import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.compose.desktop.application.tasks.AbstractJPackageTask
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.security.MessageDigest
import java.util.UUID
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.Classpath
import org.gradle.process.CommandLineArgumentProvider

plugins {
    id("org.jetbrains.kotlin.jvm")
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.kotlin.serialization)
}

val desktopModelCatalogResources = layout.buildDirectory.dir("generated/desktop-model-catalog-resources")
// Desktop release identity is independent of the Android version. This does not publish a release.
val desktopVersion = providers.gradleProperty("desktopVersion").getOrElse("0.1.0-preview.1")
require(desktopVersion.matches(Regex("[0-9]+\\.[0-9]+\\.[0-9]+(?:-[0-9A-Za-z.-]+)?")))
val desktopBuildNumber = providers.gradleProperty("desktopBuildNumber").orNull?.also {
    require(it.matches(Regex("[1-9][0-9]*")) && it.toIntOrNull() != null) { "DESKTOP_BUILD_NUMBER_INVALID" }
}
// Windows compares only three numeric fields; never silently strip Preview identity for installers.
val explicitInstallerVersion = providers.gradleProperty("desktopInstallerVersion")
val desktopInstallerVersion = explicitInstallerVersion.getOrElse(desktopVersion.substringBefore('-'))
fun windowsVersion(value: String): List<Int> {
    require(value.matches(Regex("(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)"))) { "DESKTOP_INSTALLER_VERSION_INVALID" }
    val parts = value.split('.').map { it.toIntOrNull() ?: error("DESKTOP_INSTALLER_VERSION_INVALID") }
    require(parts[0] in 0..255 && parts[1] in 0..255 && parts[2] in 0..65535) { "DESKTOP_INSTALLER_VERSION_RANGE" }
    return parts
}
windowsVersion(desktopInstallerVersion)
val desktopPackagingProfile = providers.gradleProperty("desktopPackagingProfile").getOrElse("desktop")
require(desktopPackagingProfile in setOf("desktop", "synthetic")) { "DESKTOP_PACKAGING_PROFILE_INVALID" }
val desktopNativeName = if (desktopPackagingProfile == "synthetic") "ChatChatBarDesktopSynthetic" else "ChatChatBarDesktop"
// Desktop-owned, stable product identities. Synthetic install/upgrade cannot replace the ordinary product.
val desktopUpgradeUuid = if (desktopPackagingProfile == "synthetic") "58e95fd1-709d-5813-9b5b-f518a4612bae" else "8e4fddbd-141f-5c1d-bfb2-1b48a6e46b81"
val previousInstallerVersion = providers.gradleProperty("desktopPreviousInstallerVersion")
val verifyDesktopInstallerIdentity by tasks.registering {
    group = "verification"
    val receipt = layout.buildDirectory.file("reports/desktop-installer/identity.properties")
    outputs.file(receipt)
    outputs.upToDateWhen { false }
    doLast {
        require(explicitInstallerVersion.isPresent) { "DESKTOP_INSTALLER_VERSION_EXPLICIT_REQUIRED" }
        val current = windowsVersion(desktopInstallerVersion)
        previousInstallerVersion.orNull?.let { previous ->
            val old = windowsVersion(previous)
            val differing = current.zip(old).firstOrNull { it.first != it.second }
            require(differing != null && differing.first > differing.second) { "DESKTOP_INSTALLER_VERSION_NOT_INCREASING" }
        }
        val target = receipt.get().asFile
        target.parentFile.mkdirs()
        target.writeText("version=$desktopVersion\ninstallerVersion=$desktopInstallerVersion\nprofile=$desktopPackagingProfile\npackageName=$desktopNativeName\nupgradeUuid=$desktopUpgradeUuid\npreviousInstallerVersion=${previousInstallerVersion.orNull ?: "UNSPECIFIED"}\n")
        println("DESKTOP_INSTALLER_IDENTITY_VERIFIED")
    }
}
tasks.configureEach {
    if (name in setOf("packageExe", "packageMsi", "packageReleaseExe", "packageReleaseMsi")) dependsOn(verifyDesktopInstallerIdentity)
}
// JDK17 generates recursive installation-directory cleanup and removes old products before
// the rollback transaction. Correct only the generated unsigned MSI; its CAB payload is unchanged.
// Compose1.10.3 reads wixToolsetDir for every Windows jpackage environment, even --type app-image.
// With downloads explicitly disabled, that non-MSI task only needs an empty, owned PATH entry.
val desktopAppImageWithoutWix = System.getProperty("os.name").startsWith("Windows", ignoreCase = true) &&
    providers.gradleProperty("compose.desktop.application.downloadWix").orNull == "false" && System.getenv("WIX_PATH") == null
