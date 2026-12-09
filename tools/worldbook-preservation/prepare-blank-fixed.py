from pathlib import Path
import subprocess,sys,hashlib,json,shutil
expected=sys.argv[1]
assert subprocess.check_output(['git','rev-parse','HEAD'],text=True).strip()==expected
before={str(p):hashlib.sha256(p.read_bytes()).hexdigest() for p in Path('app/app/src/main').rglob('*.kt')}
src=Path('tools/worldbook-preservation/WorldBookSourcePreservationTest.kt')
dst=Path('app/app/src/test/java/com/example/chatbar/domain/card/WorldBookSourcePreservationTest.kt')
if dst.exists(): assert dst.read_bytes()==src.read_bytes()
else: shutil.copyfile(src,dst)
with Path('app/app/build.gradle.kts').open('a') as f:
 f.write('\ntasks.withType<org.gradle.api.tasks.testing.Test>().configureEach { maxHeapSize = "2g"; testLogging { events("started", "passed", "failed", "skipped"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL } }\n')
assert all(hashlib.sha256(Path(p).read_bytes()).hexdigest()==h for p,h in before.items())
out=Path('app/app/build/r07-evidence');out.mkdir(parents=True,exist_ok=True)
(out/'SOURCE_IDENTITY.json').write_text(json.dumps({'product':expected,'mainUnchanged':True,'mainHashes':before,'testSHA256':hashlib.sha256(dst.read_bytes()).hexdigest()},indent=2))

other=Path('tools/worldbook-preservation/WorldBookBlankSourceBoundaryTest.kt')
target=Path('app/app/src/test/java/com/example/chatbar/domain/card/WorldBookBlankSourceBoundaryTest.kt')
assert target.read_bytes()==other.read_bytes()
(out/'BLANK_TEST_IDENTITY.json').write_text(json.dumps({'product':expected,'testSHA256':hashlib.sha256(target.read_bytes()).hexdigest()},indent=2))
