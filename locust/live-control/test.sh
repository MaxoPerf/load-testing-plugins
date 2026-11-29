#!/usr/bin/env bash
# Unit and integration tests in Docker, on both supported Python and Locust versions.
set -euo pipefail
plugin="$(cd "$(dirname "$0")" && pwd)"
root="$(cd "$plugin/../.." && pwd)"

run() {
  local python="$1" locust="$2"
  echo "=== Python $python, $locust ==="
  docker run --rm --memory=2g -v "$plugin:/src:ro" -v "$root/specs:/specs:ro" \
    -e SPECS_DIR=/specs -e PYTHONDONTWRITEBYTECODE=1 "python:$python-slim" bash -euc '
      cp -r /src /work && cd /work
      pip="pip install -q --disable-pip-version-check --root-user-action=ignore"
      $pip "$1" && $pip -e ".[test]"
      python -c "import locust, sys; print(\"locust\", locust.__version__, sys.version.split()[0])"
      timeout 600 python -m pytest -q -p no:cacheprovider --cov --cov-report=term-missing \
        --cov-fail-under=90
    ' test "$locust"
}

run 3.11 'locust==2.47.0'
run 3.13 'locust>=2.38,<3'
