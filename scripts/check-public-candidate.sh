#!/usr/bin/env bash
# Check the publishable history and the exact tree CI will build.
set -euo pipefail
source_repo="$(cd "$(dirname "$0")/.." && pwd)"
cd "$source_repo"
event_commit="$(git rev-parse --verify 'HEAD^{commit}')"
default_ref="refs/remotes/origin/${1:?default branch required}"
event="${2:?event required}"
[[ "$(git rev-parse --is-shallow-repository)" == false ]] || { echo "Full history required" >&2; exit 2; }

case "$event" in
  pull_request)
    base="${3:?base commit required}"
    candidate="${4:?candidate commit required}"
    # Only the platform-generated test merge may be excluded from history.
    [[ "$(git show -s --format=%P "$event_commit")" == "$base $candidate" ]] ||
      { echo "Checkout does not match the event parents" >&2; exit 2; }
    ;;
  push) candidate="$event_commit"; base="$event_commit" ;;
  *) echo "Unsupported event" >&2; exit 2 ;;
esac

scratch="$(mktemp -d)"
trap 'rm -rf -- "$scratch"' EXIT
git init -q "$scratch"
cd "$scratch"
# Retain every release tag and the full default, target and candidate ancestry.
# Fetch the event commit for its tree without creating a ref for a test merge.
git fetch -q --no-tags "$source_repo" '+refs/tags/*:refs/tags/*' \
  "$default_ref:refs/heads/default" "$base:refs/heads/base" "$candidate:refs/heads/candidate" "$event_commit"
git checkout -q --detach "$candidate"
declare -A checked
for revision in "$event_commit" "$candidate" "$base" refs/heads/default; do
  tree="$(git rev-parse "$revision^{tree}")"
  if [[ ! -v checked[$tree] ]]; then
    git read-tree --reset -u "$tree"
    "$source_repo/scripts/check-public.sh" "$scratch"
    checked[$tree]=1
  fi
done
