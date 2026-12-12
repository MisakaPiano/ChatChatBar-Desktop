from pathlib import Path
import subprocess,hashlib,shutil,json,sys
expected=sys.argv[1]
assert subprocess.check_output(['git','rev-parse','HEAD'],text=True).strip()==expected
originalTests={str(p):hashlib.sha256(p.read_bytes()).hexdigest() for p in Path('app/app/src/test').rglob('*') if p.is_file()}
before={str(p):hashlib.sha256(p.read_bytes()).hexdigest() for p in Path('app/app/src/main').rglob('*.kt')}
import re
qualified = sorted(set(re.findall(r'--tests\s+(com\.example\.chatbar\.[A-Za-z0-9_.]+)', sys.argv[2])))
qualified = sorted(set('.'.join(parts[:next(i for i, part in enumerate(parts) if part[0].isupper()) + 1]) for parts in (name.split('.') for name in qualified)))
assert qualified, sys.argv[2]
tests={name.rsplit('.',1)[1]:name.removeprefix('com.example.chatbar.').rsplit('.',1)[0].replace('.','/') for name in qualified}
originalTestHashes={}
for name,package in tests.items():
 src=Path('tools/origin-safety')/(name+'.kt');dst=Path('app/app/src/test/java/com/example/chatbar')/package/(name+'.kt')
 dst.parent.mkdir(parents=True,exist_ok=True)
 if dst.exists(): originalTestHashes[str(dst)]=hashlib.sha256(dst.read_bytes()).hexdigest()
 shutil.copyfile(src,dst)
with Path('app/app/build.gradle.kts').open('a') as f:
 f.write('\ntasks.withType<org.gradle.api.tasks.testing.Test>().configureEach { maxHeapSize = "2g"; systemProperty("robolectric.dependency.repo.url", "https://repo.maven.apache.org/maven2"); testLogging { events("started", "passed", "failed", "skipped"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL } }\n')
assert all(hashlib.sha256(Path(p).read_bytes()).hexdigest()==h for p,h in before.items())
out=Path('app/app/build/origin-safety-evidence');out.mkdir(parents=True,exist_ok=True)
(out/'SOURCE_IDENTITY.json').write_text(json.dumps({'source':expected,'mainUnchanged':True,'mainHashes':before,'originalTestHashes':originalTestHashes,'testHashes':{name:hashlib.sha256((Path('tools/origin-safety')/(name+'.kt')).read_bytes()).hexdigest() for name in tests},'scope':'R07 COLD02 ordinary API draft witness and normal controls; synthetic host only, no UI/device/API claim'},indent=2))

_cfg=Path("app/app/build.gradle.kts")
_cfg.write_text("import java.security.MessageDigest as DraftSdkDigest\nimport java.util.Properties as DraftSdkProperties\n" + _cfg.read_text())
with _cfg.open("a") as f:
 f.write('\n// Test control only: unchanged SDK28 execution + target-resource SDK35.\nval draftSdkVersions = mapOf(\n    "9-robolectric-4913185-2-i7" to "62774277200aae1785bba84232aec389dc7a0953",\n    "14-robolectric-10818077-i7" to "dd5e1d356107e9d99ebf58beb5329debe2849140",\n    "15-robolectric-12650502-i7" to "4a72756411af462a4ca89b355b0834799dc8258e"\n)\nval draftSdkConfigurations = draftSdkVersions.keys.associateWith { version ->\n    configurations.create("draftHostSdk" + version.substringBefore(\'-\')) {\n        isCanBeConsumed = false\n        isCanBeResolved = true\n        isTransitive = false\n    }.also { dependencies.add(it.name, "org.robolectric:android-all-instrumented:$version") }\n}\ntasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {\n    inputs.files(draftSdkConfigurations.values)\n    doFirst {\n        val output = layout.buildDirectory.dir("origin-safety-evidence").get().asFile.apply { mkdirs() }\n        val mapping = output.resolve("sdk.properties")\n        val properties = DraftSdkProperties()\n        val identities = mutableListOf<String>()\n        draftSdkConfigurations.forEach { (version, configuration) ->\n            val file = configuration.singleFile\n            val digest = DraftSdkDigest.getInstance("SHA-1")\n            file.inputStream().buffered().use { input ->\n                val buffer = ByteArray(65536)\n                while (true) {\n                    val count = input.read(buffer)\n                    if (count < 0) break\n                    digest.update(buffer, 0, count)\n                }\n            }\n            val sha1 = digest.digest().joinToString("") { "%02x".format(it) }\n            check(sha1 == draftSdkVersions.getValue(version)) { "Runtime SDK identity mismatch" }\n            properties.setProperty("org.robolectric:android-all-instrumented:$version", file.absolutePath)\n            identities += "${file.name}\\t${file.length()}\\t$sha1"\n        }\n        mapping.outputStream().use { properties.store(it, "Identical existing SDKs through Gradle cache") }\n        output.resolve("SDK_IDENTITY.txt").writeText(identities.joinToString("\\n"))\n        systemProperty("robolectric-deps.properties", mapping.absolutePath)\n    }\n}\n')

# Observation-only input: read-only watcher on this test's temporary directory.
_observer = Path('tools/origin-safety/r01-read-observer.py').resolve()
assert _observer.is_file()
with Path('app/app/build.gradle.kts').open('a') as f:
    f.write('\ntasks.withType<org.gradle.api.tasks.testing.Test>().configureEach { systemProperty("r01.observerScript", ' + json.dumps(str(_observer)) + ') }\n')
(out/'OBSERVER_IDENTITY.json').write_text(json.dumps({'path':str(_observer),'sha256':hashlib.sha256(_observer.read_bytes()).hexdigest(),'notAndroidFileObserver':True,'readOnlySyntheticDirectory':True,'noTimingOracle':True},indent=2))

# Test-control identity: preserve the candidate's entire original test tree;
# the single added frozen synthetic class is the only permitted overlay.
assert all(hashlib.sha256(Path(p).read_bytes()).hexdigest()==h for p,h in originalTests.items())
overlay=Path('app/app/src/test/java/com/example/chatbar/data/repository/R07DocumentColdWitnessHostTest.kt')
assert overlay.is_file()
assert set(str(p) for p in Path('app/app/src/test').rglob('*') if p.is_file()) == set(originalTests) | {str(overlay)}
(out/'TEST_TREE_IDENTITY.json').write_text(json.dumps({
    'source':expected,
    'productionTree':subprocess.check_output(['git','rev-parse',expected+':app/app/src/main'],text=True).strip(),
    'originalTestTree':subprocess.check_output(['git','rev-parse',expected+':app/app/src/test'],text=True).strip(),
    'originalTestFiles':originalTests,'allOriginalTestsUnchanged':True,
    'onlyAddedTest':str(overlay),'addedTestSHA256':hashlib.sha256(overlay.read_bytes()).hexdigest(),
    'qualification':'Production is exact fixed source; original test tree is exact plus this explicit synthetic test overlay. No assertion that the added test was in the product commit.'
},indent=2))
