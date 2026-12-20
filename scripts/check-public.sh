#!/usr/bin/env bash
# Guard for a public repository: no internal references or private keys in files or history.
# Bracket expressions below keep this script from matching itself.
# shellcheck disable=SC2329 # functions are invoked through report()
set -uo pipefail
# CI may apply this revision of the policy to a separate checkout.
cd "${1:-$(dirname "$0")/..}" || exit 2
fail=0

# report <label> <command...>: grep-like exit codes (0 = found = violation).
report() {
  local label="$1" out status
  shift
  out="$("$@")"
  status=$?
  case "$status" in
    0) printf 'check-public: %s\n%s\n' "$label" "$out" >&2; fail=1 ;;
    1) ;;
    *) echo "check-public: could not check '$label' (exit $status)" >&2; exit 2 ;;
  esac
}

# Tracked and untracked (not ignored) text files.
files() { git grep --untracked -nIE "$@"; }

internal='TASK-[0-9]+|[Ss][Pp][Ee][Ee][Dd][Yy]|(^|[^[:alnum:]_])\.curso[r]'
report 'internal reference' files "$internal"
# Runner-only workarounds belong to the live-control helper and nowhere else.
report 'runner-only name outside locust/live-control' files 'patch-bz[t]|_maxoper[f]_' -- . ':!locust/live-control'
report 'private key block' files -e '-----BEGIN ([A-Z0-9]+ )*PRIVATE KEY' -- . ':!testkit'

hosts() {
  git grep --untracked -ohIiE '[[:alnum:]_.*{}$-]*\.maxoperf\.com\b' |
    grep -viE '^(www|app|demo)\.maxoperf\.com$'
}
report 'non-public host' hosts

names() { git ls-files -co --exclude-standard | grep -E "$internal"; }
report 'internal reference in a file name' names

history() {
  git rev-parse -q --verify HEAD >/dev/null || return 1 # no commits yet
  git log --all --format='%h %an <%ae> %cn <%ce>%n%B' | grep -E "$internal"
}
report 'internal reference in commit history' history

[ "$fail" -eq 0 ] && echo "check-public: ok"
exit "$fail"
