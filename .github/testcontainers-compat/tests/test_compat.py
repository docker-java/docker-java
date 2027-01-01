import sys
sys.dont_write_bytecode = True
import importlib.util
import json
from pathlib import Path
import tempfile
import unittest
import zipfile

ROOT = Path(__file__).resolve().parents[1]


def module(name):
    spec = importlib.util.spec_from_file_location(name, ROOT/(name+'.py'))
    m = importlib.util.module_from_spec(spec); spec.loader.exec_module(m)
    return m


a = module('analyze')
v = module('verify_provenance')
o = module('outcome')


def result(failures=(), complete=True, infra=False):
    return dict(tests={k:dict(state='failed' if k in failures else 'passed',exception='Error',message='port 12345 id abcdef123456 at 2026-12-11T09:23:30Z',trace='at org.testcontainers.Foo.bar(Foo.java:123)') for k in ('Foo#one','Foo#two')}, complete=complete, infrastructure=infra, provenance_ok=True, status={'exit_code': 1 if failures else 0})


def complete_results(root):
    states = {}
    for task in ('test', 'jarFileTest'):
        folder = root/'test-results'/task
        folder.mkdir(parents=True)
        (folder/'TEST-Fixture.xml').write_text('<testsuite><testcase classname="Fixture" name="'+task+'"/></testsuite>')
        states[task] = dict(executed=True, skipped=False)
    (root/'task-states.json').write_text(json.dumps(states))
    (root/'status.json').write_text('{"exit_code":0}')
    (root/'verification.log').write_text('PROVENANCE OK: '+root.name+'\n')