val desktopAppImageEnvironmentDirectory = layout.buildDirectory.dir("compose/app-image-empty-path")
val prepareDesktopAppImageEnvironment by tasks.registering {
    outputs.dir(desktopAppImageEnvironmentDirectory)
    outputs.upToDateWhen { false }
    doLast {
        val directory = desktopAppImageEnvironmentDirectory.get().asFile.toPath()
        Files.createDirectories(directory)
        Files.list(directory).use { check(it.findAny().isEmpty) { "DESKTOP_APP_IMAGE_ENVIRONMENT_NOT_EMPTY" } }
    }
}
tasks.withType<AbstractJPackageTask>().configureEach {
    if (targetFormat == TargetFormat.AppImage && desktopAppImageWithoutWix) {
        dependsOn(prepareDesktopAppImageEnvironment)
        wixToolsetDir.set(desktopAppImageEnvironmentDirectory)
    }
    if (targetFormat == TargetFormat.Msi) {
        val safetyTool = rootProject.projectDir.parentFile.resolve("tools/desktop/windows/msi_safety.py")
        // WiX3 file APIs reject MAX_PATH-length generated inputs. Keep this task-owned
        // jpackage scratch short instead of suppressing installer validation errors.
        val scratchId = UUID.randomUUID().toString()
        val packageScratch = project.projectDir.resolve("build/jpkg/$scratchId")
        freeArgs.addAll("--verbose", "--temp", packageScratch.absolutePath)
        doFirst {
            check(!packageScratch.exists()) { "DESKTOP_PACKAGE_SCRATCH_ALREADY_EXISTS" }
            Files.createDirectories(packageScratch.parentFile.toPath())
            Files.writeString(packageScratch.parentFile.resolve("$scratchId.owner").toPath(),
                "CCB_DESKTOP_JPACKAGE_SCRATCH\n$desktopPackagingProfile\n", StandardOpenOption.CREATE_NEW)
        }
        inputs.file(safetyTool)
        inputs.file(safetyTool.parentFile.resolve("directory_guard.c"))
        inputs.file(safetyTool.parentFile.resolve("operation_guard.h"))
        inputs.file(safetyTool.parentFile.resolve("build_directory_guard.py"))
        doLast {
            val artifact = destinationDir.get().asFile.resolve("$desktopNativeName-$desktopInstallerVersion.msi")
            check(artifact.isFile) { "DESKTOP_MSI_OUTPUT_MISSING" }
            val digest = MessageDigest.getInstance("SHA-256")
            artifact.inputStream().use { source ->
                val buffer = ByteArray(65536)
                while (true) { val count = source.read(buffer); if (count < 0) break; digest.update(buffer, 0, count) }
            }
            val hash = digest.digest().joinToString("") { "%02x".format(it) }
            val retained = layout.buildDirectory.dir("reports/windows-installer-safety/$name-${UUID.randomUUID()}").get().asFile
            check(retained.mkdirs())
            val raw = retained.resolve("original-jpackage-output.msi")
            Files.move(artifact.toPath(), raw.toPath())
            // A failed correction leaves no apparently deliverable unsafe MSI in the output folder.
            val result = providers.exec {
                commandLine("python", "-I", safetyTool.absolutePath, "--msi", raw.absolutePath, "--workspace", retained.resolve("verified").absolutePath,
                    "--expected-sha256", hash, "--profile", desktopPackagingProfile, "--output", artifact.absolutePath)
            }.standardOutput.asText.get()
            logger.lifecycle(result.trim())
        }
    }
}
val desktopBuildResources = layout.buildDirectory.dir("generated/desktop-build-resources")
val desktopCommit = providers.exec {
    commandLine("git", "-C", rootProject.projectDir.parentFile.absolutePath, "rev-parse", "HEAD")
}.standardOutput.asText.map { it.trim() }
abstract class WriteDesktopBuildIdentity : DefaultTask() {
    @get:Input abstract val appVersion: Property<String>
    @get:Input abstract val sourceCommit: Property<String>
    @get:Input abstract val installerVersion: Property<String>
    @get:Input abstract val installerVersionAssigned: Property<Boolean>
    @get:Input abstract val packagingProfile: Property<String>
    @get:InputFiles @get:PathSensitive(PathSensitivity.NONE)
    abstract val promptSources: ConfigurableFileCollection
    @get:OutputDirectory abstract val identityDirectory: DirectoryProperty

