from pathlib import Path
import subprocess, hashlib, shutil, json, sys
expected = sys.argv[1]
assert subprocess.check_output(['git', 'rev-parse', 'HEAD'], text=True).strip() == expected
before = {str(p): hashlib.sha256(p.read_bytes()).hexdigest() for p in Path('app/app/src/main').rglob('*.kt')}
src = Path('tools/origin-safety/BackupStudioProjectionTest.kt')
dst = Path('app/app/src/test/java/com/example/chatbar/domain/backup/BackupStudioProjectionTest.kt')
original = {str(dst): hashlib.sha256(dst.read_bytes()).hexdigest()} if dst.exists() else {}
dst.parent.mkdir(parents=True, exist_ok=True)
shutil.copyfile(src, dst)
with Path('app/app/build.gradle.kts').open('a') as f:
    f.write('\ntasks.withType<org.gradle.api.tasks.testing.Test>().configureEach { maxHeapSize = "768m"; testLogging { events("started", "passed", "failed", "skipped"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL } }\n')
assert all(hashlib.sha256(Path(p).read_bytes()).hexdigest() == h for p, h in before.items())
out = Path('app/app/build/origin-safety-evidence'); out.mkdir(parents=True, exist_ok=True)
(out / 'SOURCE_IDENTITY.json').write_text(json.dumps({'source': expected, 'mainUnchanged': True,
    'mainHashes': before, 'originalTestHashes': original,
    'testHashes': {'BackupStudioProjectionTest': hashlib.sha256(src.read_bytes()).hexdigest()},
    'scope': 'original Android in-app workspace selected archive projection; pure JVM backend, no Robolectric or device or real API'}, indent=2))
