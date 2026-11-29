#!/bin/sh
# demo/long-running: prints one line per second for SLEEP_SECONDS seconds.
set -eu
total="${SLEEP_SECONDS:-120}"
i=0
while [ "$i" -lt "$total" ]; do
  i=$((i + 1))
  echo "tick ${i}/${total}"
  sleep 1
done
echo "long-running finished"
