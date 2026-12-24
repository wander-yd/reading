#!/usr/bin/env bash
# Checks out the pinned Liseur commit into DIR and applies our changes to it.
# usage: prepare.sh DIR
set -euo pipefail
here="$(cd "$(dirname "$0")/.." && pwd)"
dir="$1"
git init -q "$dir"
git -C "$dir" fetch -q --depth 1 https://github.com/chmouel/liseur.git "$(cat "$here/UPSTREAM")"
git -C "$dir" checkout -q FETCH_HEAD
for patch in "$here"/patches/*.patch; do
  git -C "$dir" apply --index "$patch"
done
cp -R "$here/overlay/." "$dir/"
