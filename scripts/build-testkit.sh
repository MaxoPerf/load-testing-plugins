#!/usr/bin/env bash
# Build the mock server image (default tag maxoperf-testkit:local).
set -euo pipefail
root="$(cd "$(dirname "$0")/.." && pwd)"
docker build -t "${TESTKIT_IMAGE:-maxoperf-testkit:local}" -f "$root/testkit/Dockerfile" "$root"
