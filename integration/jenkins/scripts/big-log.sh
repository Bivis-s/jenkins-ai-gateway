#!/bin/sh
# demo/big-log: prints about SIZE_MB MiB of log quickly.
# Every generated line is exactly 100 bytes including the newline and starts with a 9-digit
# line counter. A line "NEEDLE: middle of the big log" is printed half way, and
# "BIG-LOG DONE" is the last line printed by this script.
set -eu
size_mb="${SIZE_MB:-5}"
lines=$((size_mb * 1048576 / 100))
half=$((lines / 2))
echo "big-log: generating ${lines} lines (~${size_mb} MiB)"
awk -v n="$lines" -v half="$half" 'BEGIN {
  pad = "lorem ipsum dolor sit amet consectetur adipiscing elit sed do eiusmod tempor incididunt ut lab";
  pad = substr(pad, 1, 89);
  for (i = 1; i <= n; i++) {
    printf "%09d %s\n", i, pad;
    if (i == half) print "NEEDLE: middle of the big log";
  }
}'
echo "BIG-LOG DONE"
