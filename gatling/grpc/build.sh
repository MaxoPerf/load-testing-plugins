#!/usr/bin/env bash
# Usage: build.sh <outdir>
# Builds, for the latest Gatling and for 3.9.5, the plugin jar and the self-contained -all jar.
set -euo pipefail
[ $# -eq 1 ] || { echo "usage: $0 <outdir>" >&2; exit 2; }
dir="$(cd "$(dirname "$0")" && pwd)"
root="$(cd "$dir/../.." && pwd)"
mkdir -p "$1"
out="$(cd "$1" && pwd)"
version="$(sed -n 's:^  <version>\(.*\)</version>:\1:p' "$root/pom.xml")"
[ -n "$version" ] || { echo "build.sh: no version in $root/pom.xml" >&2; exit 1; }

for module in . gatling39; do
  docker run --rm --memory=3g -v "$root:/repo" -v m2-cache:/root/.m2 -w /repo/gatling/grpc \
    maven:3.9-eclipse-temurin-17 \
    sh -c "mvn -B -ntp -q -f $module/pom.xml clean package -Dmaven.test.skip=true; rc=\$?
      chown -R $(id -u):$(id -g) $module/target; exit \$rc"
done

for name in "maxoperf-gatling-grpc" "maxoperf-gatling-grpc-gatling39"; do
  module="$dir"
  [ "$name" = maxoperf-gatling-grpc ] || module="$dir/gatling39"
  for jar in "$name-$version.jar" "$name-$version-all.jar"; do
    cp "$module/target/$jar" "$out/$jar" || { echo "build.sh: $jar was not built" >&2; exit 1; }
  done
done