    @TaskAction
    fun writeIdentity() {
        val directory = identityDirectory.get().asFile.apply { mkdirs() }
        val sources = promptSources.files.sortedBy { it.name }
        check(sources.isNotEmpty() && sources.map { it.name }.distinct().size == sources.size)
        val promptHash = MessageDigest.getInstance("SHA-256")
        sources.forEach { file ->
            promptHash.update(file.name.toByteArray(Charsets.UTF_8)); promptHash.update(0.toByte())
            promptHash.update(file.readText(Charsets.UTF_8).replace("\r\n", "\n").toByteArray(Charsets.UTF_8))
            promptHash.update(0.toByte())
        }
        val promptSha = promptHash.digest().joinToString("") { "%02x".format(it) }
        directory.resolve("desktop-build.properties").writeText("version=${appVersion.get()}\ncommit=${sourceCommit.get()}\ninstallerVersion=${installerVersion.get()}\ninstallerVersionAssigned=${installerVersionAssigned.get()}\npackagingProfile=${packagingProfile.get()}\n")
        // Installer identity has an exact separate contract; template evidence must not extend it.
        directory.resolve("desktop-prompt-source.properties").writeText("promptSourceSha256=$promptSha\n")
    }
}
val writeDesktopBuildIdentity by tasks.registering(WriteDesktopBuildIdentity::class) {
    appVersion.set(desktopVersion)
    sourceCommit.set(desktopCommit)
    installerVersion.set(desktopInstallerVersion)
    installerVersionAssigned.set(explicitInstallerVersion.isPresent)
    packagingProfile.set(desktopPackagingProfile)
    promptSources.from(project(":sharedCore").fileTree("src/main/kotlin/com/example/chatbar/domain/prompt") {
        include("*.kt")
    }, rootProject.file("app/src/main/java/com/example/chatbar/domain/prompt/PromptTemplates.kt"))
    identityDirectory.set(desktopBuildResources)
}
val syncDesktopModelCatalogResources by tasks.registering(Copy::class) {
    from(rootProject.projectDir.resolve("app/src/main/assets")) {
        include("presets/manifest.json")
        include("presets/models/**")
        include("presets/formats/**")
        include("presets/characters/**")
        include("presets/world_books/**")
        include("presets/novelai/**", "danbooru/**", "prompt_dictionary/**", "tag_completion/**", "tokenizers/**")
        include("presets/image_styles/**")
    }
    into(desktopModelCatalogResources.map { it.dir("chatbar-assets") })
}

kotlin {
    jvmToolchain(17)
    sourceSets.getByName("test").kotlin.srcDir(rootProject.file("../tools/lan-sync/fixtures"))
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

sourceSets {
    main {
        resources.srcDir(desktopModelCatalogResources)
        resources.srcDir(desktopBuildResources)
    }
}

tasks.named("processResources") {
    dependsOn(syncDesktopModelCatalogResources)
    dependsOn(writeDesktopBuildIdentity)
}

// Explicit cloud-only candidate resource build; default builds retain the old refusal.
val avifWorkerBuild = providers.gradleProperty("ccbAvifWorkerBuild").orNull.also {
    require(it == null || it == "true" || it == "false")
} == "true"
if (avifWorkerBuild) {
    val mainResources = layout.buildDirectory.dir("generated/avifResources")
    val testResources = layout.buildDirectory.dir("generated/avifTestResources")
    val buildAvifWorker = tasks.register<Exec>("buildAvifWorker") {
        inputs.dir(rootProject.file("../tools/lan-sync/avif-worker"))
        outputs.dir(mainResources); outputs.dir(testResources)
        commandLine("python", rootProject.file("../tools/lan-sync/avif-worker/build_worker.py").absolutePath,
            "--build-root", layout.buildDirectory.dir("nativeAvif").get().asFile.absolutePath,
            "--resources", mainResources.get().asFile.absolutePath,
            "--test-resources", testResources.get().asFile.absolutePath)
    }
    sourceSets.main.get().resources.srcDir(mainResources)
    sourceSets.test.get().resources.srcDir(testResources)
    tasks.named("processResources") { dependsOn(buildAvifWorker) }
    tasks.named("processTestResources") { dependsOn(buildAvifWorker) }
}

abstract class DesktopChildClasspathArguments : CommandLineArgumentProvider {
    @get:Classpath abstract val runtimeClasspath: ConfigurableFileCollection

    override fun asArguments(): Iterable<String> =
        listOf("-Dccb.readonly.classpath=${runtimeClasspath.asPath}")
}

tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    val childArguments = objects.newInstance<DesktopChildClasspathArguments>()
    childArguments.runtimeClasspath.from(classpath)
    jvmArgumentProviders.add(childArguments)
    providers.gradleProperty("desktopTestHeadless").orNull?.let { headless ->
        require(headless == "true" || headless == "false")
        systemProperty("java.awt.headless", headless)
    }
}

