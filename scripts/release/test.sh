#!/usr/bin/env bash
# Tests for the release scripts: decide.sh and tag.sh against real git repositories made here
# (tag.sh pushes to a bare one), with the Central Portal stubbed; published.sh with curl stubbed;
# verify.sh against a repository on disk. CI runs it (ci.yml). Locally: scripts/release/test.sh
# The checks in the Gradle build are test-gradle.sh's.
set -euo pipefail

here=$(cd "$(dirname "$0")" && pwd)
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

# The fixtures' git: no global or system config, and an identity of its own, which tag.sh must
# not use for a tag.
export GIT_CONFIG_GLOBAL=/dev/null GIT_CONFIG_NOSYSTEM=1
export GIT_AUTHOR_NAME=release-test GIT_AUTHOR_EMAIL=release-test@example.com
export GIT_COMMITTER_NAME=release-test GIT_COMMITTER_EMAIL=release-test@example.com
unset GITHUB_STEP_SUMMARY GITHUB_OUTPUT DRY_RUN CI_PASSED MAIN_REF PUBLISHED_CHECK SHA ALLOW_VERSION_JUMP

# The Central Portal, as decide.sh asks it: PORTAL=published, unpublished, garbage or down, except
# for the versions in PUBLISHED_VERSIONS, which are published, and those in DOWN_VERSIONS, about
# which it doesn't answer.
cat > "$work/portal" << 'EOF'
#!/bin/sh
echo "$1" >> "$PORTAL_CALLS"
case " ${DOWN_VERSIONS:-} " in
  *" $1 "*) echo "curl: (22) The requested URL returned error: 503" >&2; exit 22 ;;
esac
case " ${PUBLISHED_VERSIONS:-} " in
  *" $1 "*) echo true; exit 0 ;;
esac
case $PORTAL in
  published) echo true ;;
  unpublished) echo false ;;
  garbage) echo maybe ;;
  *) echo "curl: (22) The requested URL returned error: 503" >&2; exit 22 ;;
esac
EOF
chmod +x "$work/portal"

failures=0
fixtures=0

# A repository on main whose SdkInfo.VERSION is $1 and whose README installs $2, tagged $3...
fixture() {
  local version=$1 readme_version=$2
  shift 2
  fixtures=$((fixtures + 1))
  repo="$work/repo$fixtures"
  mkdir -p "$repo/catchdev/src/main/java/dev/catchdev"
  cat > "$repo/catchdev/src/main/java/dev/catchdev/SdkInfo.kt" << EOF
package dev.catchdev

internal object SdkInfo {
    const val NAME = "catchdev-android"
    const val VERSION = "$version"
}
EOF
  cat > "$repo/README.md" << EOF
## Installation

    implementation("dev.catch:catchdev-android:$readme_version")
EOF
  git -C "$repo" init --quiet --initial-branch=main
  git -C "$repo" add --all
  git -C "$repo" commit --quiet --message "Set the version to $version"
  local tag
  for tag in "$@"; do git -C "$repo" tag --annotate "$tag" --message "$tag"; done
  git -C "$repo" update-ref refs/remotes/origin/main HEAD
}

# A commit on a branch that isn't on main.
branch_off() {
  git -C "$repo" checkout --quiet -b topic
  git -C "$repo" commit --quiet --allow-empty --message "Not on main"
}

# SdkInfo.kt in the fixture, with a line added above its VERSION line.
add_line_above_version() {
  local file="$repo/catchdev/src/main/java/dev/catchdev/SdkInfo.kt"
  awk -v line="$1" '/^[[:space:]]*const val VERSION = /{ print line } { print }' "$file" > "$file.new"
  mv "$file.new" "$file"
}

# Runs a command in the fixture repository. Sets status, out, err and summary.
in_repo() {
  : > "$work/summary"
  status=0
  (cd "$repo" && env GITHUB_STEP_SUMMARY="$work/summary" "$@" > "$work/out" 2> "$work/err") || status=$?
  out=$(cat "$work/out")
  err=$(cat "$work/err")
  summary=$(cat "$work/summary")
}

# Runs decide.sh in the fixture with CI passed and the Portal saying "unpublished", unless the
# arguments (VAR=value) say otherwise. Also sets portal_calls.
decide() {
  : > "$work/portal-calls"
  in_repo CI_PASSED=true PORTAL=unpublished PORTAL_CALLS="$work/portal-calls" \
    PUBLISHED_CHECK="$work/portal" "$@" "$here/decide.sh"
  portal_calls=$(tr '\n' ' ' < "$work/portal-calls" | sed 's/ $//')
}

