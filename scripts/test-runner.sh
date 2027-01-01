#!/bin/sh
# Run a test binary, echo its output, and surface failures as workflow
# annotations so they can be read without opening the Actions log.
# Exit code is the test binary's own, unchanged.
out=$(mktemp)
"$@" >"$out" 2>&1
code=$?
cat "$out"
if [ "$code" -ne 0 ]; then
  grep -E "FAILED|panicked at|assertion|left:|right:|error\[|failures:" "$out" | head -20 | while IFS= read -r line; do
    echo "::error::test failure: $line"
  done
  tail -15 "$out" | while IFS= read -r line; do
    echo "::error::test tail: $line"
  done
fi
rm -f "$out"
exit "$code"
