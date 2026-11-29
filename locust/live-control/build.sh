#!/usr/bin/env bash
# Usage: build.sh <outdir>   writes the wheel and the sdist into <outdir>.
set -euo pipefail
[ $# -eq 1 ] || { echo "usage: $0 <outdir>" >&2; exit 2; }
plugin="$(cd "$(dirname "$0")" && pwd)"
mkdir -p "$1"
out="$(cd "$1" && pwd)"

# Build from a copy so the source tree gets no build/ or egg-info.
build='set -e
work="$(mktemp -d)"
trap "rm -rf \"$work\"" EXIT
cp -r "$1/pyproject.toml" "$1/README.md" "$1/LICENSE" "$1/src" "$work/"
find "$work" -name "__pycache__" -prune -exec rm -rf {} +
find "$work" -name "*.egg-info" -prune -exec rm -rf {} +
python -m pip install -q --disable-pip-version-check build
python -m build -q --outdir "$2" "$work"'

# Inside a container already (the test image) or on a machine without Docker: build directly.
if [ -f /.dockerenv ] || ! command -v docker >/dev/null; then
  bash -c "$build" build "$plugin" "$out"
else
  docker run --rm --memory=1g --user "$(id -u):$(id -g)" -e HOME=/tmp \
    -v "$plugin:/src:ro" -v "$out:/out" python:3.11-slim \
    bash -c "python -m venv /tmp/venv && . /tmp/venv/bin/activate && $build" build /src /out
fi
