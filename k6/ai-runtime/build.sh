#!/usr/bin/env bash
set -euo pipefail
[ "$#" -eq 1 ] || { echo "usage: $0 <outdir>" >&2; exit 2; }
scripts="$(cd "$(dirname "$0")/../../scripts" && pwd)"
exec "$scripts/runtime-plugin.sh" build k6 ai-runtime "$1"
