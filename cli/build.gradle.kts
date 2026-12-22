plugins {
    id("jks.native")
    id("jks.serialization")
}

val jksEditionProvider = providers.gradleProperty("jksEdition").orElse("all")

application {
    mainClass.set(
        jksEditionProvider.map { edition ->
            when (edition.lowercase()) {
                "readonly", "ro" -> "io.jkscli.cli.ReadOnlyMainKt"
                "all", "full" -> "io.jkscli.cli.MainKt"
                else -> error("Unsupported jksEdition '$edition' (expected 'readonly' or 'all')")
            }
        },
    )
    applicationDefaultJvmArgs = listOf("--enable-native-access=ALL-UNNAMED")
}

val cliVersionProvider = providers.gradleProperty("jksVersion")
val generateVersionResource =
    tasks.register("generateVersionResource") {
        group = "build"
        description = "Generates jks-version.properties embedded into the CLI for --version output."
        val versionValue = cliVersionProvider
        val outDir = layout.buildDirectory.dir("generated/jks-version")
        inputs.property("jksVersion", versionValue)
        outputs.dir(outDir)
        doLast {
            val dir = outDir.get().asFile
            dir.mkdirs()
            dir.resolve("jks-version.properties").writeText("version=${versionValue.get()}\n")
        }
    }

// CLI-05: `jks skill` prints the repository's SKILL.md, so the binary always carries its own version of it.
tasks.named<ProcessResources>("processResources") {
    from(isolated.rootProject.projectDirectory.file("SKILL.md")) {
        rename { "jks-skill.md" }
    }
}

sourceSets.named("main") {
    resources.srcDir(generateVersionResource.map { layout.buildDirectory.dir("generated/jks-version").get() })
}

dependencies {
    implementation(projects.core.model)
    implementation(projects.core.io)
    implementation(projects.core.config)
    implementation(projects.jenkins)
    implementation(projects.os)
    implementation(libs.clikt)
    implementation(libs.kotlinx.coroutines.core)
    runtimeOnly(libs.slf4j.nop)

    testImplementation(testFixtures(projects.jenkins))
}

@Suppress("UnstableApiUsage")
testing {
    suites {
        register<JvmTestSuite>("integrationTest") {
            dependencies {
                implementation(project())
                implementation(projects.core.model)
                implementation(projects.core.io)
                implementation(projects.core.config)
                implementation(projects.jenkins)
                implementation(projects.os)
                implementation(libs.clikt)
                implementation(testFixtures(projects.jenkins))
            }
        }
    }
}

tasks.withType<Test>().configureEach {
    jvmArgs("--enable-native-access=ALL-UNNAMED")
}

tasks.named("check") {
    dependsOn(testing.suites.named("integrationTest"))
}