output() { sed -n "s/^$1=//p" <<< "$out"; }

expect() { # expect <what> <actual> <expected>
  if [ "$2" != "$3" ]; then
    echo "    $1: expected [$3], got [$2]"
    failed=true
  fi
}

expect_in() { # expect_in <what> <text> <part>
  case $2 in
    *"$3"*) ;;
    *)
      echo "    $1: expected it to contain [$3], got [$2]"
      failed=true
      ;;
  esac
}

expect_not_in() { # expect_not_in <what> <text> <part>
  case $2 in
    *"$3"*)
      echo "    $1: expected it not to contain [$3], got [$2]"
      failed=true
      ;;
  esac
}

run() { # run <name> <function>
  failed=false
  "$2"
  if $failed; then
    echo "not ok - $1"
    failures=$((failures + 1))
  else
    echo "ok - $1"
  fi
}

# decide.sh

no_bump() {
  fixture 0.2.1 0.2.1 0.2.0 0.2.1
  decide
  expect status "$status" 0
  expect action "$(output action)" skip
  expect version "$(output version)" 0.2.1
  expect summary "$summary" "0.2.1 is already tagged: nothing to release"
  expect "Portal asked about" "$portal_calls" ""
}
run "no bump: the version already has a tag, so nothing is released" no_bump

bump() {
  fixture 0.2.2 0.2.2 0.2.0 0.2.1
  decide
  expect status "$status" 0
  expect action "$(output action)" release
  expect version "$(output version)" 0.2.2
  expect newest_tag "$(output newest_tag)" 0.2.1
  expect "Portal asked about" "$portal_calls" 0.2.2
  expect_in summary "$summary" "0.2.2 is new (the newest tag is 0.2.1)"
}
run "bump: a new version is released" bump

first_release() {
  fixture 0.1.0 0.1.0
  decide
  expect status "$status" 0
  expect action "$(output action)" release
  expect newest_tag "$(output newest_tag)" ""
}
run "first release: with no tags at all, the version is released" first_release

tag_exists_behind() {
  fixture 0.2.0 0.2.0 0.2.0 0.2.1
  decide
  expect status "$status" 0
  expect action "$(output action)" skip
  expect summary "$summary" "0.2.0 is already tagged: nothing to release"
  expect_in "log" "$err" "::warning::SdkInfo.VERSION (0.2.0) is behind the newest tag (0.2.1)"
  expect "Portal asked about" "$portal_calls" ""
}
run "tag exists: an older version that has a tag is skipped too, with a warning" tag_exists_behind

tag_exists_not_on_main() {
  fixture 0.2.1 0.2.1 0.2.1
  branch_off
  decide CI_PASSED=false
  expect status "$status" 0
  expect action "$(output action)" skip
}
run "tag exists: skipped before the main and CI checks, which only a release needs" tag_exists_not_on_main

published_without_tag() {
  fixture 0.2.2 0.2.2 0.2.1
  decide PORTAL=published
  expect status "$status" 0
  expect action "$(output action)" tag
  expect "Portal asked about" "$portal_calls" 0.2.2
  expect_in summary "$summary" "0.2.2 is on Maven Central but has no tag"
  expect_in summary "$summary" "tag the commit its POM names"
}
run "published without a tag: it is only tagged, on the commit its POM names" published_without_tag

published_without_tag_below_newest() {
  fixture 0.3.0 0.3.0 0.2.1 0.3.1
  decide PORTAL=published
  expect status "$status" 0
  expect action "$(output action)" tag
}
run "published without a tag, below a newer tag: still tagged (a re-run after a later release)" published_without_tag_below_newest

readme_mismatch() {
  fixture 0.2.2 0.2.1 0.2.1
  decide
  expect status "$status" 1
  expect action "$(output action)" ""
  expect_in log "$err" "::error::README.md installs 0.2.1, but SdkInfo.VERSION is 0.2.2"
  expect_in summary "$summary" "Refused: README.md installs 0.2.1"
  expect "Portal asked about" "$portal_calls" ""
}
run "README mismatch: an install line naming another version fails" readme_mismatch

