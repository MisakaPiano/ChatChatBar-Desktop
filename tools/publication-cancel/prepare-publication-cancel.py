from pathlib import Path
import subprocess,hashlib,shutil,json,sys
expected=sys.argv[1]
assert subprocess.check_output(['git','rev-parse','HEAD'],text=True).strip()==expected
before={str(p):hashlib.sha256(p.read_bytes()).hexdigest() for p in Path('app/app/src/main').rglob('*.kt')}
src=Path('tools/publication-cancel/WorldBookImportedSourceWitnessHostTest.kt')
dst=Path('app/app/src/test/java/com/example/chatbar/data/repository/WorldBookImportedSourceWitnessHostTest.kt')
assert not dst.exists();shutil.copyfile(src,dst)
with Path('app/app/build.gradle.kts').open('a') as f:f.write('\ntasks.withType<org.gradle.api.tasks.testing.Test>().configureEach { maxHeapSize = "2g"; testLogging { events("started", "passed", "failed", "skipped"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL } }\n')
assert all(hashlib.sha256(Path(p).read_bytes()).hexdigest()==h for p,h in before.items())
out=Path('app/app/build/publication-cancel-evidence');out.mkdir(parents=True,exist_ok=True)
(out/'SOURCE_IDENTITY.json').write_text(json.dumps({'source':expected,'mainUnchanged':True,'mainHashes':before,'testSHA256':hashlib.sha256(dst.read_bytes()).hexdigest(),'scope':'real job cancellation at storage publication, known synthetic data only; no raw future field requirement or UI claim'},indent=2))

with Path('app/app/build.gradle.kts').open('a') as f:
    f.write('\nandroid { testOptions.unitTests.isIncludeAndroidResources = true }\ntasks.withType<org.gradle.api.tasks.testing.Test>().configureEach { systemProperty("robolectric.dependency.repo.url", "https://repo.maven.apache.org/maven2") }\n')
