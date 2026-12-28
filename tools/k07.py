"""Linux Release equal-work comparison. Each arm owns an isolated single-node store."""
import concurrent.futures
import json
import os
from pathlib import Path
import re
import runpy
import subprocess
import sys
import tempfile
import time
import traceback
import urllib.request

interop = runpy.run_path(str(Path(__file__).with_name("koris-interop.py")))
server, test = (Path(x).resolve(strict=True) for x in sys.argv[1:])
epochs = 8
rounds = int(os.getenv("KORIS_ROUNDS", "25"))
workers = int(os.getenv("KORIS_WORKERS", "8"))
output = Path("build/k07").resolve()
output.mkdir(parents=True, exist_ok=True)
arms = {"idle": 0, "put": 0, "put-compact": 1000, "session-compact": 1000,
        "watch": 0, "watch-compact": 1000}
if os.getenv("K07_CACHE_PAIR") == "1":
    arms = {"put": 0, "put-small": 0, "watch": 0, "watch-small": 0,
            "watch-compact": 1000, "watch-compact-small": 1000}
    arms.update({"watch-compact-budget": 1000, "watch-compact-nowal": 1000,
                 "watch-compact-tiny": 1000})
sampling = os.getenv("K07_STACKS") == "1"
if sampling:
    # Keep stack bookkeeping out of the RSS and Memcheck reference runs.
    import k07_stacks
    arms = {"watch-compact": 1000, "watch-small": 1000, "put-compact": 1000,
            "watch-slow": 1000, "watch-wide": 10000, "watch-short": 1000}
ports = interop["ports"](3 * len(arms))