class Analysis(unittest.TestCase):
    def test_partial_task_failure_is_inconclusive(self):
        with tempfile.TemporaryDirectory() as temp:
            p = Path(temp)
            complete_results(p)
            (p/'status.json').write_text('{"exit_code":1}')
            states = json.loads((p/'task-states.json').read_text())
            states['test'].update(failure='verification', testFailure=True)
            file = p/'test-results/test/TEST-Fixture.xml'
            file.write_text('<testsuite><testcase classname="Fixture" name="test"><failure/></testcase></testsuite>')
            (p/'task-states.json').write_text(json.dumps(states))
            baseline = a.side(p)
            self.assertTrue(baseline['complete'])
            states['jarFileTest'].update(failure='worker crashed', testFailure=False)
            (p/'task-states.json').write_text(json.dumps(states))
            self.assertEqual(a.classify(a.side(p), baseline)[0], 'inconclusive')

    def test_confirmation_filters_follow_task(self):
        with tempfile.TemporaryDirectory() as temp:
            p = Path(temp)
            complete_results(p)
            baseline = a.side(p)
            path = p/'filter'
            a.emit_confirmation(baseline, baseline, path)
            self.assertFalse(path.exists())
            (p/'status.json').write_text('{"exit_code":1}')
            for task, expected in [('jarFileTest', ''), ('test', 'Fixture.test\n')]:
                file = p/'test-results'/task/'TEST-Fixture.xml'
                file.write_text(file.read_text().replace('/></testsuite>', '><failure/></testcase></testsuite>'))
                candidate = a.side(p)
                a.emit_confirmation(candidate, baseline, path)
                self.assertEqual(path.read_text(), expected)
                self.assertEqual(a.classify(candidate, baseline, candidate, baseline)[0], 'docker-java-regression')

    def test_no_junit_diagnostics(self):
        with tempfile.TemporaryDirectory() as temp:
            p = Path(temp)
            def fingerprint(text):
                (p/'gradle.log').write_text(text)
                return a.fingerprint('inconclusive', 'main', a.side(p))
            first = fingerprint('/tmp/a/Foo.java:42: error: cannot find symbol')
            self.assertEqual(first, fingerprint('/tmp/b/Foo.java:88: error: cannot find symbol'))
            self.assertNotEqual(first, fingerprint('error: incompatible types'))
            self.assertNotEqual(fingerprint('PROVENANCE FAILED: missing jar'),
                                fingerprint('PROVENANCE FAILED: unexpected version'))

    def test_categories(self):
        c,b=result(['Foo#one']),result()
        self.assertEqual(a.classify(c,b,c,b)[0], 'docker-java-regression')
        self.assertEqual(a.reproduced_deltas(c,b,c,b), ['Foo#one'])
        self.assertEqual(a.reproduced_deltas(c,b,None,None), [])
        self.assertEqual(a.classify(c,c)[0], 'tc-upstream-baseline')
        c['environmental_failures']=['Foo#one']
        self.assertEqual(a.classify(c,c)[0], 'environment')
        self.assertEqual(a.classify(c,result(['Foo#one']))[0], 'tc-upstream-baseline')
        self.assertEqual(a.classify(c,b)[0], 'inconclusive')
        self.assertEqual(a.classify(c,None)[0], 'inconclusive')
        self.assertEqual(a.classify(c,result(complete=False),c,b)[0], 'inconclusive')
        self.assertEqual(a.classify(dict(tests={},infrastructure=True,complete=False),None)[0], 'environment')

    def test_clean_candidate_passed(self):
        clean=result()
        self.assertEqual(a.classify(clean,None)[0], 'passed')
        for changed in ({'status': {'exit_code': 1}}, {'provenance_ok': False}, {'complete': False}):
            self.assertNotEqual(a.classify(dict(clean,**changed),None)[0], 'passed')
        self.assertNotEqual(a.classify(result(['Foo#one']),None)[0], 'passed')

    def test_fingerprint_normalizes(self):
        c=result(['Foo#one']); d=result(['Foo#one'])
        d['tests']['Foo#one']['message']='port 63452 id fedcba654321 at 2027-01-01T12:00:00Z'
        self.assertEqual(a.fingerprint('inconclusive','main',c),a.fingerprint('inconclusive','main',d))
        self.assertNotEqual(a.fingerprint('inconclusive','main',c),a.fingerprint('inconclusive','release',d))

    def test_xml_and_incomplete_results(self):
        with tempfile.TemporaryDirectory() as temp:
            p=Path(temp); (p/'test-results/test').mkdir(parents=True)
            (p/'test-results/test/TEST-Foo.xml').write_text('<testsuite><testcase classname="Foo" name="one"><failure type="Oops" message="bad">stack</failure></testcase><testcase classname="Foo" name="two"><skipped/></testcase></testsuite>')
            (p/'status.json').write_text('{"exit_code":1}')
            s=a.side(p)
            self.assertEqual(s['totals'],dict(passed=0,failed=1,skipped=1))
            self.assertFalse(s['complete'])

    def test_repeated_junit_ids_keep_counts_and_failures(self):
        with tempfile.TemporaryDirectory() as temp:
            p=Path(temp); (p/'test-results/test').mkdir(parents=True)
            (p/'test-results/test/TEST-Foo.xml').write_text('<testsuite><testcase classname="Foo" name="one"><failure type="Oops" message="first">stack</failure></testcase><testcase classname="Foo" name="one"/><testcase classname="Foo" name="one"><skipped/></testcase></testsuite>')
            (p/'status.json').write_text('{"exit_code":1}')
            parsed=a.side(p)
            self.assertEqual(parsed['totals'],dict(passed=1,failed=1,skipped=1))
            self.assertEqual(a.failed(parsed),{'Foo#one'})
            self.assertEqual(len(parsed['tests']['Foo#one']['instances']),3)
            self.assertEqual(parsed['ambiguous_failures'],['Foo#one'])
            parsed['complete']=True
            self.assertEqual(a.classify(parsed,parsed)[0],'inconclusive')


