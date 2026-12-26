#!/usr/bin/env python3
"""Fail closed on component, classpath and shaded-core provenance mismatches."""
import argparse
import hashlib
import json
from pathlib import Path
import re
import sys
import zipfile
import xml.etree.ElementTree as ET


def sha(path):
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()


def require(ok, message):
    if not ok:
        raise ValueError(message)


def class_names(path, prefix):
    with zipfile.ZipFile(path) as z:
        return {n[len(prefix):] for n in z.namelist() if n.startswith(prefix) and n.endswith('.class')}


def verify(mode, candidate, directory, shadow, baseline_version):
    directory = Path(directory)
    try:
        states = json.loads((directory/'task-states.json').read_text())
    except (OSError, ValueError):
        states = {}
    for task in ('test', 'jarFileTest'):
        files = sorted((directory/'test-results'/task).rglob('TEST-*.xml'))
        require(files, f'results: {task} missing/empty')
        testcases = 0
        for file in files:
            try:
                testcases += sum(1 for _ in ET.parse(file).getroot().iter('testcase'))
            except (ET.ParseError, OSError) as e:
                raise ValueError(f'results: {task} unparseable: {e}') from e
        require(testcases > 0, f'results: {task} empty')
        require(states.get(task, {}).get('executed') is True and states.get(task, {}).get('skipped') is False,
                f'results: {task} not executed')
    repo = Path(candidate['repo']).resolve()
    data = json.loads((directory / 'provenance.json').read_text())
    expected = candidate['version'] if mode == 'candidate' else baseline_version
    required = {'docker-java-api', 'docker-java-core', 'docker-java-transport', 'docker-java-transport-zerodep'}
    seen = set()
    resolved_files = {}
    for name in ('compileClasspath', 'runtimeClasspath', 'testRuntimeClasspath', 'shaded', 'api', 'jarFileTestRuntimeClasspath'):
        config = data['configurations'][name]
        if name != 'jarFileTestRuntimeClasspath':
            require(config['components'], f'{name}: no docker-java components')
        for c in config['components']:
            require(c['version'] == expected, f"{name}: published/wrong component {c}")
            seen.add(c['artifact'])
        for f in config['files']:
            p = Path(f['file']).resolve()
            resolved_files[str(p)] = f['sha256']
            require(p.is_relative_to(repo) == (mode == 'candidate'), f'{name}: wrong repository: {p}')
            require(sha(p) == f['sha256'], f'{name}: artifact changed: {p}')
            if mode == 'candidate':
                require(candidate['files'].get(str(p)) == f['sha256'], f'{name}: artifact absent from build manifest: {p}')
    require(data['mode'] == mode, 'provenance mode mismatch')
    require(required <= seen and 'docker-java-bom' in seen, 'missing aligned docker-java modules/BOM')
    for task in ('test', 'jarFileTest'):
        entries = json.loads((directory / (task + '-classpath.json')).read_text())
        counts = {}
        for entry in entries:
            p = Path(entry['file']).resolve()
            # Match coordinates by path as well as filename; reject renamed/cached duplicates.
            match = re.match(r'(docker-java-(?:api|core|transport(?:-zerodep)?))-.*\.jar$', p.name)
            if match:
                a = match[1]; counts[a] = counts.get(a, 0) + 1
                require(p.is_relative_to(repo) == (mode == 'candidate'), f'{task}: wrong classpath artifact: {p}')
                require(sha(p) == entry['sha256'], f'{task}: classpath hash changed')
                require(resolved_files.get(str(p)) == entry['sha256'], f'{task}: classpath jar not in verified resolution: {p}')
                if mode == 'candidate':
                    require(candidate['files'].get(str(p)) == entry['sha256'], f'{task}: not built here: {p}')
        require(all(n == 1 for n in counts.values()), f'{task}: duplicate docker-java artifact: {counts}')
        # jarFileTest intentionally tests the standalone shadow jar; it need not have external API deps.
        if task == 'test':
            require({'docker-java-api', 'docker-java-transport-zerodep', 'docker-java-transport'} <= counts.keys(), 'test: missing external API/transport')
    prefix = 'com/github/dockerjava/core/'
    relocated = class_names(shadow, 'org/testcontainers/shaded/' + prefix)
    require(relocated, 'no relocated docker-java-core classes')
    require(not class_names(shadow, 'com/github/dockerjava/'), 'unrelocated dockerjava classes in shadow jar')
    if mode == 'candidate':
        core = next(p for p in candidate['files'] if Path(p).name == 'docker-java-core-' + expected + '.jar')
    else:
        core = next(f['file'] for c in data['configurations'].values() for f in c['files'] if f['artifact'] == 'docker-java-core')
    require(relocated == class_names(core, prefix), 'shaded core class set differs from selected core')
    actual = json.loads((directory / 'test-classpath.json').read_text())
    shadows = [e for e in actual if Path(e['file']).name == Path(shadow).name]
    require(len(shadows) == 1 and shadows[0]['sha256'] == sha(shadow),
            'actual Test shadow jar hash differs from copied/verified shadow artifact')


def main():
    p = argparse.ArgumentParser()
    p.add_argument('--mode', choices=['candidate', 'baseline'], required=True)
    p.add_argument('--candidate-json', required=True)
    p.add_argument('--provenance-dir', required=True)
    p.add_argument('--shadow-jar', required=True)
    p.add_argument('--baseline-version', required=True)
    a = p.parse_args()
    try:
        verify(a.mode, json.loads(Path(a.candidate_json).read_text()), a.provenance_dir, a.shadow_jar, a.baseline_version)
    except (ValueError, KeyError, OSError, StopIteration, zipfile.BadZipFile) as e:
        print('PROVENANCE FAILED: ' + str(e), file=sys.stderr)
        return 1
    print('PROVENANCE OK: ' + a.mode)
    return 0


if __name__ == '__main__':
    sys.exit(main())
