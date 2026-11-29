#!/usr/bin/env bash
# Usage: build.sh <outdir>   Writes <outdir>/maxoperf-jmeter-oauth2-0.1.0.jar (no tests).
set -euo pipefail
[ $# -eq 1 ] || { echo "usage: $0 <outdir>" >&2; exit 2; }
root="$(cd "$(dirname "$0")/../.." && pwd)"
jar=maxoperf-jmeter-oauth2-0.1.0.jar
mkdir -p "$1"
# The container runs as root (shared Maven cache volume): hand target/ back afterwards.
docker run --rm --memory=3g -v "$root:/work" -v m2-cache:/root/.m2 -w /work maven:3.9-eclipse-temurin-17 \
  bash -c 'mvn -B -ntp -f jmeter/oauth2/pom.xml clean package -DskipTests; rc=$?; chown -R '"$(id -u):$(id -g)"' jmeter/oauth2/target; exit $rc'
cp "$root/jmeter/oauth2/target/$jar" "$1/"
