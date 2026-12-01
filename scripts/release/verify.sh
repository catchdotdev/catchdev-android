#!/usr/bin/env bash
# Waits until Maven Central serves dev.catch:catchdev-android:<version>, then checks it can be
# installed: the POM names that version, and the AAR and the Gradle module file are beside it.
# Prints, for $GITHUB_OUTPUT, the commit the POM names (<scm><tag>, which the release build
# sets to the commit it uploaded; empty if it names none):
#   commit=<full commit id>
#
# Environment (the tests, and the dry run, point these elsewhere):
#   MAVEN_REPO_URL   the repository (default https://repo1.maven.org/maven2)
#   VERIFY_TRIES     how many times to look for the POM (default 60)
#   VERIFY_INTERVAL  seconds between looks (default 60)
set -euo pipefail

version=${1:?usage: verify.sh <version>}
dir="${MAVEN_REPO_URL:-https://repo1.maven.org/maven2}/dev/catch/catchdev-android/$version"
pom_url="$dir/catchdev-android-$version.pom"
tries=${VERIFY_TRIES:-60}
interval=${VERIFY_INTERVAL:-60}

fail() {
  echo "::error::$1" >&2
  if [ -n "${GITHUB_STEP_SUMMARY:-}" ]; then echo "Failed: $1" >> "$GITHUB_STEP_SUMMARY"; fi
  exit 1
}

pom=$(mktemp)
trap 'rm -f "$pom"' EXIT
try=1
until curl --silent --fail --max-time 30 --output "$pom" "$pom_url"; do
  if [ "$try" -ge "$tries" ]; then
    fail "$pom_url isn't there after $tries tries, $interval seconds apart. If the upload failed the Central Portal's validation, its Deployments page says why."
  fi
  try=$((try + 1))
  sleep "$interval"
done

# The project's own coordinates, not a dependency's: the direct children of <project>.
read_pom=$(python3 -I - "$pom" << 'PY'
import sys
import xml.etree.ElementTree as ET

ns = {"m": "http://maven.apache.org/POM/4.0.0"}
project = ET.parse(sys.argv[1]).getroot()
print(":".join(project.findtext(f"m:{tag}", "", ns) for tag in ("groupId", "artifactId", "version")))
print(project.findtext("m:scm/m:tag", "", ns).strip())
PY
) || fail "$pom_url isn't a POM this can read."
coordinates=$(sed -n 1p <<< "$read_pom")
commit=$(sed -n 2p <<< "$read_pom")
if [ "$coordinates" != "dev.catch:catchdev-android:$version" ]; then
  fail "$pom_url is the POM of $coordinates, not dev.catch:catchdev-android:$version."
fi

for file in "catchdev-android-$version.aar" "catchdev-android-$version.module"; do
  if ! curl --silent --fail --head --max-time 30 --output /dev/null "$dir/$file"; then
    fail "$dir/$file isn't there, though the POM is."
  fi
done

line="dev.catch:catchdev-android:$version can be installed: $dir/ (its POM names commit ${commit:-none})"
echo "$line" >&2
if [ -n "${GITHUB_STEP_SUMMARY:-}" ]; then echo "$line" >> "$GITHUB_STEP_SUMMARY"; fi
echo "commit=$commit"
