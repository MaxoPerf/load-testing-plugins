#!/usr/bin/env bash
# All tests, on the oldest and newest supported Python and Locust. Run via scripts/test.sh locust/grpc.
set -euo pipefail
dir="$(cd "$(dirname "$0")" && pwd)"
root="$(cd "$dir/../.." && pwd)"
# shellcheck source=../../scripts/lib.sh
source "$root/scripts/lib.sh"

dist="$(mktemp -d "${TMPDIR:-/tmp}/locust-grpc-dist.XXXXXX")"
trap 'stop_testkit; rm -rf "$dist"' EXIT
"$dir/build.sh" "$dist"
start_testkit
trap 'stop_testkit; rm -rf "$dist"' EXIT

for pair in "3.11 locust==2.47.0" "3.13 locust>=2.47,<3"; do
  read -r python locust <<<"$pair"
  echo "=== Python $python, $locust"
  docker run --rm --memory=2g --user "$(id -u):$(id -g)" -e HOME=/tmp -e LOCUST="$locust" \
    --network "container:$TESTKIT_CONTAINER" -v "$TESTKIT_CERT_DIR:/certs:ro" -e TESTKIT_CERT_DIR=/certs \
    -e TESTKIT_GRPC_PORT="$TESTKIT_GRPC_PORT" -e TESTKIT_GRPC_TLS_PORT="$TESTKIT_GRPC_TLS_PORT" \
    -e TESTKIT_GRPC_MTLS_PORT="$TESTKIT_GRPC_MTLS_PORT" -e WHEEL_DIR=/dist \
    -v "$root:/repo:ro" -v "$dist:/dist:ro" "python:$python-slim" bash -euc '
      mkdir -p /tmp/w/locust/grpc /tmp/w/specs
      cp /repo/specs/echo.proto /tmp/w/specs/
      cd /repo/locust/grpc
      cp -r pyproject.toml README.md LICENSE src tests examples /tmp/w/locust/grpc/
      cd /tmp/w/locust/grpc
      find . -name "*.egg-info" -prune -exec rm -rf {} +
      find . \( -name __pycache__ -o -name "*_pb2*.py" \) -prune -exec rm -rf {} +
      python -m venv /tmp/venv
      /tmp/venv/bin/pip install -q -e ".[test]" "$LOCUST"
      /tmp/venv/bin/pip list 2>/dev/null | grep -iE "^(locust|grpcio|grpcio-tools|protobuf|gevent) "
      /tmp/venv/bin/python -m pytest -q -p no:cacheprovider \
        --cov --cov-report=term-missing --cov-fail-under=90
    '
done
echo "locust/grpc: ok"
