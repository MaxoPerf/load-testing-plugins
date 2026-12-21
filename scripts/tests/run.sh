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
# The tool name can contain a hyphen. Each browser runtime has its own directory.
for driver in k6-browser playwright selenium; do
  mkdir -p "$r/$driver/ai-runtime"
  # shellcheck disable=SC2016 # RELEASE_VERSION is read by the fixture.
  printf '#!/bin/sh\ntouch "$1/%s-ai-runtime-${RELEASE_VERSION}.tar.gz"\n' "$driver" >"$r/$driver/ai-runtime/build.sh"
  chmod +x "$r/$driver/ai-runtime/build.sh"
  "$r/scripts/release.sh" "$driver-ai-runtime-v1.2.3" "$tmp/$driver" >"$tmp/log" 2>&1 ||
    die "$driver release was routed to the wrong plugin"
  grep -q " $driver-ai-runtime-1.2.3.tar.gz$" "$tmp/$driver/SHA256SUMS" || die "$driver archive missing"
done
if "$r/scripts/release.sh" k6-browser-ai-runtime-v1.2 "$tmp/invalid" >"$tmp/log" 2>&1; then
  die "incomplete browser release version accepted"
fi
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

# A runtime tag must not publish a different plugin archive.
# shellcheck disable=SC2016 # RELEASE_VERSION is read by the fixture.
printf '#!/bin/sh\ntouch "$1/k6-correlation-${RELEASE_VERSION}.tar.gz"\n' >"$r/k6-browser/ai-runtime/build.sh"
if "$r/scripts/release.sh" k6-browser-ai-runtime-v1.2.3 "$tmp/wrong-identity" >"$tmp/log" 2>&1; then
  die "wrong runtime archive identity accepted"
fi
grep -q 'unexpected runtime archive identity' "$tmp/log" || die "wrong identity failure"

# Wrapper selection must ignore inherited feature variables for both operations.
mkdir -p "$tmp/bin"
cat >"$tmp/bin/docker" <<'STUB'
#!/bin/sh
printf '%s\n' "$@" >>"$DOCKER_ARGS"
STUB
chmod +x "$tmp/bin/docker"
for engine in k6 jmeter locust gatling; do
  for feature in ai-runtime correlation; do
    for action in test build; do
      mkdir -p "$tmp/wrapper-out"
      args=()
      if [[ "$action" == build ]]; then args+=("$tmp/wrapper-out"); fi
      rm -f "$tmp/docker-args"
      DOCKER_ARGS="$tmp/docker-args" PATH="$tmp/bin:$PATH" PLUGIN_FEATURE=wrong \
        "$scripts/../$engine/$feature/$action.sh" "${args[@]}" >"$tmp/log" 2>&1 || die "$engine $feature $action failed"
      grep -Fxq "/plugins/$engine/$feature" "$tmp/docker-args" || die "$engine $feature $action selected wrong feature"
    done
  done
done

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
"$scripts/tests/public-candidate.sh"
echo "scripts tests: ok"
