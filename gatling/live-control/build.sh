#!/usr/bin/env bash
# Usage: build.sh <outdir>   Builds maxoperf-gatling-live-control-<version>.jar in a container.
set -euo pipefail
[ $# -eq 1 ] || { echo "usage: $0 <outdir>" >&2; exit 2; }
dir="$(cd "$(dirname "$0")" && pwd)"
root="$(cd "$dir/../.." && pwd)"
mkdir -p "$1"
out="$(cd "$1" && pwd)"
docker run --rm --memory=3g -v "$root:/repo" -v m2-cache:/root/.m2 -w /repo/gatling/live-control \
  maven:3.9-eclipse-temurin-17 \
  sh -c "mvn -B -ntp -q clean package -DskipTests; rc=\$?; chown -R $(id -u):$(id -g) target; exit \$rc"
cp "$dir"/target/maxoperf-gatling-live-control-*[0-9].jar "$out/"
