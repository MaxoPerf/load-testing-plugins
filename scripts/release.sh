#!/usr/bin/env bash
# Usage: scripts/release.sh <tool>-<feature>-v<semver> <outdir>
# Tests the plugin, builds its artifacts into <outdir> and writes <outdir>/SHA256SUMS.
# build.sh gets the tag's version as RELEASE_VERSION. No artifact name may carry another version and
# at least one must carry the tag's; unversioned names are allowed.
set -euo pipefail
root="$(cd "$(dirname "$0")/.." && pwd)"
[ $# -eq 2 ] || { echo "usage: $0 <tag> <outdir>" >&2; exit 2; }
tag="$1"
if ! [[ "$tag" =~ ^(k6-browser|selenium|playwright|jmeter|k6|gatling|locust)-([a-z0-9]+(-[a-z0-9]+)*)-v([0-9]+\.[0-9]+\.[0-9]+(-[0-9A-Za-z.]+)?)$ ]]; then
  echo "not a release tag: $tag" >&2
  exit 2
fi
tool="${BASH_REMATCH[1]}"
feature="${BASH_REMATCH[2]}"
dir="$root/$tool/$feature"
version="${BASH_REMATCH[4]}"
[ -x "$dir/build.sh" ] || { echo "no plugin to release at $dir" >&2; exit 2; }
mkdir -p "$2"
out="$(cd "$2" && pwd)"
[ -z "$(ls -A "$out")" ] || { echo "$out is not empty" >&2; exit 2; }

"$root/scripts/test.sh" "$dir"
RELEASE_VERSION="$version" "$dir/build.sh" "$out"
[ -n "$(ls -A "$out")" ] || { echo "$dir/build.sh produced nothing" >&2; exit 1; }
versioned=0
for file in "$out"/*; do
  name="${file##*/}"
  if [[ "$feature" == ai-runtime || "$feature" == correlation ]] &&
      [[ ! -f "$file" || "$name" != "$tool-$feature-$version.tar.gz" ]]; then
    echo "unexpected runtime archive identity: $name" >&2
    exit 1
  fi
  numbers="$(grep -oE '[0-9]+\.[0-9]+\.[0-9]+' <<<"$name" || true)"
  [ -n "$numbers" ] || continue
  if [[ "$name" != *"$version"* ]] || grep -qvxF "${version%%-*}" <<<"$numbers"; then
    echo "artifact $name does not carry version $version" >&2
    exit 1
  fi
  versioned=1
done
[ "$versioned" -eq 1 ] || { echo "no artifact name carries version $version" >&2; exit 1; }
(cd "$out" && sha256sum -- * >SHA256SUMS)
cat "$out/SHA256SUMS"
