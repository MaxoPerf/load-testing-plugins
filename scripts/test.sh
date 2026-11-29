#!/usr/bin/env bash
# Usage: scripts/test.sh <plugin-dir>
# Builds the testkit image if missing, then runs <plugin-dir>/test.sh with TESTKIT_IMAGE set.
set -euo pipefail
scripts="$(cd "$(dirname "$0")" && pwd)"
[ $# -eq 1 ] || { echo "usage: $0 <plugin-dir>" >&2; exit 2; }
[ -x "$1/test.sh" ] || { echo "$1/test.sh is missing or not executable" >&2; exit 2; }
dir="$(cd "$1" && pwd)"
export TESTKIT_IMAGE="${TESTKIT_IMAGE:-maxoperf-testkit:local}"
docker image inspect "$TESTKIT_IMAGE" >/dev/null 2>&1 || "$scripts/build-testkit.sh"
exec "$dir/test.sh"
