#!/usr/bin/env bash
# Compiles the plugin and runs LlmSimulation in Docker. Needs only Docker.
#
#   BASE_URL=https://your-llm.example/v1 MODEL=your-model LLM_API_KEY=... ./run.sh
#
# BASE_URL is an OpenAI compatible endpoint. Only point this at a system you are allowed to load
# test. GATLING_VERSION is 3.9.5 (default) or 3.16.1; EXAMPLE_LANG is java (default) or scala.
# DOCKER_ARGS adds `docker run` options (for example a --network).
set -euo pipefail
: "${BASE_URL:?set BASE_URL to the OpenAI compatible endpoint, including /v1}"
: "${MODEL:?set MODEL}"
root="$(cd "$(dirname "$0")/../../.." && pwd)"
# shellcheck disable=SC2086 # DOCKER_ARGS is a list of options
docker run --rm --memory=3g ${DOCKER_ARGS:-} -e BASE_URL -e MODEL -e LLM_API_KEY \
  -e GATLING_VERSION="${GATLING_VERSION:-3.9.5}" -e EXAMPLE_LANG="${EXAMPLE_LANG:-java}" \
  -v "$root:/src:ro" -v m2-cache:/root/.m2 maven:3.9-eclipse-temurin-17 bash -euc '
    mkdir -p /tmp/w/gatling && cp -r /src/pom.xml /src/LICENSE /src/NOTICE /tmp/w/
    cp -r /src/gatling/llm /tmp/w/gatling/ && cd /tmp/w/gatling/llm
    case "$GATLING_VERSION" in 3.9.*) module=gatling39 ;; *) module=. ;; esac
    rm -rf target gatling39/target
    # The examples are compiled with the plugin, as the test sources.
    rm -rf src/test && mkdir -p src/test/java src/test/scala
    cp "examples/LlmSimulation.$EXAMPLE_LANG" "src/test/$EXAMPLE_LANG/"
    mvn -B -ntp -q -f "$module/pom.xml" test-compile dependency:build-classpath \
      -Dgatling.version="$GATLING_VERSION" -Dmdep.outputFile=/tmp/classpath
    java --add-opens=java.base/java.lang=ALL-UNNAMED -DbaseUrl="$BASE_URL" -Dmodel="$MODEL" \
      -cp "$module/target/test-classes:$module/target/classes:$(cat /tmp/classpath)" \
      io.gatling.app.Gatling -nr -s LlmSimulation -rf /tmp/results
  '
