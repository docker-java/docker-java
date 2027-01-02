#!/usr/bin/env bash
set -euo pipefail
out=$(realpath -m "${1:?output directory required}")
root=$(git rev-parse --show-toplevel)
[[ ! -e $out/dj-src ]] || { echo 'Use a fresh build directory' >&2; exit 2; }
mkdir -p "$out/dj-src" "$out/dj-m2" "$out/maven-home"
sha=$(git -C "$root" rev-parse --verify 'HEAD^{commit}')
version=0.0.0-tccompat.${sha:0:12}
cd "$root"
git -C "$root" archive --format=tar "$sha" | tar -xf - -C "$out/dj-src"
export MAVEN_USER_HOME="$out/maven-home"
cd "$out/dj-src"
# Shows the end of the log on failure, which would otherwise only be on the runner.
logged() {
  local log=$1
  shift
  "$@" > "$log" 2>&1 || { tail -n 40 "$log" >&2; return 1; }
}
# The first call of the wrapper downloads Maven and doesn't retry by itself.
for delay in 10 30 0; do
  if logged "$out/maven.txt" ./mvnw -version; then break; fi
  [[ $delay != 0 ]] || { echo 'Could not get Maven' >&2; exit 1; }
  sleep "$delay"
done
logged "$out/versions.log" ./mvnw -B -ntp "-Dmaven.repo.local=$out/dj-m2" versions:set "-DnewVersion=$version" -DgenerateBackupPoms=false -DprocessAllModules
logged "$out/build.log" ./mvnw -B -ntp "-Dmaven.repo.local=$out/dj-m2" -DskipTests -Dmaven.javadoc.skip=true -Dgpg.skip=true install
java -version > "$out/java.txt" 2>&1
python3 -I - "$out" "$sha" "$version" <<'PY'
import hashlib,json,pathlib,sys
out=pathlib.Path(sys.argv[1]); version=sys.argv[3]; repo=out/'dj-m2'
files={str(p.resolve()):hashlib.sha256(p.read_bytes()).hexdigest() for p in repo.glob('com/github/docker-java/*/'+version+'/*') if p.suffix in ('.pom','.jar')}
for a in ('bom','api','core','transport','transport-zerodep'):
    assert (repo/'com/github/docker-java'/('docker-java-'+a)/version).is_dir(), a
(out/'candidate.json').write_text(json.dumps(dict(dj_sha=sys.argv[2],source="git-archive",version=version,repo=str(repo),files=files,jdk=(out/'java.txt').read_text(),maven=(out/'maven.txt').read_text()),indent=2)+'\n')
PY
