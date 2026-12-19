#!/usr/bin/env bash
set -euo pipefail
[[ $# -le 1 ]] || { echo "usage: $0 [miniperf-directory]" >&2; exit 2; }
root="$(cd "$(dirname "$0")/../.." && pwd)"
docker run --rm --network none --read-only --user "$(id -u):$(id -g)" \
  -v "$root:/plugins:ro" -w /plugins/k6-browser/ai-runtime \
  node:22.22.0-bookworm-slim node --disable-warning=ExperimentalWarning --test control.test.mjs
if [[ $# -eq 1 ]]; then
  cd "$1"
  cmp "$root/k6-browser/ai-runtime/plugin.ts" src/executors/load/k6-browser-runtime-plugin.ts
  node --test test/control-native-browser.test.mjs
fi
