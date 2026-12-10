from pathlib import Path
import subprocess, hashlib, shutil, json, sys
expected = sys.argv[1]
filters = sys.argv[2] if len(sys.argv) > 2 else ''
assert subprocess.check_output(['git', 'rev-parse', 'HEAD'], text=True).strip() == expected
before = {str(p): hashlib.sha256(p.read_bytes()).hexdigest() for p in Path('app/app/src/main').rglob('*.kt')}
names = ['BackupStudioProjectionTest']
if Path('tools/origin-safety/BackupStudioProjectionAdmissionTest.kt').exists(): names.append('BackupStudioProjectionAdmissionTest')
original = {}
for name in names:
    src = Path('tools/origin-safety') / (name + '.kt')
    dst = Path('app/app/src/test/java/com/example/chatbar/domain/backup') / (name + '.kt')
    if dst.exists(): original[str(dst)] = hashlib.sha256(dst.read_bytes()).hexdigest()
    dst.parent.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(src, dst)
with Path('app/app/build.gradle.kts').open('a') as f:
    f.write('\ntasks.withType<org.gradle.api.tasks.testing.Test>().configureEach { maxHeapSize = "2g"; systemProperty("robolectric.dependency.repo.url", "https://repo.maven.apache.org/maven2"); testLogging { events("started", "passed", "failed", "skipped"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL } }\n')
if 'BackupStudioProjectionAdmissionTest' in filters:
    sdk = Path('tools/origin-safety/configure-host-sdk.py')
    exec(compile(sdk.read_text(), str(sdk), 'exec'))
assert all(hashlib.sha256(Path(p).read_bytes()).hexdigest() == h for p, h in before.items())
out = Path('app/app/build/origin-safety-evidence'); out.mkdir(parents=True, exist_ok=True)
(out / 'SOURCE_IDENTITY.json').write_text(json.dumps({'source': expected, 'mainUnchanged': True,
    'mainHashes': before, 'originalTestHashes': original,
    'testHashes': {name: hashlib.sha256((Path('tools/origin-safety')/(name+'.kt')).read_bytes()).hexdigest() for name in names},
    'scope': 'original Android in-app workspace archive + production export/incoming validators; JVM/Robolectric isolated contexts, no device or real API'}, indent=2))