// Explicit cloud-only updater argv/public-target probe; never installed or part of normal tests.
tasks.register<JavaExec>("verifyUpdateRuntimeArgv") {
    group = "verification"
    dependsOn("testClasses")
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("com.example.chatbar.desktop.DesktopUpdateRuntimeArgvProbe")
}

// Separate reports preserve the original full-suite result while checking packaged production jars.
tasks.register<org.gradle.api.tasks.testing.Test>("proxyPackagedRoutingTest") {
    group = "verification"
    dependsOn("testClasses", "createDistributable")
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    filter { includeTestsMatching("com.example.chatbar.desktop.DesktopProxyPhysicalRoutingTest") }
    environment("CCB_PROXY_PRODUCTION_IMAGE", layout.buildDirectory.dir("compose/binaries/main/app/$desktopNativeName").get().asFile.absolutePath)
}

// Deliberately not part of check/test/run; this opt-in runner never accepts a credential.
tasks.register<JavaExec>("runNovelAiPhase7Smoke") {
    group = "verification"
    dependsOn("classes")
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("com.example.chatbar.desktop.DesktopNovelAiPhase7Smoke")
    systemProperty("ccb.phase7.liveConfirmed", providers.gradleProperty("phase7LiveConfirmed").getOrElse("false"))
    systemProperty("ccb.phase7.outputRoot", rootProject.projectDir.parentFile.resolve(".phase7-live-data").absolutePath)
    systemProperty("ccb.phase7.smokePrompt", providers.gradleProperty("phase7SmokePrompt").getOrElse(""))
}

// Offline reuse of the already accepted image. Never loads a credential or sends HTTP.
tasks.register<JavaExec>("verifyPhase7LocalFixture") {
    group = "verification"
    dependsOn("testClasses")
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("com.example.chatbar.desktop.DesktopPhase7LocalFixtureCheck")
    args(rootProject.projectDir.parentFile.resolve(".phase7-live-data").absolutePath)
}

dependencies {
    implementation(project(":sharedCore"))
    implementation("com.google.zxing:core:3.5.4")
    implementation(compose.desktop.currentOs)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)
    implementation(libs.sqlite.jdbc)
    implementation(libs.jna)
    implementation(libs.jna.platform)
    implementation(libs.icons.lucide.cmp)
    implementation(libs.commonmark)
    implementation(libs.jsoup)
    implementation("org.apache.pdfbox:pdfbox:3.0.8")
    // D-038: selected official v1.4.5 archive codec uses this exact Tink release.
    implementation("com.google.crypto.tink:tink:1.23.0")
    implementation("com.google.code.gson:gson:2.13.2")
    implementation("com.twelvemonkeys.imageio:imageio-webp:3.15.0")

    testImplementation(kotlin("test"))
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.msgpack.core)
    testImplementation(testFixtures(project(":sharedCore")))
}

// Local manual product acceptance fixture; test classpath only, no real AI transport or credentials.
tasks.register<JavaExec>("runPhase7FinalProductFixture") {
    group = "verification"
    dependsOn("testClasses")
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("com.example.chatbar.desktop.DesktopFinalProductFixture")
}

