from pathlib import Path
import subprocess,hashlib,shutil,json,sys
expected=sys.argv[1]
assert subprocess.check_output(['git','rev-parse','HEAD'],text=True).strip()==expected
before={str(p):hashlib.sha256(p.read_bytes()).hexdigest() for p in Path('app/app/src/main').rglob('*.kt')}
tests={'WorldBookRawDraftHostTest': 'com.example.chatbar.data.repository', 'WorldBookDraftLifecycleHostTest': 'com.example.chatbar.data.repository', 'EditorDraftRepresentationRepositoryTest': 'com.example.chatbar.data.repository', 'WorldBookEditorOriginHostTest': 'com.example.chatbar.data.repository', 'WorldBookEditorBoundaryHostTest': 'com.example.chatbar.data.repository', 'WorldBookImportedSourceWitnessHostTest': 'com.example.chatbar.data.repository', 'WorldBookImportArrayBoundaryHostTest': 'com.example.chatbar.data.repository', 'WorldBookImportUnifiedHostTest': 'com.example.chatbar.data.repository', 'WorldBookPayloadAuthorityTest': 'com.example.chatbar.data.repository', 'WorldBookPayloadCredentialsTest': 'com.example.chatbar.data.repository', 'WorldBookPayloadFreezeTest': 'com.example.chatbar.data.repository', 'RepositoryPublicationCancellationTest': 'com.example.chatbar.data.repository', 'RepositoryMutationCancellationTest': 'com.example.chatbar.data.repository', 'WorldBookCopyPublicationTest': 'com.example.chatbar.domain.card', 'WorldBookMigrationPreservationTest': 'com.example.chatbar.domain.card'}
for name,package in tests.items():
 src=Path('tools/origin-safety')/(name+'.kt');dst=Path('app/app/src/test/java')/package.replace('.','/')/(name+'.kt')
 assert not dst.exists(),str(dst)
 dst.parent.mkdir(parents=True,exist_ok=True);shutil.copyfile(src,dst)
with Path('app/app/build.gradle.kts').open('a') as f:
 f.write('\nandroid { testOptions.unitTests.isIncludeAndroidResources = true }\ntasks.withType<org.gradle.api.tasks.testing.Test>().configureEach { maxHeapSize = "2g"; systemProperty("robolectric.dependency.repo.url", "https://repo.maven.apache.org/maven2"); testLogging { events("started", "passed", "failed", "skipped"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL } }\n')
assert all(hashlib.sha256(Path(p).read_bytes()).hexdigest()==h for p,h in before.items())
out=Path('app/app/build/origin-safety-evidence');out.mkdir(parents=True,exist_ok=True)
(out/'SOURCE_IDENTITY.json').write_text(json.dumps({'source':expected,'mainUnchanged':True,'mainHashes':before,'testHashes':{name:hashlib.sha256((Path('tools/origin-safety')/(name+'.kt')).read_bytes()).hexdigest() for name in tests},'scope':'actual raw WorldBook draft repository and ViewModel lifecycle; synthetic host only; no app bootstrap, device or whole-goal claim'},indent=2))
