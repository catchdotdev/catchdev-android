#!/usr/bin/env bash
# Tests for the release scripts: decide.sh against real git repositories made here, with the
# Central Portal stubbed; published.sh with curl stubbed; verify.sh against a repository on disk.
# CI runs it (ci.yml). Locally: scripts/release/test.sh
set -euo pipefail

here=$(cd "$(dirname "$0")" && pwd)
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

# The fixtures' git: no global or system config, and an identity of its own.
export GIT_CONFIG_GLOBAL=/dev/null GIT_CONFIG_NOSYSTEM=1
export GIT_AUTHOR_NAME=release-test GIT_AUTHOR_EMAIL=release-test@example.com
export GIT_COMMITTER_NAME=release-test GIT_COMMITTER_EMAIL=release-test@example.com
unset GITHUB_STEP_SUMMARY GITHUB_OUTPUT DRY_RUN CI_PASSED MAIN_REF PUBLISHED_CHECK

# The Central Portal, as decide.sh asks it: PORTAL=published, unpublished or down.
cat > "$work/portal" << 'EOF'
#!/bin/sh
echo "$1" >> "$PORTAL_CALLS"
case $PORTAL in
  published) echo true ;;
  unpublished) echo false ;;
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

# Runs decide.sh in the fixture with CI passed and the Portal saying "unpublished", unless the
# arguments (VAR=value) say otherwise. Sets status, out, err, summary and portal_calls.
decide() {
  : > "$work/summary" && : > "$work/portal-calls"
  status=0
  (cd "$repo" && env CI_PASSED=true PORTAL=unpublished PORTAL_CALLS="$work/portal-calls" \
    PUBLISHED_CHECK="$work/portal" GITHUB_STEP_SUMMARY="$work/summary" "$@" \
    "$here/decide.sh" > "$work/out" 2> "$work/err") || status=$?
  out=$(cat "$work/out")
  err=$(cat "$work/err")
  summary=$(cat "$work/summary")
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
}
run "published without a tag: it is only tagged" published_without_tag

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

lower_version() {
  fixture 0.2.0 0.2.0 0.1.0 0.2.1
  decide
  expect status "$status" 1
  expect action "$(output action)" ""
  expect_in log "$err" "::error::0.2.0 is lower than the newest tag, 0.2.1"
  expect "Portal asked about" "$portal_calls" ""
}
run "lower version: a version below the newest tag fails" lower_version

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

ci_not_passed() {
  fixture 0.2.2 0.2.2 0.2.1
  decide CI_PASSED=false
  expect status "$status" 1
  expect_in log "$err" "::error::CI hasn't passed on"
}
run "CI not passed: a commit CI hasn't passed fails" ci_not_passed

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

# published.sh, with curl stubbed: it records its arguments and stdin, and answers $CURL_ANSWER.
mkdir -p "$work/bin"
cat > "$work/bin/curl" << 'EOF'
#!/bin/sh
echo "$@" > "$CURL_ARGS"
cat > "$CURL_STDIN"
[ -n "$CURL_ANSWER" ] || { echo "curl: (22) The requested URL returned error: 401" >&2; exit 22; }
echo "$CURL_ANSWER"
EOF
chmod +x "$work/bin/curl"

published() { # published <curl answer>; sets status, out, err
  status=0
  env PATH="$work/bin:$PATH" CURL_ANSWER="$1" CURL_ARGS="$work/curl-args" CURL_STDIN="$work/curl-stdin" \
    MAVEN_CENTRAL_USERNAME=user-half MAVEN_CENTRAL_PASSWORD=password-half \
    "$here/published.sh" 0.2.2 > "$work/out" 2> "$work/err" || status=$?
  out=$(cat "$work/out")
  err=$(cat "$work/err")
}

portal_answers() {
  published '{"published":true}'
  expect "true: printed" "$out" true
  published '{ "published": false }'
  expect "false: printed" "$out" false
  published '{"error":{"message":"Invalid auth"}}'
  expect "an error body: status" "$status" 1
  expect "an error body: printed" "$out" ""
  published ""
  expect "HTTP 401: status" "$status" 22
  expect "HTTP 401: printed" "$out" ""
}
run "published.sh: reads the Portal's answer, and fails on anything else" portal_answers

token_never_on_command_line() {
  published '{"published":false}'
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

# A repository holding version $1 of the SDK, whose POM says version $2.
maven_repo() {
  fixtures=$((fixtures + 1))
  maven="$work/maven$fixtures"
  local dir="$maven/dev/catch/catchdev-android/$1"
  mkdir -p "$dir"
  cat > "$dir/catchdev-android-$1.pom" << EOF
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <groupId>dev.catch</groupId>
  <artifactId>catchdev-android</artifactId>
  <version>$2</version>
  <packaging>aar</packaging>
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

verify_served() {
  maven_repo 0.2.2 0.2.2
  verify 0.2.2
  expect status "$status" 0
  expect_in printed "$out" "dev.catch:catchdev-android:0.2.2 can be installed"
}
run "verify.sh: passes when the POM names the version and the AAR and module are there" verify_served

verify_wrong_version() {
  maven_repo 0.2.2 0.2.1
  verify 0.2.2
  expect status "$status" 1
  expect_in log "$err" "is the POM of dev.catch:catchdev-android:0.2.1"
}
run "verify.sh: fails when the POM names another version" verify_wrong_version

verify_never_served() {
  maven_repo 0.2.1 0.2.1
  verify 0.2.2
  expect status "$status" 1
  expect_in log "$err" "isn't there after 2 tries"
}
run "verify.sh: fails when the POM never appears" verify_never_served

verify_missing_aar() {
  maven_repo 0.2.2 0.2.2
  rm "$maven/dev/catch/catchdev-android/0.2.2/catchdev-android-0.2.2.aar"
  verify 0.2.2
  expect status "$status" 1
  expect_in log "$err" "catchdev-android-0.2.2.aar isn't there"
}
run "verify.sh: fails when the AAR is missing" verify_missing_aar

if [ "$failures" -gt 0 ]; then
  echo "$failures failed"
  exit 1
fi
echo "All passed"
