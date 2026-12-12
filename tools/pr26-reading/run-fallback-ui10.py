from pathlib import Path
import subprocess, json, shutil, sys, xml.etree.ElementTree as ET
methods = ['doubleFailureResumesBoundaryPagingWithoutPassiveBookmarkOverwrite', 'doubleFailureManualReadingPersistsTheNewViewport', 'doubleFailureAccessibilityReadingPersistsTheNewViewport', 'doubleFailureLeavingWithoutReadingPreservesTheOriginalBookmark', 'doubleFailureDefaultAccessibilityScrollBySavesTheReaderPosition', 'doubleFailureExplicitBottomControlSavesTheReaderPosition', 'staleHomeResultRestoresSavedViewportAndDisposalDoesNotReplaceIt', 'missingHomeTargetWithoutSavedPositionReturnsToOrdinaryLatestWindow', 'unreadableOriginalAnchorRemainsUncommittedAndCanBeRetried', 'ordinaryEntryWithoutInitialSearchRetainsItsReaderBookmark']
project = Path('app')
evidence = project/'app/build/origin-safety-evidence'
evidence.mkdir(parents=True, exist_ok=True)
base = ['./gradlew', '--no-daemon', '--no-configuration-cache', '--max-workers=1', '-Dorg.gradle.jvmargs=-Xmx3g -Dfile.encoding=UTF-8', '--stacktrace']
summary = {'kind':'real Compose host UI, not Android device','source':'b506d39bb0e6e10261c72697b68395d323498896','plannedMethods':methods,'executed':[]}
def run(args, log):
    with log.open('wb') as output:
        process = subprocess.run(args, cwd=project, stdout=output, stderr=subprocess.STDOUT)
    print(log.name, 'exit', process.returncode, flush=True)
    print(log.read_text(errors='replace')[-12000:], flush=True)
    return process.returncode
compile_exit = run(base + [':app:compileDebugUnitTestKotlin'], evidence/'compile.log')
summary['compileExit'] = compile_exit
(evidence/'TEN_CASE_RESULTS.json').write_text(json.dumps(summary, indent=2))
if compile_exit: sys.exit(compile_exit)
failed = False
for method in methods:
    result = evidence/method
    result.mkdir()
    code = run(base + [':app:testDebugUnitTest', '--tests', 'com.example.chatbar.validation.ChatSearchFallbackPagingHostUiTest.'+method], result/'gradle.log')
    suites = []
    source = project/'app/build/test-results/testDebugUnitTest'
    if source.exists():
        shutil.copytree(source, result/'test-results')
        for xml in source.glob('TEST-*.xml'):
            root=ET.parse(xml).getroot()
            for case in root.iter('testcase'):
                suites.append({'class':case.get('classname'),'name':case.get('name'),'failed':case.find('failure') is not None or case.find('error') is not None,'skipped':case.find('skipped') is not None})
    report=project/'app/build/reports/tests/testDebugUnitTest'
    if report.exists(): shutil.copytree(report,result/'reports')
    exact=len(suites)==1 and suites[0]['class']=='com.example.chatbar.validation.ChatSearchFallbackPagingHostUiTest' and suites[0]['name']==method
    summary['executed'].append({'method':method,'exit':code,'onlyExpectedMethod':exact,'cases':suites})
    (evidence/'TEN_CASE_RESULTS.json').write_text(json.dumps(summary,indent=2))
    failed = failed or code != 0 or not exact
    if not suites:
        summary['stopped']='No actual testcase XML; do not repeat a compile/framework failure for remaining methods'
        (evidence/'TEN_CASE_RESULTS.json').write_text(json.dumps(summary,indent=2))
        break
sys.exit(1 if failed or len(summary['executed'])!=len(methods) else 0)
