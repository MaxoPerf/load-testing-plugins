#!/usr/bin/env bash
# Usage: build.sh <outdir>. Writes the npm tarball and the single-file module.
set -euo pipefail
[ $# -eq 1 ] || { echo "usage: $0 <outdir>" >&2; exit 2; }
here="$(cd "$(dirname "$0")" && pwd)"
version="$(sed -n 's/^  "version": "\(.*\)",$/\1/p' "$here/package.json")"
if [ -n "${RELEASE_VERSION:-}" ] && [ "$RELEASE_VERSION" != "$version" ]; then
  echo "build.sh: RELEASE_VERSION $RELEASE_VERSION does not match the package version $version" >&2
  exit 1
fi
mkdir -p "$1"
out="$(cd "$1" && pwd)"
stage="$(mktemp -d)"
trap 'rm -rf "$stage"' EXIT

# Files are listed one by one so a local token file can never be packed.
mkdir "$stage/bin" "$stage/examples"
cp "$here"/{index.js,index.d.ts,package.json,README.md} "$here"/../../{LICENSE,NOTICE} "$stage"/
cp "$here/bin/login.mjs" "$stage/bin/"
cp "$here"/examples/*.js "$stage/examples/"

timeout 120 docker run --rm --memory=2g --user "$(id -u):$(id -g)" -e HOME=/tmp \
  -v "$stage:/stage:ro" -v "$out:/out" -w /stage node:22 npm pack --pack-destination /out
cp "$here/index.js" "$out/maxoperf-k6-oauth2.js"
