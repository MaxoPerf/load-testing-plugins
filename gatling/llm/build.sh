#!/usr/bin/env bash
# Usage: build.sh <outdir>   Builds both jars in a container:
#   maxoperf-gatling-llm-<version>.jar            latest Gatling
#   maxoperf-gatling-llm-gatling39-<version>.jar  Gatling 3.9
set -euo pipefail
[ $# -eq 1 ] || { echo "usage: $0 <outdir>" >&2; exit 2; }
dir="$(cd "$(dirname "$0")" && pwd)"
root="$(cd "$dir/../.." && pwd)"
mkdir -p "$1"
out="$(cd "$1" && pwd)"
docker run --rm --memory=3g -v "$root:/repo" -v m2-cache:/root/.m2 -w /repo/gatling/llm \
  maven:3.9-eclipse-temurin-17 \
  sh -c "mvn -B -ntp -q clean package -Dmaven.test.skip=true &&
    mvn -B -ntp -q -f gatling39/pom.xml clean package -Dmaven.test.skip=true; rc=\$?
    chown -R $(id -u):$(id -g) target gatling39/target; exit \$rc"
cp "$dir"/target/maxoperf-gatling-llm-*[0-9].jar "$out/"
cp "$dir"/gatling39/target/maxoperf-gatling-llm-gatling39-*[0-9].jar "$out/"
