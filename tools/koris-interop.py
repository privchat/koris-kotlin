#!/usr/bin/env python3
"""Start koris, run the Native contract, restart on the same data and verify clean recovery."""
from contextlib import ExitStack
from concurrent.futures import ThreadPoolExecutor
from threading import Event
import os
import base64
import hashlib
import ipaddress
import json
import re
import secrets
from pathlib import Path
import socket
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request


def ports(count=3):
    with ExitStack() as stack:
        sockets = [stack.enter_context(socket.socket()) for _ in range(count)]
        for sock in sockets:
            sock.bind(("127.0.0.1", 0))
        return [sock.getsockname()[1] for sock in sockets]


def ready(process, metrics):
    http = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    deadline = time.monotonic() + 30
    while time.monotonic() < deadline:
        if process.poll() is not None:
            raise RuntimeError("koris failed to start")
        try:
            with http.open(f"http://127.0.0.1:{metrics}/readyz", timeout=1) as response:
                if response.status == 200:
                    return
        except (OSError, urllib.error.URLError):
            time.sleep(0.1)
    raise TimeoutError("koris readiness timeout")


def check_client_boundary(server):
    for flag, reason in [
        ("--client-addr=0.0.0.0:0", b"loopback client address"),
        ("--enable-grpc-gateway=true", b"unexpected argument"),
        ("--admin-addr=0.0.0.0:0", b"admin requires loopback"),
    ]:
        with tempfile.TemporaryDirectory() as work:
            check = subprocess.run([server, flag], cwd=work, timeout=10, capture_output=True)
            if not check.returncode or reason not in check.stderr or list(Path(work).iterdir()):
                raise RuntimeError(f"client boundary failed for {flag}")


def pin(directory, name):
    pem = subprocess.check_output(["openssl", "x509", "-in", name, "-pubkey", "-noout"], cwd=directory)
    der = subprocess.check_output(["openssl", "pkey", "-pubin", "-outform", "DER"], input=pem)
    return base64.b64encode(hashlib.sha256(der).digest()).decode()


def verify_admin(server, directory, host, client, admin, password):
    """Exercise the real diagnostic CLI and the private HTTP allowlist."""

    def ctl(*args, cert="server.pem", token=None, ok=True):
        env = dict(os.environ)
        env.pop("KORIS_TOKEN", None)
        if args[0] == "login":
            env["KORIS_PASSWORD"] = password
        if token:
            env["KORIS_TOKEN"] = token
        p = subprocess.run([server.with_name("korisctl"), "--addr", f"{host}:{client}",
                            "--pin", pin(directory, cert), *args], env=env, cwd=directory, timeout=12,
                           capture_output=True, text=True)
        if (p.returncode == 0) != ok:
            raise RuntimeError(f"korisctl {args[0]} returned {p.returncode}: {p.stderr[:150]}")
        return p.stdout.strip()

    for ca, name, ok in [("root.pem", host, True), ("other.pem", host, False),
                         ("root.pem", "wrong.example", False)]:
        probe = subprocess.run([server.with_name("korisctl"), "--addr", f"{host}:{client}",
                                "--ca", ca, "--server-name", name, "login", "root"],
                               env=dict(os.environ, KORIS_PASSWORD=password), cwd=directory,
                               stdout=subprocess.DEVNULL, stderr=subprocess.PIPE, timeout=12)
        if (probe.returncode == 0) != ok:
            raise RuntimeError(f"CA policy mismatch for {ca}, {name}")
    ctl("status", cert="other.pem", ok=False)
    token = ctl("login", "root")
    if not token:
        raise RuntimeError("empty token")
    http = urllib.request.build_opener(urllib.request.ProxyHandler({}))

    def inspect(name, bearer, expected):
        headers = {"Authorization": "Bearer " + bearer} if bearer else {}
        req = urllib.request.Request(f"http://127.0.0.1:{admin}/v1/{name}", headers=headers)
        try:
            with http.open(req, timeout=5) as reply:
                if expected != reply.status or "result" not in json.load(reply):
                    raise RuntimeError("invalid inspection response")
        except urllib.error.HTTPError as e:
            if e.code != expected:
                raise

    inspect("status", None, 401)
    inspect("members", "invalid", 403)
    inspect("auth/disable", token, 404)
    for name in ("status", "members", "leases"):
        json.loads(ctl(name, token=token))
        inspect(name, token, 200)
    data = json.loads(ctl("get", "/koris/v1/data/test/config/orders/current", token=token))
    if base64.b64decode(data["kvs"][0]["value"]) != b"v3":
        raise RuntimeError("incorrect CLI configuration pointer")
    print("KORIS_ADMIN_OK")