readme_second_line_mismatch() {
  fixture 0.2.2 0.2.2 0.2.1
  printf '\nGroovy:\n\n    implementation "dev.catch:catchdev-android:0.2.1"\n' >> "$repo/README.md"
  decide
  expect status "$status" 1
  expect_in log "$err" "README.md installs 0.2.1 0.2.2"
}
run "README mismatch: every install line is checked, not only the first" readme_second_line_mismatch

readme_mismatch_tagged() {
  fixture 0.2.1 0.2.0 0.2.0 0.2.1
  decide
  expect status "$status" 1
  expect_in log "$err" "README.md installs 0.2.0, but SdkInfo.VERSION is 0.2.1"
}
run "README mismatch: fails even when there is nothing to release" readme_mismatch_tagged

readme_without_install_line() {
  fixture 0.2.2 0.2.2 0.2.1
  echo "No install line" > "$repo/README.md"
  decide
  expect status "$status" 1
  expect_in log "$err" "README.md has no install line naming a version"
}
run "README without an install line: fails" readme_without_install_line

version_decoys() {
  fixture 0.2.2 0.2.2 0.2.1
  add_line_above_version '    const val PROTOCOL_VERSION = "2"'
  add_line_above_version '    // const val VERSION = "9.9.9"'
  decide
  expect status "$status" 0
  expect version "$(output version)" 0.2.2
}
run "the version is the VERSION line, not PROTOCOL_VERSION or a comment, as Gradle reads it" version_decoys

two_version_lines() {
  fixture 0.2.2 0.2.2 0.2.1
  add_line_above_version '    const val VERSION = "0.2.3"'
  decide
  expect status "$status" 1
  expect_in log "$err" "exactly one line"
}
run "two VERSION lines fail" two_version_lines

lower_version() {
  fixture 0.2.0 0.2.0 0.1.0 0.2.1
  decide
  expect status "$status" 1
  expect action "$(output action)" ""
  expect_in log "$err" "::error::0.2.0 is lower than the newest tag, 0.2.1, and isn't on Maven Central"
  expect "Portal asked about" "$portal_calls" 0.2.0
}
run "lower version: a version below the newest tag that isn't published fails" lower_version

numeric_order() {
  fixture 0.10.0 0.10.0 0.2.0 0.9.0
  decide
  expect "0.10.0 after 0.9.0: status" "$status" 0
  expect "0.10.0 after 0.9.0: action" "$(output action)" release
  fixture 0.9.1 0.9.1 0.9.0 0.10.0
  decide
  expect "0.9.1 after 0.10.0: status" "$status" 1
}
run "versions compare as numbers: 0.10.0 is higher than 0.9.0" numeric_order

next_versions_only() {
  local version
  for version in 0.2.2 0.3.0 1.0.0; do
    fixture "$version" "$version" 0.2.0 0.2.1
    decide
    expect "$version after 0.2.1: action" "$(output action)" release
  done
  for version in 0.2.3 0.2.10 0.21.0 2.0.1 0.3.1 1.0.1 2.0.0; do
    fixture "$version" "$version" 0.2.0 0.2.1
    decide
    expect "$version after 0.2.1: status" "$status" 1
    expect_in "$version after 0.2.1: log" "$err" "$version isn't the next version after 0.2.1, which is one of: 0.2.2 0.3.0 1.0.0"
  done
}
run "typo guard: an upload must be the next patch, minor or major (0.2.1 to 0.2.2, 0.3.0 or 1.0.0)" next_versions_only

version_jump_allowed() {
  fixture 0.2.10 0.2.10 0.2.1
  decide ALLOW_VERSION_JUMP=true
  expect status "$status" 0
  expect action "$(output action)" release
  expect_in summary "$summary" "Warning: 0.2.10 isn't the next version after 0.2.1"
}
run "typo guard: allow_version_jump lets a jump through, with a warning" version_jump_allowed

version_jump_never_lower() {
  fixture 0.2.0 0.2.0 0.1.0 0.2.1
  decide ALLOW_VERSION_JUMP=true
  expect status "$status" 1
  expect_in log "$err" "0.2.0 is lower than the newest tag"
}
run "typo guard: allow_version_jump never lets a lower version through" version_jump_never_lower

version_jump_tag_only() {
  fixture 0.2.10 0.2.10 0.2.1
  decide PORTAL=published
  expect status "$status" 0
  expect action "$(output action)" tag
}
run "typo guard: tagging a published version uploads nothing, so the guard doesn't apply" version_jump_tag_only

