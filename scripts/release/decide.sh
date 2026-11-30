#!/usr/bin/env bash
# Decides what the Release workflow does for the commit checked out in the current directory:
# release SdkInfo.VERSION, only tag it, or nothing. Refuses (exits 1) a release that would be
# wrong, since a Maven Central release can never be deleted or replaced. Tested by test.sh.
#
# Prints, for $GITHUB_OUTPUT:
#   version=X.Y.Z       SdkInfo.VERSION
#   newest_tag=A.B.C    the highest version tag so far (empty if there is none)
#   action=skip         X has a tag: nothing to release. Every push that doesn't bump X ends here.
#   action=release      X is new: publish it, then tag this commit X.
#   action=tag          X is on Maven Central but has no tag (a run stopped after publishing it):
#                       only tag it.
# and adds a line saying why to $GITHUB_STEP_SUMMARY, when that is set.
#
# Environment:
#   CI_PASSED        "true" when CI passed on this commit
#   DRY_RUN          "true" makes "not on main" and "CI hasn't passed" warnings instead of
#                    refusals, so a dry run can try a branch before it is merged
#   MAIN_REF         the ref that "on main" means (default origin/main)
#   PUBLISHED_CHECK  a command that prints true or false: is this version on Maven Central?
#                    (default published.sh beside this script, which asks the Central Portal)
set -euo pipefail

here=$(cd "$(dirname "$0")" && pwd)
sdk_info=catchdev/src/main/java/dev/catchdev/SdkInfo.kt
readme=README.md
# X.Y.Z with no leading zeros: the only versions this releases, and the only tags it compares.
release_version='^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)$'

summary() {
  echo "$1" >&2
  if [ -n "${GITHUB_STEP_SUMMARY:-}" ]; then echo "$1" >> "$GITHUB_STEP_SUMMARY"; fi
}

refuse() {
  echo "::error::$1" >&2
  if [ -n "${GITHUB_STEP_SUMMARY:-}" ]; then echo "Refused: $1" >> "$GITHUB_STEP_SUMMARY"; fi
  exit 1
}

# A check that only a real release must pass: a dry run reports it and goes on.
real_run_requires() {
  if [ "${DRY_RUN:-}" = true ]; then
    echo "::warning::$1: a real run would refuse it." >&2
    if [ -n "${GITHUB_STEP_SUMMARY:-}" ]; then
      echo "Warning: $1: a real run would refuse it." >> "$GITHUB_STEP_SUMMARY"
    fi
  else
    refuse "$1"
  fi
}

# Succeeds when version $1 is higher than version $2 (both X.Y.Z), comparing numbers.
newer() {
  local a1 a2 a3 b1 b2 b3
  IFS=. read -r a1 a2 a3 <<< "$1"
  IFS=. read -r b1 b2 b3 <<< "$2"
  if [ "$a1" -ne "$b1" ]; then [ "$a1" -gt "$b1" ]; return; fi
  if [ "$a2" -ne "$b2" ]; then [ "$a2" -gt "$b2" ]; return; fi
  [ "$a3" -gt "$b3" ]
}

version=$(sed -n 's/.*const val VERSION = "\(.*\)".*/\1/p' "$sdk_info" 2> /dev/null || true)
if ! [[ $version =~ $release_version ]]; then
  refuse "SdkInfo.VERSION is \"$version\", which isn't a release version (X.Y.Z)."
fi

# Customers copy the install line, so it must name the version this would release.
readme_versions=$(grep -o 'dev\.catch:catchdev-android:[^")[:space:]]*' "$readme" |
  sed 's/^dev\.catch:catchdev-android://' | sort -u | tr '\n' ' ' | sed 's/ $//' || true)
if [ -z "$readme_versions" ]; then
  refuse "README.md has no install line naming a version: implementation(\"dev.catch:catchdev-android:$version\")."
fi
if [ "$readme_versions" != "$version" ]; then
  refuse "README.md installs $readme_versions, but SdkInfo.VERSION is $version. Change the install line to $version."
fi

newest=""
while read -r tag; do
  [[ $tag =~ $release_version ]] || continue
  if [ -z "$newest" ] || newer "$tag" "$newest"; then newest=$tag; fi
done < <(git tag --list)

if git rev-parse --quiet --verify "refs/tags/$version" > /dev/null; then
  if newer "$newest" "$version"; then
    echo "::warning::SdkInfo.VERSION ($version) is behind the newest tag ($newest)." >&2
  fi
  summary "$version is already tagged: nothing to release"
  printf 'version=%s\nnewest_tag=%s\naction=skip\n' "$version" "$newest"
  exit 0
fi

if [ -n "$newest" ] && ! newer "$version" "$newest"; then
  refuse "$version is lower than the newest tag, $newest. A release must be higher: bump SdkInfo.VERSION (and the README) above $newest."
fi

commit=$(git rev-parse --short HEAD)
if ! git merge-base --is-ancestor HEAD "${MAIN_REF:-origin/main}" 2> /dev/null; then
  real_run_requires "$commit is not on main"
fi
if [ "${CI_PASSED:-}" != true ]; then
  real_run_requires "CI hasn't passed on $commit"
fi

# Ask, rather than assume: a run that stopped after publishing left a release without a tag.
if ! published=$("${PUBLISHED_CHECK:-$here/published.sh}" "$version"); then
  refuse "Couldn't ask the Central Portal whether $version is published (the error is above). Nothing was uploaded."
fi
case $published in
  true)
    action=tag
    summary "$version is on Maven Central but has no tag (a run stopped after publishing it): tag $commit $version"
    ;;
  false)
    action=release
    summary "$version is new (the newest tag is ${newest:-none}) and the Central Portal hasn't published it: release it from $commit"
    ;;
  *)
    refuse "The Central Portal check answered \"$published\", not true or false."
    ;;
esac
printf 'version=%s\nnewest_tag=%s\naction=%s\n' "$version" "$newest" "$action"
