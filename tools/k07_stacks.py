"""Decode K-07B live allocation snapshots from the diagnostic Release binary."""
import bisect
import collections
import functools
import json
import re
import struct
import subprocess
import time

TRACE = struct.Struct("<25Q")


@functools.lru_cache(maxsize=1)
def symbols(binary):
    # The probe reports offsets relative to the PIE load base.
    raw = subprocess.check_output(["nm", "-n", "--demangle=rust", binary], text=True)
    table = [(int(a, 16), name) for a, name in re.findall(r"^([0-9a-f]+) [tTwW] (.+)$", raw, re.M)]
    addresses, names = zip(*table)
    if not any("redb" in n for n in names) or not any("::" in n for n in names):
        raise RuntimeError("Release needs demangled symbols")
    return addresses, names


def describe(stack):
    # First owner on the allocation path. These are not disjoint subsystems
    # in the source tree, so preserve the actual stacks alongside summaries.
    for frame in stack:
        for tag, fragment in (("redb", "redb::"), ("raft", "openraft::"),
                              ("wal", "wal_log_store::"), ("mvcc", "mvcc::"),
                              ("transport", "msgtrans::"), ("runtime", "tokio::"),
                              ("other_koris", "koris")):
            if fragment in frame:
                return tag
    return "other"


class Profile:
    def __init__(self, root, name, server, output):
        self.root, self.name = root, name
        self.addr, self.names = symbols(server)
        self.report = output / (name + "-stacks.jsonl")
        self.rows = []
        self.report.write_text("")

    @functools.lru_cache(maxsize=65536)
    def frame(self, pc):
        i = bisect.bisect_right(self.addr, pc) - 1
        return re.sub(r"::h[0-9a-f]{16}$", "", self.names[i]) if i >= 0 else "?"

    def sample(self, data):
        path = self.root / "stack.bin"
        (self.root / "stack.request").touch()
        deadline = time.monotonic() + 8
        while not path.exists():
            if time.monotonic() > deadline:
                raise RuntimeError("missing Rust allocator snapshot")
            time.sleep(.02)
        raw = path.read_bytes()
        path.unlink()
        small, missing = struct.unpack_from("<QQ", raw)
        if missing:
            raise RuntimeError(f"tracker lost {missing} allocation records")
        live, sampled = collections.Counter(), collections.Counter()
        for row in TRACE.iter_unpack(raw[16:]):
            target = live if row[0] >= 1024 else sampled
            target[row[1:]] += row[0]
        if not live:
            raise RuntimeError("empty allocation trace")
        data["small"] = small // 1024
        data["rust"] = (small + live.total()) // 1024
        top = {}
        groups = collections.Counter()
        for label, counter in (("large", live), ("small_sample", sampled)):
            folded = collections.Counter()
            for stack, size in counter.items():
                frames = tuple(self.frame(pc) for pc in stack if pc)
                if label == "large":
                    # 16 pending timestamps fit below the large-allocation cutoff.
                    if any("VecDeque<(u64, std::time::Instant)>" in f for f in frames) and any(
                            "openraft::core::raft_core::RaftCore" in f for f in frames):
                        raise RuntimeError(f"unbounded RaftCore flush queue: {size} bytes")
                    groups[describe(frames)] += size
                folded[frames] += size
            top[label] = [(size, frames) for frames, size in folded.most_common(40)]
        data.update({k: v // 1024 for k, v in groups.items()})
        with self.report.open("a") as f:
            print(json.dumps(dict(**data, stacks=top)), file=f)
        self.rows.append((data, top["large"]))

    def finish(self, points):
        rests = points[::2] + [points[-1]]
        fields = ("seconds rust small redb mvcc raft wal runtime transport other_koris other "
                  "allocated free VmRSS wal_cached_bytes key_index_bytes applied snapshot purged synced "
                  "durable current_revision compact_revision").split()
        summary = [" ".join(k + "=" + ",".join(str(p.get(k, 0)) for p in rests) for k in fields)]
        for k in ("snapshot", "purged", "synced", "compact_revision"):
            events = [(b["seconds"], b[k], b["rust"]-a["rust"]) for (a, _), (b, _) in
                      zip(self.rows, self.rows[1:]) if b[k] != a[k]]
            summary.append(f"{k}_changes={len(events)} last={events[-4:]}")
        # Keep representative causal frames for auditing without artifact access.
        for size, frames in self.rows[-2][1][:5]:
            trace = [s[:95] for s in frames if "::" in s and "k07_alloc" not in s][:4]
            summary.append(f"{size}B " + " <- ".join(trace))
        print(f"::notice title=K07B-{self.name}::" + " | ".join(summary).replace("%", "%25"), flush=True)
