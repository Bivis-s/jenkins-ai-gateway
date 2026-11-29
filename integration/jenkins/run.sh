#!/usr/bin/env bash
# Starts a test Jenkins instance from the snapshot image and waits until it serves /login.
#   integration/jenkins/run.sh <name> <hostPort>
# Several instances can run at once on different ports. Remove one with:
#   docker rm -fv <name>        (-v also drops the unused anonymous /var/jenkins_home volume)
set -euo pipefail
export MSYS_NO_PATHCONV=1 MSYS2_ARG_CONV_EXCL='*'

if [ $# -ne 2 ]; then
  echo "usage: $0 <container-name> <host-port>" >&2
  exit 2
fi
NAME="$1"
PORT="$2"
IMAGE="${SNAPSHOT_IMAGE:-jgw-test-jenkins:snapshot}"
TIMEOUT="${START_TIMEOUT:-180}"

if ! docker image inspect "$IMAGE" >/dev/null 2>&1; then
  echo "image $IMAGE not found; run integration/jenkins/build-snapshot.sh first" >&2
  exit 1
fi

start=$(date +%s)
docker run -d --name "$NAME" -p "127.0.0.1:${PORT}:8080" \
  --label jgw-test-jenkins=1 "$IMAGE" >/dev/null

while true; do
  code=$(curl -s -o /dev/null -w '%{http_code}' "http://127.0.0.1:${PORT}/login" || true)
  if [ "$code" = "200" ]; then break; fi
  if [ "$(docker inspect -f '{{.State.Running}}' "$NAME" 2>/dev/null)" != "true" ]; then
    docker logs --tail 50 "$NAME" >&2 || true
    echo "container $NAME is not running" >&2
    exit 1
  fi
  if [ $(( $(date +%s) - start )) -ge "$TIMEOUT" ]; then
    echo "timeout: $NAME did not become ready on port $PORT" >&2
    exit 1
  fi
  sleep 1
done
echo "$NAME ready at http://127.0.0.1:${PORT}/ after $(( $(date +%s) - start ))s"
