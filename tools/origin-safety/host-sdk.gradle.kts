
// Test control only: existing SDK34 execution + target-resource SDK35.
val draftSdkVersions = mapOf(
    "14-robolectric-10818077-i7" to "dd5e1d356107e9d99ebf58beb5329debe2849140",
    "15-robolectric-12650502-i7" to "4a72756411af462a4ca89b355b0834799dc8258e"
)
val draftSdkConfigurations = draftSdkVersions.keys.associateWith { version ->
    configurations.create("draftHostSdk" + version.substringBefore('-')) {
        isCanBeConsumed = false
        isCanBeResolved = true
        isTransitive = false
    }.also { dependencies.add(it.name, "org.robolectric:android-all-instrumented:$version") }
}
tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    inputs.files(draftSdkConfigurations.values)
    doFirst {
        val output = layout.buildDirectory.dir("origin-safety-evidence").get().asFile.apply { mkdirs() }
        val mapping = output.resolve("sdk.properties")
        val properties = DraftSdkProperties()
        val identities = mutableListOf<String>()
        draftSdkConfigurations.forEach { (version, configuration) ->
            val file = configuration.singleFile
            val digest = DraftSdkDigest.getInstance("SHA-1")
            file.inputStream().buffered().use { input ->
                val buffer = ByteArray(65536)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
            }
            val sha1 = digest.digest().joinToString("") { "%02x".format(it) }
            check(sha1 == draftSdkVersions.getValue(version)) { "Runtime SDK identity mismatch" }
            properties.setProperty("org.robolectric:android-all-instrumented:$version", file.absolutePath)
            identities += "${file.name}\t${file.length()}\t$sha1"
        }
        mapping.outputStream().use { properties.store(it, "Identical existing SDKs through Gradle cache") }
        output.resolve("SDK_IDENTITY.txt").writeText(identities.joinToString("\n"))
        systemProperty("robolectric-deps.properties", mapping.absolutePath)
    }
}
