#!/usr/bin/env bash
# Lint, unit tests with coverage, xk6 builds for both k6 lines, integration tests with the built
# binaries and packaging checks. Run through scripts/test.sh k6/llm.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
root="$(cd "$here/../.." && pwd)"
# shellcheck source=../../scripts/lib.sh
source "$root/scripts/lib.sh"

go_image=golang:1.26
xk6_image=grafana/xk6:1.5.1
lint_image=golangci/golangci-lint:v2.15.0
module=github.com/MaxoPerf/xk6-maxoperf-llm
memory="${DOCKER_MEMORY:-3g}"

fail() {
  echo "test.sh: $*" >&2
  exit 1
}

rm -rf "$here/testdata"
mkdir -p "$here/testdata"
cp -r "$root/specs/fixtures/llm" "$here/testdata/llm"

work="$(mktemp -d)"
trap 'rm -rf "$work"; stop_testkit' EXIT
mkdir "$work/bin" "$work/out" "$work/v1" "$work/dist" "$work/mirror"

# Go caches live in named volumes so that later runs are fast.
docker volume create maxoperf-k6-llm-cache >/dev/null
timeout 300 docker run --rm -v maxoperf-k6-llm-cache:/cache "$go_image" \
  sh -c "mkdir -p /cache/mod /cache/build /cache/lint && chown -R $(id -u):$(id -g) /cache"

# dock <image and arguments...>: the repository read-only at /r, the scratch directory at /work.
dock() {
  timeout 900 docker run --rm --memory="$memory" --user "$(id -u):$(id -g)" \
    -e HOME=/tmp -e GOMODCACHE=/cache/mod -e GOCACHE=/cache/build -e GOLANGCI_LINT_CACHE=/cache/lint \
    -e GOFLAGS=-modcacherw \
    -v maxoperf-k6-llm-cache:/cache -v "$root:/r:ro" -v "$work:/work" "$@"
}

"$here/to-v1.sh" "$work/v1/src"

echo '== lint'
unformatted="$(dock -w /r/k6/llm "$go_image" gofmt -l .)"
[ -z "$unformatted" ] || fail "gofmt: $unformatted"
dock -w /r/k6/llm "$lint_image" golangci-lint run ./...

echo '== unit tests, k6 2.x'
dock -w /r/k6/llm "$go_image" sh -euc '
  go vet ./...
  go test -coverprofile=/work/out/cover ./...
  go tool cover -func=/work/out/cover >/work/out/cover.txt'
coverage="$(awk '/^total:/ {sub("%", "", $NF); print $NF}' "$work/out/cover.txt")"
echo "line coverage: $coverage%"
awk -v c="$coverage" 'BEGIN { exit !(c >= 90) }' || fail "coverage $coverage% is below 90%"

echo '== unit tests, k6 1.8.1 variant'
dock -w /work/v1/src "$go_image" go test ./...

echo '== release tarball'
if RELEASE_VERSION=9.9.9 timeout 120 "$here/build.sh" "$work/mismatch" >/dev/null 2>&1; then
  fail 'build.sh accepted another release version'
fi
"$here/build.sh" "$work/dist"
tar -xzf "$work/dist/xk6-maxoperf-llm-v1src-0.1.0.tar.gz" -C "$work/dist"
expected='v1src/LICENSE
v1src/NOTICE
v1src/go.mod
v1src/go.sum
v1src/module.go
v1src/samples.go
v1src/stream.go'
actual="$(tar -tzf "$work/dist/xk6-maxoperf-llm-v1src-0.1.0.tar.gz" | grep -v '/$' | LC_ALL=C sort)"
[ "$actual" = "$expected" ] || fail "unexpected tarball content: $actual"

echo '== xk6 build: k6 1.8.1 from the unpacked tarball only'
dock -w /work/dist --entrypoint xk6 "$xk6_image" build v1.8.1 --with "$module=./v1src" --output /work/bin/k6-1.8.1
echo '== xk6 build: k6 2.4.0'
dock -w /work --entrypoint xk6 "$xk6_image" build v2.4.0 --with "$module=/r/k6/llm" --output /work/bin/k6-2.4.0