untagged_release() {
  fixture 0.2.3 0.2.3 0.2.1
  decide PUBLISHED_VERSIONS=0.2.2
  expect status "$status" 1
  expect_in log "$err" "0.2.2 is on Maven Central but has no tag"
  expect_in log "$err" "Re-run that run, which only tags it, or tag by hand"
  expect_in log "$err" "git tag --annotate --no-sign 0.2.2 --message 0.2.2 <commit>"
  expect_not_in log "$err" "allow_version_jump"
}
run "untagged release: a bump after a published, untagged release says to tag that one, not to jump" untagged_release

untagged_release_no_jump() {
  fixture 0.2.3 0.2.3 0.2.1
  decide PUBLISHED_VERSIONS=0.2.2 ALLOW_VERSION_JUMP=true
  expect status "$status" 1
  expect_in log "$err" "0.2.2 is on Maven Central but has no tag"
}
run "untagged release: allow_version_jump doesn't jump past it, which would leave it untagged" untagged_release_no_jump

untagged_release_unknown() {
  fixture 0.2.10 0.2.10 0.2.1
  decide DOWN_VERSIONS=0.2.2 ALLOW_VERSION_JUMP=true
  expect status "$status" 1
  expect_in log "$err" "Couldn't ask the Central Portal whether 0.2.2 is published"
}
run "untagged release: no answer about the next version stops even an allowed jump" untagged_release_unknown

other_tags_ignored() {
  fixture 0.2.2 0.2.2 0.2.1 v9.9.9 latest 10.0 01.0.0
  decide
  expect status "$status" 0
  expect action "$(output action)" release
  expect newest_tag "$(output newest_tag)" 0.2.1
}
run "tags that aren't X.Y.Z versions are ignored" other_tags_ignored

not_a_release_version() {
  fixture 0.3.0-beta 0.3.0-beta 0.2.1
  decide
  expect "0.3.0-beta: status" "$status" 1
  expect_in "0.3.0-beta: log" "$err" "isn't a release version"
  fixture 0.2.1 0.2.1 0.2.1
  sed -i.bak '/VERSION/d' "$repo/catchdev/src/main/java/dev/catchdev/SdkInfo.kt"
  decide
  expect "no VERSION: status" "$status" 1
}
run "a version that isn't X.Y.Z fails" not_a_release_version

not_on_main() {
  fixture 0.2.2 0.2.2 0.2.1
  branch_off
  decide
  expect status "$status" 1
  expect_in log "$err" "is not on main"
  expect "Portal asked about" "$portal_calls" ""
}
run "not on main: a commit that isn't on main fails" not_on_main

ambiguous_main() {
  fixture 0.2.2 0.2.2 0.2.1
  branch_off
  git -C "$repo" tag origin/main
  git -C "$repo" tag main
  decide
  expect status "$status" 1
  expect_in log "$err" "is not on main"
}
run "not on main: a tag named origin/main or main doesn't put a commit on main" ambiguous_main

ci_not_passed() {
  fixture 0.2.2 0.2.2 0.2.1
  decide CI_PASSED=false
  expect status "$status" 1
  expect_in log "$err" "::error::CI hasn't passed on"
  fixture 0.2.2 0.2.2 0.2.1
  decide CI_PASSED=false PORTAL=published
  expect "a published version to tag: status" "$status" 1
  expect_in "a published version to tag: log" "$err" "::error::CI hasn't passed on"
}
run "CI not passed: a commit CI hasn't passed fails, whether it would upload or only tag" ci_not_passed

dry_run_on_a_branch() {
  fixture 0.2.2 0.2.2 0.2.1
  branch_off
  decide DRY_RUN=true CI_PASSED=false
  expect status "$status" 0
  expect action "$(output action)" release
  expect_in log "$err" "is not on main: a real run would refuse it."
  expect_in log "$err" "::warning::CI hasn't passed on"
  expect_in summary "$summary" "Warning: CI hasn't passed on"
  expect "Portal asked about" "$portal_calls" 0.2.2
}
run "dry run on a branch: not on main and CI not passed are warnings, and it decides" dry_run_on_a_branch

portal_down() {
  fixture 0.2.2 0.2.2 0.2.1
  decide PORTAL=down
  expect status "$status" 1
  expect action "$(output action)" ""
  expect_in log "$err" "Couldn't ask the Central Portal whether 0.2.2 is published"
}
run "Portal down: no answer is never taken for not published" portal_down

