#!/usr/bin/env bash
set -euo pipefail
mode=${1:?mode}; tc=$(realpath "${2:?TC directory}"); out=$(realpath -m "${3:?output directory}")
filter=${4:-}
if [[ -n $filter ]]; then filter=$(realpath -e -- "$filter") || { echo 'Filter file not found' >&2; exit 2; }; fi
[[ $mode == candidate || $mode == baseline ]] || exit 2
: "${TC_EXPECTED_SHA:?expected SHA required}" "${CANDIDATE_JSON:?candidate manifest required}"
[[ $(git -C "$tc" rev-parse HEAD) == "$TC_EXPECTED_SHA" ]] || { echo 'TC SHA mismatch' >&2; exit 2; }
helper=$(cd "$(dirname "$0")" && pwd)
dest=$out/$mode
[[ ! -e $dest ]] || { echo 'Use a fresh evidence directory' >&2; exit 2; }
mkdir -p "$dest"
export GRADLE_USER_HOME=${GRADLE_USER_HOME:-$out/gradle-home}
start=$(date +%s)
seconds=${TC_TIMEOUT_SECONDS:-3000}
[[ $seconds =~ ^[0-9]+$ && $seconds -le 3600 && $seconds -gt 0 ]] || exit 2
deadline=$((start + seconds))
bounded() {
  local cap=$1 remaining
  shift
  remaining=$((deadline - $(date +%s)))
  (( remaining > 0 )) || return 124
  (( cap <= remaining )) || cap=$remaining
  timeout --signal=TERM --kill-after=10 "$cap" "$@"
}
finish() {
  rc=$?
  trap - EXIT
  if [[ -d $tc/core/build/test-results ]]; then cp -a "$tc/core/build/test-results" "$dest/"; fi
  if [[ -d $tc/core/build/libs ]]; then mkdir -p "$dest/shadow"; cp "$tc"/core/build/libs/*.jar "$dest/shadow/" 2>/dev/null || true; fi
  python3 -I - "$dest/status.json" "$rc" "$start" "$TC_EXPECTED_SHA" <<'PY'
import json,sys,time
from pathlib import Path
Path(sys.argv[1]).write_text(json.dumps(dict(exit_code=int(sys.argv[2]),seconds=int(time.time())-int(sys.argv[3]),tc_sha=sys.argv[4]))+'\n')
PY
  exit "$rc"
}
trap finish EXIT
# Preserve previous generated outputs, keeping stale results out of this attempt.
if [[ -d $tc/core/build ]]; then mv "$tc/core/build" "$dest/prior-build"; fi
python3 -I - "$tc/core/build.gradle" "$dest/baseline-version.txt" <<'PYVER'
import pathlib,re,sys
s=pathlib.Path(sys.argv[1]).read_text()
v=set(re.findall(r"com.github.docker-java:docker-java-bom:([0-9][A-Za-z0-9.+-]*)",s))
assert len(v)==1, 'cannot determine pinned baseline BOM'
pathlib.Path(sys.argv[2]).write_text(v.pop()+chr(10))
PYVER
java -version > "$dest/java.txt" 2>&1
if ! bounded 30 docker version --format '{{json .}}' > "$dest/docker.json" 2> "$dest/docker-version-errors.txt"; then echo 'Docker unreachable' > "$dest/environment.txt"; exit 3; fi
if ! bounded 30 docker info > "$dest/docker-info.txt" 2>&1; then echo 'Docker unreachable' > "$dest/environment.txt"; exit 3; fi
readarray -t candidate < <(python3 -I - "$CANDIDATE_JSON" <<'PY'
import json,sys
c=json.load(open(sys.argv[1]));print(c['repo']);print(c['version'])
PY
)
args=(--no-scan --no-daemon --no-build-cache --continue -I "$helper/tc-compat.init.gradle" "-PtcCompat.mode=$mode" "-PtcCompat.repo=${candidate[0]}" "-PtcCompat.version=${candidate[1]}" "-PtcCompat.out=$dest" -Porg.gradle.java.installations.auto-download=false)
if [[ -n ${JAVA_HOME:-} ]]; then args+=("-Porg.gradle.java.installations.paths=$JAVA_HOME"); fi
cd "$tc"
# Gradle clean uses the checkout's own build layout, never deletes the checkout.
bounded 180 env -u CI -u DEVELOCITY_ACCESS_KEY -u GRADLE_ENTERPRISE_ACCESS_KEY ./gradlew --no-scan --version > "$dest/gradle.txt" 2>&1
bounded 600 env -u CI -u DEVELOCITY_ACCESS_KEY -u GRADLE_ENTERPRISE_ACCESS_KEY ./gradlew "${args[@]}" :testcontainers:tcCompatCheckTasks > "$dest/tasks.log" 2>&1
for task in test jarFileTest; do
  grep -qE "^$task( |$)" "$dest/tasks.log" || { echo "Missing task $task" >&2; exit 2; }
done
# Clean is in the same invocation; provenance and classpath hooks always run.
tasks=(:testcontainers:clean :testcontainers:tcCompatProvenance :testcontainers:test)
if [[ -n $filter ]]; then
  while IFS= read -r pattern; do [[ -z $pattern ]] || tasks+=(--tests "$pattern"); done < "$filter"
fi
tasks+=(:testcontainers:jarFileTest)
bounded "$seconds" env -u CI -u DEVELOCITY_ACCESS_KEY -u GRADLE_ENTERPRISE_ACCESS_KEY ./gradlew "${args[@]}" "${tasks[@]}" > "$dest/gradle.log" 2>&1
