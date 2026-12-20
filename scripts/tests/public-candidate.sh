#!/usr/bin/env bash
# Exercise the exact merge tree, candidate parents and published ancestry.
set -euo pipefail
scripts="$(cd "$(dirname "$0")/.." && pwd)"
tmp="$(mktemp -d)"
trap 'rm -rf -- "$tmp"' EXIT
cd "$tmp"
git init -qb main
git config user.name Tester
git config user.email test@example.org
mkdir scripts
cp "$scripts"/check-public{,-candidate}.sh scripts/
git add scripts
git commit -qm base
base="$(git rev-parse HEAD)"
git update-ref refs/remotes/origin/main "$base"
git switch -qc feature
git commit -q --allow-empty -m candidate
head="$(git rev-parse HEAD)"
# Assemble a test merge with clean parents and a nonpublishable test message.
restricted='TA''SK-123'
merge() {
  local tree="$1" first="$2" second="$3"
  git checkout -q --detach "$(git commit-tree "$tree" -p "$first" -p "$second" -m "$restricted")"
}
check() { scripts/check-public-candidate.sh main "$@" >"$tmp/log" 2>&1; }
reject() {
  local reason="$1"
  shift
  if check "$@" || ! grep -Fq "$reason" "$tmp/log"; then
    cat "$tmp/log" >&2
    echo "Expected $reason" >&2
    exit 1
  fi
}
merge "$head^{tree}" "$base" "$head"
git update-ref refs/remotes/origin/other HEAD
check pull_request "$base" "$head"
reject 'does not match' pull_request "$head" "$base"
reject 'internal reference in commit history' push

# A released ancestor stays in scope even when it is on another branch.
git tag example-v1 HEAD
reject 'internal reference in commit history' pull_request "$base" "$head"
git tag -d example-v1 >/dev/null
git update-ref refs/remotes/origin/main HEAD
reject 'internal reference in commit history' pull_request "$base" "$head"
git update-ref refs/remotes/origin/main "$base"

# An integration-only file must be scanned even though neither parent has it.
echo "$restricted" > together.txt
git add together.txt
merge "$(git write-tree)" "$base" "$head"
reject 'internal reference' pull_request "$base" "$head"

# A target-side deletion in the merge must not hide a candidate file.
git checkout -q --detach "$head"
echo "$restricted" > candidate.txt
git add candidate.txt
git commit -qm change
dirty_tree="$(git rev-parse HEAD)"
merge "$base^{tree}" "$base" "$dirty_tree"
reject 'internal reference' pull_request "$base" "$dirty_tree"

# An earlier candidate commit remains in scope even with a clean tip.
git checkout -q --detach "$head"
git commit -q --allow-empty -m "$restricted"
git commit -q --allow-empty -m clean
bad="$(git rev-parse HEAD)"
merge "$bad^{tree}" "$base" "$bad"
reject 'internal reference in commit history' pull_request "$base" "$bad"

git checkout -q --detach "$head"
check push
echo "candidate history tests: ok"
