#!/usr/bin/env bash
# Tests the release checks in catchdev/build.gradle.kts: the build reads the same VERSION line as
# decide.sh, stops before any task when RELEASE_VERSION or RELEASE_COMMIT isn't what it reads,
# puts RELEASE_COMMIT in the POM, and won't publish to Maven Central without both.
#
# It runs Gradle, so CI runs it in the Release scripts job, with Java set up. Nothing is built or
# uploaded: it configures the project and writes the POM, and the Maven Central task runs with
# --dry-run (no task runs) and no credentials. Locally, with a JDK and the Android SDK:
# scripts/release/test-gradle.sh
set -euo pipefail

cd "$(dirname "$0")/../.."
sdk_info=catchdev/src/main/java/dev/catchdev/SdkInfo.kt
pom=catchdev/build/publications/maven/pom-default.xml
version=$(sed -n 's/^[[:space:]]*const val VERSION = "\([^"]*\)"[[:space:]]*$/\1/p' "$sdk_info")
head=$(git rev-parse HEAD)
work=$(mktemp -d)
cp "$sdk_info" "$work/SdkInfo.kt"
trap 'cp "$work/SdkInfo.kt" "$sdk_info"; rm -rf "$work"' EXIT
unset RELEASE_VERSION RELEASE_COMMIT

failures=0

# Runs a command, keeping its exit status and output: try env A=1 ./gradlew ...
try() {
  status=0
  out=$("$@" 2>&1) || status=$?
}

expect_status() { # expect_status <0 or "failure">
  if [ "$1" = 0 ] && [ "$status" -ne 0 ]; then
    echo "    expected success, got $status: $(tail -5 <<< "$out")"
    failed=true
  elif [ "$1" = failure ] && [ "$status" -eq 0 ]; then
    echo "    expected a failure, got success"
    failed=true
  fi
}

expect_in() { # expect_in <what> <text> <part>
  case $2 in
    *"$3"*) ;;
    *)
      echo "    $1: expected it to contain [$3], got [$(tail -5 <<< "$2")]"
      failed=true
      ;;
  esac
}

expect_not_in() { # expect_not_in <what> <text> <part>
  case $2 in
    *"$3"*)
      echo "    $1: expected it not to contain [$3]"
      failed=true
      ;;
  esac
}

run() { # run <name> <function>
  failed=false
  cp "$work/SdkInfo.kt" "$sdk_info"
  "$2"
  if $failed; then
    echo "not ok - $1"
    failures=$((failures + 1))
  else
    echo "ok - $1"
  fi
}

# SdkInfo.kt with the given line added above the VERSION line.
add_line_above_version() {
  awk -v line="$1" '/^[[:space:]]*const val VERSION = /{ print line } { print }' "$work/SdkInfo.kt" > "$sdk_info"
}

version_mismatch() {
  try env RELEASE_VERSION=9.9.9 ./gradlew --quiet :catchdev:help
  expect_status failure
  expect_in output "$out" "decided to release 9.9.9, but SdkInfo.kt says $version"
}
run "a RELEASE_VERSION the build doesn't read stops it before any task" version_mismatch

decoys() {
  add_line_above_version '    const val PROTOCOL_VERSION = "2"'
  try env RELEASE_VERSION="$version" ./gradlew --quiet :catchdev:help
  expect_status 0
  try env RELEASE_VERSION=2 ./gradlew --quiet :catchdev:help
  expect_status failure
  add_line_above_version '    // const val VERSION = "9.9.9"'
  try env RELEASE_VERSION="$version" ./gradlew --quiet :catchdev:help
  expect_status 0
}
run "the version is the VERSION line, not PROTOCOL_VERSION or a comment, as decide.sh reads it" decoys

two_versions() {
  add_line_above_version '    const val VERSION = "0.0.1"'
  try ./gradlew --quiet :catchdev:help
  expect_status failure
  expect_in output "$out" "exactly one line"
}
run "two VERSION lines stop the build" two_versions

commit_in_pom() {
  try env RELEASE_VERSION="$version" RELEASE_COMMIT="$head" ./gradlew --quiet :catchdev:generatePomFileForMavenPublication
  expect_status 0
  expect_in POM "$(cat "$pom")" "<tag>$head</tag>"
  try ./gradlew --quiet :catchdev:generatePomFileForMavenPublication
  expect_status 0
  expect_not_in "POM without RELEASE_COMMIT" "$(cat "$pom")" "<tag>"
}
run "RELEASE_COMMIT is the POM's <scm><tag>, and a build without it names no commit" commit_in_pom

commit_not_head() {
  try env RELEASE_VERSION="$version" RELEASE_COMMIT=0000000000000000000000000000000000000000 ./gradlew --quiet :catchdev:help
  expect_status failure
  expect_in output "$out" "but this checkout is at $head"
}
run "a RELEASE_COMMIT that isn't the checkout stops the build" commit_not_head

central_needs_both() {
  # Every task that uploads to Maven Central: the release's, the upload without the release,
  # and plain publish, which publishes to every repository.
  local task
  for task in publishAndReleaseToMavenCentral publishToMavenCentral publish; do
    try ./gradlew --quiet --dry-run ":catchdev:$task"
    expect_status failure
    expect_in "$task without either" "$out" "needs RELEASE_VERSION and RELEASE_COMMIT"
  done
  try env RELEASE_VERSION="$version" ./gradlew --quiet --dry-run :catchdev:publishAndReleaseToMavenCentral
  expect_status failure
  try env RELEASE_VERSION="$version" RELEASE_COMMIT="$head" ./gradlew --quiet --dry-run :catchdev:publishAndReleaseToMavenCentral
  expect_status 0
}
run "publishing to Maven Central, by any task, needs RELEASE_VERSION and RELEASE_COMMIT" central_needs_both

if [ "$failures" -gt 0 ]; then
  echo "$failures failed"
  exit 1
fi
echo "All passed"
