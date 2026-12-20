#!/usr/bin/env bash
# Build the native source example without installing Node on the host.
set -euo pipefail
root="$(cd "$(dirname "$0")/.." && pwd)"
case "${2:-}" in
  k6) file=runtime.js ;;
  jmeter) file=runtime.groovy ;;
  locust) file=miniperf_runtime.py ;;
  gatling) file=MiniPerfRuntime.java ;;
  *) exit 2 ;;
esac
feature="${3:?feature required}"
if [[ "$feature" == correlation ]]; then
  case "$2" in
    k6) file=correlation.js ;;
    jmeter) file=correlation.groovy ;;
    locust) file=miniperf_correlation.py ;;
    gatling) file=MiniPerfCorrelation.java ;;
  esac
elif [[ "$feature" != ai-runtime ]]; then
  exit 2
fi
args=(--rm --network none --read-only --user "$(id -u):$(id -g)" -v "$root:/plugins:ro" -w "/plugins/$2/$feature")
case "$1" in
  test) ;;
  build)
    mkdir -p "${4:?output directory required}"
    args+=(-v "$(cd "$4" && pwd):/out" --tmpfs /work:mode=1777)
    ;;
  *) exit 2 ;;
esac
node_image=node:22.22.0-bookworm-slim
docker run "${args[@]}" "$node_image" bash -euc '
  node --disable-warning=ExperimentalWarning /plugins/scripts/runtime-plugin.mjs "$@"
  if [[ "$1" == test && -f control.test.mjs && ( "$2" != locust || "$5" != ai-runtime ) ]]; then
    node --disable-warning=ExperimentalWarning --test control.test.mjs
  fi
  if [[ "$1" == build ]]; then
    cp README.md plugin.ts /plugins/LICENSE /plugins/NOTICE /plugins/specs/$5.md /work/
    tar -C /work -czf "/out/$2-$5-$4.tar.gz" .
  fi
' bash "$1" "$2" "$file" "${RELEASE_VERSION:-0.1.0}" "$feature"

# The slim Node image lacks Python. Run the generated Locust tests in the
# existing Python testkit container without a network or writable mount.
if [[ "$1" == test && "$2" == locust && "$feature" == correlation ]]; then
  docker run "${args[@]}" "$node_image" node --disable-warning=ExperimentalWarning /plugins/scripts/runtime-plugin.mjs test locust "$file" "${RELEASE_VERSION:-0.1.0}" correlation --emit-python |
    docker run --rm -i --network none --read-only --user "$(id -u):$(id -g)" \
      --entrypoint python "${TESTKIT_IMAGE:-python:3.11-slim}" -IB -
fi
if [[ "$1" == test && "$2" == locust && "$feature" == ai-runtime ]]; then
  docker run "${args[@]}" "$node_image" node --disable-warning=ExperimentalWarning control.test.mjs --emit-python |
    docker run --rm -i --network none --read-only --user "$(id -u):$(id -g)" \
      --entrypoint python "${TESTKIT_IMAGE:-python:3.11-slim}" -IB -
fi
