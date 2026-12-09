from pathlib import Path
import sys,subprocess,json,hashlib,shutil
expected=sys.argv[1]
assert subprocess.check_output(['git','rev-parse','HEAD'],text=True).strip()==expected
before={str(p):hashlib.sha256(p.read_bytes()).hexdigest() for p in Path('app/app/src/main').rglob('*.kt')}
build=Path('app/app/build.gradle.kts');s=build.read_text()
s='import java.util.Properties as SearchSdkProperties\n'+s
s=s.replace('android {','android {\n    testOptions { unitTests.isIncludeAndroidResources = true }',1)
s+='\ndependencies { testImplementation(libs.androidx.compose.ui.test.junit4); testImplementation(libs.androidx.test.core) }\n'
s+='tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach { maxHeapSize = "2g"; testLogging { events("failed", "skipped"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL } }\n'
s+=Path('tools/chat-search-review/host-sdk-config.gradle.kts').read_text();build.write_text(s)
screen=Path('app/app/src/main/java/com/example/chatbar/ui/chat/ChatScreen.kt').read_text()
imeEffect=screen.index('    LaunchedEffect(imeBottomPx, initialScrollDone, searchNavigationActive)')
imeLine=screen[:screen.index('withFrameNanos { }',imeEffect)].count('\n')+1
with build.open('a') as f:f.write('\ntasks.withType<org.gradle.api.tasks.testing.Test>().configureEach { systemProperty("reviewImeLine", "'+str(imeLine)+'") }\n')
for name,package in [('ChatSearchReviewScopeTest.kt','domain/chat'),('ChatSearchReviewHostUiTest.kt','validation')]:
 dest=Path('app/app/src/test/java/com/example/chatbar')/package/name;dest.parent.mkdir(parents=True,exist_ok=True);shutil.copyfile('tools/chat-search-review/'+name,dest)
assert all(hashlib.sha256(Path(p).read_bytes()).hexdigest()==h for p,h in before.items())
out=Path('app/app/build/search-ui-evidence');out.mkdir(parents=True,exist_ok=True)
(out/'REVIEW_SOURCE_IDENTITY.json').write_text(json.dumps({'product':expected,'mainUnchanged':True,'mainHashes':before,'actualImeFrameSourceLine':imeLine},indent=2))

dest=Path("app/app/src/test/java/com/example/chatbar/validation/SelectionAtomicityReviewTest.kt")
assert not dest.exists();shutil.copyfile("tools/chat-search-review/SelectionAtomicityReviewTest.kt",dest)
with build.open("a") as f:f.write('\ntasks.withType<org.gradle.api.tasks.testing.Test>().configureEach { val part = providers.gradleProperty("reviewCase").orElse("preflight").get(); reports.junitXml.outputLocation.set(layout.buildDirectory.dir("bounded-reports/" + part + "/xml")); reports.html.outputLocation.set(layout.buildDirectory.dir("bounded-reports/" + part + "/html")); testLogging { events("started", "passed", "failed", "skipped") } }\n')
