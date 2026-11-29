#!/usr/bin/env bash
# Unit and integration tests of both builds (latest Gatling and 3.9.5), then the check that neither
# adds a runtime dependency. Run through scripts/test.sh, which builds the testkit image.
set -euo pipefail
dir="$(cd "$(dirname "$0")" && pwd)"
root="$(cd "$dir/../.." && pwd)"
# shellcheck source=../../scripts/lib.sh
. "$root/scripts/lib.sh"

start_testkit
for module in . gatling39; do
  echo "=== $module ==="
  rc=0
  docker run --rm --memory=3g --network "container:$TESTKIT_CONTAINER" \
    -v "$TESTKIT_CERT_DIR:/certs:ro" -e TESTKIT_HTTP_PORT \
    -v "$root:/repo" -v m2-cache:/root/.m2 -w /repo/gatling/llm \
    maven:3.9-eclipse-temurin-17 \
    sh -c "mvn -B -ntp -f $module/pom.xml clean verify \
        org.apache.maven.plugins:maven-dependency-plugin:3.8.1:list -DincludeScope=runtime \
        -DoutputFile=target/runtime-dependencies.txt; rc=\$?
      chown -R $(id -u):$(id -g) $module/target; exit \$rc" ||
    rc=$?
  [ "$rc" -eq 0 ] || exit "$rc"
  require_its "$dir/$module"
  if grep -E ':(compile|runtime)' "$dir/$module/target/runtime-dependencies.txt"; then
    echo "gatling/llm/$module: unexpected runtime dependencies" >&2
    exit 1
  fi
done
