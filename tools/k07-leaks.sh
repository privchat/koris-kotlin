#!/usr/bin/env bash
# Exercise the server only. The Kotlin process is a separate, uninstrumented driver.
set -euo pipefail
mkdir -p build/k07
export K07_SERVER="$(realpath "$1")"
export K07_LOG="$PWD/build/k07/memcheck.log"
cat > build/k07/memcheck-server <<'SH'
#!/usr/bin/env bash
exec valgrind --tool=memcheck --leak-check=full --show-leak-kinds=definite,indirect \
  --errors-for-leak-kinds=definite,indirect --error-exitcode=85 --undef-value-errors=no \
  --log-file="$K07_LOG" "$K07_SERVER" "$@"
SH
chmod +x build/k07/memcheck-server
export TOKIO_WORKER_THREADS=2 KORIS_WORKERS=2 KORIS_ROUNDS=3 KORIS_PROFILE=watch
rc=0
python3 -Bu tools/koris-interop.py build/k07/memcheck-server "$2" --soak 90 || rc=$?
tail -18 "$K07_LOG"
echo "::notice title=K07-Memcheck::$(grep -E 'definitely lost:|indirectly lost:|possibly lost:|still reachable:|ERROR SUMMARY:' "$K07_LOG" | tr '\n' ' ')"
grep -q 'ERROR SUMMARY: 0 errors' "$K07_LOG"
exit "$rc"
