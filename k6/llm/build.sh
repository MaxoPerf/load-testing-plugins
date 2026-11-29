#!/usr/bin/env bash
# Usage: build.sh <outdir>. Writes xk6-maxoperf-llm-v1src-<version>.tar.gz, the source to build
# against k6 1.8.1. No k6 binary is published.
set -euo pipefail
[ $# -eq 1 ] || { echo "usage: $0 <outdir>" >&2; exit 2; }
here="$(cd "$(dirname "$0")" && pwd)"
version=0.1.0
if [ -n "${RELEASE_VERSION:-}" ] && [ "$RELEASE_VERSION" != "$version" ]; then
  echo "build.sh: RELEASE_VERSION $RELEASE_VERSION does not match the package version $version" >&2
  exit 1
fi
mkdir -p "$1"
out="$(cd "$1" && pwd)"
stage="$(mktemp -d)"
trap 'rm -rf "$stage"' EXIT

"$here/to-v1.sh" "$stage/v1src"
rm -rf "$stage"/v1src/testdata "$stage"/v1src/*_test.go # users only need what gets compiled
tar -C "$stage" --sort=name --owner=0 --group=0 --numeric-owner \
  -czf "$out/xk6-maxoperf-llm-v1src-$version.tar.gz" v1src
