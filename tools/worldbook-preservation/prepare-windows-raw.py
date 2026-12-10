from pathlib import Path
import subprocess,shutil,json,hashlib,sys
expected=sys.argv[1]
assert subprocess.check_output(["git","rev-parse","HEAD"],text=True).strip()==expected
before={str(p):hashlib.sha256(p.read_bytes()).hexdigest() for p in Path("app/app/src/main").rglob("*.kt")}
src=Path("tools/worldbook-preservation/WorldBookMigrationPersistenceBoundaryTest.kt")
dst=Path("app/app/src/test/java/com/example/chatbar/domain/card/WorldBookMigrationPersistenceBoundaryTest.kt")
assert not dst.exists();shutil.copyfile(src,dst)
extra=Path("tools/worldbook-preservation/RepositoryWindowsUnreadableProjectionTest.kt")
extraDst=Path("app/app/src/test/java/com/example/chatbar/data/repository/RepositoryWindowsUnreadableProjectionTest.kt")
assert not extraDst.exists();shutil.copyfile(extra,extraDst)

with Path("app/app/build.gradle.kts").open("a") as f:f.write('\ntasks.withType<org.gradle.api.tasks.testing.Test>().configureEach { maxHeapSize = "2g"; testLogging { events("started", "passed", "failed", "skipped"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL } }\n')
assert all(hashlib.sha256(Path(p).read_bytes()).hexdigest()==h for p,h in before.items())
out=Path("app/app/build/r07-evidence");out.mkdir(parents=True,exist_ok=True)
(out/"SOURCE_IDENTITY.json").write_text(json.dumps({"product":expected,"mainUnchanged":True,"mainHashes":before,"originalTestSHA256":hashlib.sha256(src.read_bytes()).hexdigest(),"newTestSHA256":hashlib.sha256(extra.read_bytes()).hexdigest()},indent=2))
