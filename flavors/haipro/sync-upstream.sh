#!/usr/bin/env bash
# Sync the HaiPro OS fork with upstream Taku OS, then validate the flavor layer.
#
# Usage: flavors/haipro/sync-upstream.sh [--merge] [--push]
#   (default)  fetch upstream and fast-forward the local main branch when possible
#   --merge    when main has diverged, create a merge commit instead of stopping
#   --push     push the updated main branch to origin afterwards
# Never pushes to the upstream remote.
set -euo pipefail

UPSTREAM_REMOTE="${HAIPRO_UPSTREAM_REMOTE:-upstream}"
UPSTREAM_URL="https://github.com/Taku-OS/taku-os.git"
BRANCH="${HAIPRO_SYNC_BRANCH:-main}"
merge=0
push=0
for arg in "$@"; do
  case "$arg" in
    --merge) merge=1 ;;
    --push) push=1 ;;
    -h|--help) sed -n '2,8p' "$0"; exit 0 ;;
    *) echo "Unknown option: $arg" >&2; exit 2 ;;
  esac
done

root="$(git -C "$(dirname "$0")" rev-parse --show-toplevel)"
cd "$root"

if ! git remote get-url "$UPSTREAM_REMOTE" >/dev/null 2>&1; then
  echo "Adding remote $UPSTREAM_REMOTE -> $UPSTREAM_URL"
  git remote add "$UPSTREAM_REMOTE" "$UPSTREAM_URL"
fi
# Refuse accidental pushes to upstream from this checkout.
git remote set-url --push "$UPSTREAM_REMOTE" DISABLED

if [ -n "$(git status --porcelain --untracked-files=no)" ]; then
  echo "Working tree has uncommitted changes; commit or stash them first." >&2
  exit 1
fi

git fetch "$UPSTREAM_REMOTE"
current="$(git rev-parse --abbrev-ref HEAD)"
if [ "$current" != "$BRANCH" ]; then
  echo "Switching from $current to $BRANCH"
  git checkout "$BRANCH"
fi

target="$UPSTREAM_REMOTE/$BRANCH"
if git merge-base --is-ancestor "$target" HEAD; then
  echo "$BRANCH already contains $target"
elif git merge-base --is-ancestor HEAD "$target"; then
  git merge --ff-only "$target"
elif [ "$merge" = 1 ]; then
  git merge --no-edit "$target"
else
  echo "$BRANCH has diverged from $target." >&2
  echo "Re-run with --merge to create a merge commit, or rebase your flavor commits manually." >&2
  exit 1
fi

python3 flavors/haipro/apply-flavor.py --check
python3 -m unittest discover -s flavors/haipro/tests -p 'test_*.py'

if [ "$push" = 1 ]; then
  git push origin "$BRANCH"
fi
echo "Upstream sync finished: $(git rev-parse --short HEAD)"
