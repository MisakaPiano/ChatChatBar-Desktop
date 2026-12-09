from pathlib import Path
import subprocess,hashlib,shutil,json
expected="de70b875371f5c1416f2f9ede907444b41735ff0"
assert subprocess.check_output(["git","rev-parse","HEAD"],text=True).strip()==expected
before={str(p):hashlib.sha256(p.read_bytes()).hexdigest() for p in Path("app/app/src/main").rglob("*.kt")}
identities={}
for name in ["WorldBookDuplicateRawTest.kt","WorldBookCopyPublicationTest.kt"]:
 src=Path("tools/worldbook-duplicate")/name;dst=Path("app/app/src/test/java/com/example/chatbar/domain/card")/name
 assert not dst.exists();shutil.copyfile(src,dst);identities[name]=hashlib.sha256(dst.read_bytes()).hexdigest()
with Path("app/app/build.gradle.kts").open("a") as f:f.write('\ntasks.withType<org.gradle.api.tasks.testing.Test>().configureEach { maxHeapSize = "2g"; testLogging { events("started", "passed", "failed", "skipped"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL } }\n')
assert all(hashlib.sha256(Path(p).read_bytes()).hexdigest()==h for p,h in before.items())
out=Path("app/app/build/duplicate-raw-evidence");out.mkdir(parents=True,exist_ok=True)
(out/"SOURCE_IDENTITY.json").write_text(json.dumps({"source":expected,"mainUnchanged":True,"mainHashes":before,"tests":identities},indent=2))
