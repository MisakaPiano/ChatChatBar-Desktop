import hashlib, json, os, pathlib, shutil, subprocess, tempfile, xml.etree.ElementTree as ET

assert os.environ.get('GITHUB_ACTIONS') == 'true' and os.environ.get('RUNNER_OS') == 'Linux', 'Cloud entry only'
root = pathlib.Path.cwd()
candidate = '3cf67f21f8bdb436919f21a7ba715298fbd1094d'
baseline = 'ff8b13eaf8abf6a50a3004496176aa0e3eb4e0bc'
test = 'app/sharedCore/src/test/kotlin/com/example/chatbar/domain/lanSync/LanSyncGroupDependenciesTest.kt'
out = pathlib.Path(tempfile.mkdtemp(prefix='r13-space.', dir=os.environ['RUNNER_TEMP']))
print('Evidence directory:', out, flush=True)
def git(*args):
    return subprocess.check_output(['git','-C',str(root),*args])
assert git('rev-parse','HEAD').decode().strip() == candidate
assert not git('status','--porcelain').strip()
fixture = git('show', candidate+':'+test)
(out/'fixture-sha256.txt').write_text(hashlib.sha256(fixture).hexdigest())
methods = ['localSpaceRefusalKeepsTheSignedAttachmentPendingAndRetriesTheSameVersion',
           'localSpaceRefusalDuringFetchDoesNotRejectTheSourceBody',
           'resourceBudgetsAndIoFailuresAreNotRelabelledAsDiskSpace']
class_name = 'com.example.chatbar.domain.lanSync.LanSyncGroupDependenciesTest'
common = ['-PlanSyncPreviewSeries=next','-PlanSyncPreviewCode=87','-Pkotlin.daemon.jvmargs=-Xmx4g',
          '--no-daemon','--max-workers=1','--no-parallel','--console=plain','--stacktrace']
def run(label, selectors, old=False):
    phase = out/label; phase.mkdir()
    (phase/'head.txt').write_bytes(git('rev-parse','HEAD'))
    (phase/'source.diff').write_bytes(git('diff','--binary'))
    (phase/'fixture-sha256.txt').write_text(hashlib.sha256((root/test).read_bytes()).hexdigest())
    cmd = ['bash','./gradlew',':sharedCore:cleanTest',':sharedCore:test']
    for item in selectors: cmd += ['--tests', item]
    cmd += common
    (phase/'command.json').write_text(json.dumps(cmd, indent=2))
    with (phase/'console.log').open('wb') as log:
        result = subprocess.run(cmd,cwd=root/'app',stdout=log,stderr=subprocess.STDOUT)
    cases = []
    for p in sorted((root/'app/sharedCore/build/test-results/test').glob('TEST-*.xml')):
        shutil.copy2(p,phase/p.name)
        cases.extend(ET.parse(p).getroot().iter('testcase'))
    assert cases, f'{label}: no executed cases, see console'
    assert not any(c.find('skipped') is not None for c in cases), f'{label}: skipped test'
    failed = [c for c in cases if c.find('failure') is not None or c.find('error') is not None]
    names = [c.get('name','').removesuffix('()') for c in cases]
    if old:
        assert sorted(names) == sorted(methods) and len(cases) == 3, (label,names)
        assert result.returncode != 0 and len(failed) == 2
        assert sorted(c.get('name','').removesuffix('()') for c in failed) == sorted(methods[:2])
        for c in failed:
            detail = ET.tostring(c,encoding='unicode')
            assert 'LOCAL_STORAGE_BLOCKED' in detail and 'INVALID_CONTENT' in detail, detail
    else:
        assert result.returncode == 0 and not failed, (label,result.returncode,len(failed))
        for method in methods: assert names.count(method) == 1, (label,method)
    summary = {'phase':label,'gradle_exit':result.returncode,'executed':len(cases),
               'failed_or_error':len(failed),'skipped':0,'expected_outcome_verified':True}
    (phase/'verified.json').write_text(json.dumps(summary,indent=2))
    print(json.dumps(summary),flush=True)
try:
    run('candidate', [class_name,
        'com.example.chatbar.domain.lanSync.LanSyncResourceStoreTest',
        'com.example.chatbar.domain.lanSync.LanSyncConversationTest.actualV8LibraryTransferForkLoadsOriginalMessagesAndMedia'])
    assert not git('status','--porcelain').strip()
    subprocess.run(['git','switch','--detach',baseline],cwd=root,check=True)
    # Same test blob, old product unchanged. This one-file test overlay is recorded, not called clean.
    (root/test).write_bytes(fixture)
    assert git('diff','--name-only').decode().strip() == test
    run('baseline_same_fixture',[class_name+'.'+m for m in methods],old=True)
    (root/test).write_bytes(git('show',baseline+':'+test))
    assert not git('status','--porcelain').strip()
    subprocess.run(['git','switch','--detach',candidate],cwd=root,check=True)
    run('candidate_restored',[class_name+'.'+m for m in methods])
    assert not git('status','--porcelain').strip()
finally:
    # Only restore our explicitly-owned test overlay from the currently checked-out HEAD.
    (root/test).write_bytes(git('show','HEAD:'+test))
    (out/'final-head.txt').write_bytes(git('rev-parse','HEAD'))
    (out/'final-status.txt').write_bytes(git('status','--porcelain'))
