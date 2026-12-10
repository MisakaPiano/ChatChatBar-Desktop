from pathlib import Path
import subprocess,hashlib,shutil,json,sys
expected=sys.argv[1]
assert subprocess.check_output(['git','rev-parse','HEAD'],text=True).strip()==expected
before={str(p):hashlib.sha256(p.read_bytes()).hexdigest() for p in Path('app/app/src/main').rglob('*.kt')}
tests=['WorldBookImportedSourceWitnessHostTest', 'WorldBookPayloadFreezeTest', 'WorldBookEditorBoundaryHostTest', 'WorldBookPayloadAuthorityTest', 'WorldBookPayloadCredentialsTest', 'WorldBookEditorOriginHostTest', 'RepositoryPublicationCancellationTest', 'RepositoryMutationCancellationTest']
for name in tests:
 src=Path('tools/origin-safety')/(name+'.kt');dst=Path('app/app/src/test/java/com/example/chatbar/data/repository')/(name+'.kt')
 assert not dst.exists();shutil.copyfile(src,dst)
with Path('app/app/build.gradle.kts').open('a') as f:
 f.write('\nandroid { testOptions.unitTests.isIncludeAndroidResources = true }\ntasks.withType<org.gradle.api.tasks.testing.Test>().configureEach { maxHeapSize = "2g"; systemProperty("robolectric.dependency.repo.url", "https://repo.maven.apache.org/maven2"); testLogging { events("started", "passed", "failed", "skipped"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL } }\n')
assert all(hashlib.sha256(Path(p).read_bytes()).hexdigest()==h for p,h in before.items())
out=Path('app/app/build/origin-safety-evidence');out.mkdir(parents=True,exist_ok=True)
(out/'SOURCE_IDENTITY.json').write_text(json.dumps({'source':expected,'mainUnchanged':True,'mainHashes':before,'testHashes':{name:hashlib.sha256((Path('tools/origin-safety')/(name+'.kt')).read_bytes()).hexdigest() for name in tests},'scope':'actual editor VM calls and bounded payload API synthetic controls, host only; no actual draft VM completion'},indent=2))