class Provenance(unittest.TestCase):
    def fixture(self, root):
        repo=root/'repo'; repo.mkdir()
        files={}; artifacts=[]
        for name in ('api','core','transport','transport-zerodep'):
            artifact='docker-java-'+name
            path=repo/(artifact+'-unique.jar')
            with zipfile.ZipFile(path,'w') as z:
                z.writestr('com/github/dockerjava/'+('core/Client.class' if name=='core' else name+'/Other.class'),b'fixture')
            files[str(path)]=v.sha(path)
            artifacts.append(dict(artifact=artifact,version='unique',file=str(path),sha256=v.sha(path)))
        components=[dict(artifact=f['artifact'],version='unique') for f in artifacts]+[dict(artifact='docker-java-bom',version='unique')]
        data=dict(mode='candidate',configurations={n:dict(components=components,files=artifacts) for n in ('compileClasspath','runtimeClasspath','testRuntimeClasspath','shaded','api','jarFileTestRuntimeClasspath')})
        data['configurations']['jarFileTestRuntimeClasspath'] = dict(components=[], files=[])
        (root/'provenance.json').write_text(json.dumps(data))
        cp=[dict(file=f['file'],sha256=f['sha256']) for f in artifacts]
        for t in ('test','jarFileTest'): (root/(t+'-classpath.json')).write_text(json.dumps(cp if t=='test' else []))
        shadow=root/'shadow.jar'
        with zipfile.ZipFile(shadow,'w') as z: z.writestr('org/testcontainers/shaded/com/github/dockerjava/core/Client.class',b'fixture')
        cp.append(dict(file=str(shadow),sha256=v.sha(shadow)))
        (root/'test-classpath.json').write_text(json.dumps(cp))
        complete_results(root)
        return dict(repo=str(repo),version='unique',files=files),shadow,cp

    def test_good_duplicate_and_published(self):
        with tempfile.TemporaryDirectory() as t:
            p=Path(t); c,shadow,cp=self.fixture(p)
            v.verify('candidate',c,p,shadow,'3.7.1')
            (p/'test-classpath.json').write_text(json.dumps(cp+[cp[0]]))
            with self.assertRaisesRegex(ValueError,'duplicate'): v.verify('candidate',c,p,shadow,'3.7.1')
            data=json.loads((p/'provenance.json').read_text())
            data['configurations']['api']['components'][0]['version']='3.7.1'
            (p/'provenance.json').write_text(json.dumps(data))
            with self.assertRaisesRegex(ValueError,'published/wrong'): v.verify('candidate',c,p,shadow,'3.7.1')

    def test_shadow_leak(self):
        with tempfile.TemporaryDirectory() as t:
            p=Path(t); c,shadow,cp=self.fixture(p)
            with zipfile.ZipFile(shadow,'a') as z: z.writestr('com/github/dockerjava/Leaked.class',b'leak')
            with self.assertRaisesRegex(ValueError,'unrelocated'): v.verify('candidate',c,p,shadow,'3.7.1')



class TaskCompleteness(unittest.TestCase):
    def test_both_tasks_positive(self):
        with tempfile.TemporaryDirectory() as temp:
            p=Path(temp); c,shadow,_=Provenance().fixture(p)
            v.verify('candidate',c,p,shadow,'3.7.1')
            parsed=a.side(p)
            self.assertTrue(parsed['complete'])
            self.assertEqual(a.classify(parsed,None)[0],'passed')
            for task in ('test','jarFileTest'):
                self.assertEqual(parsed['task_results'][task],dict(xml_files=1,testcases=1,parse_errors=[]))
            # The same completion gate applies to published baseline verification.
            data=json.loads((p/'provenance.json').read_text()); data['mode']='baseline'
            (p/'provenance.json').write_text(json.dumps(data))
            v.verify('baseline',dict(c,repo=str(p/'unused-candidate')),p,shadow,'unique')

    def reject_shaded(self, defect):
        import shutil
        with tempfile.TemporaryDirectory() as temp:
            p=Path(temp); c,shadow,_=Provenance().fixture(p)
            folder=p/'test-results/jarFileTest'; xml=folder/'TEST-Fixture.xml'
            if defect=='missing': shutil.rmtree(folder)
            elif defect=='empty': xml.unlink()
            elif defect=='malformed': (folder/'TEST-Broken.xml').write_text('<testsuite>')
            elif defect=='zero': xml.write_text('<testsuite/>')
            elif defect=='skipped':
                states=json.loads((p/'task-states.json').read_text())
                states['jarFileTest']['skipped']=True
                (p/'task-states.json').write_text(json.dumps(states))
            for mode in ('candidate','baseline'):
                with self.subTest(mode=mode):
                    with self.assertRaisesRegex(ValueError,'results: jarFileTest'):
                        v.verify(mode,c,p,shadow,'unique')
            parsed=a.side(p)
            self.assertFalse(parsed['complete'])
            self.assertNotEqual(a.classify(parsed,None)[0],'passed')

    def test_missing_shaded_results(self): self.reject_shaded('missing')
    def test_empty_shaded_results(self): self.reject_shaded('empty')
    def test_malformed_shaded_results(self): self.reject_shaded('malformed')
    def test_zero_shaded_testcases(self): self.reject_shaded('zero')
    def test_skipped_shaded_task(self): self.reject_shaded('skipped')


