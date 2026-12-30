#!/usr/bin/env python3
"""Deterministic attribution. outcome.py decides from the category whether the job fails."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import platform
import re
import xml.etree.ElementTree as ET


def normalize(text):
    for pattern, replacement in [
        (r'\b\d{4}-\d\d-\d\d[T ][\d:.+Z-]+', '<time>'),
        (r'\b[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}\b', '<uuid>'),
        (r'\b[0-9a-fA-F]{12,}\b', '<hex>'),
        (r'/(?:tmp|home|Users|var|runner)[^\s:)]*', '<path>'),
        (r'\b\d+\b', '<n>'),
    ]:
        text = re.sub(pattern, replacement, text)
    return ' '.join(text.split())[:500]


def load(path, default):
    return json.loads(path.read_text()) if path.exists() else default


def side(directory):
    if directory is None:
        return None
    p = Path(directory)
    status = load(p/'status.json', {'exit_code': None})
    tests = {}; errors = []; environmental_failures = set()
    totals = {s: 0 for s in ('passed', 'failed', 'skipped')}
    task_results = {t: dict(xml_files=0, testcases=0, parse_errors=[]) for t in ('test', 'jarFileTest')}
    files = [(task, f) for task in task_results for f in sorted((p/'test-results'/task).rglob('TEST-*.xml'))]
    for task, file in files:
        task_results[task]['xml_files'] += 1
        try:
            root = ET.parse(file).getroot()
            task_results[task]['testcases'] += sum(1 for _ in root.iter('testcase'))
            output = '\n'.join(n.text or '' for n in root.iter() if n.tag in ('system-out', 'system-err'))
            for case in root.iter('testcase'):
                key = case.get('classname', '') + '#' + case.get('name', '')
                failure = case.find('failure')
                if failure is None:
                    failure = case.find('error')
                state = 'failed' if failure is not None else 'skipped' if case.find('skipped') is not None else 'passed'
                case_data = dict(task=task, state=state, exception=failure.get('type','') if failure is not None else '', message=failure.get('message','') if failure is not None else '', trace=(failure.text or '') if failure is not None else '')
                totals[state] += 1
                if key in tests:
                    previous = tests[key]
                    instances = previous.setdefault('instances', [previous.copy()])
                    instances.append(case_data)
                    # Keep every instance and never overwrite a failure with a later pass.
                    if state == 'failed' or (state == 'passed' and previous['state'] == 'skipped'):
                        previous.update(case_data)
                else:
                    tests[key] = case_data
                if failure is not None and 'exec format error' in output and 'ContainerLaunchException' in str(failure.attrib):
                    environmental_failures.add(key)
        except (ET.ParseError, OSError) as e:
            errors.append(str(e))
            task_results[task]['parse_errors'].append(str(e))
    states = load(p/'task-states.json', {})
    provenance_ok = (p/'verification.log').exists() and (p/'verification.log').read_text().strip() == 'PROVENANCE OK: ' + p.name
    failed_tasks = {case['task'] for test in tests.values()
                    for case in test.get('instances', [test]) if case['state'] == 'failed'}
    complete = provenance_ok and bool(tests) and not errors and status['exit_code'] == int(bool(failed_tasks)) and all(
        r['xml_files'] > 0 and r['testcases'] > 0 and not r['parse_errors']
        and states.get(t,{}).get('executed') is True and states.get(t,{}).get('skipped') is False
        and (not states[t].get('failure') or (t in failed_tasks and states[t].get('testFailure') is True))
        for t,r in task_results.items())
    log = '\n'.join(f.read_text(errors='replace')[-100000:] for f in p.glob('*.log'))
    log += '\n' + (p/'gradle.txt').read_text(errors='replace') if (p/'gradle.txt').exists() else ''
    infra = bool(status['exit_code'] in (3,124,137) or (p/'environment.txt').exists() or re.search(
        r'PKIX path building failed|Could not resolve|Could not GET|Could not download|No matching Java installation|OutOfMemoryError|Approval required|GradleWrapperMain', log))
    signatures = sorted({normalize(line) for line in log.splitlines() if re.search(r'Approval required|PKIX path building failed|Could not (?:resolve|GET|download)|OutOfMemoryError|No matching Java installation', line)})[:8]
    if status['exit_code'] in (124,137):
        signatures.append('timeout-or-killed')
    diagnostics = sorted({normalize(line) for line in log.splitlines()
                          if re.search(r'error:|^\s*symbol:|^e: |PROVENANCE FAILED:|Compilation failed', line, re.I)})
    return dict(failure_diagnostics=diagnostics[:20], status=status, complete=complete, tests=tests, totals=totals, ambiguous_failures=sorted(k for k,t in tests.items() if t['state']=='failed' and len(t.get('instances',[]))>1), parse_errors=errors, task_results=task_results, infrastructure=infra, provenance_ok=provenance_ok, infrastructure_signatures=signatures, environmental_failures=sorted(environmental_failures))


def failed(s):
    return {k for k,v in s['tests'].items() if v['state']=='failed'} if s else set()


def reproduced_deltas(c, b, cc, bc):
    sides = (c, b, cc, bc)
    if not all(s and s['complete'] for s in sides):
        return []
    ambiguous = set().union(*(set(s.get('ambiguous_failures', [])) for s in sides))
    return sorted(k for k in (failed(c) - failed(b)) & failed(cc)
                  if len({s['tests'].get(k, {}).get('task') for s in sides}) == 1
                  and k not in ambiguous and b['tests'].get(k, {}).get('state') == 'passed'
                  and bc['tests'].get(k, {}).get('state') == 'passed'
                  and len(cc['tests'][k].get('instances', [cc['tests'][k]])) == 1
                  and len(bc['tests'][k].get('instances', [bc['tests'][k]])) == 1)


def unrepeated(c, b, cc, bc):
    """Whether every candidate-only failure passed when the candidate ran it again."""
    delta = failed(c) - failed(b)
    if not delta or not all(s and s['complete'] for s in (cc, bc)):
        return False
    return all(b['tests'].get(k, {}).get('state') == 'passed'
               and cc['tests'].get(k, {}).get('state') == 'passed'
               and all(len(s['tests'][k].get('instances', [None])) == 1 for s in (c, b, cc))
               and len({s['tests'][k].get('task') for s in (c, b, cc)}) == 1 for k in delta)


def classify(c, b, cc=None, bc=None):
    if c['complete'] and c['provenance_ok'] and c['status']['exit_code'] == 0 and not failed(c) and not c.get('ambiguous_failures'):
        return 'passed', 'Complete candidate suite with verified provenance and no test failures.'
    cf, bf = failed(c), failed(b)
    if c['infrastructure'] and not c['tests']:
        return 'environment', 'Candidate blocked before test execution by bootstrap/environment failure.'
    if not b or not c['complete'] or not b['complete']:
        return 'inconclusive', 'Control missing or a suite did not complete; no regression claim.'
    if c.get('ambiguous_failures') or b.get('ambiguous_failures'):
        return 'inconclusive', 'Repeated JUnit class/method IDs contain failures; parameter instances cannot be matched reliably across sides.'
    if cf and cf <= bf and cf <= set(c.get('environmental_failures', [])) and cf <= set(b.get('environmental_failures', [])):
        return 'environment', 'All candidate failures also fail on baseline with container launch errors and explicit exec-format errors in both class logs.'
    if cf and cf <= bf:
        return 'tc-upstream-baseline', 'All candidate failures also occur with the published pinned baseline.'
    delta = cf - bf
    if unrepeated(c, b, cc, bc):
        return 'inconclusive', 'Candidate-only failures did not reproduce: they passed when the candidate ran them again.'
    if bf - cf:
        return 'inconclusive', 'Mixed signals: baseline also has failures absent from candidate.'
    if delta and all(b['tests'].get(k,{}).get('state')=='passed' for k in delta):
        rd = reproduced_deltas(c,b,cc,bc)
        if set(rd) == delta:
            return 'docker-java-regression', 'Candidate-only failures reproduced; baseline passed those tests twice.'
        return 'inconclusive', 'Candidate-only failures not reproduced unambiguously'
    return 'inconclusive', 'No reproduced candidate-only failure (or mixed/incomplete signals).'


def fingerprint(category, target, c):
    records = []
    for key in sorted(failed(c)):
        grouped = c['tests'][key]
        for t in grouped.get('instances', [grouped]):
            if t['state'] != 'failed':
                continue
            frame = next((s.strip() for s in t['trace'].splitlines() if re.search(r'at (?:[\w.]+/+)?(?:org.testcontainers|com.github.dockerjava)\.',s)), '')
            records.append('|'.join((key,t['exception'],normalize(t['message']),normalize(frame))))
    records.sort()
    if not records:
        records = c.get('infrastructure_signatures', []) + c.get('failure_diagnostics', [])
    return hashlib.sha256(('\n'.join([category,target]+records)).encode()).hexdigest()


def emit_confirmation(c, b, path):
    # The runner always runs jarFileTest in full. An empty file requests
    # an unfiltered core run alongside a shaded-only confirmation.
    path.unlink(missing_ok=True)
    if not b or not c['complete'] or not b['complete']:
        return
    patterns = set()
    shaded = False
    for key in failed(c) - failed(b):
        if b['tests'].get(key, {}).get('state') != 'passed':
            continue
        if c['tests'][key]['task'] == 'jarFileTest':
            shaded = True
            continue
        cls, method = key.split('#', 1)
        pattern = cls + '.' + re.split(r'[\[(]', method)[0]
        if re.fullmatch(r'[A-Za-z_$][\w.$]*', pattern):
            patterns.add(pattern)
    if patterns or shaded:
        path.write_text(''.join(s+'\n' for s in sorted(patterns)[:25]))


def main():
    p = argparse.ArgumentParser()
    for name in ('target','candidate-dir','refs','candidate-json','out'):
        p.add_argument('--'+name, required=True)
    p.add_argument('--baseline-dir'); p.add_argument('--confirm-dir'); p.add_argument('--emit-confirm-filter')
    a = p.parse_args()
    assert a.target in ('release','main')
    c, b = side(a.candidate_dir), side(a.baseline_dir)
    cc = side(Path(a.confirm_dir)/'candidate') if a.confirm_dir else None
    bc = side(Path(a.confirm_dir)/'baseline') if a.confirm_dir else None
    if a.emit_confirm_filter:
        emit_confirmation(c, b, Path(a.emit_confirm_filter))
    category, reason = classify(c,b,cc,bc)
    refs = json.loads(Path(a.refs).read_text()); candidate=json.loads(Path(a.candidate_json).read_text())
    out = Path(a.out); out.mkdir(parents=True, exist_ok=True)
    source=Path(a.candidate_dir)
    try:
        docker=load(source/'docker.json',{})
    except json.JSONDecodeError:
        docker={}
    env=dict(os=platform.system(),arch=platform.machine(),docker=docker.get('Server',{}),jdk=(source/'java.txt').read_text() if (source/'java.txt').exists() else None,gradle=(source/'gradle.txt').read_text() if (source/'gradle.txt').exists() else None)
    url = (os.environ.get('GITHUB_SERVER_URL','https://github.com')+'/'+os.environ['GITHUB_REPOSITORY']+'/actions/runs/'+os.environ['GITHUB_RUN_ID']) if os.environ.get('GITHUB_RUN_ID') and os.environ.get('GITHUB_REPOSITORY') else None
    result=dict(schema='tc-compat-evidence/v1',target=a.target,tc_ref=refs['release_tag' if a.target=='release' else 'main_ref'],tc_sha=refs[a.target+'_sha'],dj_sha=candidate['dj_sha'],candidate_version=candidate['version'],baseline_version=(source/'baseline-version.txt').read_text().strip() if (source/'baseline-version.txt').exists() else None,environment=env,candidate=c,baseline=b,confirmation=dict(candidate=cc,baseline=bc),deltas=sorted(failed(c)-failed(b)),reproduced_deltas=reproduced_deltas(c,b,cc,bc),category=category,reason=reason,fingerprint=fingerprint(category,a.target,c),run_url=url)
    (out/'evidence.json').write_text(json.dumps(result,indent=2)+'\n')
    lines=[f'[tc-compat] {category}: {a.target}', '', reason, '',f'TC: `{result["tc_sha"]}`; Docker Java: `{candidate["dj_sha"]}`.',f'Candidate: {c["totals"]}; baseline: {b["totals"] if b else "not run"}.',f'Fingerprint: `{result["fingerprint"]}`', '', 'Reproduce with JDK 17 and Docker; see docs/testcontainers-compatibility.md.',f'`TC_EXPECTED_SHA={result["tc_sha"]} CANDIDATE_JSON=<build>/candidate.json .github/testcontainers-compat/run-tc-suite.sh candidate <tc> <fresh-out>`', '',f'Evidence: {url or str(out.resolve())} (artifact `tc-compat-{a.target}` on GitHub)', '']
    if result['reproduced_deltas']:
        lines += ['Unique candidate-only deltas reproduced (overall category still applies):']
        lines += ['- '+k for k in result['reproduced_deltas'][:5]]
        lines += ['']
    for key in sorted(failed(c))[:20]:
        lines.append('- '+key+': '+normalize(c['tests'][key]['message'])[:180])
    (out/'diagnostic.md').write_text('\n'.join(lines)+'\n')


if __name__ == '__main__':
    main()