portal_garbage() {
  fixture 0.2.2 0.2.2 0.2.1
  decide PORTAL=garbage
  expect status "$status" 1
  expect action "$(output action)" ""
  expect_in log "$err" "answered \"maybe\", not true or false"
}
run "Portal answers neither true nor false: an error, never a release" portal_garbage

# published.sh, with curl stubbed: it records its arguments and stdin, and answers with
# $CURL_STATUS and $CURL_ANSWER, failing on an error status only when asked to with --fail.
mkdir -p "$work/bin"
cat > "$work/bin/curl" << 'EOF'
#!/bin/sh
echo "$@" > "$CURL_ARGS"
cat > "$CURL_STDIN"
if [ "$CURL_STATUS" != 200 ]; then
  case " $* " in
    *" --fail "*) echo "curl: (22) The requested URL returned error: $CURL_STATUS" >&2; exit 22 ;;
  esac
fi
echo "$CURL_ANSWER"
EOF
chmod +x "$work/bin/curl"

published() { # published <HTTP status> <body>; sets status, out, err
  status=0
  env PATH="$work/bin:$PATH" CURL_STATUS="$1" CURL_ANSWER="$2" CURL_ARGS="$work/curl-args" \
    CURL_STDIN="$work/curl-stdin" MAVEN_CENTRAL_USERNAME=user-half MAVEN_CENTRAL_PASSWORD=password-half \
    "$here/published.sh" 0.2.2 > "$work/out" 2> "$work/err" || status=$?
  out=$(cat "$work/out")
  err=$(cat "$work/err")
}

portal_answers() {
  published 200 '{"published":true}'
  expect "true: printed" "$out" true
  published 200 '{ "published": false }'
  expect "false: printed" "$out" false
  published 200 '{"published":false,"note":"true"}'
  expect "false, with true elsewhere in the body: printed" "$out" false
  published 200 '{"published":"true"}'
  expect "a string, not a boolean: status" "$status" 1
  expect "a string, not a boolean: printed" "$out" ""
  published 200 '{"error":{"message":"Invalid auth"}}'
  expect "an error body: status" "$status" 1
  expect "an error body: printed" "$out" ""
  published 200 'not json'
  expect "not JSON: status" "$status" 1
  published 401 '{"error":{"message":"Invalid auth"}}'
  expect "HTTP 401: status" "$status" 22
  expect "HTTP 401: printed" "$out" ""
}
run "published.sh: reads the Portal's \"published\" field exactly, and fails on anything else" portal_answers

curl_limits() {
  published 200 '{"published":false}'
  local args
  args=$(cat "$work/curl-args")
  expect_in "curl's arguments" " $args " " --fail "
  expect_in "curl's arguments" " $args " " --max-time 30 "
}
run "published.sh: curl fails on an error status, and gives up after 30 seconds" curl_limits

token_never_on_command_line() {
  published 200 '{"published":false}'
  local token
  token=$(printf 'user-half:password-half' | base64)
  expect "header on stdin" "$(cat "$work/curl-stdin")" "Authorization: Bearer $token"
  expect_in "curl's arguments" "$(cat "$work/curl-args")" "namespace=dev.catch&name=catchdev-android&version=0.2.2"
  for secret in "$token" user-half password-half; do
    expect_not_in "curl's arguments" "$(cat "$work/curl-args")" "$secret"
    expect_not_in "what it printed" "$out $err" "$secret"
  done
}
run "published.sh: the token goes in a header on stdin, never on a command line" token_never_on_command_line

# verify.sh, against a repository on disk.

# A repository holding version $1 of the SDK, whose POM says version $2 and names commit $3.
maven_repo() {
  fixtures=$((fixtures + 1))
  maven="$work/maven$fixtures"
  local dir="$maven/dev/catch/catchdev-android/$1" scm=""
  if [ -n "${3:-}" ]; then scm="<scm><url>https://github.com/catchdotdev/catchdev-android</url><tag>$3</tag></scm>"; fi
  mkdir -p "$dir"
  cat > "$dir/catchdev-android-$1.pom" << EOF
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <groupId>dev.catch</groupId>
  <artifactId>catchdev-android</artifactId>
  <version>$2</version>
  <packaging>aar</packaging>
  $scm
  <dependencies>
    <dependency>
      <groupId>org.jetbrains.kotlin</groupId>
      <artifactId>kotlin-stdlib</artifactId>
      <version>$1</version>
    </dependency>
  </dependencies>
</project>
EOF
  echo aar > "$dir/catchdev-android-$1.aar"
  echo module > "$dir/catchdev-android-$1.module"
}

