from pathlib import Path
p = Path("app/app/build.gradle.kts")
p.write_text("import java.security.MessageDigest as DraftSdkDigest\nimport java.util.Properties as DraftSdkProperties\n" + p.read_text())
with p.open("a") as f:
    f.write(Path("tools/origin-safety/host-sdk.gradle.kts").read_text())
