#!/usr/bin/env bash
# All tests, in Docker, on every JMeter version in JMETER_VERSIONS. Run via: scripts/test.sh jmeter/oauth2
# UNIT_ONLY=1 runs only the unit tests (first version only).
set -euo pipefail
plugin="$(cd "$(dirname "$0")" && pwd)"
root="$(cd "$plugin/../.." && pwd)"
# shellcheck source=/dev/null
source "$root/scripts/lib.sh"
read -r -a versions <<<"${JMETER_VERSIONS:-5.5 5.6.3}"

# mvn_in <image> <extra docker args...> -- <maven goals...>
mvn_in() {
  local image="$1" args=()
  shift
  while [ "$1" != -- ]; do args+=("$1"); shift; done
  shift
  # The container runs as root (shared Maven cache volume): hand target/ back afterwards.
  docker run --rm --memory=3g -v "$root:/work" -v m2-cache:/root/.m2 -w /work "${args[@]}" "$image" \
    bash -c 'mvn -B -ntp -f jmeter/oauth2/pom.xml "$@"; rc=$?; chown -R '"$(id -u):$(id -g)"' jmeter/oauth2/target; exit $rc' \
    mvn "$@"
}

build_image() {
  docker build -q --build-arg "JMETER_VERSION=$1" -t "maxoperf-jmeter-oauth2-test:$1" "$plugin/test"
}

if [ "${UNIT_ONLY:-}" = 1 ]; then
  build_image "${versions[0]}"
  mvn_in "maxoperf-jmeter-oauth2-test:${versions[0]}" -- clean test
  exit 0
fi

start_testkit
for version in "${versions[@]}"; do
  echo "=== JMeter $version ==="
  build_image "$version"
  mvn_in "maxoperf-jmeter-oauth2-test:$version" \
    --network "container:$TESTKIT_CONTAINER" -v "$TESTKIT_CERT_DIR:/certs:ro" \
    -e "TESTKIT_HTTP_PORT=$TESTKIT_HTTP_PORT" -- clean verify
  require_its "$plugin"
done
