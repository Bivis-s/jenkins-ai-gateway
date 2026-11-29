#!/bin/sh
# Stage "Package" of demo/pipeline-stages.
set -eu
mkdir -p dist
tar -czf dist/app.tar.gz build
echo "Packaged dist/app.tar.gz ($(wc -c < dist/app.tar.gz) bytes)"
