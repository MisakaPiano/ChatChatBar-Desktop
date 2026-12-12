"""Test infrastructure only. Same SDK bytes; no product or test-oracle changes."""
from pathlib import Path
import hashlib,os,urllib.request,urllib.error,time,json
versions={
 '9-robolectric-4913185-2-i7':'62774277200aae1785bba84232aec389dc7a0953',
 '14-robolectric-10818077-i7':'dd5e1d356107e9d99ebf58beb5329debe2849140',
 '15-robolectric-12650502-i7':'4a72756411af462a4ca89b355b0834799dc8258e'}
evidence=Path('app/app/build/origin-safety-evidence');evidence.mkdir(parents=True,exist_ok=True)
out=Path(os.environ['PR26_SDK_MAPPING']); temp=out.parent/'pr26-pinned-sdks';temp.mkdir(exist_ok=True)
cache=Path(os.environ.get('GRADLE_USER_HOME',str(Path.home()/'.gradle')))/'caches/modules-2/files-2.1/org.robolectric/android-all-instrumented'
report=[];mapping=[]
def sha(path):
 h=hashlib.sha1()
 with path.open('rb') as f:
  for block in iter(lambda:f.read(1024*1024),b''):h.update(block)
 return h.hexdigest()
try:
 for version,digest in versions.items():
  name='android-all-instrumented-'+version+'.jar'
  hits=list((cache/version).glob('*/'+name))
  selected=next((p for p in hits if sha(p)==digest),None)
  events=[]
  entry={'version':version,'sha1':digest,'cacheReuse':selected in hits,'downloadAttempts':events,'verified':False}
  report.append(entry)
  if selected is None:
   target=temp/name
   for attempt in range(4):
    # Google Cloud documented Maven Central mirror, then Central endpoints. Pinned bytes required.
    host=['maven-central.storage-download.googleapis.com/maven2','repo.maven.apache.org/maven2','repo1.maven.org/maven2','maven-central.storage-download.googleapis.com/maven2'][attempt]
    url='https://'+host+'/org/robolectric/android-all-instrumented/'+version+'/'+name
    try:
     with urllib.request.urlopen(url,timeout=120) as response,target.open('wb') as f:
      while block:=response.read(1024*1024):f.write(block)
     actual=sha(target)
     if actual!=digest:raise RuntimeError('Pinned SDK digest mismatch '+version)
     selected=target;events.append({'attempt':attempt+1,'host':host,'result':'verified'});break
    except (urllib.error.URLError,TimeoutError) as failure:
     events.append({'attempt':attempt+1,'host':host,'error':str(failure)})
     if attempt==3:raise
     time.sleep(5*(2**attempt))
  assert selected and sha(selected)==digest
  entry['verified']=True
  mapping.append(version+'='+str(selected.resolve()))
  print(version,digest,'cached' if selected in hits else 'downloaded',flush=True)
 out.write_text('\n'.join(mapping)+'\n')
finally:
 (evidence/'SDK_PREFETCH.json').write_text(json.dumps(report,indent=2))
