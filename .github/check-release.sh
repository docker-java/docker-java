#!/usr/bin/env bash
# Run after signing the last module and before Central uploads the bundle.
set -euo pipefail
cd "$(dirname "$0")/.."

fail() {
  echo "::error::$1"
  exit 1
}

# Tests take long, and they don't belong into a release.
reports=$(find . -path '*/target/*-reports/*.xml' -print -quit)
[ -z "$reports" ] || fail "Tests were run although they should be skipped, see $reports"

# The dry run also compares the finished bundle with the signed inputs.
bundle=${2:-}
entries=()
# Maven Central rejects a module that lacks any of these.
for pom in pom.xml docker-java*/pom.xml; do
  module=$(dirname "$pom")
  [ "$module" != docker-java-transport-tck ] || continue
  artifact=$module
  [ "$module" != . ] || artifact=docker-java-parent
  prefix="$module/target/$artifact-$1"
  if grep -q '<packaging>pom</packaging>' "$pom"; then
    suffixes=(.pom)
  else
    suffixes=(.pom .jar -sources.jar -javadoc.jar)
    if [ -f "$prefix-tests.jar" ]; then
      suffixes+=(-tests.jar)
    fi
  fi
  for suffix in "${suffixes[@]}"; do
    file="$prefix$suffix"
    [ -s "$file" ] || fail "Missing $file"
    [ -s "$file.asc" ] || fail "$module has no signature for $file"
    gpg --batch --verify "$file.asc" "$file" || fail "Bad signature for $file"
    if [ -n "$bundle" ]; then
      for input in "$file" "$file.asc"; do
        entry="com/github/docker-java/$artifact/$1/${input##*/}"
        entries+=("$entry")
        unzip -p "$bundle" "$entry" | cmp - "$input" || fail "Bundle differs from $input"
      done
    fi
  done
done
if [ -n "$bundle" ]; then
  unzip -tq "$bundle"
  diff -u <(printf '%s\n' "${entries[@]}" | sort) \
    <(unzip -Z1 "$bundle" | grep -E '\.(jar|pom|asc)$' | sort) || fail "Unexpected bundle contents"
fi
echo "Everything is signed."
