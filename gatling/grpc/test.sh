#!/usr/bin/env bash
# Unit and integration tests of both builds (latest Gatling and 3.9.5) against the testkit.
# Run through scripts/test.sh, which builds the testkit image.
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
    -v "$TESTKIT_CERT_DIR:/certs:ro" \
    -e TESTKIT_GRPC_PORT -e TESTKIT_GRPC_TLS_PORT -e TESTKIT_GRPC_MTLS_PORT \
    -v "$root:/repo" -v m2-cache:/root/.m2 -w /repo/gatling/grpc \
    maven:3.9-eclipse-temurin-17 \
    sh -c "mvn -B -ntp -f $module/pom.xml clean verify \
        org.apache.maven.plugins:maven-dependency-plugin:3.8.1:tree -DoutputFile=target/dependency-tree.txt; rc=\$?
      chown -R $(id -u):$(id -g) $module/target; exit \$rc" ||
    rc=$?
  [ "$rc" -eq 0 ] || exit "$rc"
  require_its "$dir/$module"
  # Gatling's own gRPC module (any io.gatling gRPC artifact) is Enterprise-licensed: never allow it.
  if grep -E 'io\.gatling[^:]*:gatling-[a-z-]*grpc' "$dir/$module/target/dependency-tree.txt"; then
    echo "gatling/grpc/$module: forbidden dependency" >&2
    exit 1
  fi
done