compose.desktop {
    application {
        mainClass = "com.example.chatbar.desktop.MainKt"
        // Java reads the system-proxy opt-in once at VM startup; keep it app-local.
        jvmArgs("-Dchatbar.desktop.applicationHome=\$ROOTDIR", "-Djava.net.useSystemProxies=true")

        nativeDistributions {
            // The packaged runtime must retain JDBC and native-library support for local tag catalogs.
            modules("java.sql", "jdk.unsupported")
            // Historical MSI tasks remain opt-in. Preview ships packageNsis from this app-image.
            targetFormats(TargetFormat.Msi)
            packageName = desktopNativeName
            packageVersion = desktopInstallerVersion
            description = "ChatChatBar Desktop"
            vendor = "ChatChatBar"
            windows {
                upgradeUuid = desktopUpgradeUuid
                perUserInstall = true
                // Keep programs separate from the default LOCALAPPDATA/ChatChatBarDesktop data root.
                // JDK17's nested per-user path omits intermediate directory cleanup (ICE64).
                // A distinct single-level program folder avoids the data root without bypassing ICE.
                installationPath = "${desktopNativeName}App"
                shortcut = desktopPackagingProfile == "desktop"
                menu = desktopPackagingProfile == "desktop"
                if (desktopPackagingProfile == "desktop") menuGroup = desktopNativeName
                // 256px PNG-in-ICO derived from baseline 5e76a9c mipmap-xxxhdpi/ic_launcher.png.
                iconFile.set(project.file("src/main/resources/brand/ccb.ico"))
            }
        }
    }
}

val updaterSources = rootProject.projectDir.parentFile.resolve("tools/desktop/update")
val updaterInputFiles = fileTree(updaterSources) {
    include("*.py", "*.cs", "artifacts.json", "update-root.json")
    exclude("test_*.py")
}
val updaterSourceKey = providers.provider {
    val digest = MessageDigest.getInstance("SHA-256")
    // Gradle invalidates Exec actions when this recipe changes. Give that recipe a
    // fresh immutable destination too, rather than re-entering an existing runtime.
    digest.update("desktopApp/build.gradle.kts".toByteArray(Charsets.UTF_8))
    digest.update(project.buildFile.readBytes())
    updaterInputFiles.files.sortedBy { it.name }.forEach { file ->
        digest.update(file.name.toByteArray(Charsets.UTF_8)); digest.update(file.readBytes())
    }
    digest.digest().joinToString("") { "%02x".format(it) }.take(20)
}
val updaterRuntimeDirectory = layout.buildDirectory.dir(updaterSourceKey.map { "desktop-updater/$it" })
val prepareDesktopUpdater by tasks.registering(Exec::class) {
    group = "distribution"
    inputs.file(project.buildFile)
    inputs.files(updaterInputFiles)
    outputs.dir(updaterRuntimeDirectory)
    doFirst {
        commandLine("python", updaterSources.resolve("prepare_runtime.py").absolutePath,
            "--destination", updaterRuntimeDirectory.get().asFile.absolutePath,
            "--artifact-cache", layout.buildDirectory.dir("updater-artifact-cache").get().asFile.absolutePath, "--download")
    }
}
val attachDesktopUpdater by tasks.registering(Exec::class) {
    group = "distribution"
    dependsOn("createDistributable", prepareDesktopUpdater)
    doFirst {
        val command = mutableListOf("python", updaterSources.resolve("attach_runtime.py").absolutePath,
            "--image", layout.buildDirectory.dir("compose/binaries/main/app/$desktopNativeName").get().asFile.absolutePath,
            "--runtime", updaterRuntimeDirectory.get().asFile.absolutePath,
            "--root", updaterSources.resolve("update-root.json").absolutePath,
            "--version", desktopVersion, "--commit", desktopCommit.get())
        desktopBuildNumber?.let { command += listOf("--build-number", it) }
        commandLine(command)
    }
}

tasks.register<Exec>("packageNsis") {
    group = "distribution"
    description = "Build the current-user NSIS installer from an audited app-image"
    dependsOn(verifyDesktopInstallerIdentity, attachDesktopUpdater)
    doFirst {
        val compiler = providers.gradleProperty("desktopNsisCompiler").orNull
            ?: error("Supply -PdesktopNsisCompiler=<makensis.exe>")
        val output = providers.gradleProperty("desktopNsisOutput").orNull
            ?: error("Supply a new -PdesktopNsisOutput=<directory>")
        check(desktopPackagingProfile == "desktop") { "NSIS uses the ordinary app-image; installer test identity is independent" }
        val command = mutableListOf("python", rootProject.projectDir.parentFile.resolve("tools/desktop/nsis/build_installer.py").absolutePath,
            "--image", layout.buildDirectory.dir("compose/binaries/main/app/$desktopNativeName").get().asFile.absolutePath,
            "--output", output, "--version", desktopVersion, "--commit", desktopCommit.get(),
            "--installer-version", desktopInstallerVersion,
            "--profile", providers.gradleProperty("desktopNsisProfile").getOrElse("desktop"), "--makensis", compiler)
        desktopBuildNumber?.let { command += listOf("--build-number", it) }
        commandLine(command)
    }
}
