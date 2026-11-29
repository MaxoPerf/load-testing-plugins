#!/usr/bin/env bash
# Runs LiveControlSimulation.java in Docker with the HTTP endpoint on, pauses it, resumes it with
# 2 users, then waits for it to finish. Needs only Docker.
#
#   TARGET_URL=https://your-test-system.example ./run.sh
#
# Only point this at a system you are allowed to load test. DOCKER_ARGS adds `docker run` options
# (for example a --network).
set -euo pipefail
: "${TARGET_URL:?set TARGET_URL to the system under test}"
root="$(cd "$(dirname "$0")/../../.." && pwd)"
# shellcheck disable=SC2086 # DOCKER_ARGS is a list of options
docker run --rm --memory=3g ${DOCKER_ARGS:-} -e TARGET_URL -e GATLING_VERSION="${GATLING_VERSION:-3.9.5}" \
  -v "$root:/src:ro" -v m2-cache:/root/.m2 maven:3.9-eclipse-temurin-17 bash -euc '
    mkdir -p /tmp/w/gatling && cp -r /src/pom.xml /src/LICENSE /src/NOTICE /tmp/w/
    cp -r /src/gatling/live-control /tmp/w/gatling/ && cd /tmp/w/gatling/live-control
    rm -rf target
    mvn -B -ntp -q compile dependency:build-classpath -Dgatling.version="$GATLING_VERSION" \
      -Dmdep.outputFile=/tmp/classpath
    classpath="target/classes:$(cat /tmp/classpath)"
    mkdir /tmp/example && javac -d /tmp/example -cp "$classpath" examples/LiveControlSimulation.java

    export MAXOPERF_RUNTIME_DIR=/tmp/maxoperf-runtime MAXOPERF_LIVE_CONTROLS_HTTP_PORT=6565
    java --add-opens=java.base/java.lang=ALL-UNNAMED -DbaseUrl="$TARGET_URL" \
      -DpeakLoad=5 -Dthroughput=10 -DdurationSeconds=30 \
      -Dlogback.configurationFile=src/test/resources/logback-test.xml -cp "/tmp/example:$classpath" \
      io.gatling.app.Gatling -nr -s LiveControlSimulation -rf /tmp/results &
    gatling=$!

    patch() { curl -fsS -X PATCH localhost:6565/state -H "Content-Type: application/json" -d "$1"; echo; }
    until curl -fs localhost:6565/state >/dev/null; do
      kill -0 $gatling || exit 1
      sleep 1
    done
    sleep 5;  echo "--- pause";             patch "{\"paused\":true}"
    sleep 5;  echo "--- resume, 2 users";   patch "{\"paused\":false,\"virtualUsers\":2}"
    wait $gatling
  '
