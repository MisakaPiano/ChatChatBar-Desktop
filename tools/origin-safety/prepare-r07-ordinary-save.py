from pathlib import Path
import subprocess,sys,json,hashlib,shutil
expected=sys.argv[1]
assert subprocess.check_output(['git','rev-parse','HEAD'],text=True).strip()==expected
before={str(p):hashlib.sha256(p.read_bytes()).hexdigest() for p in Path('app/app/src/main').rglob('*.kt')}
tests={'WorldBookMigrationPreservationTest':'domain/card','RepositoryRawSaveIntentTest':'data/repository','PreservedEntityJsonTest':'data/local'}
for name,package in tests.items():
 src=Path('tools/origin-safety')/(name+'.kt');dst=Path('app/app/src/test/java/com/example/chatbar')/package/(name+'.kt')
 assert not dst.exists(),str(dst)
 dst.parent.mkdir(parents=True,exist_ok=True);shutil.copyfile(src,dst)
with Path('app/app/build.gradle.kts').open('a') as f:
 f.write('\ntasks.withType<org.gradle.api.tasks.testing.Test>().configureEach { maxHeapSize = "2g"; systemProperty("r07Evidence", layout.buildDirectory.dir("r07-evidence").get().asFile.absolutePath); testLogging { events("started", "passed", "failed", "skipped"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL } }\n')
assert all(hashlib.sha256(Path(p).read_bytes()).hexdigest()==h for p,h in before.items())
out=Path('app/app/build/origin-safety-evidence');out.mkdir(parents=True,exist_ok=True)
(out/'SOURCE_IDENTITY.json').write_text(json.dumps({'source':expected,'mainUnchanged':True,'mainHashes':before,'testHashes':{name:hashlib.sha256((Path('tools/origin-safety')/(name+'.kt')).read_bytes()).hexdigest() for name in tests},'scope':'R07 ordinary-save core only; not deliverable until editor provenance and remaining normal callers are complete'},indent=2))
