#!/usr/bin/env bash
# Usage: to-v1.sh <outdir>. Writes the source variant that builds against k6 1.8.1: the same files with
# the k6 2.x import paths rewritten, plus go.mod.v1 / go.sum.v1.
set -euo pipefail
[ $# -eq 1 ] || { echo "usage: $0 <outdir>" >&2; exit 2; }
here="$(cd "$(dirname "$0")" && pwd)"
mkdir -p "$1"
cp "$here"/*.go "$1"/
if [ -d "$here/testdata" ]; then cp -r "$here/testdata" "$1"/; fi
# In the plugin repository the licence files live at its root; in the mirror, next to the sources.
for file in LICENSE NOTICE; do
  if [ -f "$here/$file" ]; then cp "$here/$file" "$1"/; else cp "$here/../../$file" "$1"/; fi
done
sed -i 's#go\.k6\.io/k6/v2#go.k6.io/k6#g' "$1"/*.go
cp "$here/go.mod.v1" "$1/go.mod"
cp "$here/go.sum.v1" "$1/go.sum"
