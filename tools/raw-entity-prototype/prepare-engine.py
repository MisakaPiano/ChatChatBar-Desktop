from pathlib import Path
import subprocess,hashlib,json,shutil
base="1848abb7596cc1cfd31010334b8b274da0859d13"
assert subprocess.check_output(["git","rev-parse","HEAD"],text=True).strip()==base
before={str(p):hashlib.sha256(p.read_bytes()).hexdigest() for p in Path("app/app/src/main").rglob("*.kt")}
inputs={}
for name in ["PreservedEntityJson.kt","PreservedEntityJsonTest.kt"]:
 src=Path("tools/raw-entity-prototype")/name
 dst=Path("app/app/src/test/java/com/example/chatbar/data/local")/name
 assert not dst.exists();dst.parent.mkdir(parents=True,exist_ok=True);shutil.copyfile(src,dst)
 inputs[name]=hashlib.sha256(dst.read_bytes()).hexdigest()
with Path("app/app/build.gradle.kts").open("a") as f:f.write('\ntasks.withType<org.gradle.api.tasks.testing.Test>().configureEach { maxHeapSize = "2g"; testLogging { events("started", "passed", "failed", "skipped"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL } }\n')
assert all(hashlib.sha256(Path(p).read_bytes()).hexdigest()==h for p,h in before.items())
out=Path("app/app/build/raw-prototype-evidence");out.mkdir(parents=True,exist_ok=True)
(out/"SOURCE_IDENTITY.json").write_text(json.dumps({"productBaseline":base,"prototypeInTestSourceOnly":True,"mainUnchanged":True,"mainHashes":before,"prototypeInputs":inputs,"repositoryBehaviorNotChanged":True},indent=2))
