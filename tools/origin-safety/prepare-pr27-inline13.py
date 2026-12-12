from pathlib import Path
import subprocess,hashlib,json,sys,shutil
expected=sys.argv[1]
assert subprocess.check_output(['git','rev-parse','HEAD'],text=True).strip()==expected
hashes=lambda root:{str(p):hashlib.sha256(p.read_bytes()).hexdigest() for p in Path(root).rglob('*.kt')}
main=hashes('app/app/src/main');original=hashes('app/app/src/test')
assert all(Path(p).read_bytes()==subprocess.check_output(['git','show',expected+':'+p]) for p in main)
assert all(Path(p).read_bytes()==subprocess.check_output(['git','show',expected+':'+p]) for p in original)
OVERLAY={'app/app/src/test/java/com/example/chatbar/domain/card/WorldBookPackageInlineDependencyEntryTest.kt': '2a894eb49f9344b7faf0e326733825647f015b20adaa41aa3b95213ed1de92d3', 'app/app/src/test/java/com/example/chatbar/domain/card/WorldBookPackageInlinePolicyTest.kt': 'e3d4602b9b36065bb525c38ac3771ce706f6b1891b05f5d0ccfc29e383a26269', 'app/app/src/test/java/com/example/chatbar/domain/card/WorldBookPackageVersionRoundTripTest.kt': 'c681374984f2588af60aea0c19f861fd4f651fa5c33f52c59631f87b00c98773'}
for path,digest in OVERLAY.items():
    src=Path('tools/origin-safety/inline13')/Path(path).name
    assert hashlib.sha256(src.read_bytes()).hexdigest()==digest
    dst=Path(path);dst.parent.mkdir(parents=True,exist_ok=True);shutil.copyfile(src,dst)
after=hashes('app/app/src/test')
assert set(after)==set(original)|set(OVERLAY)
assert all(after[p]==h for p,h in original.items() if p not in OVERLAY)
assert all(after[p]==h for p,h in OVERLAY.items())
out=Path('app/app/build/origin-safety-evidence');out.mkdir(parents=True,exist_ok=True)
(out/'SOURCE_IDENTITY.json').write_text(json.dumps({'source':expected,'mainUnchanged':True,'mainHashes':main,'originalTestHashes':original,'testHashes':after,'explicitOverlay':OVERLAY,'mainTree':subprocess.check_output(['git','rev-parse',expected+':app/app/src/main'],text=True).strip(),'originalTestTree':subprocess.check_output(['git','rev-parse',expected+':app/app/src/test'],text=True).strip(),'filters':sys.argv[2],'scope':'PR27 inline/explicit package identity/version only; identical13 synthetic host cases on fixed old/new source, no real API/device'},indent=2))
with Path('app/app/build.gradle.kts').open('a') as f:
 f.write('\ntasks.withType<org.gradle.api.tasks.testing.Test>().configureEach { maxHeapSize = "2g"; systemProperty("robolectric.dependency.repo.url", "https://repo.maven.apache.org/maven2"); testLogging { events("started", "passed", "failed", "skipped"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL } }\n')
_cfg=Path("app/app/build.gradle.kts")
_cfg.write_text("import java.security.MessageDigest as DraftSdkDigest\nimport java.util.Properties as DraftSdkProperties\n" + _cfg.read_text())
with _cfg.open("a") as f:
 f.write('\n// Test control only: unchanged SDK28 execution + target-resource SDK35.\nval draftSdkVersions = mapOf(\n    "9-robolectric-4913185-2-i7" to "62774277200aae1785bba84232aec389dc7a0953",\n    "14-robolectric-10818077-i7" to "dd5e1d356107e9d99ebf58beb5329debe2849140",\n    "15-robolectric-12650502-i7" to "4a72756411af462a4ca89b355b0834799dc8258e"\n)\nval draftSdkConfigurations = draftSdkVersions.keys.associateWith { version ->\n    configurations.create("draftHostSdk" + version.substringBefore(\'-\')) {\n        isCanBeConsumed = false\n        isCanBeResolved = true\n        isTransitive = false\n    }.also { dependencies.add(it.name, "org.robolectric:android-all-instrumented:$version") }\n}\ntasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {\n    inputs.files(draftSdkConfigurations.values)\n    doFirst {\n        val output = layout.buildDirectory.dir("origin-safety-evidence").get().asFile.apply { mkdirs() }\n        val mapping = output.resolve("sdk.properties")\n        val properties = DraftSdkProperties()\n        val identities = mutableListOf<String>()\n        draftSdkConfigurations.forEach { (version, configuration) ->\n            val file = configuration.singleFile\n            val digest = DraftSdkDigest.getInstance("SHA-1")\n            file.inputStream().buffered().use { input ->\n                val buffer = ByteArray(65536)\n                while (true) {\n                    val count = input.read(buffer)\n                    if (count < 0) break\n                    digest.update(buffer, 0, count)\n                }\n            }\n            val sha1 = digest.digest().joinToString("") { "%02x".format(it) }\n            check(sha1 == draftSdkVersions.getValue(version)) { "Runtime SDK identity mismatch" }\n            properties.setProperty("org.robolectric:android-all-instrumented:$version", file.absolutePath)\n            identities += "${file.name}\\t${file.length()}\\t$sha1"\n        }\n        mapping.outputStream().use { properties.store(it, "Identical existing SDKs through Gradle cache") }\n        output.resolve("SDK_IDENTITY.txt").writeText(identities.joinToString("\\n"))\n        systemProperty("robolectric-deps.properties", mapping.absolutePath)\n    }\n}\n')

assert hashes('app/app/src/main')==main
assert hashes('app/app/src/test')==after
