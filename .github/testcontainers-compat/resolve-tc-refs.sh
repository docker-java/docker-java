#!/usr/bin/env bash
set -euo pipefail
out=${1:?output directory required}
mkdir -p "$out"
url=https://github.com/testcontainers/testcontainers-java
for ref in "${TC_RELEASE_REF:-}" "${TC_MAIN_REF:-}"; do
  [[ -z $ref || $ref =~ ^[A-Za-z0-9._/-]{1,100}$ ]] || { echo 'Invalid ref' >&2; exit 2; }
done
git ls-remote --tags "$url" > "$out/tags.txt"
git ls-remote --symref "$url" HEAD > "$out/head.txt"
api_check=available
curl --fail --silent --show-error --max-time 30 https://api.github.com/repos/testcontainers/testcontainers-java/releases/latest > "$out/latest.json" || api_check=unavailable
export TC_API_CHECK=$api_check
python3 -I - "$out" <<'PY'
import json, os, pathlib, re, subprocess, sys
p = pathlib.Path(sys.argv[1]); tags = {}
for line in (p/'tags.txt').read_text().splitlines():
    sha, ref = line.split(); tags[ref.removeprefix('refs/tags/')] = sha
stable = [t for t in tags if re.fullmatch(r'\d+\.\d+\.\d+', t)]
latest = max(stable, key=lambda t: tuple(map(int, t.split('.'))))
api = os.environ['TC_API_CHECK']
if api == 'available':
    release = json.loads((p/'latest.json').read_text())
    assert release['tag_name'] == latest and not release['draft'] and not release['prerelease'], 'release API mismatch'
head = (p/'head.txt').read_text()
branch = re.search(r'ref: refs/heads/(\S+)\s+HEAD', head)[1]
def resolve(ref):
    if ref.startswith('refs/'):
        patterns = [ref, ref+'^{}']
    elif ref == 'HEAD':
        patterns = ['HEAD']
    else:
        patterns = ['refs/heads/'+ref, 'refs/tags/'+ref, 'refs/tags/'+ref+'^{}']
    data = subprocess.check_output(['git','ls-remote','--','https://github.com/testcontainers/testcontainers-java',*patterns], text=True)
    pairs = dict((r,s) for s,r in (line.split() for line in data.splitlines()))
    values = {pairs.get(r+'^{}',s) for r,s in pairs.items() if not r.endswith('^{}')}
    if len(values) != 1: raise SystemExit('Unresolvable or ambiguous ref: '+ref)
    sha = values.pop(); assert re.fullmatch('[0-9a-f]{40}',sha)
    return sha
r = os.environ.get('TC_RELEASE_REF') or latest
m = os.environ.get('TC_MAIN_REF') or branch
result = dict(release_tag=r, release_sha=resolve(r), main_ref=m, main_sha=resolve(m), api_check=api)
(p/'refs.json').write_text(json.dumps(result, indent=2)+'\n')
lines = ''.join(f'{k}={v}\n' for k,v in result.items()); print(lines, end='')
if os.environ.get('GITHUB_OUTPUT'):
    with open(os.environ['GITHUB_OUTPUT'],'a') as f: f.write(lines)
PY
