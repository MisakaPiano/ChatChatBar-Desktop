// Same pinned Robolectric runtime/framework artifacts as the existing scoped test setup.
// Resolve through the normal Gradle cache once instead of uncached per-worker Maven fetches.
val searchSdkVersions = mapOf(
    "14-robolectric-10818077-i7" to "dd5e1d356107e9d99ebf58beb5329debe2849140",
    "15-robolectric-12650502-i7" to "4a72756411af462a4ca89b355b0834799dc8258e"
)
val searchSdkConfigurations = searchSdkVersions.keys.associateWith { version ->
    configurations.create("searchHostSdk" + version.substringBefore('-')) {
        isCanBeConsumed = false
        isCanBeResolved = true
        isTransitive = false
    }.also { dependencies.add(it.name, "org.robolectric:android-all-instrumented:$version") }
}
tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    inputs.files(searchSdkConfigurations.values)
    doFirst {
        val evidence = layout.buildDirectory.dir("search-ui-evidence").get().asFile.apply { mkdirs() }
        val properties = SearchSdkProperties()
        val identities = mutableListOf<String>()
        searchSdkConfigurations.forEach { (version, configuration) ->
            val file = configuration.singleFile
            val digest = MessageDigest.getInstance("SHA-1")
            file.inputStream().buffered().use { input ->
                val buffer = ByteArray(65536)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
            }
            val sha1 = digest.digest().joinToString("") { "%02x".format(it) }
            check(sha1 == searchSdkVersions.getValue(version)) { "Pinned Robolectric SDK identity mismatch" }
            properties.setProperty("org.robolectric:android-all-instrumented:$version", file.absolutePath)
            identities += "$version\t${file.name}\t$sha1\t${file.length()}"
        }
        val mapping = evidence.resolve("robolectric-deps.properties")
        mapping.outputStream().use { properties.store(it, "Pinned and content-verified host dependencies only") }
        evidence.resolve("SDK_IDENTITY.txt").writeText(identities.joinToString("\n"))
        systemProperty("robolectric-deps.properties", mapping.absolutePath)
        systemProperty("robolectric.offline", "true")
    }
}
