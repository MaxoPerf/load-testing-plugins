#!/usr/bin/env bash
set -euo pipefail
root="$(cd "$(dirname "$0")/../.." && pwd)"
plugin=/plugins/jmeter/ai-runtime
args=(--rm --network none --read-only --user "$(id -u):$(id -g)" -v "$root:/plugins:ro" -w "$plugin")

# Use the same checksum-verified JMeter distribution as the JMeter sampler tests.
image=$(docker build -q --build-arg JMETER_VERSION=5.6.3 "$root/jmeter/llm/test")
docker run "${args[@]}" node:22.22.0-bookworm-slim node --input-type=module -e \
  "import {jmeterRuntimePlugin} from './plugin.ts'; process.stdout.write(jmeterRuntimePlugin([], 5000, {}, true))" |
  docker run -i "${args[@]}" "$image" sh -ec \
    'exec java -cp "$JMETER_HOME/lib/*" groovy.ui.GroovyMain evidence.test.groovy'

exec "$root/scripts/runtime-plugin.sh" test jmeter ai-runtime
