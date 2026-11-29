#!/usr/bin/env bash
# Rebuilds the test Jenkins from scratch (idempotent):
#   1. jgw-test-jenkins:base      - pinned Jenkins LTS + pinned plugins + provisioning scripts
#   2. a temporary prep container provisions itself and runs the seed builds
#   3. its JENKINS_HOME is exported to build/jgw-home.tar
#   4. jgw-test-jenkins:snapshot  - base + baked JENKINS_HOME (starts in seconds)
# The snapshot image stays local; nothing is pushed.
set -euo pipefail
export MSYS_NO_PATHCONV=1 MSYS2_ARG_CONV_EXCL='*'

# On Git Bash path conversion is disabled (container paths must stay as-is), so host paths
# are passed to docker in Windows form (pwd -W); elsewhere plain pwd.
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && (pwd -W 2>/dev/null || pwd))"
BASE_IMAGE="${BASE_IMAGE:-jgw-test-jenkins:base}"
SNAPSHOT_IMAGE="${SNAPSHOT_IMAGE:-jgw-test-jenkins:snapshot}"
PREP="${PREP_CONTAINER:-jgw-test-jenkins-prep}"
BUILD_DIR="$HERE/build"
SEED_TIMEOUT="${SEED_TIMEOUT:-900}"

log() { printf '[build-snapshot %s] %s\n' "$(date +%H:%M:%S)" "$*"; }
cleanup() { docker rm -fv "$PREP" >/dev/null 2>&1 || true; }
trap cleanup EXIT

start_ts=$(date +%s)
log "building $BASE_IMAGE"
docker build -t "$BASE_IMAGE" -f "$HERE/Dockerfile" "$HERE"

cleanup
log "starting prep container $PREP (provisioning + seed builds)"
docker run -d --name "$PREP" "$BASE_IMAGE" >/dev/null

waited=0
while true; do
  if docker exec "$PREP" test -f /opt/jgw-home/.jgw-seeded; then break; fi
  if docker exec "$PREP" test -f /opt/jgw-home/.jgw-seed-failed; then
    docker exec "$PREP" cat /opt/jgw-home/.jgw-seed-failed || true
    docker logs --tail 100 "$PREP"; log "seeding failed"; exit 1
  fi
  if [ "$(docker inspect -f '{{.State.Running}}' "$PREP")" != "true" ]; then
    docker logs --tail 100 "$PREP"; log "prep container exited"; exit 1
  fi
  if [ "$waited" -ge "$SEED_TIMEOUT" ]; then
    docker logs --tail 100 "$PREP"; log "timeout waiting for seed builds"; exit 1
  fi
  sleep 5; waited=$((waited + 5))
done
log "seed builds finished after ~${waited}s"
docker logs "$PREP" 2>&1 | grep 'jgw seed' || true

log "stopping prep container (graceful)"
docker stop -t 120 "$PREP" >/dev/null

mkdir -p "$BUILD_DIR"
rm -f "$BUILD_DIR/jgw-home.tar"
log "exporting JENKINS_HOME to $BUILD_DIR/jgw-home.tar"
docker cp "$PREP:/opt/jgw-home" - > "$BUILD_DIR/jgw-home.tar"
cleanup

log "building $SNAPSHOT_IMAGE"
docker build -t "$SNAPSHOT_IMAGE" --build-arg BASE_IMAGE="$BASE_IMAGE" \
  -f "$HERE/Dockerfile.snapshot" "$BUILD_DIR"

if [ "${KEEP_TAR:-0}" != "1" ]; then
  rm -f "$BUILD_DIR/jgw-home.tar"
  rmdir "$BUILD_DIR" 2>/dev/null || true
fi
log "done in $(( $(date +%s) - start_ts ))s: $SNAPSHOT_IMAGE"
docker image ls "$SNAPSHOT_IMAGE"
