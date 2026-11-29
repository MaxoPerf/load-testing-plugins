#!/usr/bin/env bash
# All tests, on the oldest and newest supported Python and Locust. Run via scripts/test.sh locust/llm.
set -euo pipefail
dir="$(cd "$(dirname "$0")" && pwd)"
root="$(cd "$dir/../.." && pwd)"
# shellcheck source=../../scripts/lib.sh
source "$root/scripts/lib.sh"

dist="$(mktemp -d "${TMPDIR:-/tmp}/locust-llm-dist.XXXXXX")"
trap 'stop_testkit; rm -rf "$dist"' EXIT
"$dir/build.sh" "$dist"
start_testkit
trap 'stop_testkit; rm -rf "$dist"' EXIT

for pair in "3.11 locust==2.47.0" "3.13 locust>=2.47,<3"; do
  read -r python locust <<<"$pair"
  echo "=== Python $python, $locust"
  docker run --rm --memory=3g --user "$(id -u):$(id -g)" -e HOME=/tmp -e LOCUST="$locust" \
    --network "container:$TESTKIT_CONTAINER" -v "$TESTKIT_CERT_DIR:/certs:ro" \
    -e TESTKIT_URL="http://localhost:$TESTKIT_HTTP_PORT" -e WHEEL_DIR=/dist \
    -v "$root:/repo:ro" -v "$dist:/dist:ro" "python:$python-slim" bash -euc '
      mkdir -p /tmp/w/locust/llm /tmp/w/specs
      cp -r /repo/specs/fixtures /tmp/w/specs/
      cd /repo/locust/llm
      cp -r pyproject.toml README.md LICENSE src tests examples /tmp/w/locust/llm/
      cd /tmp/w/locust/llm
      find . -name "*.egg-info" -prune -exec rm -rf {} +
      find . -name __pycache__ -prune -exec rm -rf {} +
      python -m venv /tmp/venv
      /tmp/venv/bin/pip install -q -e ".[test]" "$LOCUST"
      /tmp/venv/bin/pip list 2>/dev/null | grep -iE "^(locust|requests|urllib3|gevent) "
      /tmp/venv/bin/python -m pytest -q -p no:cacheprovider \
        --cov --cov-report=term-missing --cov-fail-under=90
    '
done
echo "locust/llm: ok"
