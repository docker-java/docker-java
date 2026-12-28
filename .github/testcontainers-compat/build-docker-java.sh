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
./mvnw -B -ntp "-Dmaven.repo.local=$out/dj-m2" versions:set "-DnewVersion=$version" -DgenerateBackupPoms=false -DprocessAllModules > "$out/versions.log" 2>&1
./mvnw -B -ntp "-Dmaven.repo.local=$out/dj-m2" -DskipTests -Dmaven.javadoc.skip=true -Dgpg.skip=true install > "$out/build.log" 2>&1
java -version > "$out/java.txt" 2>&1
./mvnw -version > "$out/maven.txt" 2>&1
python3 -I - "$out" "$sha" "$version" <<'PY'
import hashlib,json,pathlib,sys
out=pathlib.Path(sys.argv[1]); version=sys.argv[3]; repo=out/'dj-m2'
files={str(p.resolve()):hashlib.sha256(p.read_bytes()).hexdigest() for p in repo.glob('com/github/docker-java/*/'+version+'/*') if p.suffix in ('.pom','.jar')}
for a in ('bom','api','core','transport','transport-zerodep'):
    assert (repo/'com/github/docker-java'/('docker-java-'+a)/version).is_dir(), a
(out/'candidate.json').write_text(json.dumps(dict(dj_sha=sys.argv[2],source="git-archive",version=version,repo=str(repo),files=files,jdk=(out/'java.txt').read_text(),maven=(out/'maven.txt').read_text()),indent=2)+'\n')
PY
