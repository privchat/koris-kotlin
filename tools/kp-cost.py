"""Compare isolated release builds. Pass a directory containing {binary,json}-{server,client}."""
import os
from pathlib import Path
import runpy
import subprocess
import sys
import tempfile
import time

interop = runpy.run_path(str(Path(__file__).with_name("koris-interop.py")))


def sample(pid):
    rss = subprocess.check_output(["ps", "-p", str(pid), "-o", "rss="], text=True)
    files = subprocess.check_output(["lsof", "-nP", "-p", str(pid), "-Ff"], text=True)
    print("rss_kib", int(rss), "fd", sum(f.startswith("f") and f[1:].isdigit()
                                         for f in files.splitlines()))


def run(base, mode):
    client, peer, metrics = interop["ports"]()
    url = f"http://127.0.0.1:{peer}"
    with tempfile.TemporaryDirectory() as wd, tempfile.TemporaryFile() as log:
        args = [base / f"{mode}-server", "--data-dir", wd + "/db",
                "--client-addr", f"127.0.0.1:{client}",
                "--listen-metrics-url", f"127.0.0.1:{metrics}", "--listen-peer-urls", url,
                "--initial-advertise-peer-urls", url, "--initial-cluster", f"default={url}"]
        print(mode)
        with subprocess.Popen(args, cwd=wd, stdout=log, stderr=log) as node:
            try:
                interop["ready"](node, metrics)
                sample(node.pid)
                subprocess.run([base / f"{mode}-client"], cwd=wd, check=True,
                               env=dict(os.environ, KORIS_PORT=str(client)), timeout=180)
                sample(node.pid)
                time.sleep(16)
                sample(node.pid)
            finally:
                node.terminate()
                try:
                    node.wait(timeout=10)
                except subprocess.TimeoutExpired:
                    node.kill()


if __name__ == "__main__":
    for name in ("json", "binary", "binary", "json"):
        run(Path(sys.argv[1]).resolve(), name)