def run(name, retention, addresses):
    client, peer, metrics = addresses
    url = f"http://127.0.0.1:{peer}"
    args = [server, "--client-addr", f"127.0.0.1:{client}",
            "--listen-metrics-url", f"127.0.0.1:{metrics}", "--listen-peer-urls", url,
            "--initial-advertise-peer-urls", url, "--initial-cluster", f"default={url}",
            "--auto-compaction-retention", str(retention)]
    if retention and os.getenv("K07_RATE_WINDOW") == "1":
        args[-2:] = ["--peak-revisions-per-sec", str(retention // 10),
                     "--replay-window-secs", "10", "--watch-budget", str(workers * 2)]
    if name.endswith("-budget"):
        args += ["--cache-budget-bytes", str(40 << 20)]
    if name.endswith("-small"):
        args += ["--engine-cache-bytes", str(8 * 1024 * 1024)]
    if name.endswith("-nowal"):
        args += ["--wal-cache-bytes", "0"]
    if name.endswith("-tiny"):
        args += ["--engine-cache-bytes", str(2 << 20)]
    if sampling:
        args += ["--snapshot-count", {"watch-slow": "20000", "watch-short": "2000"}.get(name, "5000")]
    profile = name.split("-")[0]
    http = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    with tempfile.TemporaryDirectory() as tmp, (output / (name + ".jsonl")).open("w") as report, \
            tempfile.TemporaryFile() as log, subprocess.Popen(
                args, cwd=tmp, stdout=log, stderr=subprocess.STDOUT,
                env=dict(os.environ, K07_OBSERVE="1", TOKIO_WORKER_THREADS="2",
                         RUST_LOG="warn,koris::server::wire=debug")) as node:
        root = Path(tmp)
        proc = Path(f"/proc/{node.pid}")
        start = time.monotonic()

        sampler = k07_stacks.Profile(root, name, server, output) if sampling else None

        def sample(phase):
            if node.poll() is not None:
                raise RuntimeError(f"{name} server stopped")
            status = (proc / "status").read_text()
            used, mapped, free = (int(x) // 1024 for x in (root / "heap").read_text().split())
            data = dict(seconds=round(time.monotonic()-start), phase=phase, allocated=used+mapped,
                        mapped=mapped, free=free, fd=len(list((proc / "fd").iterdir())))
            for field in ["VmRSS", "RssAnon", "RssFile", "Threads"]:
                data[field] = int(re.search(rf"^{field}:\s+(\d+)", status, re.M)[1])
            with http.open(f"http://127.0.0.1:{metrics}/metrics", timeout=5) as response:
                body = response.read().decode()
            for key in ("current_revision", "compact_revision", "watcher_total"):
                match = re.search(rf"^etcd_debugging_mvcc_{key}\s+([0-9.e+-]+)", body, re.M)
                data[key] = int(float(match[1])) if match else None
            for key in ("key_index_bytes", "value_cache_bytes", "wal_cached_bytes"):
                match = re.search(rf"^fastetcd_{key}\s+([0-9.e+-]+)", body, re.M)
                if not match:
                    raise RuntimeError("missing gauge: " + key)
                data[key] = int(float(match[1])) // 1024
            for key in ("watch_resyncs_total", "watch_lag_cancels_total", "wal_segments"):
                match = re.search(rf"^fastetcd_{key}\s+([0-9.e+-]+)", body, re.M)
                if not match:
                    raise RuntimeError("missing counter: " + key)
                data[key] = int(float(match[1]))
            for key, metric in (("applied", "etcd_server_proposals_applied_total"),
                                ("snapshot", "koris_raft_snapshot_index"),
                                ("purged", "koris_raft_purged_index"),
                                ("synced", "koris_wal_synced_purge_index"),
                                ("durable", "fastetcd_checkpoint_durable_applied_index")):
                match = re.search(rf"^{metric}\s+([0-9.e+-]+)", body, re.M)
                if not match:
                    raise RuntimeError("missing gauge: " + metric)
                data[key] = int(float(match[1]))
            # Correlate arms without relying on their different startup times.
            data["monotonic_ms"] = time.monotonic_ns() // 1_000_000
            for resource in ("cpu", "io", "memory"):
                pressure = Path("/proc/pressure", resource)
                if pressure.is_file():
                    for kind, total in re.findall(r"^(some|full) .*total=(\d+)", pressure.read_text(), re.M):
                        data[f"{resource}_{kind}_us"] = int(total)
            for metric in ("queue_depth", "wait_max_us", "rejected_total", "expired_total", "cancelled_total"):
                match = re.search(rf"^koris_proposal_{metric}\s+([0-9.e+-]+)", body, re.M)
                if match:
                    data["proposal_" + metric] = int(float(match[1]))
            for gauge in ("wal_fsync_max", "wal_fsync_inflight", "checkpoint_max"):
                match = re.search(rf"^fastetcd_{gauge}_seconds\s+([0-9.e+-]+)", body, re.M)
                if match:
                    data[gauge + "_ms"] = round(1000 * float(match[1]), 3)
            if sampler:
                sampler.sample(data)
            if name.endswith("-budget"):
                budget = re.search(r"^fastetcd_value_cache_budget_bytes\s+([0-9.e+-]+)", body, re.M)
                if not budget or int(float(budget[1])) != (40 << 20) // 5:
                    raise RuntimeError("wrong value cache share")
            print(json.dumps(data), file=report, flush=True)
            return data

        def rest(phase, duration):
            deadline = time.monotonic() + duration
            while time.monotonic() < deadline:
                time.sleep(min(15, max(0, deadline-time.monotonic())))
                last = sample(phase)
            return last

        try:
            interop["ready"](node, metrics)
            points = [rest("ready", 10)]
            for epoch in range(1, epochs + 1):
                phase = f"load{epoch}"
                if profile == "idle":
                    rest(phase, rounds * 10)
                else:
                    env = dict(os.environ, KORIS_DISPOSABLE="1", KORIS_PORT=str(client),
                               K07_VERIFY_RELEASE="1", KORIS_MODE="soak", KORIS_SECONDS="1", KORIS_ROUNDS=str(rounds),
                               KORIS_PROFILE=profile, KORIS_WORKERS=str(workers))
                    with tempfile.TemporaryFile() as out, subprocess.Popen(
                            [test], env=env, stdout=out, stderr=subprocess.STDOUT, cwd=tmp) as child:
                        deadline = time.monotonic() + rounds * 16 + 90
                        try:
                            while child.poll() is None:
                                if time.monotonic() > deadline:
                                    raise TimeoutError(name)
                                try:
                                    child.wait(timeout=4 if sampling else 15)
                                except subprocess.TimeoutExpired:
                                    sample(phase)
                            out.seek(0)
                            text = out.read().decode(errors="replace")
                            marker = f"KORIS_SOAK_OK workers={workers} batches={workers*rounds*100}"
                            if child.returncode or marker not in text.splitlines():
                                raise RuntimeError(name + " epoch " + str(epoch) + "\n" + text[:3000] + "\n" + text[-900:])
                        finally:
                            if child.poll() is None:
                                child.kill()
                points.append(sample(phase))
                point = rest(f"rest{epoch}", 60)
                points.append(point)
                if profile != "idle" and point["current_revision"] - points[-3]["current_revision"] < workers * rounds * 100:
                    raise RuntimeError(f"{name} missing writes: {point}")
                if not retention and point["compact_revision"]:
                    raise RuntimeError(f"{name} unexpected compaction: {point}")
            (root / "trim.request").touch()
            points.append(rest("trim", 15))
            if not (root / "trim.done").exists():
                raise RuntimeError("missing trim probe")
            if sampler:
                sampler.finish(points)
            fields = ["applied", "snapshot", "purged", "synced", "durable", "seconds", "Threads", "VmRSS", "RssAnon", "allocated", "free", "fd", "current_revision",
                      "compact_revision", "watcher_total", "key_index_bytes", "value_cache_bytes", "wal_cached_bytes",
                      "watch_resyncs_total", "watch_lag_cancels_total", "wal_segments"]
            if profile != "idle" and not (0 < points[-1]["synced"] <= points[-1]["purged"] <= points[-1]["snapshot"]):
                raise RuntimeError(f"{name} missing snapshot/purge evidence: {points[-1]}")
            if not sampling:
                print(f"::notice title=K07-{name}::" + " ".join(
                    f"{key}=" + ",".join(str(p[key]) for p in points) for key in fields), flush=True)
            if points[-1]["watcher_total"] != 0 or (profile != "idle" and not points[-1]["current_revision"]):
                raise RuntimeError(f"{name} incomplete measurements or outstanding subscriptions")
            for point in points[2:-1:2]:
                if point["watcher_total"] != 0 or point["fd"] > points[0]["fd"] + 2:
                    raise RuntimeError(f"{name} idle resources: {point}")
                if retention and point["current_revision"] - point["compact_revision"] > retention + 1:
                    raise RuntimeError(f"{name} compaction behind: {point}")
            if retention and not points[-1]["compact_revision"]:
                raise RuntimeError(f"{name} compaction not observed")
        except Exception:
            # Do not seek the server's shared log descriptor while it is writing.
            size = os.fstat(log.fileno()).st_size
            tail = os.pread(log.fileno(), min(size, 65536), max(size-65536, 0))
            for line in tail.decode(errors="replace").splitlines():
                if any(marker in line for marker in ("closing bound session", "slow raft WAL fdatasync",
                        "request rejected or deadline exceeded", "retrying missed session probe",
                        "session keepalive timed out", "session marker lookup failed")):
                    print(name, line, file=sys.stderr)
            raise
        finally:
            node.terminate()
            try:
                node.wait(timeout=25)
            except subprocess.TimeoutExpired:
                node.kill()
                raise
            if node.returncode:
                log.seek(0)
                raise RuntimeError(name + log.read().decode(errors="replace")[-1200:])


parallel = int(os.getenv("K07_PARALLEL_ARMS", str(len(arms))))
if not 1 <= parallel <= len(arms):
    raise ValueError("invalid K07_PARALLEL_ARMS")
with concurrent.futures.ThreadPoolExecutor(parallel) as pool:
    jobs = {pool.submit(run, name, retention, ports[i*3:i*3+3]): name
            for i, (name, retention) in enumerate(arms.items())}
    failed = []
    for job in concurrent.futures.as_completed(jobs):
        try:
            job.result()
        except Exception:
            failed.append(jobs[job])
            print(f"K-07 arm failed: {jobs[job]}", file=sys.stderr, flush=True)
            traceback.print_exc()
    if failed:
        raise RuntimeError(f"K-07 failed arms: {', '.join(sorted(failed))}")
