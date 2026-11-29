#!/usr/bin/env bash
# Unit, CLI, real-k6 and packaging tests. Run through scripts/test.sh k6/oauth2.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
root="$(cd "$here/../.." && pwd)"
# shellcheck source=../../scripts/lib.sh
source "$root/scripts/lib.sh"

start_testkit
work="$(mktemp -d)"
trap 'rm -rf "$work"; stop_testkit' EXIT
logs="$work/logs"
mkdir "$logs" "$work/plugin"
cp -r "$here"/{index.js,package.json,bin,examples,itest,test} "$work/plugin/"
rm -f "$work"/plugin/examples/*-token.json

fail() {
  echo "test.sh: $*" >&2
  exit 1
}
in_testkit() {
  timeout 600 docker run --rm --memory=2g --user "$(id -u):$(id -g)" \
    --network "container:$TESTKIT_CONTAINER" -v "$TESTKIT_CERT_DIR:/certs:ro" "$@"
}
idp="http://localhost:$TESTKIT_HTTP_PORT"
repo=(-v "$root:/r:ro" -w /r/k6/oauth2 -e "TESTKIT_URL=$idp")
coverage=(--experimental-test-coverage --test-coverage-lines=90)

echo '== unit tests (node 22)'
in_testkit "${repo[@]}" node:22 node --import ./test/register.mjs --test "${coverage[@]}" \
  --test-coverage-include=index.js test/index.test.mjs
echo '== login CLI (node 22, with coverage)'
in_testkit "${repo[@]}" node:22 node --test "${coverage[@]}" --test-coverage-include=bin/login.mjs test/cli.test.mjs
echo '== login CLI (node 18)'
in_testkit "${repo[@]}" node:18 node --test test/cli.test.mjs

echo '== interactive login for the example'
in_testkit -v "$work/plugin:/p" -w /p -e MOCK_SECRET=mock-secret node:22 node test/drive.mjs \
  --authorization-url "$idp/oauth/authorize" --token-url "$idp/oauth/token" --client-id mock-client \
  --client-secret-env MOCK_SECRET --out examples/maxoperf-oauth2-token.json --timeout 60 \
  >"$logs/cli.log" 2>&1 || { cat "$logs/cli.log"; fail 'interactive login failed'; }

refresh_token="$(docker exec "$TESTKIT_CONTAINER" python -c '
import json, sys, urllib.parse, urllib.request
form = dict(grant_type="password", username="alice", password="wonderland",
            client_id="mock-client", client_secret="mock-secret")
print(json.load(urllib.request.urlopen(sys.argv[1], urllib.parse.urlencode(form).encode()))["refresh_token"])
' "$idp/oauth/token")"

example_env=(
  -e "TOKEN_URL=$idp/oauth/token" -e "AUTHORIZATION_URL=$idp/oauth/authorize"
  -e "DEVICE_AUTHORIZATION_URL=$idp/oauth/device_authorization" -e "IDP=$idp"
  -e REDIRECT_URI=https://example.test/callback -e "API_URL=$idp/oauth/protected"
  -e CLIENT_ID=mock-client -e CLIENT_SECRET=mock-secret -e OAUTH_USERNAME=alice
  -e OAUTH_PASSWORD=wonderland -e "REFRESH_TOKEN=$refresh_token"
)

# k6 <version> <log> <k6 run arguments...>
k6() {
  local version="$1" log="$2"
  shift 2
  in_testkit -v "$work/plugin:/p:ro" -w /p "grafana/k6:$version" run --no-usage-report "$@" >"$log" 2>&1
}

# k6 exits 0 after a script exception, so the log is checked as well.
expect_clean() {
  local log="$1"
  if grep -q 'level=error' "$log" || ! grep -Eq 'http_req_failed\.*: +0\.00%' "$log"; then
    cat "$log"
    fail "${log##*/}: errors or failed requests"
  fi
}

for version in 1.8.1 2.4.0; do
  echo "== k6 $version: flows"
  log="$logs/$version-flows.log"
  k6 "$version" "$log" -e "TESTKIT_URL=$idp" itest/flows.js || { cat "$log"; fail "flows failed on k6 $version"; }
  if grep -q 'level=error' "$log"; then
    cat "$log"
    fail "script error on k6 $version"
  fi
  grep -E 'checks_succeeded|flows_done' "$log"

  for example in client-credentials password refresh-token pkce-scripted pkce-interactive device; do
    echo "== k6 $version: examples/$example.js"
    log="$logs/$version-$example.log"
    k6 "$version" "$log" "${example_env[@]}" --vus 2 --iterations 4 "examples/$example.js" &
    pid=$!
    if [ "$example" = device ]; then
      # Play the human: approve the printed code.
      code=
      for _ in $(seq 150); do
        code="$(sed -n 's/.*enter the code \([0-9A-F]\{8\}\).*/\1/p' "$log" 2>/dev/null | head -n 1)"
        [ -n "$code" ] && break
        sleep 0.2
      done
      [ -n "$code" ] || { cat "$log"; fail 'no device prompt'; }
      sleep 1.5 # let at least one poll be answered "pending"
      docker exec "$TESTKIT_CONTAINER" python -c '
import sys, urllib.parse, urllib.request
urllib.request.urlopen(sys.argv[1], urllib.parse.urlencode({"user_code": sys.argv[2]}).encode())
' "$idp/oauth/device/approve" "$code"
    fi
    wait "$pid" || { cat "$log"; fail "$example failed on k6 $version"; }
    expect_clean "$log"
  done

  echo "== k6 $version: rejected client"
  log="$logs/$version-rejected.log"
  k6 "$version" "$log" "${example_env[@]}" -e CLIENT_SECRET=mock-secret-wrong --iterations 1 --vus 1 \
    examples/client-credentials.js || true
  grep -q 'oauth2 request failed: status=401 error=invalid_client' "$log" || { cat "$log"; fail 'no typed error'; }
done

echo '== no secrets in k6 or CLI output'
if grep -EHn 'mock-secret|wonderland|\bpw[0-9]+\b|\b(at|rt)-[A-Za-z0-9_-]{20,}|[?&](device_)?code=|code_verifier' "$logs"/*.log; then
  fail 'secret, token or code found in output'
fi
grep -qF -- "$refresh_token" "$logs"/*.log && fail 'refresh token found in output'

echo '== package'
if RELEASE_VERSION=9.9.9 timeout 120 "$here/build.sh" "$work/mismatch" >/dev/null 2>&1; then
  fail 'build.sh accepted another release version'
fi
"$here/build.sh" "$work/dist"
expected='package/LICENSE
package/NOTICE
package/README.md
package/bin/login.mjs
package/examples/client-credentials.js
package/examples/device.js
package/examples/password.js
package/examples/pkce-interactive.js
package/examples/pkce-scripted.js
package/examples/refresh-token.js
package/index.d.ts
package/index.js
package/package.json'
actual="$(tar -tzf "$work/dist/maxoperf-k6-oauth2-0.1.0.tgz" | LC_ALL=C sort)"
[ "$actual" = "$expected" ] || fail "unexpected package content: $actual"
cmp "$here/index.js" "$work/dist/maxoperf-k6-oauth2.js"

echo 'k6/oauth2: all tests passed'
