#!/bin/sh
# Build step of demo/drift-params: prints the parameters the build received. The integration tests
# change the job's parameter definitions and restore them afterwards.
set -eu
echo "GREETING=${GREETING:-}"
echo "TARGET=${TARGET:-}"
echo "OLD=${OLD:-}"
echo "FLAG=${FLAG:-}"
echo "ADDED_LATER=${ADDED_LATER:-}"
