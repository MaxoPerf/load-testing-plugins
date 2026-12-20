#!/usr/bin/env bash
# Tests for release.sh and check-public.sh, each run from a throwaway copy of the repo layout.
set -euo pipefail
scripts="$(cd "$(dirname "$0")/.." && pwd)"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
die() { echo "FAIL: $*" >&2; cat "$tmp/log" >&2 || true; exit 1; }

# release.sh
r="$tmp/release"
mkdir -p "$r/scripts" "$r/locust/demo"
cp "$scripts/release.sh" "$r/scripts/"
printf '#!/bin/sh\nexit 0\n' >"$r/scripts/test.sh"
# shellcheck disable=SC2016 # expanded by the fake build.sh
printf '#!/bin/sh\ntouch "$1/demo-${FIXED:-$RELEASE_VERSION}.tar.gz" ${EXTRA:+"$1/$EXTRA"}\n' >"$r/locust/demo/build.sh"
chmod +x "$r/scripts/test.sh" "$r/locust/demo/build.sh"

"$r/scripts/release.sh" locust-demo-v1.2.3 "$tmp/ok" >"$tmp/log" 2>&1 || die "matching version rejected"
grep -q ' demo-1.2.3.tar.gz$' "$tmp/ok/SHA256SUMS" || die "artifact missing from SHA256SUMS"
"$r/scripts/release.sh" locust-demo-v1.2.3-rc.1 "$tmp/rc" >"$tmp/log" 2>&1 || die "pre-release rejected"
[ -f "$tmp/rc/demo-1.2.3-rc.1.tar.gz" ] || die "pre-release version not passed to build.sh"
if FIXED=0.1.0 "$r/scripts/release.sh" locust-demo-v1.2.3 "$tmp/bad" >"$tmp/log" 2>&1; then
  die "stale artifact version accepted"
fi
grep -q 'does not carry version 1.2.3' "$tmp/log" || die "wrong failure"
[ ! -e "$tmp/bad/SHA256SUMS" ] || die "checksums written for a rejected release"

EXTRA=demo.js "$r/scripts/release.sh" locust-demo-v1.2.3 "$tmp/mixed" >"$tmp/log" 2>&1 ||
  die "unversioned extra artifact rejected"
if EXTRA=old-0.1.0.js "$r/scripts/release.sh" locust-demo-v1.2.3 "$tmp/other" >"$tmp/log" 2>&1; then
  die "second, different version accepted"
fi
# shellcheck disable=SC2016 # expanded by the fake build.sh
printf '#!/bin/sh\ntouch "$1/demo.js"\n' >"$r/locust/demo/build.sh"
if "$r/scripts/release.sh" locust-demo-v1.2.3 "$tmp/none" >"$tmp/log" 2>&1; then
  die "release with no versioned artifact accepted"
fi
grep -q 'no artifact name carries version 1.2.3' "$tmp/log" || die "wrong failure"

# Locust cookie, XML and HTML selectors: generate the module and run it against a stubbed locust.
mkdir -p "$tmp/locust-plugin"
(cd "$scripts/.." && node --disable-warning=ExperimentalWarning -e \
  "import('./locust/correlation/plugin.ts').then(m=>require('fs').writeFileSync(process.argv[1],m.locustCorrelationPlugin()))" \
  "$tmp/locust-plugin/miniperf_correlation.py")
python3 -I "$scripts/tests/locust_extract_test.py" "$tmp/locust-plugin" >"$tmp/log" 2>&1 || die "locust extractors"

# check-public.sh
c="$tmp/public"
mkdir -p "$c/scripts" "$c/locust/live-control" "$c/k6"
cp "$scripts/check-public.sh" "$c/scripts/"
git -C "$c" init -q
check() { "$c/scripts/check-public.sh" >"$tmp/log" 2>&1; }
check || die "clean tree rejected"
# Split so that this file does not contain the words itself.
for word in "patch-""bzt" "_max""operf_vu"; do
  echo "$word" >"$c/locust/live-control/f"
  check || die "$word rejected inside locust/live-control"
  echo "$word" >"$c/k6/f"
  if check; then die "$word accepted outside locust/live-control"; fi
  grep -q 'runner-only name' "$tmp/log" || die "wrong failure for $word"
  rm "$c/k6/f"
done
echo "scripts tests: ok"
