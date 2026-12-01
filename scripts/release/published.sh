#!/usr/bin/env bash
# Asks the Central Portal whether dev.catch:catchdev-android:<version> is published on Maven
# Central, and prints true or false. Exits non-zero when the Portal doesn't say, so a run never
# takes "no answer" for "not published".
#
# Needs MAVEN_CENTRAL_USERNAME and MAVEN_CENTRAL_PASSWORD, the two halves of the Portal user
# token. The token reaches curl as a header on stdin, so it is on no command line, and nothing
# here prints it.
set -euo pipefail

version=${1:?usage: published.sh <version>}
if ! [[ $version =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]]; then
  echo "Not a version: $version" >&2
  exit 2
fi
: "${MAVEN_CENTRAL_USERNAME:?is not set}" "${MAVEN_CENTRAL_PASSWORD:?is not set}"

url="https://central.sonatype.com/api/v1/publisher/published?namespace=dev.catch&name=catchdev-android&version=$version"
token=$(printf '%s:%s' "$MAVEN_CENTRAL_USERNAME" "$MAVEN_CENTRAL_PASSWORD" | base64 | tr -d '\n')
# --fail: an error status is a failure, never a body to read. --max-time: a Portal that hangs
# can't hold a run.
answer=$(printf 'Authorization: Bearer %s\n' "$token" |
  curl --silent --show-error --fail --max-time 30 --retry 3 --header @- "$url")

# The Portal answers {"published":true} or {"published":false}: read that field, as a boolean.
published=$(jq -r '.published | if type == "boolean" then tostring else error("not a boolean") end' \
  <<< "$answer" 2> /dev/null || true)
case $published in
  true | false) echo "$published" ;;
  *)
    echo "The Central Portal's answer has no true or false \"published\": $answer" >&2
    exit 1
    ;;
esac
