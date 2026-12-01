#!/usr/bin/env bash
# Tags <commit> with <version> and pushes the tag. The release workflow passes the commit that
# Maven Central's POM of that version names (<scm><tag>, which the release build sets to the
# commit it uploaded), so the tag goes on what was released, whichever run uploaded it.
#
# The tag is annotated and unsigned, and its tagger is mecatchdev <me@catch.dev> whatever the
# machine's git identity or signing setup is: the repository is public, and a signature can
# carry a machine's key.
#
# Usage: tag.sh <version> <commit>
# Environment:
#   DRY_RUN   the tag is pushed only when this is exactly "false". Otherwise the tag is made here
#             and the push is only asked about (git push --dry-run), and "not on main" is a
#             warning, so a dry run can try a branch.
#   SHA       this run's commit, to say so when the tag goes on another one
#   MAIN_REF  the ref that "on main" means (default refs/remotes/origin/main)
set -euo pipefail

version=${1:?usage: tag.sh <version> <commit>}
commit=${2:-}
main_ref=${MAIN_REF:-refs/remotes/origin/main}
# The next step when this can't tag the release itself.
by_hand="git tag --annotate --no-sign $version --message $version <commit>, then git push origin refs/tags/$version"

summary() {
  echo "$1" >&2
  if [ -n "${GITHUB_STEP_SUMMARY:-}" ]; then echo "$1" >> "$GITHUB_STEP_SUMMARY"; fi
}

refuse() {
  echo "::error::$1" >&2
  if [ -n "${GITHUB_STEP_SUMMARY:-}" ]; then echo "Refused: $1" >> "$GITHUB_STEP_SUMMARY"; fi
  exit 1
}

if [ -z "$commit" ]; then
  refuse "The POM of $version on Maven Central names no commit (<scm><tag>), so this can't tell which commit was released. Tag it by hand: $by_hand."
fi
if ! [[ $commit =~ ^[0-9a-f]{40}$ ]]; then
  refuse "The POM of $version names \"$commit\" as its commit, which isn't a full commit id."
fi
if ! git cat-file -e "$commit^{commit}" 2> /dev/null; then
  refuse "The POM of $version names $commit, which isn't a commit in this repository."
fi
short=$(git rev-parse --short "$commit")
if ! git merge-base --is-ancestor "$commit" "$main_ref"; then
  if [ "${DRY_RUN:-}" = false ]; then
    refuse "The POM of $version names $short, which is not on main, so this won't tag it. Find the commit that was released, and tag it by hand: $by_hand."
  fi
  echo "::warning::$short is not on main: a real run would refuse to tag it." >&2
  if [ -n "${GITHUB_STEP_SUMMARY:-}" ]; then
    echo "Warning: $short is not on main: a real run would refuse to tag it." >> "$GITHUB_STEP_SUMMARY"
  fi
fi

GIT_COMMITTER_NAME=mecatchdev GIT_COMMITTER_EMAIL=me@catch.dev \
  git -c user.name=mecatchdev -c user.email=me@catch.dev \
  tag --annotate --no-sign "$version" --message "$version" "$commit"

if [ "${DRY_RUN:-}" = false ]; then
  git push origin "refs/tags/$version"
  summary "Tagged $short $version."
else
  # Asks the server whether the token may push the tag, and sends nothing. Its output reads
  # like a real push's, hence the prefix.
  git push --dry-run origin "refs/tags/$version" 2>&1 | sed 's/^/git push --dry-run (nothing sent): /' >&2
  summary "Would tag $short $version (annotated, unsigned, by mecatchdev); the token may push it."
fi
if [ -n "${SHA:-}" ] && [ "$commit" != "$(git rev-parse "$SHA")" ]; then
  summary "That is the commit Maven Central's POM names, not this run's ($(git rev-parse --short "$SHA")): an earlier run uploaded it."
fi
