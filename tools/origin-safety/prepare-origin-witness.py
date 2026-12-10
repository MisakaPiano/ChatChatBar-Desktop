from pathlib import Path
import subprocess,hashlib,json,sys,shutil
expected=sys.argv[1]
assert subprocess.check_output(['git','rev-parse','HEAD'],text=True).strip()==expected
before={str(p):hashlib.sha256(p.read_bytes()).hexdigest() for p in Path('app/app/src/main').rglob('*.kt')}
name='SpeakerMigrationInputBoundaryTest'
src=Path('tools/origin-safety')/(name+'.kt');dst=Path('app/app/src/test/java/com/example/chatbar/domain/card')/(name+'.kt')
assert not dst.exists();dst.parent.mkdir(parents=True,exist_ok=True);shutil.copyfile(src,dst)
with Path('app/app/build.gradle.kts').open('a') as f:
 f.write('\ntasks.withType<org.gradle.api.tasks.testing.Test>().configureEach { maxHeapSize = "2g"; testLogging { events("started", "passed", "failed", "skipped"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL } }\n')
assert all(hashlib.sha256(Path(p).read_bytes()).hexdigest()==h for p,h in before.items())
out=Path('app/app/build/origin-safety-evidence');out.mkdir(parents=True,exist_ok=True)
(out/'SOURCE_IDENTITY.json').write_text(json.dumps({'source':expected,'mainUnchanged':True,'mainHashes':before,'testHashes':{name:hashlib.sha256(src.read_bytes()).hexdigest()},'scope':'complete initial input versus post-publication refresh failure, actual directory/read faults, cancellation and normal empty input; host only'},indent=2))
