#!/usr/bin/env bash
# Exercise the server only. The Kotlin process is a separate, uninstrumented driver.
set -euo pipefail
mkdir -p build/k07
export K07_SERVER="$(realpath "$1")"
export TOKIO_WORKER_THREADS=2 KORIS_WORKERS=2 KORIS_ROUNDS=${KORIS_ROUNDS:-3} KORIS_PROFILE=${KORIS_PROFILE:-watch}
label="$KORIS_PROFILE-$KORIS_ROUNDS"
export K07_LOG="$PWD/build/k07/memcheck-$label.log"
cat > build/k07/memcheck-server <<'SH'
#!/usr/bin/env bash
exec valgrind --tool=memcheck --leak-check=full --show-leak-kinds=definite,indirect,possible --num-callers=32 \
  --errors-for-leak-kinds=definite,indirect --error-exitcode=85 --undef-value-errors=no \
  --log-file="$K07_LOG" "$K07_SERVER" "$@"
SH
chmod +x build/k07/memcheck-server
rc=0
python3 -Bu tools/koris-interop.py build/k07/memcheck-server "$2" --soak 300 || rc=$?
tail -18 "$K07_LOG"
echo "::notice title=K07-Memcheck-$label::$(grep -E 'definitely lost:|indirectly lost:|possibly lost:|still reachable:|ERROR SUMMARY:' "$K07_LOG" | tr '\n' ' ')"
python3 - "$K07_LOG" "$label" <<'PYTHON'
import re
import sys
from pathlib import Path

text = re.sub(r"^==[0-9]+== ?", "", Path(sys.argv[1]).read_text(), flags=re.M)
records = [x for x in text.split("\n\n") if "possibly lost in loss record" in x]
def compact(record):
    head = record.splitlines()[0]
    frames = re.findall(r"(?:at|by) 0x[0-9a-fA-F]+: (.*)", record)
    symbols = [f.split(" (in ")[0] for f in frames]
    first = [s[:78] for s in symbols[:3]]
    owner = next((s[:110] for s in symbols if "koris::server::" in s), "")
    return head + " " + " > ".join(first + [owner])


summary = " | ".join(compact(x) for x in records) or "no possible losses"
print("::notice title=K07-stacks-" + sys.argv[2] + "::" + summary[:12000].replace("%", "%25"))
PYTHON
grep -q 'ERROR SUMMARY: 0 errors' "$K07_LOG"
exit "$rc"
