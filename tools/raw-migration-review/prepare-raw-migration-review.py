from pathlib import Path
import subprocess,hashlib,json,shutil,sys
expected=sys.argv[1]
assert subprocess.check_output(["git","rev-parse","HEAD"],text=True).strip()==expected
before={str(p):hashlib.sha256(p.read_bytes()).hexdigest() for p in Path("app/app/src/main").rglob("*.kt")}
targets={"WorldBookMigrationPreservationTest.kt":"domain/card","WorldBookSourcePreservationTest.kt":"domain/card","WorldBookBlankSourceBoundaryTest.kt":"domain/card","WorldBookRawPublicationTest.kt":"domain/card","RepositoryRawSaveIntentTest.kt":"data/repository","PreservedEntityJsonTest.kt":"data/local"}
identities={}
for name,package in targets.items():
 src=Path("tools/raw-migration-review")/name;dst=Path("app/app/src/test/java/com/example/chatbar")/package/name
 assert not dst.exists();dst.parent.mkdir(parents=True,exist_ok=True);shutil.copyfile(src,dst)
 identities[name]=hashlib.sha256(dst.read_bytes()).hexdigest()
with Path("app/app/build.gradle.kts").open("a") as f:f.write('\ntasks.withType<org.gradle.api.tasks.testing.Test>().configureEach { maxHeapSize = "2g"; systemProperty("r07Evidence", layout.buildDirectory.dir("raw-migration-evidence").get().asFile.absolutePath); systemProperty("robolectric.dependency.repo.url", "https://repo.maven.apache.org/maven2"); testLogging { events("started", "passed", "failed", "skipped"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL } }\n')
assert all(hashlib.sha256(Path(p).read_bytes()).hexdigest()==h for p,h in before.items())
out=Path("app/app/build/raw-migration-evidence");out.mkdir(parents=True,exist_ok=True)
(out/"SOURCE_IDENTITY.json").write_text(json.dumps({"source":expected,"mainUnchanged":True,"mainHashes":before,"tests":identities,"WIPNotFullR07Fix":True},indent=2))
