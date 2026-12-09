from pathlib import Path
import subprocess,hashlib,shutil,sys,json
expected=sys.argv[1]
assert subprocess.check_output(["git","rev-parse","HEAD"],text=True).strip()==expected
before={str(p):hashlib.sha256(p.read_bytes()).hexdigest() for p in Path("app/app/src/main").rglob("*.kt")}
root=Path("tools/preset-selection")
targets={root/"PresetDependencySelectionTest.kt":Path("app/app/src/test/java/com/example/chatbar/domain/card/PresetDependencySelectionTest.kt")}
for p in (root/"assets").rglob("*.json"):targets[p]=Path("app/app/src/test/resources/pr27")/p.relative_to(root/"assets")
for src,dst in targets.items():
 if dst.exists():assert dst.read_bytes()==src.read_bytes()
 else:dst.parent.mkdir(parents=True,exist_ok=True);shutil.copyfile(src,dst)
with Path("app/app/build.gradle.kts").open("a") as f:f.write('\ntasks.withType<org.gradle.api.tasks.testing.Test>().configureEach { maxHeapSize = "2g"; systemProperty("robolectric.dependency.repo.url", "https://repo.maven.apache.org/maven2"); testLogging { events("started", "passed", "failed", "skipped"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL } }\n')
out=Path("app/app/build/preset-selection-evidence");out.mkdir(parents=True,exist_ok=True)
assert all(hashlib.sha256(Path(p).read_bytes()).hexdigest()==h for p,h in before.items())
(out/"SOURCE_IDENTITY.json").write_text(json.dumps({"source":expected,"mainUnchanged":True,"mainHashes":before,"tests":{str(dst):hashlib.sha256(dst.read_bytes()).hexdigest() for dst in targets.values()}},indent=2))
