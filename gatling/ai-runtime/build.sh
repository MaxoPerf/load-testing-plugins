#!/usr/bin/env bash
set -euo pipefail
here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
exec "$here/../../scripts/runtime-plugin.sh" build gatling ai-runtime "${1:?Usage: build.sh <outdir>}"
