#!/bin/sh
# Transparent rustc wrapper. Only in the CI test job it captures rustc's
# stderr and re-emits error lines as workflow annotations, so a desktop
# compile/link failure can be read without opening the Actions log.
# Everywhere else (local, check/apk/smoke jobs) it execs rustc directly.
if [ "$GITHUB_JOB" != "test" ]; then
  exec "$@"
fi
out=$(mktemp)
err=$(mktemp)
"$@" >"$out" 2>"$err"
code=$?
cat "$out"
cat "$err" >&2
if [ "$code" -ne 0 ]; then
  grep -E "^error" "$err" | head -20 | while IFS= read -r line; do
    echo "::error::rustc: $line"
  done
  tail -15 "$err" | while IFS= read -r line; do
    echo "::error::rustc tail: $line"
  done
fi
rm -f "$out" "$err"
exit "$code"
