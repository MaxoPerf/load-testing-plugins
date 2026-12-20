#!/usr/bin/env bash
set -euo pipefail
scripts="$(cd "$(dirname "$0")/../../scripts" && pwd)"
exec "$scripts/runtime-plugin.sh" test k6 ai-runtime
