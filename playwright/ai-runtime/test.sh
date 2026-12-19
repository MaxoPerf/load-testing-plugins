#!/usr/bin/env bash
set -euo pipefail
root="$(cd "$(dirname "$0")/../.." && pwd)"
docker run --rm --network none --read-only --user "$(id -u):$(id -g)" \
  -v "$root:/plugins:ro" -w /plugins/playwright/ai-runtime \
  node:22.22.0-bookworm-slim node --disable-warning=ExperimentalWarning --test control.test.mjs
if [[ $# -eq 1 ]]; then
  cd "$1"
  cmp "$root/playwright/ai-runtime/plugin.ts" src/executors/functional/playwright-runtime-plugin.ts
  node --test test/control-playwright.test.mjs
fi
