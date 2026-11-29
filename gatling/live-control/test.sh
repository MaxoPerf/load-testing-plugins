#!/usr/bin/env bash
# Unit and integration tests on every supported Gatling version, plus the schema contract check.
# Run through scripts/test.sh, which builds the testkit image.
set -euo pipefail
dir="$(cd "$(dirname "$0")" && pwd)"
root="$(cd "$dir/../.." && pwd)"
# shellcheck source=../../scripts/lib.sh
. "$root/scripts/lib.sh"

start_testkit
for gatling in 3.9.5 3.16.1; do
  echo "=== Gatling $gatling ==="
  rc=0
  docker run --rm --memory=3g --network "container:$TESTKIT_CONTAINER" \
    -v "$TESTKIT_CERT_DIR:/certs:ro" -e TESTKIT_HTTP_PORT \
    -v "$root:/repo" -v m2-cache:/root/.m2 -w /repo/gatling/live-control \
    maven:3.9-eclipse-temurin-17 \
    sh -c "mvn -B -ntp clean verify -Dgatling.version=$gatling; rc=\$?; chown -R $(id -u):$(id -g) target; exit \$rc" ||
    rc=$?
  [ "$rc" -eq 0 ] || exit "$rc"
  require_its "$dir"
  docker run --rm -v "$root:/repo:ro" python:3.11 sh -c \
    "pip install -q --root-user-action=ignore jsonschema==4.23.0 pyyaml==6.0.2 &&
     python /repo/gatling/live-control/validate_contract.py /repo/specs/schemas /repo/gatling/live-control/target/contract"
done
