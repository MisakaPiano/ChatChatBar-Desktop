from pathlib import Path
import subprocess,hashlib,json,shutil
expected="238e44558e131da6d9002ba36a6cf465a8cf08e1"
assert subprocess.check_output(["git","rev-parse","HEAD"],text=True).strip()==expected
before={str(p):hashlib.sha256(p.read_bytes()).hexdigest() for p in Path("app/app/src/main").rglob("*.kt")}
dest=Path("app/app/src/test/java/com/example/chatbar/domain/chat/ChatSearchOwnershipReviewTest.kt")
assert not dest.exists() or dest.read_bytes()==Path("tools/chat-search-ownership/ChatSearchOwnershipReviewTest.kt").read_bytes()
if not dest.exists():shutil.copyfile("tools/chat-search-ownership/ChatSearchOwnershipReviewTest.kt",dest)
build=Path("app/app/build.gradle.kts")
with build.open("a") as f:f.write('\ntasks.withType<org.gradle.api.tasks.testing.Test>().configureEach { maxHeapSize = "2g"; systemProperty("ownerEvidence", layout.buildDirectory.dir("owner-evidence").get().asFile.absolutePath); testLogging { events("failed", "skipped"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL } }\n')
assert all(hashlib.sha256(Path(p).read_bytes()).hexdigest()==h for p,h in before.items())
out=Path("app/app/build/owner-evidence");out.mkdir(parents=True,exist_ok=True)
(out/"SOURCE_IDENTITY.json").write_text(json.dumps({"product":expected,"mainUnchanged":True,"mainHashes":before,"testHash":hashlib.sha256(dest.read_bytes()).hexdigest()},indent=2))
