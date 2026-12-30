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


def tests(side, state):
    return {k for k, t in side['tests'].items() if t['state'] == state} if side else set()


def outcome(evidence):
    category = evidence['category']
    if category == 'passed':
        return 0, None
    control = evidence['baseline'] if evidence['baseline'] and evidence['baseline']['complete'] else None
    names, failed_too, passed = tests(evidence['candidate'], 'failed'), tests(control, 'failed'), tests(control, 'passed')
    launch = evidence['candidate'].get('environmental_failures', [])
    title = 'title=Testcontainers ' + evidence['target']
    parts = [('Fails only with this Docker Java', sorted(names & passed)),
             ('Also fails with the published Docker Java', sorted(names & failed_too)),
             ('Failed, with no result from the published Docker Java', sorted(names - passed - failed_too)),
             ('The container could not run on this machine', launch)]
    failed = ''.join(f' {label}: {listed(k)}.' for label, k in parts if k)
    shared = category == 'tc-upstream-baseline' and names and names <= failed_too and not launch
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
