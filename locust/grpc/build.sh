#!/usr/bin/env bash
# Usage: build.sh <outdir>   Builds the wheel and sdist in a container.
set -euo pipefail
[ $# -eq 1 ] || { echo "usage: $0 <outdir>" >&2; exit 2; }
dir="$(cd "$(dirname "$0")" && pwd)"
mkdir -p "$1"
out="$(cd "$1" && pwd)"
# Fixed timestamp: the same sources give the same wheel, so it can be pinned by checksum.
docker run --rm --memory=2g --user "$(id -u):$(id -g)" -e HOME=/tmp -e SOURCE_DATE_EPOCH=315532800 \
  -v "$dir:/src:ro" -v "$out:/out" python:3.11-slim bash -euc '
    mkdir /tmp/w
    cp -r /src/pyproject.toml /src/README.md /src/LICENSE /src/src /tmp/w/
    find /tmp/w -name "*.egg-info" -prune -exec rm -rf {} +
    find /tmp/w -name __pycache__ -prune -exec rm -rf {} +
    python -m venv /tmp/venv
    /tmp/venv/bin/pip install -q build
    /tmp/venv/bin/python -m build --outdir /out /tmp/w
  '
