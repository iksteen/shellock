#!/bin/sh
# Prints the notes of a release: what changed since the previous one, from the commits.
#   tools/release-notes.sh TAG
# A release candidate is compared with the version before it, a release with the previous release.
set -eu
tag=$1
git rev-parse -q --verify "refs/tags/$tag" >/dev/null || { echo "There is no tag $tag." >&2; exit 1; }
tags=$(git -c versionsort.suffix=-rc tag --merged "$tag" --sort=-v:refname --list 'v*' |
    grep -xE 'v[0-9]+\.[0-9]+\.[0-9]+(-rc\.[0-9]+)?')
case $tag in
*-rc.*) echo "This is a release candidate: a preview of the next version, for testing." && echo ;;
*) tags=$(echo "$tags" | grep -v -e '-rc\.') ;;
esac
previous=$(echo "$tags" | awk -v tag="$tag" 'found { print; exit } $0 == tag { found = 1 }')
if [ -n "$previous" ]; then
    echo "Changes since $previous:"
    echo
    git log --no-merges --reverse --format='- %s' "$previous..$tag"
else
    echo "The first release."
fi