verify() { # verify <version>; sets status, out, err
  status=0
  env MAVEN_REPO_URL="file://$maven" VERIFY_TRIES=2 VERIFY_INTERVAL=0 \
    "$here/verify.sh" "$1" > "$work/out" 2> "$work/err" || status=$?
  out=$(cat "$work/out")
  err=$(cat "$work/err")
}

commit_id=0123456789abcdef0123456789abcdef01234567

verify_served() {
  maven_repo 0.2.2 0.2.2 "$commit_id"
  verify 0.2.2
  expect status "$status" 0
  expect_in log "$err" "dev.catch:catchdev-android:0.2.2 can be installed"
  expect "the POM's commit" "$out" "commit=$commit_id"
}
run "verify.sh: passes when the POM names the version and the AAR and module are there, and prints its commit" verify_served

verify_no_commit() {
  maven_repo 0.2.2 0.2.2
  verify 0.2.2
  expect status "$status" 0
  expect "the POM's commit" "$out" "commit="
}
run "verify.sh: a POM that names no commit prints an empty one, for tag.sh to refuse" verify_no_commit

verify_wrong_version() {
  maven_repo 0.2.2 0.2.1 "$commit_id"
  verify 0.2.2
  expect status "$status" 1
  expect_in log "$err" "is the POM of dev.catch:catchdev-android:0.2.1"
}
run "verify.sh: fails when the POM names another version" verify_wrong_version

verify_never_served() {
  maven_repo 0.2.1 0.2.1 "$commit_id"
  verify 0.2.2
  expect status "$status" 1
  expect_in log "$err" "isn't there after 2 tries"
}
run "verify.sh: fails when the POM never appears" verify_never_served

verify_missing_file() {
  local file
  for file in aar module; do
    maven_repo 0.2.2 0.2.2 "$commit_id"
    rm "$maven/dev/catch/catchdev-android/0.2.2/catchdev-android-0.2.2.$file"
    verify 0.2.2
    expect "no .$file: status" "$status" 1
    expect_in "no .$file: log" "$err" "catchdev-android-0.2.2.$file isn't there"
  done
}
run "verify.sh: fails when the AAR or the Gradle module file is missing" verify_missing_file

# tag.sh, in a repository with a bare origin to push to.

# A fixture with an origin; main has two commits, first_commit and HEAD.
tag_fixture() {
  fixture 0.2.2 0.2.2 0.2.1
  first_commit=$(git -C "$repo" rev-parse HEAD)
  git -C "$repo" commit --quiet --allow-empty --message "Later on main"
  git init --quiet --bare "$repo.git"
  git -C "$repo" remote add origin "$repo.git"
  git -C "$repo" push --quiet origin main 'refs/tags/*'
  git -C "$repo" fetch --quiet origin
}

origin_tag() { git -C "$repo.git" rev-parse --quiet --verify "refs/tags/$1^{commit}" || true; }

tag_pushed() {
  tag_fixture
  # A machine that signs every tag: the release tag must not carry its key.
  ssh-keygen -q -t ed25519 -N '' -C signing-test -f "$work/signing-key$fixtures"
  git -C "$repo" config tag.gpgSign true
  git -C "$repo" config gpg.format ssh
  git -C "$repo" config user.signingkey "$work/signing-key$fixtures"
  in_repo DRY_RUN=false SHA="$first_commit" "$here/tag.sh" 0.2.2 "$first_commit"
  expect status "$status" 0
  expect "origin's tag" "$(origin_tag 0.2.2)" "$first_commit"
  local object
  object=$(git -C "$repo.git" cat-file tag 0.2.2)
  expect "tagger" "$(sed -n 's/^tagger \(.*>\).*/\1/p' <<< "$object")" "mecatchdev <me@catch.dev>"
  expect_not_in "the tag" "$object" "SIGNATURE"
  expect_in summary "$summary" "Tagged $(git -C "$repo" rev-parse --short "$first_commit") 0.2.2."
  expect_not_in summary "$summary" "not this run's"
}
run "tag.sh: tags the commit, annotated and unsigned, as mecatchdev, and pushes it" tag_pushed