start_testkit
mock="http://localhost:$TESTKIT_HTTP_PORT"

# k6 <version> <log name> <arguments...>
k6() {
  local version="$1" log="$work/out/$2.log"
  shift 2
  dock --network "container:$TESTKIT_CONTAINER" -w /r/k6/llm --entrypoint "/work/bin/k6-$version" \
    "$go_image" "$@" >"$log" 2>&1
}
# k6 exits 0 after a script exception, so the log is checked as well.
show_and_fail() {
  cat "$work/out/$1.log"
  fail "$2"
}

for version in 1.8.1 2.4.0; do
  echo "== k6 $version: version lists the extension"
  k6 "$version" "$version-version" version || show_and_fail "$version-version" 'k6 version failed'
  grep -F 'k6/x/maxoperf-llm' "$work/out/$version-version.log" || show_and_fail "$version-version" 'extension missing'

  echo "== k6 $version: all models against the mock server"
  log="$version-checks"
  k6 "$version" "$log" run --no-usage-report -e "MOCK=$mock" itest/llm_test.js ||
    show_and_fail "$log" "checks failed on k6 $version"
  if grep -q 'level=error' "$work/out/$log.log" || ! grep -Eq 'checks_succeeded\.*: +100\.00%' "$work/out/$log.log"; then
    show_and_fail "$log" "errors on k6 $version"
  fi
  grep -E 'checks_succeeded|llm_ttft' "$work/out/$log.log"

  echo "== k6 $version: interrupted calls are not recorded"
  log="$version-interrupt"
  k6 "$version" "$log" run --no-usage-report -e "MOCK=$mock" -e MODE=interrupt \
    --out "csv=/work/out/$log.csv" itest/llm_test.js || show_and_fail "$log" 'interrupt run failed'
  grep -q 'calling ' "$work/out/$log.log" || show_and_fail "$log" 'no call was made'
  grep -q '^metric_name' "$work/out/$log.csv" || fail 'no CSV output'
  if grep -E '^(http_req|llm_)' "$work/out/$log.csv"; then
    fail 'an interrupted call was recorded'
  fi

  echo "== k6 $version: CSV pairing of mixed traffic, with a secret and --http-debug"
  log="$version-pairing"
  k6 "$version" "$log" run --no-usage-report -e "MOCK=$mock" -e MODE=pairing -e LLM_API_KEY=sk-SENTINEL \
    --http-debug=full --out "csv=/work/out/$log.csv" itest/llm_test.js || show_and_fail "$log" 'pairing run failed'
  if grep -q 'level=error' "$work/out/$log.log"; then
    show_and_fail "$log" 'script error'
  fi
  # --http-debug is only meant to print the native request.
  grep -q '/oauth/stats' "$work/out/$log.log" || show_and_fail "$log" 'http debug output missing'
  if grep -l 'sk-SENTINEL' "$work/out/$log.log" "$work/out/$log.csv"; then
    fail 'the API key was written out'
  fi

  # The reader runs from stdin: nothing is executed or imported from the output directory.
  timeout 120 docker run --rm -i --memory="$memory" -v "$work/out:/out:ro" python:3.11-slim \
    python -I - "/out/$log.csv" <"$here/itest/csv_pairing.py" || fail "CSV pairing on k6 $version"

  echo "== k6 $version: smoke example"
  k6 "$version" "$version-smoke" run --no-usage-report examples/smoke.js ||
    show_and_fail "$version-smoke" 'smoke failed'
  for example in basic anthropic; do
    provider_base="$mock/openai/v1"
    [ "$example" = basic ] || provider_base="$mock/anthropic"
    log="$version-$example"
    k6 "$version" "$log" run --no-usage-report -e "LLM_BASE_URL=$provider_base" -e LLM_API_KEY=sk-SENTINEL \
      -e LLM_MODEL=mock-ok "examples/$example.js" || show_and_fail "$log" "example $example failed"
    if grep -Eq 'level=(error|warning)|sk-SENTINEL' "$work/out/$log.log"; then
      show_and_fail "$log" "example $example: errors"
    fi
  done
