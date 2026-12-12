from pathlib import Path
import subprocess,json,shutil,sys,xml.etree.ElementTree as ET
project=Path('app');out=project/'app/build/origin-safety-evidence';out.mkdir(parents=True,exist_ok=True)
method='versionContentReadDoesNotBlockUnrelatedFormalWorldBookSave'
klass='com.example.chatbar.domain.draft.PR33VersionReadOwnerSaveCounterTest'
base=['./gradlew','--no-daemon','--no-configuration-cache','--max-workers=1','-Dorg.gradle.jvmargs=-Xmx3g -Dfile.encoding=UTF-8','--stacktrace']
result={'source':'28f15f8ff1235ed09bd43a72d6ddefa5b4978b83','kind':'single old-source host counter, no device or performance benchmark','plannedMethods':[method],'cases':[]}
def run(args,name):
 with (out/name).open('wb') as log:r=subprocess.run(base+args,cwd=project,stdout=log,stderr=subprocess.STDOUT)
 print(name,'exit',r.returncode,flush=True);print((out/name).read_text(errors='replace')[-10000:],flush=True)
 return r.returncode
result['compileExit']=run([':app:compileDebugUnitTestKotlin'],'compile.log')
(out/'PR33_COUNTER1_RESULT.json').write_text(json.dumps(result,indent=2))
if result['compileExit']:sys.exit(result['compileExit'])
result['testExit']=run([':app:testDebugUnitTest','--tests',klass+'.'+method],'counter.log')
for folder in ['test-results/testDebugUnitTest','reports/tests/testDebugUnitTest']:
 source=project/'app/build'/folder
 if source.exists():shutil.copytree(source,out/folder)
source=project/'app/build/test-results/testDebugUnitTest'
if source.exists():
 for file in source.glob('TEST-*.xml'):
  for case in ET.parse(file).getroot().iter('testcase'):
   failure=case.find('failure');error=case.find('error');problem=failure if failure is not None else error
   result['cases'].append({'class':case.get('classname'),'name':case.get('name'),'failed':problem is not None,'skipped':case.find('skipped') is not None,'failureType':problem.get('type') if problem is not None else None,'message':problem.get('message') if problem is not None else None})
result['onlyExpectedMethod']=len(result['cases'])==1 and result['cases'][0]['class']==klass and result['cases'][0]['name']==method
(out/'PR33_COUNTER1_RESULT.json').write_text(json.dumps(result,indent=2))
sys.exit(result['testExit'] if result['onlyExpectedMethod'] else 1)
