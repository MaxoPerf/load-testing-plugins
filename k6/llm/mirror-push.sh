#!/usr/bin/env bash
# Usage: mirror-push.sh <mirror-clone> <tag>. Publishes what mirror.sh wrote as main and <tag>. A
# published module version never moves: an existing tag must have the same content, and then nothing
# is pushed, so rerunning an older release cannot move main back. A push that loses a race for main is
# retried on top of it; when main already holds a newer release, only the tag is pushed.
set -euo pipefail
[ $# -eq 2 ] || { echo "usage: $0 <mirror-clone> <tag>" >&2; exit 2; }
cd "$1"
tag="$2"
git add -A
if git rev-parse -q --verify "refs/tags/$tag" >/dev/null; then
  if [ "$(git write-tree)" != "$(git rev-parse "refs/tags/$tag^{tree}")" ]; then
    echo "$tag is already published with other content" >&2
    exit 1
  fi
  echo "$tag is already published"
  exit 0
fi
git diff --cached --quiet || git commit -qm "Mirror k6/llm $tag"
git tag "$tag"
for _ in 1 2 3 4 5; do
  if git push --atomic origin HEAD:refs/heads/main "refs/tags/$tag"; then
    exit 0
  fi
  # Another release moved main meanwhile. Its tag is needed too, and FETCH_HEAD must end up at main.
  git fetch -q origin 'refs/tags/*:refs/tags/*'
  git fetch -q origin main
  newest="$({ git tag --merged FETCH_HEAD -l 'v*'; echo "$tag"; } | sort -V | tail -n 1)"
  if [ "$newest" != "$tag" ]; then
    git push origin "refs/tags/$tag" # main already holds a newer release: it stays
    exit 0
  fi
  git update-ref HEAD "$(git commit-tree 'HEAD^{tree}' -p FETCH_HEAD -m "Mirror k6/llm $tag")"
  git tag -f "$tag" >/dev/null
done
echo "could not push $tag" >&2
exit 1
