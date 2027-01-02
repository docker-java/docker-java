#!/usr/bin/env bash
# Runs only shouldReportOOMAfterWait of a Testcontainers checkout, $2 times, without Gradle retries.
set -euo pipefail
cd "$1"
python3 -I - "$2" <<'PY'
import re,sys
p='core/src/test/java/org/testcontainers/containers/GenericContainerTest.java'
s=open(p).read()
s,n=re.subn(r'@Test(\s+(?:public )?void shouldReportOOMAfterWait\()',r'@org.junit.jupiter.api.RepeatedTest(%s)\1'%sys.argv[1],s)
assert n==1
open(p,'w').write(s)
PY
shift 2
env -u CI ./gradlew --no-daemon --no-scan --no-build-cache "$@" :testcontainers:test --tests '*GenericContainerTest.shouldReportOOMAfterWait' ${TASK_OPTS:-} > gradle.log 2>&1 || true
python3 -I - <<'PY'
import glob,collections,re
import xml.etree.ElementTree as E
c=collections.Counter()
for f in glob.glob('core/build/test-results/test/*.xml'):
    for t in E.parse(f).iter('testcase'):
        x=t.find('failure'); s=t.find('skipped')
        if x is None: c['skipped' if s is not None else 'passed']+=1
        else:
            m=re.search(r'Container (?:exited with code \d+|crashed[^\n]*)',x.text or ''); c['failed: '+(m.group(0) if m else (x.get('message') or '')[:150])]+=1
print('SUMMARY',dict(c))
PY
