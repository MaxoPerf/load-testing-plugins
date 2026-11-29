#!/usr/bin/env bash
# Runs GrpcExampleSimulation.java in Docker against a server that implements specs/echo.proto.
# Needs only Docker.
#
#   TARGET=your-test-server.example:50051 ./run.sh
#
# The connection is plaintext. Only point this at a system you are allowed to load test.
# DOCKER_ARGS adds `docker run` options (for example a --network).
set -euo pipefail
: "${TARGET:?set TARGET to host:port of the gRPC server under test}"
root="$(cd "$(dirname "$0")/../../.." && pwd)"
# shellcheck disable=SC2086 # DOCKER_ARGS is a list of options
docker run --rm --memory=3g ${DOCKER_ARGS:-} -e TARGET \
  -v "$root:/src:ro" -v m2-cache:/root/.m2 maven:3.9-eclipse-temurin-17 bash -euc '
    mkdir -p /tmp/w/gatling && cp -r /src/pom.xml /src/LICENSE /src/NOTICE /src/specs /tmp/w/
    cp -r /src/gatling/grpc /tmp/w/gatling/ && cd /tmp/w/gatling/grpc/gatling39
    rm -rf target ../target
    # test-compile generates the Java stubs of echo.proto
    mvn -B -ntp -q test-compile dependency:build-classpath -Dmdep.outputFile=/tmp/classpath
    classpath="target/classes:target/test-classes:$(cat /tmp/classpath)"
    mkdir /tmp/example && javac -d /tmp/example -cp "$classpath" ../examples/GrpcExampleSimulation.java
    java --add-opens=java.base/java.lang=ALL-UNNAMED -Dtarget="$TARGET" \
      -Dlogback.configurationFile=../src/test/resources/logback-test.xml -cp "/tmp/example:$classpath" \
      io.gatling.app.Gatling -nr -s GrpcExampleSimulation -rf /tmp/results
  '