tag_other_runs_commit() {
  tag_fixture
  in_repo DRY_RUN=false SHA="$(git -C "$repo" rev-parse HEAD)" "$here/tag.sh" 0.2.2 "$first_commit"
  expect status "$status" 0
  expect "origin's tag" "$(origin_tag 0.2.2)" "$first_commit"
  expect_in summary "$summary" "not this run's"
}
run "tag.sh: says so when the POM's commit isn't this run's" tag_other_runs_commit

tag_no_commit() {
  tag_fixture
  in_repo DRY_RUN=false "$here/tag.sh" 0.2.2 ""
  expect status "$status" 1
  expect_in log "$err" "names no commit"
  expect_in log "$err" "Tag it by hand: git tag --annotate --no-sign 0.2.2 --message 0.2.2 <commit>, then git push origin refs/tags/0.2.2"
  expect "origin's tag" "$(origin_tag 0.2.2)" ""
}
run "tag.sh: a POM that names no commit fails, and says to tag by hand" tag_no_commit

tag_not_a_commit_id() {
  tag_fixture
  local commit
  for commit in HEAD "$(git -C "$repo" rev-parse --short HEAD)" 0000000000000000000000000000000000000000; do
    in_repo DRY_RUN=false "$here/tag.sh" 0.2.2 "$commit"
    expect "$commit: status" "$status" 1
  done
  expect "origin's tag" "$(origin_tag 0.2.2)" ""
}
run "tag.sh: a commit that isn't a full id of a commit here fails" tag_not_a_commit_id

# The run itself is on main: what must be on main is the commit the POM names.
tag_not_on_main() {
  tag_fixture
  branch_off
  local topic
  topic=$(git -C "$repo" rev-parse HEAD)
  git -C "$repo" checkout --quiet main
  in_repo DRY_RUN=false "$here/tag.sh" 0.2.2 "$topic"
  expect "real run: status" "$status" 1
  expect_in "real run: log" "$err" "which is not on main"
  expect_in "real run: log" "$err" "tag it by hand: git tag --annotate --no-sign 0.2.2 --message 0.2.2 <commit>, then git push origin refs/tags/0.2.2"
  git -C "$repo" tag --delete 0.2.2 > /dev/null 2>&1 || true
  in_repo DRY_RUN=true "$here/tag.sh" 0.2.2 "$topic"
  expect "dry run: status" "$status" 0
  expect_in "dry run: summary" "$summary" "Warning:"
  expect "origin's tag" "$(origin_tag 0.2.2)" ""
}
run "tag.sh: a POM's commit not on main fails a real run, run from main, and is a warning in a dry run" tag_not_on_main

tag_ambiguous_main() {
  tag_fixture
  branch_off
  local topic
  topic=$(git -C "$repo" rev-parse HEAD)
  git -C "$repo" checkout --quiet main
  git -C "$repo" tag origin/main "$topic"
  in_repo DRY_RUN=false "$here/tag.sh" 0.2.2 "$topic"
  expect status "$status" 1
  expect_in log "$err" "which is not on main"
  expect "origin's tag" "$(origin_tag 0.2.2)" ""
}
run "tag.sh: a tag named origin/main doesn't put a commit on main" tag_ambiguous_main

tag_dry_run() {
  local dry_run
  for dry_run in true "" yes; do
    tag_fixture
    in_repo DRY_RUN="$dry_run" "$here/tag.sh" 0.2.2 "$first_commit"
    expect "DRY_RUN=$dry_run: status" "$status" 0
    expect "DRY_RUN=$dry_run: origin's tag" "$(origin_tag 0.2.2)" ""
    expect_in "DRY_RUN=$dry_run: log" "$err" "git push --dry-run (nothing sent): "
    expect_in "DRY_RUN=$dry_run: summary" "$summary" "Would tag"
  done
}
run "tag.sh: only DRY_RUN=false pushes; true, unset or anything else is a dry run" tag_dry_run

tag_already_on_origin() {
  tag_fixture
  local head
  head=$(git -C "$repo" rev-parse HEAD)
  git -C "$repo.git" tag 0.2.2 "$head"
  in_repo DRY_RUN=false "$here/tag.sh" 0.2.2 "$first_commit"
  expect status "$status" 1
  expect "origin's tag" "$(origin_tag 0.2.2)" "$head"
}
run "tag.sh: a tag already on origin is never moved" tag_already_on_origin

if [ "$failures" -gt 0 ]; then
  echo "$failures failed"
  exit 1
fi
echo "All passed"
