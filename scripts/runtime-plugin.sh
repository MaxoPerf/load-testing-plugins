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
feature="${PLUGIN_FEATURE:-ai-runtime}"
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
    mkdir -p "${3:?output directory required}"
    args+=(-v "$(cd "$3" && pwd):/out" --tmpfs /work:mode=1777)
    ;;
  *) exit 2 ;;
esac
docker run "${args[@]}" node:22.22.0-bookworm-slim bash -euc '
  node --disable-warning=ExperimentalWarning /plugins/scripts/runtime-plugin.mjs "$@"
  if [[ "$1" == test && -f control.test.mjs ]]; then
    node --disable-warning=ExperimentalWarning --test control.test.mjs
  fi
  if [[ "$1" == build ]]; then
    cp README.md plugin.ts /plugins/LICENSE /plugins/NOTICE /plugins/specs/$5.md /work/
    tar -C /work -czf "/out/$2-$5-$4.tar.gz" .
  fi
' bash "$1" "$2" "$file" "${RELEASE_VERSION:-0.1.0}" "$feature"
