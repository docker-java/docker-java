#!/usr/bin/env python3
"""Decide the job result from evidence.json and name the failed tests. Failures shared with the control only warn."""
import argparse
import json
from pathlib import Path
import sys


def escape(text):
    return text.replace('%', '%25').replace('\r', '%0D').replace('\n', '%0A')


def listed(names):
    return ', '.join(names[:20]) + (f' and {len(names) - 20} more' if len(names) > 20 else '')


def failures(side):
    return {k for k, t in side['tests'].items() if t['state'] == 'failed'} if side else set()


def outcome(evidence):
    category = evidence['category']
    if category == 'passed':
        return 0, None
    names, baseline = failures(evidence['candidate']), failures(evidence['baseline'])
    title = 'title=Testcontainers ' + evidence['target']
    parts = [('Fails only with this Docker Java' if evidence['baseline'] else 'Failed', sorted(names - baseline)),
             ('Also fails with the published Docker Java', sorted(names & baseline))]
    failed = ''.join(f' {label}: {listed(k)}.' for label, k in parts if k)
    shared = category == 'tc-upstream-baseline' and names and names <= baseline
    return int(not shared), f'::{"warning" if shared else "error"} {title}::' + escape(f'{category}: {evidence["reason"]}{failed}')


def main():
    p = argparse.ArgumentParser()
    p.add_argument('evidence')
    code, message = outcome(json.loads(Path(p.parse_args().evidence).read_text()))
    if message:
        print(message)
    return code


if __name__ == '__main__':
    sys.exit(main())