def certificates(directory, host, rotate):
    for name in ("root", "other"):
        subprocess.run(["openssl", "req", "-x509", "-nodes", "-newkey", "rsa:2048",
                        "-days", "1", "-subj", f"/CN=koris-{name}-ca", "-addext", "basicConstraints=critical,CA:TRUE",
                        "-keyout", name + ".key", "-out", name + ".pem"],
                       cwd=directory, check=True, stderr=subprocess.PIPE)
    Path(directory, "extensions").write_text(
        f"subjectAltName=IP:{host}\nbasicConstraints=critical,CA:FALSE\nextendedKeyUsage=serverAuth\n")
    leaves = ["server", "next"] if rotate else ["server"]
    roots = ["root", "other"]
    for leaf, root in zip(leaves, roots):
        subprocess.run(["openssl", "req", "-new", "-nodes", "-newkey", "rsa:2048", "-subj", "/CN=koris.test",
                        "-keyout", leaf + ".key", "-out", leaf + ".csr"], cwd=directory, check=True, stderr=subprocess.PIPE)
        subprocess.run(["openssl", "x509", "-req", "-in", leaf + ".csr", "-CA", root + ".pem", "-CAkey", root + ".key",
                        "-CAcreateserial", "-days", "1", "-extfile", "extensions", "-out", leaf + ".pem"],
                       cwd=directory, check=True, stderr=subprocess.PIPE)
    return leaves, roots


