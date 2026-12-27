#!/usr/bin/env bash
# Checks the result of "./mvnw -Prelease deploy -DskipTests".
set -euo pipefail
cd "$(dirname "$0")/.."

fail() {
  echo "::error::$1"
  exit 1
}

# Tests take long, and they don't belong into a release.
reports=$(find . -path '*/target/*-reports/*.xml' -print -quit)
[ -z "$reports" ] || fail "Tests were run although they should be skipped, see $reports"

# Maven Central rejects a module that lacks any of these.
for pom in pom.xml docker-java*/pom.xml; do
  module=$(dirname "$pom")
  [ "$module" != docker-java-transport-tck ] || continue
  if grep -q '<packaging>pom</packaging>' "$pom"; then
    suffixes=(.pom)
  else
    suffixes=(.pom .jar -sources.jar -javadoc.jar)
  fi
  # The other names start like that of the POM. "*.jar" would also match "-sources.jar".
  signed_poms=("$module"/target/*.pom.asc)
  for suffix in "${suffixes[@]}"; do
    file=${signed_poms[0]%.pom.asc}$suffix
    [ -s "$file.asc" ] || fail "$module has no signature for $file"
  done
done
echo "Everything is signed."