done

echo '== k6 1.8.1 binary keeps the externally-controlled executor'
cat >"$work/out/external.js" <<'JS'
import 'k6/x/maxoperf-llm';
export const options = { scenarios: { live: { executor: 'externally-controlled', vus: 1, maxVUs: 2, duration: '1m' } } };
export default function () {}
JS
k6 1.8.1 inspect inspect /work/out/external.js || show_and_fail inspect 'k6 inspect failed'
grep -q externally-controlled "$work/out/inspect.log" || show_and_fail inspect 'executor missing'

echo '== mirror repository layout passes the registry lint'
git -C "$work/mirror" init -q -b main
"$here/mirror.sh" "$work/mirror"
git -C "$work/mirror" add -A
git -C "$work/mirror" -c user.name=test -c user.email=test@example.test commit -qm mirror
git -C "$work/mirror" tag v0.1.0
[ ! -e "$work/mirror/.gitignore" ] || fail '.gitignore was mirrored'
! grep -q '^replace' "$work/mirror/go.mod" || fail 'go.mod has a replace directive'
[ "$(dock -w /work/mirror "$go_image" go list -m)" = "$module" ] || fail 'unexpected module path'
dock -w /work/mirror "$go_image" go test ./...
# The xk6 image ships an older Go; its standard library would fail the vulnerability check.
dock -w /work/mirror -e GOTOOLCHAIN=go1.27.4 --entrypoint xk6 "$xk6_image" \
  lint --preset community --k6-version v2.4.0 /work/mirror

echo '== mirror push'
git init -q --bare -b main "$work/remote.git"
# push <content> <tag>: what the workflow does for one release, from a fresh clone.
push() {
  fresh_clone
  publish "$@"
}
fresh_clone() {
  rm -rf "$work/clone"
  git clone -q "$work/remote.git" "$work/clone" 2>/dev/null
}
publish() {
  echo "$1" >"$work/clone/file"
  GIT_AUTHOR_NAME=test GIT_AUTHOR_EMAIL=test@example.test GIT_COMMITTER_NAME=test \
    GIT_COMMITTER_EMAIL=test@example.test timeout 60 "$here/mirror-push.sh" "$work/clone" "$2"
}
published() { git -C "$work/remote.git" for-each-ref --format='%(refname) %(objectname)'; }
push one v0.1.0
push two v0.2.0
[ "$(git -C "$work/remote.git" show v0.1.0:file) $(git -C "$work/remote.git" show main:file)" = 'one two' ] ||
  fail 'mirror push did not publish'
before="$(published)"
push one v0.1.0 || fail 'rerunning a published release failed'
[ "$(published)" = "$before" ] || fail 'rerunning a published release changed the mirror'
if push changed v0.1.0 2>/dev/null; then
  fail 'a published tag was accepted with other content'
fi
[ "$(published)" = "$before" ] || fail 'a rejected release changed the mirror'
# Two releases at once: the clone is already behind when it pushes.
at() { git -C "$work/remote.git" show "$1:file"; }
fresh_clone
mv "$work/clone" "$work/stale"
push three v0.3.0
rm -rf "$work/clone" && mv "$work/stale" "$work/clone"
publish four v0.4.0 || fail 'a release that lost the race was not retried'
[ "$(at main) $(at v0.3.0) $(at v0.4.0)" = 'four three four' ] || fail 'the retry did not publish'
fresh_clone
mv "$work/clone" "$work/stale"
push six v0.6.0
rm -rf "$work/clone" && mv "$work/stale" "$work/clone"
publish five v0.5.0 || fail 'an older release that lost the race failed'
[ "$(at main) $(at v0.5.0)" = 'six five' ] || fail 'an older release moved main back'

echo 'k6/llm: all tests passed'
