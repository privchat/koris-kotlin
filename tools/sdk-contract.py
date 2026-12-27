"""Disposable plaintext loopback fixture. Arguments: server, Rust interop example, Native test."""
from pathlib import Path
import os
import runpy
import select
import socket
import subprocess
import sys
import tempfile
import threading

interop = runpy.run_path(str(Path(__file__).with_name("koris-interop.py")))


def lose_reply(command, key, env):
    """Forward the request, then disconnect on the first upstream reply."""
    marker = b"/koris/v1/data/fault/kv/" + key
    with socket.socket() as listener:
        listener.bind(("127.0.0.1", 0))
        listener.listen()
        listener.settimeout(15)

        def client():
            return subprocess.run(command, env=dict(env, KORIS_PORT=str(listener.getsockname()[1]),
                                                    KORIS_MODE="lost"), timeout=25, check=True)

        from concurrent.futures import ThreadPoolExecutor
        with ThreadPoolExecutor(1) as pool:
            job = pool.submit(client)
            with listener.accept()[0] as down, socket.create_connection(
                    ("127.0.0.1", int(env["KORIS_PORT"])), timeout=5) as up:
                sent = bytearray()
                while True:
                    readable, _, _ = select.select([up, down], [], [], 10)
                    if not readable:
                        raise TimeoutError("write did not reach the test server")
                    src = readable[0]
                    data = src.recv(65536)
                    if not data:
                        raise RuntimeError("premature EOF")
                    if src is down:
                        sent.extend(data)
                        up.sendall(data)
                    elif marker in sent:
                        break
                    else:
                        down.sendall(data)
            if sent.count(marker) != 1:
                raise RuntimeError("expected exactly one Put")
            while not job.done():
                if select.select([listener], [], [], 0.1)[0]:
                    with listener.accept()[0]:
                        raise RuntimeError("unexpected automatic reconnect")
            job.result()


def main(server, rust, native):
    port, peer, metrics = interop["ports"]()
    url = f"http://127.0.0.1:{peer}"
    env = dict(os.environ, KORIS_DISPOSABLE="1", KORIS_PORT=str(port),
               VALID_KEYS="a|_x|-0|a.b|" + "z"*128,
               INVALID_KEYS="|.|..|.hidden|a/b|a b|中文|%2f|" + "z"*129)
    with tempfile.TemporaryDirectory() as wd:
        args = [server, "--data-dir", wd+"/db", "--client-addr", f"127.0.0.1:{port}",
                "--listen-metrics-url", f"127.0.0.1:{metrics}", "--listen-peer-urls", url,
                "--initial-advertise-peer-urls", url, "--initial-cluster", "default="+url,
                "--watch-budget", "1", "--peak-revisions-per-sec", "100", "--replay-window-secs", "10"]
        with subprocess.Popen(args, cwd=wd, stdout=subprocess.DEVNULL) as node:
            try:
                interop["ready"](node, metrics)
                for mode in ("budget", "paths"):
                    subprocess.run([rust, mode], env=env, check=True, timeout=20)
                subprocess.run([native], env=dict(env, KORIS_MODE="paths"), check=True, timeout=30)
                subprocess.run([rust, "check-paths"], env=env, check=True, timeout=20)
                lose_reply([rust, "lost"], b"rust", env)
                lose_reply([native], b"kotlin", env)
                subprocess.run([rust, "check-lost"], env=env, check=True, timeout=20)
            finally:
                node.terminate()
                try:
                    node.wait(timeout=20)
                except subprocess.TimeoutExpired:
                    node.kill()
                    raise
            if node.returncode:
                raise RuntimeError("unclean shutdown")
    print("KORIS_SDK_CONTRACT_OK")


if __name__ == "__main__":
    main(*(Path(arg).resolve(strict=True) for arg in sys.argv[1:]))
