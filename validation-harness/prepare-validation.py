from pathlib import Path
import subprocess,json,hashlib
old='187b62cd2d36036c4f579767d84f07dfbd2ff89b'
head=json.loads(Path('validation-input.json').read_text())['candidate']
assert subprocess.check_output(['git','rev-parse','HEAD'],text=True).strip() in (old,head)
src=Path('app/app/src/test/java/com/example/chatbar/domain/card')
(src/'SpeakerMigrationIsolationTest.kt').write_bytes(Path('validation-harness/SpeakerMigrationIsolationTest.kt').read_bytes())
b=Path('app/app/build.gradle.kts');s=b.read_text();s+='\ntasks.withType<org.gradle.api.tasks.testing.Test>().configureEach { maxHeapSize = "2g"; testLogging { events("failed", "skipped"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL } }\n';b.write_text(s)
out=Path('app/app/build/speaker-isolation-evidence');out.mkdir(parents=True,exist_ok=True)
(out/'SOURCE.json').write_text(json.dumps({'source':subprocess.check_output(['git','rev-parse','HEAD'],text=True).strip(),'candidate':head,'old':old,'testSHA256':hashlib.sha256((src/'SpeakerMigrationIsolationTest.kt').read_bytes()).hexdigest(),'kind':'real repository/storage/migration/restore-journal synthetic host tests; not APK or device'},indent=2))
