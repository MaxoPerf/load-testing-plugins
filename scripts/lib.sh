# shellcheck shell=bash
# Docker helpers for plugin test.sh scripts: source "<repo>/scripts/lib.sh"
#
#   start_testkit   call directly, never inside $(...). Sets TESTKIT_CONTAINER, TESTKIT_CERT_DIR,
#                   TESTKIT_{HTTP,GRPC,GRPC_TLS,GRPC_MTLS}_PORT and `trap stop_testkit EXIT`.
#   stop_testkit    idempotent. A script with its own EXIT trap calls it from that trap.
#   require_its DIR fail unless DIR's failsafe summary shows completed tests and no failures.
#
# Test containers share the testkit network namespace and reach it as localhost:
#   docker run --network "container:$TESTKIT_CONTAINER" -v "$TESTKIT_CERT_DIR:/certs:ro" ...
# No host port is published.

TESTKIT_IMAGE="${TESTKIT_IMAGE:-maxoperf-testkit:local}"

start_testkit() {
  local deadline logs
  export TESTKIT_HTTP_PORT=8080 TESTKIT_GRPC_PORT=50051
  export TESTKIT_GRPC_TLS_PORT=50052 TESTKIT_GRPC_MTLS_PORT=50053
  TESTKIT_CERT_DIR="$(mktemp -d "${TMPDIR:-/tmp}/testkit-certs.XXXXXX")" || exit 1
  chmod 755 "$TESTKIT_CERT_DIR"
  export TESTKIT_CERT_DIR
  trap stop_testkit EXIT
  TESTKIT_CONTAINER="$(docker run -d --user "$(id -u):$(id -g)" -v "$TESTKIT_CERT_DIR:/certs" \
    "$TESTKIT_IMAGE" --http-port "$TESTKIT_HTTP_PORT" --grpc-port "$TESTKIT_GRPC_PORT" \
    --grpc-tls-port "$TESTKIT_GRPC_TLS_PORT" --grpc-mtls-port "$TESTKIT_GRPC_MTLS_PORT" \
    --cert-dir /certs)" || {
    echo "testkit: docker run failed" >&2
    exit 1
  }
  export TESTKIT_CONTAINER

  deadline=$((SECONDS + 60))
  while [ "$SECONDS" -lt "$deadline" ]; do
    logs="$(docker logs "$TESTKIT_CONTAINER" 2>&1)"
    case "$logs" in *'"ready": true'*) return 0 ;; esac
    [ "$(docker inspect -f '{{.State.Running}}' "$TESTKIT_CONTAINER" 2>/dev/null)" = true ] || break
    sleep 0.2
  done
  echo "testkit: not ready within 60 s" >&2
  docker logs "$TESTKIT_CONTAINER" >&2
  exit 1
}

stop_testkit() {
  if [ -n "${TESTKIT_CONTAINER:-}" ]; then
    docker rm -f "$TESTKIT_CONTAINER" >/dev/null 2>&1 || echo "testkit: could not remove $TESTKIT_CONTAINER" >&2
    TESTKIT_CONTAINER=
  fi
  if [ -n "${TESTKIT_CERT_DIR:-}" ]; then
    rm -rf "$TESTKIT_CERT_DIR"
    TESTKIT_CERT_DIR=
  fi
}

require_its() {
  local report="$1/target/failsafe-reports/failsafe-summary.xml" tag
  local completed errors failures skipped
  if [ ! -f "$report" ]; then
    echo "require_its: no integration test report at $report" >&2
    return 1
  fi
  for tag in completed errors failures skipped; do
    local "$tag=$(sed -n "s:.*<$tag>\([0-9]*\)</$tag>.*:\1:p" "$report")"
  done
  if [ -z "$completed" ] || [ "$((completed - ${skipped:-0}))" -lt 1 ] ||
    [ "${errors:-x}" != 0 ] || [ "${failures:-x}" != 0 ]; then
    echo "require_its: $report: completed=$completed skipped=$skipped errors=$errors failures=$failures" >&2
    return 1
  fi
}
