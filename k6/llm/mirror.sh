#!/usr/bin/env bash
# Usage: mirror.sh <mirror-checkout>. Makes the checkout (a Go module at its root, for the k6
# extension registry) match this directory. Everything in it except .git is replaced.
set -euo pipefail
[ $# -eq 1 ] || { echo "usage: $0 <mirror-checkout>" >&2; exit 2; }
here="$(cd "$(dirname "$0")" && pwd)"
root="$(cd "$here/../.." && pwd)"
[ -e "$1/.git" ] || { echo "$1 is not a git checkout" >&2; exit 2; }
target="$(cd "$1" && pwd)"
# The next step deletes files: never run it on the plugin repository or one of its parents.
case "$root/" in "$target"/*) echo "$target contains the plugin repository" >&2; exit 2 ;; esac
case "$target/" in "$root"/*) echo "$target is inside the plugin repository" >&2; exit 2 ;; esac

find "$target" -mindepth 1 -maxdepth 1 ! -name .git -exec rm -rf {} +
cp "$here"/{go.mod,go.sum,index.d.ts,README.md,.golangci.yml} "$here"/*.go "$root"/{LICENSE,NOTICE} "$target"/
mkdir -p "$target/examples" "$target/testdata" "$target/.github/workflows"
cp "$here"/examples/{basic.js,anthropic.js,smoke.js,README.md} "$target/examples/"
cp -r "$root/specs/fixtures/llm" "$target/testdata/llm"
cp "$here/mirror-ci.yml" "$target/.github/workflows/ci.yml"
