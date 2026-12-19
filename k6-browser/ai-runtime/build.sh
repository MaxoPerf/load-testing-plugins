#!/usr/bin/env bash
set -euo pipefail
[[ $# -eq 1 ]] || { echo "usage: $0 <outdir>" >&2; exit 2; }
root="$(cd "$(dirname "$0")/../.." && pwd)"
"$root/k6-browser/ai-runtime/test.sh"
mkdir -p "$1"
docker run --rm --network none --read-only --user "$(id -u):$(id -g)" \
  -v "$root:/plugins:ro" -w /plugins -v "$(cd "$1" && pwd):/out" \
  node:22.22.0-bookworm-slim tar -czf "/out/k6-browser-ai-runtime-${RELEASE_VERSION:-0.1.0}.tar.gz" \
  LICENSE NOTICE specs/ai-runtime.md k6-browser/ai-runtime/{plugin.ts,control.test.mjs,README.md,test.sh,build.sh}
