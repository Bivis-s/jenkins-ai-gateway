#!/bin/sh
# Build step of demo/freestyle-params and demo/freestyle-batch (which has no SECRET_PW).
# No "set -x": SECRET_PW must never be traced.
set -eu
echo "GREETING=${GREETING}"
echo "NOTES<<EOF"
printf '%s\n' "${NOTES}"
echo "EOF"
echo "FLAG=${FLAG}"
echo "TARGET=${TARGET}"
if [ -n "${SECRET_PW:-}" ]; then echo "SECRET_PW is set (value not printed)"; else echo "SECRET_PW is empty"; fi

rm -rf out
mkdir -p out/nested
printf 'greeting=%s\ntarget=%s\nflag=%s\nbuild=%s\n' "${GREETING}" "${TARGET}" "${FLAG}" "${BUILD_NUMBER}" > out/result.txt

# out/nested/data.bin: 4096 bytes, the byte sequence 0x00..0xFF repeated 16 times (deterministic).
: > out/nested/data.bin
block=$(mktemp)
i=0
while [ "$i" -lt 256 ]; do
  # shellcheck disable=SC2059
  printf "\\$(printf '%03o' "$i")" >> "$block"
  i=$((i + 1))
done
j=0
while [ "$j" -lt 16 ]; do cat "$block" >> out/nested/data.bin; j=$((j + 1)); done
rm -f "$block"
echo "wrote $(wc -c < out/result.txt) bytes to out/result.txt and $(wc -c < out/nested/data.bin) bytes to out/nested/data.bin"