def run(server, test, directory):
    check_client_boundary(server)
    client, peer, metrics, admin = ports(4)
    url = f"http://127.0.0.1:{peer}"
    password = secrets.token_hex(20)
    host = str(ipaddress.ip_address(os.getenv("KORIS_TLS_HOST", "127.0.0.1")))
    rotate = os.getenv("KORIS_ROTATION") == "1"
    if rotate and not os.getenv("KORIS_RUST_INTEROP"):
        raise RuntimeError("rotation requires Rust interop")
    leaves, roots = certificates(directory, host, rotate)
    stages = [("live", 0, []), ("restart", 0, []), ("tls", 0, [0])]
    if rotate:
        stages += [
            ("overlap", 0, [1, 0]), ("switch", 1, [0, 1]),
            ("rollback", 0, [0, 1]), ("reswitch", 1, [1, 0]),
            ("retire", 1, [1]), ("restore-trust", 1, [0, 1]),
            ("restore-old", 0, [1, 0]), ("final", 1, [1]),
        ]
    for phase, active, trust in stages:
        started = time.monotonic()
        restart = phase != "live"
        args = [
            server, "--data-dir", directory + "/db", "--client-addr", f"127.0.0.1:{client}",
            "--listen-metrics-url", f"127.0.0.1:{metrics}", "--listen-peer-urls", url,
            "--initial-advertise-peer-urls", url, "--initial-cluster", f"default={url}",
            "--initial-cluster-state", "existing" if restart else "new",
        ]
        if trust:
            args[4] = f"{host}:{client}"
            args += ["--admin-addr", f"127.0.0.1:{admin}"]
            args += ["--cert-file", leaves[active] + ".pem", "--key-file", leaves[active] + ".key"]
        with tempfile.TemporaryFile() as log:
            try:
                with subprocess.Popen(args, cwd=directory, env=dict(os.environ, RUST_LOG="info"),
                                      stdout=log, stderr=subprocess.STDOUT) as process:
                    try:
                        ready(process, metrics)
                        env = dict(os.environ, KORIS_PORT=str(client), KORIS_DISPOSABLE="1")
                        env.pop("KORIS_RESTART", None)
                        env.pop("KORIS_MODE", None)
                        env["KORIS_TEST_PASSWORD"] = password
                        env["KORIS_CACHE_PATH"] = str(Path(directory, "cache.bin"))
                        if trust:
                            if phase == "tls":
                                verify_admin(server, directory, host, client, admin, password)
                            ca = [Path(directory, name + ".pem").read_text() for name in roots]
                            env.update(KORIS_MODE="tls" if phase == "tls" else "rotation",
                                       KORIS_HOST=host, KORIS_STAGE=phase,
                                       KORIS_CA="".join(ca[i] for i in trust),
                                       KORIS_WRONG_CA=ca[1 - active])
                            if rotate:
                                pins = [pin(directory, leaf + ".pem") for leaf in leaves]
                                env.update(KORIS_PINS=",".join(pins[i] for i in trust),
                                           KORIS_REJECT_PIN=pins[1 - active])
                        elif restart:
                            env["KORIS_RESTART"] = "1"
                        rust = env.get("KORIS_RUST_INTEROP") if phase == "live" else None
                        if rust:
                            subprocess.run([rust, "seed"], env=env, cwd=directory, check=True, timeout=15)
                        run_test = subprocess.run([test], env=env, cwd=directory, timeout=50,
                                                  stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
                        print(run_test.stdout.decode(errors="replace"))
                        run_test.check_returncode()
                        if rust:
                            subprocess.run([rust, "verify"], env=env, cwd=directory, check=True, timeout=15)
                            print("KORIS_RUST_KOTLIN_OK")
                        marker = b"KORIS_RESTART_OK" if restart else b"KORIS_LIVE_OK"
                        if trust:
                            marker = b"KORIS_TLS_OK" if phase == "tls" else b"KORIS_ROTATION_OK"
                            if rotate and b"KORIS_KOTLIN_PIN_OK" not in run_test.stdout.splitlines():
                                raise RuntimeError("Kotlin pin contract missing")
                            if env.get("KORIS_RUST_INTEROP"):
                                result = subprocess.run([env["KORIS_RUST_INTEROP"], "tls"], env=env,
                                               cwd=directory, check=True, timeout=25, stdout=subprocess.PIPE)
                                print(result.stdout.decode())
                                if rotate and b"KORIS_PIN_OK" not in result.stdout.splitlines():
                                    raise RuntimeError("Rust pin contract missing")
                                print(f"TLS stage={phase} elapsed={time.monotonic()-started:.3f}s")
                        if phase == "live" and not {b"KORIS_SESSION_PUSH_OK",b"KORIS_CACHE_OK"} <= set(run_test.stdout.splitlines()):
                            raise RuntimeError("missing session/push contract")
                        if marker not in run_test.stdout.splitlines():
                            raise RuntimeError("Native interop contract did not execute")
                    finally:
                        process.terminate()
                        try:
                            process.wait(timeout=20)
                        except subprocess.TimeoutExpired:
                            process.kill()
                            raise
                log.seek(0)
                output = log.read()
                if (process.returncode or b"not closed cleanly" in output or
                        b"applied state is durable; stopped" not in output or
                        b"session drain incomplete" in output):
                    raise RuntimeError("koris did not shut down cleanly")
            except Exception:
                log.seek(0)
                print(log.read().decode(errors="replace")[-3000:], file=sys.stderr)
                raise


def roll(test, directory, ports, processes, start, handoff):
    leaves, roots = certificates(directory, "127.0.0.1", True)
    pins = [pin(directory, leaf + ".pem") for leaf in leaves]
    ca = [Path(directory, root + ".pem").read_text() for root in roots]
    # Same CSR, issuer and key as the good leaf. Only the SAN changes.
    ext = Path(directory, "extensions")
    ext.write_text(ext.read_text().replace("127.0.0.1", "192.0.2.1"))
    subprocess.run(["openssl", "x509", "-req", "-in", "server.csr", "-CA", "root.pem",
                    "-CAkey", "root.key", "-CAcreateserial", "-days", "1", "-extfile", "extensions",
                    "-out", "wrong.pem"], cwd=directory, check=True, stderr=subprocess.PIPE)

    def probe(i, mode="status", trust=(0, 1)):
        env = dict(os.environ, KORIS_PORT=str(ports[i]), KORIS_DISPOSABLE="1",
                   KORIS_MODE="roll-" + mode, KORIS_STAGE=secrets.token_hex(10),
                   KORIS_CA="".join(ca[j] for j in trust),
                   KORIS_PINS=",".join(pins[j] for j in trust) if mode != "pin" else pins[0])
        result = subprocess.run([test], cwd=directory, env=env, text=True, timeout=30,
                                stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
        if result.returncode or "KORIS_ROLL_OK" not in result.stdout or (
                mode == "write" and "KORIS_WRITE_OK" not in result.stdout):
            raise RuntimeError(result.stdout[-3500:])
        if mode in ("pin", "san"):
            return
        return re.search(r"KORIS_NODE (\d+) (\d+)", result.stdout).groups()

    def stop(i):
        node = processes[i]
        node.terminate()
        if node.wait(timeout=20):
            raise RuntimeError(f"unclean node shutdown {i}")

    def leader(nodes):
        until = time.monotonic() + 30
        while time.monotonic() < until:
            votes = {i: probe(i) for i in nodes}
            for i, (member, elected) in votes.items():
                if member == elected != "0" and all(v[1] == elected for v in votes.values()):
                    return i
            time.sleep(.1)
        raise TimeoutError(votes)

    nodes = [0, 1, 2]
    for i in nodes:
        start(i, leaf="wrong" if i == 0 else "server")
    for i in nodes:
        ready(processes[i], ports[i+6])
    probe(0, "san", (0,))
    stop(0)
    start(0, True)
    ready(processes[0], ports[6])
    first = leader(nodes)
    probe(first, "write", (0,))
    print("KORIS_SAN_OK")
    if handoff == "--maintenance":
        seconds = int(os.getenv("KORIS_TRAFFIC_SECONDS", "0"))
        if not 0 <= seconds <= 60:
            raise ValueError("KORIS_TRAFFIC_SECONDS must be 0..60")
        for crash in (False, True):
            victim = leader(nodes)
            env = dict(os.environ, KORIS_PORT=str(ports[0]), KORIS_DISPOSABLE="1",
                       KORIS_MODE="traffic", KORIS_STAGE=secrets.token_hex(8),
                       KORIS_PEERS=",".join(str(p) for p in ports[:3]),
                       KORIS_CA="".join(ca), KORIS_PINS=",".join(pins))
            path = Path(directory, "traffic.log")
            with path.open("w") as log:
                writer = subprocess.Popen([test], cwd=directory, env=env, stdout=log, stderr=subprocess.STDOUT)
                try:
                    deadline = time.monotonic() + 30 + seconds
                    while "TRAFFIC_READY" not in path.read_text():
                        if writer.poll() is not None or time.monotonic() > deadline:
                            raise RuntimeError(path.read_text()[:1800])
                        time.sleep(.025)
                    if crash:
                        processes[victim].kill()
                        processes[victim].wait(timeout=10)
                    else:
                        stop(victim)
                    result = writer.wait(timeout=65 + seconds * 8)
                    data = path.read_text()
                    expected = "Disconnected" if crash else "Draining"
                    if result or "TRAFFIC_EXIT " + expected not in data or "TRAFFIC_OK" not in data:
                        raise RuntimeError(data[:2100])
                    print(*[s for s in data.splitlines() if s.startswith("TRAFFIC_")], sep="\n")
                finally:
                    if writer.poll() is None:
                        writer.kill()
                        writer.wait()
            start(victim, True, "next")
            ready(processes[victim], ports[victim+6])
            probe(victim, "status", (1,))
            probe(leader(nodes), "write")

        # Freeze only our two disposable followers. No voting majority is available.
        import signal
        victim = leader(nodes)
        others = [i for i in nodes if i != victim]
        path = Path(directory, f"node{victim}.log")
        offset = path.stat().st_size
        begin = time.monotonic()
        try:
            for i in others:
                processes[i].send_signal(signal.SIGSTOP)
            stop(victim)
        finally:
            for i in others:
                processes[i].send_signal(signal.SIGCONT)
        output = path.read_bytes()[offset:]
        if (b"planned leader handoff confirmed" in output or b"applied state is durable; stopped" not in output
                or not (b"handoff failed" in output or b"handoff deadline exceeded" in output)):
            raise RuntimeError("missing bounded transfer failure")
        print(f"NO_QUORUM_STOP_OK elapsed={time.monotonic()-begin:.3f}s")
        start(victim, True, "next")
        ready(processes[victim], ports[victim+6])
        probe(leader(nodes), "write")
        print("KORIS_MAINTENANCE_OK")
        return

    for victim in [i for i in nodes if i != first] + [first]:
        old = leader(nodes)
        log = Path(directory, f"node{victim}.log")
        offset = log.stat().st_size
        # A single writer keeps probing while the target stops and rejoins.
        # Each attempt uses a fresh value, including after an ambiguous result.
        survivors = [i for i in nodes if i != victim]
        finished, recovered = Event(), Event()
        attempts, confirmed = [], []

        def traffic():
            # Only a caller informed of the maintenance plan can exclude the
            # departing leader up front. Discovery time counts toward recovery.
            target = leader(survivors) if handoff == "--planned" and old == victim else old
            while not finished.is_set():
                before = time.monotonic()
                try:
                    probe(target, "write")
                except (RuntimeError, subprocess.TimeoutExpired):
                    attempts.append((before, time.monotonic(), False))
                    target = leader(survivors)
                else:
                    attempts.append((before, time.monotonic(), True))
                    if target in survivors:
                        if not confirmed:
                            confirmed.append(attempts[-1][1])
                        recovered.set()
                finished.wait(.1)

        probe(old, "write")
        with ThreadPoolExecutor(max_workers=1) as pool:
            begin = time.monotonic()
            processes[victim].terminate()
            worker = pool.submit(traffic)
            try:
                if processes[victim].wait(timeout=20):
                    raise RuntimeError("unclean shutdown")
                if not recovered.wait(35):
                    raise TimeoutError("no confirmed write")
                if handoff:
                    output = re.sub(rb"\x1b\[[0-9;]*m", b"", log.read_bytes()[offset:])
                    if (b"client requests drained" not in output or
                            b"applied state is durable; stopped" not in output or
                            b"session drain incomplete" in output):
                        raise RuntimeError("incomplete planned shutdown")
                    if old == victim:
                        match = re.search(rb"planned leader handoff confirmed.*target=(\d+)", output)
                        if not match or probe(leader(survivors))[0] != match[1].decode():
                            raise RuntimeError("unconfirmed leader handoff")
                start(victim, True, "next")
                ready(processes[victim], ports[victim+6])
                probe(victim, "status", (1,))
                probe(victim, "pin")
                current = leader(nodes)
            finally:
                finished.set()
                worker.result()
        probe(current, "write")
        recovery = confirmed[0] - begin
        failures = sum(not ok for _, _, ok in attempts)
        print(f"ROLL node={victim} leader={victim == old} recovery={recovery:.3f}s "
              f"rejoined={time.monotonic()-begin:.3f}s failed={failures}/{len(attempts)}")
    for i in nodes:
        probe(i, "status", (1,))
    probe(leader(nodes), "write", (1,))
    print("KORIS_ROLLING_OK")


def cluster(server, test, directory, rolling=False, handoff=False):
    reserved = ports(9)
    nodes = list(range(3))
    peer = [f"http://127.0.0.1:{p}" for p in reserved[3:6]]
    group = ",".join(f"n{i}={peer[i]}" for i in nodes)
    cluster_token = secrets.token_hex(16)
    processes = {}

    def start(i, existing=False, leaf="server"):
        args = [server, "--name", f"n{i}", "--data-dir", f"n{i}",
                "--client-addr", f"127.0.0.1:{reserved[i]}",
                "--listen-metrics-url", f"127.0.0.1:{reserved[i+6]}",
                "--listen-peer-urls", peer[i], "--initial-advertise-peer-urls", peer[i],
                "--initial-cluster", group, "--initial-cluster-state", "existing" if existing else "new"]
        if handoff == "--maintenance":
            args += ["--initial-cluster-token", cluster_token]
        if handoff:
            args += ["--handoff-on-term"]
        if rolling:
            args += ["--cert-file", leaf + ".pem", "--key-file",
                     ("server" if leaf == "wrong" else leaf) + ".key"]
        with Path(directory, f"node{i}.log").open("ab") as log:
            processes[i] = subprocess.Popen(args, cwd=directory, stdout=log, stderr=subprocess.STDOUT,
                                             env=dict(os.environ, RUST_LOG="info") if handoff else None)

    def invoke(i, mode):
        env = dict(os.environ, KORIS_PORT=str(reserved[i]), KORIS_DISPOSABLE="1",
                   KORIS_MODE=mode)
        p = subprocess.run([test], cwd=directory, env=env, stdout=subprocess.PIPE,
                           stderr=subprocess.STDOUT, text=True, timeout=35)
        match = re.search(r"KORIS_NODE (\d+) (\d+)", p.stdout)
        if p.returncode or not match or (mode != "status" and "KORIS_CLUSTER_OK" not in p.stdout):
            raise RuntimeError(p.stdout[:1200])
        return match.groups()

    def elect():
        until = time.monotonic() + 30
        while time.monotonic() < until:
            votes = {i: invoke(i, "status") for i in processes}
            for i, (member, leader) in votes.items():
                if member == leader != "0" and all(v[1] == leader for v in votes.values()):
                    print("elected", i, votes)
                    return i
            time.sleep(.25)
        raise TimeoutError(votes)

    try:
        if rolling:
            return roll(test, directory, reserved, processes, start, handoff)
        for i in nodes:
            start(i)
        for i in nodes:
            ready(processes[i], reserved[i+6])
        old = elect()
        invoke(old, "create")
        victim = processes[old]
        marker = Path(directory, "bound.log")
        with marker.open("w") as output:
            env = dict(os.environ, KORIS_PORT=str(reserved[old]),
                       KORIS_DISPOSABLE="1", KORIS_MODE="hold",
                       KORIS_PEERS=",".join(str(reserved[i]) for i in nodes if i != old))
            holder = subprocess.Popen([test], cwd=directory, env=env, stdout=output, stderr=subprocess.STDOUT)
            try:
                until = time.monotonic() + 15
                while "KORIS_BOUND" not in marker.read_text():
                    if holder.poll() is not None or time.monotonic() >= until:
                        raise RuntimeError(marker.read_text()[-1200:])
                    time.sleep(.1)
                def query(*args):
                    cmd = [server.with_name("korisctl"), "--addr", f"127.0.0.1:{reserved[old]}", *args]
                    return json.loads(subprocess.check_output(cmd, cwd=directory, timeout=8))

                key = query("get", "/koris/v1/data/cluster/services/failover/old")["kvs"][0]
                if int(query("ttl", str(key["lease"]))["TTL"]) <= 0:
                    raise RuntimeError("missing active session TTL")
                victim.kill()
                victim.wait()
                if holder.wait(timeout=27) or "KORIS_TRANSFER_OK" not in marker.read_text():
                    raise RuntimeError(marker.read_text()[:1400])
                print("KORIS_TRANSFER_OK")
            finally:
                if holder.poll() is None:
                    holder.kill()
                holder.wait()
        del processes[old]
        invoke(elect(), "update")
        start(old, True)
        ready(processes[old], reserved[old+6])
        elect()
        for i in nodes:
            until = time.monotonic() + 20
            while True:
                try:
                    invoke(i, "read")
                    break
                except RuntimeError:
                    if time.monotonic() >= until:
                        raise
                    time.sleep(.25)
        print("KORIS_CLUSTER_OK")
    except Exception:
        for log in Path(directory).glob("node*.log"):
            print(log.read_text()[-700:])
        raise
    finally:
        for process in processes.values():
            process.terminate()
        for process in processes.values():
            try:
                process.wait(timeout=15)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait()


def soak(server, test, directory, seconds):
    if seconds < 1:
        raise ValueError("positive --soak duration required")
    client, peer, metrics = ports()
    url = f"http://127.0.0.1:{peer}"
    args = [server, "--data-dir", directory + "/db", "--client-addr", f"127.0.0.1:{client}",
            "--listen-metrics-url", f"127.0.0.1:{metrics}", "--listen-peer-urls", url,
            "--initial-advertise-peer-urls", url, "--initial-cluster", f"default={url}"]
    if "KORIS_SOAK_RETENTION" in os.environ:
        retention = int(os.environ["KORIS_SOAK_RETENTION"])
        if retention < 0:
            raise ValueError("negative retention")
        args.extend(["--auto-compaction-retention", str(retention)])
    env = dict(os.environ, KORIS_PORT=str(client), KORIS_DISPOSABLE="1",
               KORIS_MODE="soak", KORIS_SECONDS=str(seconds))
    with tempfile.TemporaryFile() as log, subprocess.Popen(args, cwd=directory, stdout=log,
                                                          stderr=subprocess.STDOUT) as node:
        try:
            ready(node, metrics)
            start = time.monotonic()
            idle = int(os.environ.get("KORIS_SOAK_IDLE", "0"))

            def sample(stage):
                rss = subprocess.check_output(["ps", "-o", "rss=", "-p", str(node.pid)], text=True)
                files = subprocess.check_output(["lsof", "-nP", "-p", str(node.pid), "-Ff"], text=True)
                count = sum(f.startswith("f") and f[1:].isdigit() for f in files.splitlines())
                print(f"{stage} server_rss_KiB={rss.strip()} fd={count}", flush=True)

            if idle > 0:
                sample("ready")
            with tempfile.TemporaryFile() as out, subprocess.Popen([test], cwd=directory, env=env,
                    stdout=out, stderr=subprocess.STDOUT) as child:
                try:
                    while child.poll() is None:
                        elapsed = int(time.monotonic() - start)
                        if elapsed > seconds + 120 or node.poll() is not None:
                            raise RuntimeError("soak timeout or server stopped")
                        rss = subprocess.check_output(["ps", "-o", "rss=", "-p", str(node.pid)], text=True)
                        print(f"elapsed={elapsed} server_rss_KiB={rss.strip()}", flush=True)
                        try:
                            child.wait(timeout=15)
                        except subprocess.TimeoutExpired:
                            pass
                    out.seek(0)
                    result = out.read().decode(errors="replace")
                    print(result[-1600:])
                    if child.returncode or "KORIS_SOAK_OK" not in result:
                        raise RuntimeError("soak failed")
                finally:
                    if child.poll() is None:
                        child.kill()
            if idle > 0:
                sample("client_exit")
                time.sleep(idle)
                sample("idle")
        finally:
            node.terminate()
            try:
                node.wait(timeout=20)
            except subprocess.TimeoutExpired:
                node.kill()
                raise
        if node.returncode:
            raise RuntimeError("unclean shutdown")


if __name__ == "__main__":
    with tempfile.TemporaryDirectory() as work:
        if sys.argv[3:] in (["--rolling"], ["--rolling", "--handoff"], ["--rolling", "--planned"], ["--rolling", "--maintenance"]):
            cluster(*(Path(arg).resolve(strict=True) for arg in sys.argv[1:3]), work, rolling=True, handoff=sys.argv[4] if len(sys.argv) == 5 else None)
            sys.exit(0)
        if len(sys.argv) == 5 and sys.argv[3] == "--soak":
            soak(*(Path(arg).resolve(strict=True) for arg in sys.argv[1:3]), work, int(sys.argv[4]))
            sys.exit(0)
        run(*(Path(arg).resolve(strict=True) for arg in sys.argv[1:]), work)
        cluster(*(Path(arg).resolve(strict=True) for arg in sys.argv[1:]), work)
