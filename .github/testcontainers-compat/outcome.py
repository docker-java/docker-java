#!/usr/bin/env python3
"""Decide the job result from evidence.json. Tolerated failures become a warning that names the tests."""
import argparse
import json
from pathlib import Path
import sys

TOLERATED = {
    'flaky': 'failed once and passed when run again',
    'tc-upstream-baseline': 'also fail with the published Docker Java',
}


def escape(text):
    return text.replace('%', '%25').replace('\r', '%0D').replace('\n', '%0A')


def outcome(evidence):
    category = evidence['category']
    tests = evidence['candidate']['tests']
    names = sorted(k for k, t in tests.items() if t['state'] == 'failed')
    if category == 'passed':
        return 0, None
    listed = ', '.join(names[:20]) + (f' and {len(names) - 20} more' if len(names) > 20 else '')
    if category in TOLERATED and names:
        return 0, '::warning title=Testcontainers %s::%s' % (
            evidence['target'], escape(f'{len(names)} test(s) {TOLERATED[category]}: {listed}'))
    return 1, '::error title=Testcontainers %s::%s' % (
        evidence['target'], escape(f'{category}: {evidence["reason"]}' + (f' Failed: {listed}' if names else '')))


def main():
    p = argparse.ArgumentParser()
    p.add_argument('evidence')
    code, message = outcome(json.loads(Path(p.parse_args().evidence).read_text()))
    if message:
        print(message)
    return code


if __name__ == '__main__':
    sys.exit(main())
