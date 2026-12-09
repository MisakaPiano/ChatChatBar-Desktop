from pathlib import Path
import json,hashlib,subprocess,shutil
expected="e11d8eb078a745e85a428dc342e991b0f967066e"
assert subprocess.check_output(["git","rev-parse","HEAD"],text=True).strip()==expected
root=Path(".");sources=list(Path("app/app/src/main").rglob("*.kt"));before={str(p):hashlib.sha256(p.read_bytes()).hexdigest() for p in sources}
build=Path("app/app/build.gradle.kts");s=build.read_text();assert "android {" in s
s = "import java.util.Properties as SearchSdkProperties\n" + s
s=s.replace("android {", "android {\n    testOptions { unitTests.isIncludeAndroidResources = true }", 1)
s += "\ndependencies { testImplementation(libs.androidx.compose.ui.test.junit4); testImplementation(libs.androidx.test.core) }\n"
s += 'tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach { maxHeapSize = "2g"; systemProperty("robolectric.dependency.repo.url", "https://repo.maven.apache.org/maven2"); testLogging { events("failed", "skipped"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL } }\n'
s += Path("tools/chat-search-host-ui/host-sdk-config.gradle.kts").read_text()
build.write_text(s)
dest=Path("app/app/src/test/java/com/example/chatbar/validation/ChatSearchEntryHostUiTest.kt");dest.parent.mkdir(parents=True,exist_ok=True);shutil.copyfile("tools/chat-search-host-ui/ChatSearchEntryHostUiTest.kt",dest)
assert all(hashlib.sha256(Path(p).read_bytes()).hexdigest()==h for p,h in before.items())
out=Path("app/app/build/search-ui-evidence");out.mkdir(parents=True,exist_ok=True)
(out/"HARNESS_IDENTITY.json").write_text(json.dumps({"productSource":expected,"mainKotlinSourceUnchanged":True,"mainKotlinSHA256":before,"harnessSHA256":hashlib.sha256(dest.read_bytes()).hexdigest(),"modifications":"test-only dependency/resource configuration and injected JVM test class; no emulator or image","framework":"Robolectric 4.14.1 native graphics; API28 default, IME-only method API34; not an actual phone or emulator","appSetup":"real dependency constructors, bootstrap not run, community readiness stays false, synthetic fixtures only","routing":"actual HomeScreen onNavigate arguments connected to actual ChatScreen, no Nav3 backstack lifecycle assertion","controlledInputs":"real page/scroll mutexes, observed real list state, VM streaming flow, dispatched host IME insets and held original frame continuation; no real generation or hardware keyboard"},indent=2))
print("Prepared exact-production host UI validation")