class ConfirmationAttribution(unittest.TestCase):
    def test_valid_confirmation(self):
        c,b=result(['Foo#one']),result()
        self.assertEqual(a.reproduced_deltas(c,b,c,b),['Foo#one'])
        self.assertEqual(a.classify(c,b,c,b)[0],'docker-java-regression')

    def reject_confirmation(self, defect):
        import copy
        c,b=result(['Foo#one']),result()
        cc,bc=copy.deepcopy(c),copy.deepcopy(b)
        if defect=='candidate-duplicates':
            entry=cc['tests']['Foo#one']
            entry['instances']=[entry.copy(),entry.copy()]
            cc['ambiguous_failures']=['Foo#one']
        elif defect=='baseline-duplicates':
            entry=bc['tests']['Foo#one']
            entry['instances']=[entry.copy(),dict(entry,state='failed')]
        elif defect=='incomplete': cc['complete']=False
        from unittest.mock import patch
        with patch.object(a,'reproduced_deltas',wraps=a.reproduced_deltas) as checked:
            self.assertEqual(a.classify(c,b,cc,bc)[0],'inconclusive')
            checked.assert_called_once_with(c,b,cc,bc)
        self.assertEqual(a.reproduced_deltas(c,b,cc,bc),[])
        self.assertEqual(a.classify(c,b,cc,bc)[1],'Candidate-only failures not reproduced unambiguously')

    def test_says_when_failures_do_not_reproduce(self):
        import copy
        c,b=result(['Foo#one']),result()
        def reason(*sides):
            category,text=a.classify(*sides)
            self.assertNotIn(category,('passed','tc-upstream-baseline'))
            return 'did not reproduce' in text
        self.assertTrue(reason(c,b,b,b))
        # Shared and baseline-only failures don't hide it.
        self.assertTrue(reason(result(['Foo#one','Foo#two']),result(['Foo#two']),result(['Foo#two']),b))
        self.assertTrue(reason(c,result(['Foo#two']),result(['Foo#two']),b))
        both=result(['Foo#one','Foo#two'])
        missing=result(); del missing['tests']['Foo#two']
        duplicate=copy.deepcopy(b); entry=duplicate['tests']['Foo#one']
        entry['instances']=[dict(entry,state='skipped'),entry.copy()]
        for name, rerun in [('one repeats',result(['Foo#one'])),('incomplete',result(complete=False)),
                            ('no rerun',None),('missing',missing),('duplicate',duplicate)]:
            with self.subTest(name):
                self.assertFalse(reason(both,b,rerun,b))

    def test_duplicate_failing_confirmation(self): self.reject_confirmation('candidate-duplicates')
    def test_duplicate_baseline_confirmation(self): self.reject_confirmation('baseline-duplicates')
    def test_incomplete_confirmation(self): self.reject_confirmation('incomplete')


class RefResolution(unittest.TestCase):
    def test_release_selection_peeled_and_override(self):
        import os
        import subprocess
        with tempfile.TemporaryDirectory() as t:
            p=Path(t); bin=p/'bin'; bin.mkdir()
            git=bin/'git'
            git.write_text('''#!/usr/bin/env python3
import sys
sha='a'*40
if '--tags' in sys.argv:
    for tag in ['1.21.3','2.0.4','2.0.5','2.1.0-rc1']:
        print(sha+'\\trefs/tags/'+tag)
elif '--symref' in sys.argv:
    print('ref: refs/heads/main\\tHEAD\\n'+sha+'\\tHEAD')
else:
    ref=sys.argv[4]
    if ref in ('refs/heads/2.0.5','refs/tags/2.0.5'): print('b'*40+'\\trefs/tags/2.0.5\\n'+sha+'\\trefs/tags/2.0.5^{}')
    elif ref=='refs/heads/main': print(sha+'\\trefs/heads/main')
'''); git.chmod(0o755)
            curl=bin/'curl';curl.write_text('#!/bin/sh\nprintf \'%s\\n\' \'{"tag_name":"2.0.5","draft":false,"prerelease":false}\'\n');curl.chmod(0o755)
            env=dict(os.environ,PATH=str(bin)+':'+os.environ['PATH'])
            env.pop('TC_RELEASE_REF',None);env.pop('TC_MAIN_REF',None);env.pop('GITHUB_OUTPUT',None)
            script=str(ROOT/'resolve-tc-refs.sh')
            r=subprocess.run([script,str(p/'out')],env=env,capture_output=True,text=True)
            self.assertEqual(r.returncode,0,r.stderr)
            data=json.loads((p/'out/refs.json').read_text())
            self.assertEqual(data['release_tag'],'2.0.5')
            self.assertEqual(data['release_sha'],'a'*40)
            r=subprocess.run([script,str(p/'fullref')],env=dict(env,TC_RELEASE_REF='refs/tags/2.0.5'),capture_output=True,text=True)
            self.assertEqual(r.returncode,0,r.stderr)
            self.assertEqual(json.loads((p/'fullref/refs.json').read_text())['release_sha'],'a'*40)
            for ref in ('bogus','bad;ref'):
                r=subprocess.run([script,str(p/'bad')],env=dict(env,TC_MAIN_REF=ref),capture_output=True,text=True)
                self.assertNotEqual(r.returncode,0)

