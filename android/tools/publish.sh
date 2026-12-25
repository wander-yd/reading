#!/usr/bin/env bash
# Publishes APK as the pre-release 0.0.BUILD, which the Android reader workflow
# runs after its checks pass. Needs gh and the whole git history.
# usage: publish.sh APK BUILD
set -euo pipefail
apk="$1"
version="0.0.$2"
keep=5

# The app's releases, newest version first. Other releases are never touched.
app_releases() {
  gh release list --limit 100 --json tagName --jq '.[].tagName' |
    { grep -E '^0\.0\.[0-9]+$' || true; } | sort -t. -k3,3nr
}

released="$(app_releases)"
latest="$(head -n 1 <<< "$released")"
if [ -n "$latest" ]; then
  if [ "${latest##*.}" -ge "$2" ]; then
    echo "::notice::$latest is already out, so $version is not published."
    exit 0
  fi
  # A branch that lacks the changes in the last release would take them away
  # from the phone, so it has to merge that release first.
  if ! git merge-base --is-ancestor "refs/tags/$latest" HEAD; then
    echo "::warning::Not published: this commit does not contain release $latest. Merge it into this branch first."
    exit 0
  fi
fi

dir="$(mktemp -d)"
cp "$apk" "$dir/reading-$version.apk"
gh release create "$version" "$dir/reading-$version.apk" \
  --target "$(git rev-parse HEAD)" --prerelease --latest=false \
  --title "Reading app $version" \
  --notes "Android app test build from commit $(git rev-parse --short HEAD). Install and update it with Obtainium. This is not the Obsidian plugin."

app_releases | tail -n +$((keep + 1)) | while read -r old; do
  gh release delete "$old" --yes --cleanup-tag
done
