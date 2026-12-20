#!/usr/bin/env bash
set -euo pipefail
[ "$#" -eq 1 ] || { echo "usage: $0 <outdir>" >&2; exit 2; }
root="$(cd "$(dirname "$0")/../.." && pwd)"
exec "$root/scripts/runtime-plugin.sh" build jmeter ai-runtime "$1"