class RunnerEnvironment(unittest.TestCase):
    def test_unreachable_docker_preserves_status_and_diagnostic(self):
        import os
        import subprocess
        with tempfile.TemporaryDirectory() as t:
            p=Path(t); tc=p/'tc'; (tc/'core').mkdir(parents=True)
            (tc/'core/build.gradle').write_text("api platform('com.github.docker-java:docker-java-bom:3.7.1')")
            bin=p/'bin'; bin.mkdir()
            for name, body in [('git', 'printf "%s\\n" '+ 'a'*40), ('docker', 'echo unreachable >&2; exit 1')]:
                f=bin/name; f.write_text('#!/bin/sh\n'+body+'\n'); f.chmod(0o755)
            env=dict(os.environ, PATH=str(bin)+':'+os.environ['PATH'], TC_EXPECTED_SHA='a'*40, CANDIDATE_JSON=str(p/'unused.json'))
            run=subprocess.run([str(ROOT/'run-tc-suite.sh'),'candidate',str(tc),str(p/'out')],env=env,capture_output=True,text=True)
            self.assertEqual(run.returncode,3,run.stderr)
            side=p/'out/candidate'
            self.assertEqual(json.loads((side/'status.json').read_text())['exit_code'],3)
            self.assertTrue((side/'environment.txt').exists())
            self.assertEqual(a.classify(a.side(side),None)[0],'environment')


class RelativeFilter(unittest.TestCase):
    def run_filter(self, missing=False):
        import os
        import subprocess
        with tempfile.TemporaryDirectory() as temp:
            p=Path(temp); tc=p/'tc'; (tc/'core').mkdir(parents=True)
            (tc/'core/build.gradle').write_text("api platform('com.github.docker-java:docker-java-bom:3.7.1')")
            (p/'rel').mkdir(); (p/'rel/filter.txt').write_text('org.Foo\n')
            manifest=p/'candidate.json'; manifest.write_text(json.dumps(dict(repo=str(p/'repo'),version='unique')))
            bin=p/'bin'; bin.mkdir()
            for name,body in [('git','printf "%s\\n" '+'a'*40),('docker','exit 0')]:
                f=bin/name; f.write_text('#!/bin/sh\n'+body+'\n'); f.chmod(0o755)
            wrapper=tc/'gradlew'
            wrapper.write_text('''#!/usr/bin/env python3
import json,os,sys
with open(os.environ['ARG_LOG'],'a') as f: f.write(json.dumps(sys.argv[1:])+'\\n')
if ':testcontainers:tcCompatCheckTasks' in sys.argv: print('test\\njarFileTest')
'''); wrapper.chmod(0o755)
            log=p/'args.jsonl'
            env=dict(os.environ,PATH=str(bin)+':'+os.environ['PATH'],TC_EXPECTED_SHA='a'*40,CANDIDATE_JSON=str(manifest),ARG_LOG=str(log))
            rel='rel/missing.txt' if missing else 'rel/filter.txt'
            run=subprocess.run([str(ROOT/'run-tc-suite.sh'),'candidate',str(tc),str(p/'out'),rel],cwd=p,env=env,capture_output=True,text=True)
            if missing:
                self.assertEqual(run.returncode,2,run.stderr)
                self.assertIn('Filter file not found',run.stderr)
                self.assertFalse(log.exists())
            else:
                self.assertEqual(run.returncode,0,run.stderr)
                calls=[json.loads(line) for line in log.read_text().splitlines()]
                actual=next(args for args in calls if ':testcontainers:test' in args)
                index=actual.index('--tests')
                self.assertEqual(actual[index+1],'org.Foo')

    def test_relative_filter_reaches_gradle(self): self.run_filter()
    def test_missing_relative_filter(self): self.run_filter(missing=True)


