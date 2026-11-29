#!/bin/sh
# Stage "Build" of demo/pipeline-stages.
set -eu
echo "Building: FAIL=${FAIL:-false} SLEEP_SECONDS=${SLEEP_SECONDS:-0} BUILD_NUMBER=${BUILD_NUMBER}"
# Raw ANSI colour sequences (ESC [ ... m) on purpose.
printf '\033[32mGREEN: compilation ok\033[0m \033[1;31mBOLD RED: not an error\033[0m \033[33mYELLOW: warning-ish\033[0m\n'
# One very long line: "LONGLINE:" + 6000 x 'x' + ":END" (6013 characters).
printf 'LONGLINE:'; head -c 6000 /dev/zero | tr '\000' 'x'; printf ':END\n'
sleep "${SLEEP_SECONDS:-0}"
rm -rf build
mkdir -p build
echo "artifact from build ${BUILD_NUMBER}" > build/app.txt
echo "Build stage done"
