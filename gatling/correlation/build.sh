#!/usr/bin/env bash
set -euo pipefail
root="$(cd "$(dirname "$0")/../.." && pwd)"
export PLUGIN_FEATURE=correlation
exec "$root/scripts/runtime-plugin.sh" build gatling "$@"