class WorkflowFailurePolicy(unittest.TestCase):
    def test_workflow_paths(self):
        workflow=(ROOT.parent/'workflows/testcontainers-compatibility.yml').read_text()
        for artifact in ('api','core','transport','transport-zerodep','transport-httpclient5','bom'):
            self.assertIn("'docker-java-"+artifact+"/**'", workflow)
        self.assertIn('pull_request:\n    paths: *paths', workflow)

    def test_scans_and_keys_disabled(self):
        runner=(ROOT/'run-tc-suite.sh').read_text()
        self.assertIn('args=(--no-scan ',runner)
        calls=[line for line in runner.splitlines() if './gradlew' in line]
        self.assertEqual(len(calls),3)
        for line in calls:
            self.assertIn('-u DEVELOCITY_ACCESS_KEY -u GRADLE_ENTERPRISE_ACCESS_KEY',line)
            self.assertTrue('--no-scan' in line or '"${args[@]}"' in line)
        workflow=(ROOT.parent/'workflows/testcontainers-compatibility.yml').read_text()
        self.assertNotIn('DEVELOCITY',workflow)
        self.assertNotIn('GRADLE_ENTERPRISE',workflow)

    def test_missing_shadow_still_records_verification(self):
        import os
        import subprocess
        workflow = (ROOT.parent/'workflows/testcontainers-compatibility.yml').read_text()
        block = workflow.split('Verify candidate provenance', 1)[1].split('run: |', 1)[1].split('      - name:', 1)[0]
        with tempfile.TemporaryDirectory() as temp:
            p = Path(temp)
            dest = p/'suite/candidate'
            dest.mkdir(parents=True)
            (dest/'baseline-version.txt').write_text('3.7.1')
            manifest = p/'candidate.json'
            manifest.write_text('{}')
            run = subprocess.run(['bash', '-c', block], cwd=ROOT.parents[1],
                                 env=dict(os.environ, WORK=temp, CANDIDATE_JSON=str(manifest)))
            self.assertNotEqual(run.returncode, 0)
            self.assertIn('PROVENANCE FAILED:', (dest/'verification.log').read_text())

    def test_actual_shell_control(self):
        import os
        import subprocess
        workflow=(ROOT.parent/'workflows/testcontainers-compatibility.yml').read_text()
        control=next(line.strip() for line in workflow.splitlines() if line.strip().startswith('if [[ $CONTROL != always'))
        for policy in ('always','never','on-failure'):
            for candidate in ('success','failure'):
                for provenance in ('success','failure'):
                    env=dict(os.environ,CONTROL=policy,CANDIDATE_OUTCOME=candidate,PROVENANCE_OUTCOME=provenance)
                    should_run=policy=='always' or (policy=='on-failure' and (candidate!='success' or provenance!='success'))
                    rc=subprocess.run(['bash','-c',control+'\nexit 7'],env=env).returncode
                    self.assertEqual(rc,7 if should_run else 0,(policy,candidate,provenance))

    def test_actual_final_gate(self):
        import os
        import subprocess
        workflow=(ROOT.parent/'workflows/testcontainers-compatibility.yml').read_text()
        gate=next(line.strip() for line in workflow.splitlines() if line.strip().startswith('[[ $PROVENANCE_OUTCOME'))
        with tempfile.TemporaryDirectory() as temp:
            folder=Path(temp)/'analysis'; folder.mkdir()
            def run(analysis,provenance='success'):
                return subprocess.run(['bash','-c',gate],cwd=ROOT.parents[1],capture_output=True,text=True,
                                      env=dict(os.environ,WORK=temp,ANALYSIS_OUTCOME=analysis,PROVENANCE_OUTCOME=provenance))
            self.assertNotEqual(run('success').returncode,0)
            for category, passes in [('passed',True),('tc-upstream-baseline',True),
                                     ('docker-java-regression',False),('inconclusive',False),('environment',False)]:
                failures=[] if category=='passed' else ['Foo#one']
                (folder/'evidence.json').write_text(json.dumps(dict(
                    category=category,reason='why',target='main',candidate=result(failures),
                    baseline=result(failures if category=='tc-upstream-baseline' else []))))
                final=run('success')
                self.assertEqual(final.returncode==0,passes,category)
                self.assertEqual('Foo#one' in final.stdout,bool(failures),category)
                self.assertNotEqual(run('failure').returncode,0)
                self.assertNotEqual(run('success','failure').returncode,0)


