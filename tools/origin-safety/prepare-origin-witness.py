from pathlib import Path
import subprocess,hashlib,shutil,json,sys
expected=sys.argv[1]
assert subprocess.check_output(['git','rev-parse','HEAD'],text=True).strip()==expected
before={str(p):hashlib.sha256(p.read_bytes()).hexdigest() for p in Path('app/app/src/main').rglob('*.kt')}
tests={'WorldBookDraftPostCommitHostTest': 'com.example.chatbar.data.repository', 'WorldBookDraftScreenHostUiTest': 'com.example.chatbar.data.repository', 'WorldBookDraftLifecycleHostTest': 'com.example.chatbar.data.repository'}
for name,package in tests.items():
 src=Path('tools/origin-safety')/(name+'.kt');dst=Path('app/app/src/test/java')/package.replace('.','/')/(name+'.kt')
 assert not dst.exists(),str(dst)
 dst.parent.mkdir(parents=True,exist_ok=True);shutil.copyfile(src,dst)
with Path('app/app/build.gradle.kts').open('a') as f:
 f.write('\ndependencies { testImplementation(libs.androidx.compose.ui.test.junit4); testImplementation(libs.androidx.test.core) }\n')
 f.write('\nandroid { testOptions.unitTests.isIncludeAndroidResources = true }\ntasks.withType<org.gradle.api.tasks.testing.Test>().configureEach { maxHeapSize = "2g"; systemProperty("robolectric.dependency.repo.url", "https://repo.maven.apache.org/maven2"); testLogging { events("started", "passed", "failed", "skipped"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL } }\n')
assert all(hashlib.sha256(Path(p).read_bytes()).hexdigest()==h for p,h in before.items())
out=Path('app/app/build/origin-safety-evidence');out.mkdir(parents=True,exist_ok=True)
(out/'SOURCE_IDENTITY.json').write_text(json.dumps({'source':expected,'mainUnchanged':True,'mainHashes':before,'testHashes':{name:hashlib.sha256((Path('tools/origin-safety')/(name+'.kt')).read_bytes()).hexdigest() for name in tests},'scope':'actual raw WorldBook draft repository and ViewModel lifecycle; synthetic host only; no app bootstrap, device or whole-goal claim'},indent=2))

# Test-only pinned dependency: standard Gradle cache instead of repeated uncached Maven requests.
with Path("app/app/build.gradle.kts").open("a") as f:
 f.write('\n// Test control only: cache the identical SDK28 dependency through Gradle.\nval draftSdk28 = configurations.create("draftHostSdk28") {\n    isCanBeConsumed = false\n    isCanBeResolved = true\n    isTransitive = false\n}\ndependencies.add(draftSdk28.name, "org.robolectric:android-all-instrumented:9-robolectric-4913185-2-i7")\ntasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {\n    inputs.files(draftSdk28)\n    doFirst {\n        val file = draftSdk28.singleFile\n        val digest = DraftSdkDigest.getInstance("SHA-1")\n        file.inputStream().buffered().use { input ->\n            val buffer = ByteArray(65536)\n            while (true) {\n                val count = input.read(buffer)\n                if (count < 0) break\n                digest.update(buffer, 0, count)\n            }\n        }\n        val sha1 = digest.digest().joinToString("") { "%02x".format(it) }\n        check(sha1 == "62774277200aae1785bba84232aec389dc7a0953") { "SDK28 identity mismatch" }\n        val output = layout.buildDirectory.dir("origin-safety-evidence").get().asFile.apply { mkdirs() }\n        val mapping = output.resolve("sdk28.properties")\n        val properties = DraftSdkProperties()\n        properties.setProperty("org.robolectric:android-all-instrumented:9-robolectric-4913185-2-i7", file.absolutePath)\n        mapping.outputStream().use { properties.store(it, "Identical SDK28 through existing Gradle cache") }\n        output.resolve("SDK28_IDENTITY.txt").writeText("${file.name}\\t${file.length()}\\t$sha1")\n        systemProperty("robolectric-deps.properties", mapping.absolutePath)\n    }\n}\n' )

_build = Path("app/app/build.gradle.kts")
_build.write_text("import java.security.MessageDigest as DraftSdkDigest\nimport java.util.Properties as DraftSdkProperties\n" + _build.read_text())
