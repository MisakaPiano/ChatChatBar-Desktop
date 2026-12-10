from pathlib import Path
import subprocess,hashlib,shutil,json,sys
expected=sys.argv[1]
assert subprocess.check_output(['git','rev-parse','HEAD'],text=True).strip()==expected
before={str(p):hashlib.sha256(p.read_bytes()).hexdigest() for p in Path('app/app/src/main').rglob('*.kt')}
tests={'WorldBookEditorOriginHostTest.kt':'data/repository','WorldBookDraftRepresentationTest.kt':'data/repository','WorldBookEditorOriginsTest.kt':'domain/draft','RepositoryInitialPublicationSnapshotTest.kt':'data/repository','RepositoryPublicationAdjacentBoundaryTest.kt':'data/repository','RepositoryIncompleteRefreshTest.kt':'data/repository','WorldBookMigrationCancellationProjectionTest.kt':'domain/card','RepositoryPublicationCancellationTest.kt': 'data/repository', 'RepositoryMutationCancellationTest.kt': 'data/repository', 'PublishedEntityCacheTest.kt': 'data/repository', 'EntityItemOriginWitnessTest.kt': 'data/local', 'RepeatedWorldBookItemOriginTest.kt': 'domain/card', 'RepeatedCharacterItemOriginTest.kt': 'domain/card', 'PreservedEntityJsonTest.kt': 'data/local', 'RepositoryRawSaveIntentTest.kt': 'data/repository', 'WorldBookDuplicateRawTest.kt': 'domain/card', 'WorldBookCopyPublicationTest.kt': 'domain/card', 'WorldBookMigrationPreservationTest.kt': 'domain/card'}
identities={}
for name,package in tests.items():
 src=Path('tools/origin-safety')/name;dst=Path('app/app/src/test/java/com/example/chatbar')/package/name
 assert not dst.exists();dst.parent.mkdir(parents=True,exist_ok=True);shutil.copyfile(src,dst)
 identities[name]=hashlib.sha256(dst.read_bytes()).hexdigest()
with Path('app/app/build.gradle.kts').open('a') as f:f.write('\ntasks.withType<org.gradle.api.tasks.testing.Test>().configureEach { maxHeapSize = "2g"; systemProperty("r07Evidence", layout.buildDirectory.dir("origin-safety-evidence").get().asFile.absolutePath); testLogging { events("started", "passed", "failed", "skipped"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL } }\n')
assert all(hashlib.sha256(Path(p).read_bytes()).hexdigest()==h for p,h in before.items())
out=Path('app/app/build/origin-safety-evidence');out.mkdir(parents=True,exist_ok=True)
(out/'SOURCE_IDENTITY.json').write_text(json.dumps({'source':expected,'mainUnchanged':True,'mainHashes':before,'tests':identities,'scope':'version-bound explicit item origins at actual storage/repository API; UI/draft callers not connected'},indent=2))

with Path('app/app/build.gradle.kts').open('a') as f:
    f.write('\nandroid { testOptions.unitTests.isIncludeAndroidResources = true }\ntasks.withType<org.gradle.api.tasks.testing.Test>().configureEach { systemProperty("robolectric.dependency.repo.url", "https://repo.maven.apache.org/maven2") }\n')