class Outcome(unittest.TestCase):
    def test_names_are_split_and_message_is_one_line(self):
        evidence=dict(category='inconclusive',reason='Why.',target='main',candidate=result(['Foo#one','Foo#two']),
                      baseline=result(['Foo#two']))
        evidence['candidate']['tests']['Bar#a\n::error::100%']=dict(state='failed')
        self.assertEqual(o.outcome(evidence),(1,'::error title=Testcontainers main::inconclusive: Why. '
                         'Fails only with this Docker Java: Foo#one. '
                         'Also fails with the published Docker Java: Foo#two. '
                         'Failed, with no result from the published Docker Java: Bar#a%0A::error::100%25.'))

    def test_shared_failures_warn(self):
        shared=result(['Foo#one'])
        evidence=dict(category='tc-upstream-baseline',reason='Why.',target='main',candidate=shared,baseline=shared)
        self.assertEqual(o.outcome(evidence),(0,'::warning title=Testcontainers main::tc-upstream-baseline: Why. '
                         'Also fails with the published Docker Java: Foo#one.'))
        # Without a complete result from the control there is nothing to compare with.
        missing,skipped=result(),result()
        del missing['tests']['Foo#one']; skipped['tests']['Foo#one']['state']='skipped'
        for baseline in (None,missing,skipped,result(complete=False),result(['Foo#one'],complete=False)):
            self.assertEqual(o.outcome(dict(evidence,category='inconclusive',baseline=baseline)),
                             (1,'::error title=Testcontainers main::inconclusive: Why. '
                              'Failed, with no result from the published Docker Java: Foo#one.'))
        # Container launch errors are about the machine, so they are red also if the control has them.
        code,message=o.outcome(dict(evidence,candidate=dict(shared,environmental_failures=['Foo#one'])))
        self.assertEqual(code,1)
        self.assertTrue(message.endswith(' The container could not run on this machine: Foo#one.'))
        # The category alone is not enough.
        for candidate, baseline in [(result(),result()),(shared,result()),(shared,None)]:
            self.assertEqual(o.outcome(dict(evidence,candidate=candidate,baseline=baseline))[0],1)


class CommittedSource(unittest.TestCase):
    def test_build_exports_commit_not_worktree(self):
        import os
        import subprocess
        with tempfile.TemporaryDirectory() as temp:
            p=Path(temp); repo=p/'repo'; repo.mkdir()
            def git(*args):
                return subprocess.check_output(['git','-C',str(repo),*args],text=True).strip()
            git('init','-q')
            (repo/'tracked.txt').write_text('committed content\n')
            wrapper=repo/'mvnw'
            wrapper.write_text('''#!/usr/bin/env python3
import pathlib,sys
repo=None
for arg in sys.argv[1:]:
    if arg.startswith('-Dmaven.repo.local='): repo=pathlib.Path(arg.split('=',1)[1])
    if arg.startswith('-DnewVersion='): pathlib.Path('version.txt').write_text(arg.split('=',1)[1])
if repo:
    version=pathlib.Path('version.txt').read_text()
    for name in ('bom','api','core','transport','transport-zerodep'):
        (repo/'com/github/docker-java'/('docker-java-'+name)/version).mkdir(parents=True,exist_ok=True)
''')
            wrapper.chmod(0o755)
            git('add','tracked.txt','mvnw')
            git('-c','user.name=Fixture','-c','user.email=fixture@example.invalid','commit','-qm','fixture')
            expected=git('rev-parse','HEAD')
            (repo/'tracked.txt').write_text('dirty content\n')
            run=subprocess.run([str(ROOT/'build-docker-java.sh'),str(p/'build')],cwd=repo,capture_output=True,text=True)
            self.assertEqual(run.returncode,0,run.stderr)
            self.assertEqual((p/'build/dj-src/tracked.txt').read_text(),'committed content\n')
            manifest=json.loads((p/'build/candidate.json').read_text())
            self.assertEqual(manifest['dj_sha'],expected)
            self.assertEqual(manifest['source'],'git-archive')
            self.assertEqual((repo/'tracked.txt').read_text(),'dirty content\n')
            self.assertIn('tracked.txt',git('status','--porcelain'))


if __name__ == '__main__': unittest.main()
