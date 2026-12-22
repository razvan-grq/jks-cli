plugins {
    id("jnks.native")
    id("jnks.serialization")
}

// RELEASE-03: like release tags, a build is read-only unless the full edition is asked for.
val jnksEditionProvider = providers.gradleProperty("jnksEdition").orElse("readonly")

application {
    mainClass.set(
        jnksEditionProvider.map { edition ->
            when (edition.lowercase()) {
                "readonly", "ro" -> "io.jnkscli.cli.ReadOnlyMainKt"
                "all", "full" -> "io.jnkscli.cli.MainKt"
                else -> error("Unsupported jnksEdition '$edition' (expected 'readonly' or 'all')")
            }
        },
    )
    applicationDefaultJvmArgs = listOf("--enable-native-access=ALL-UNNAMED")
}

val cliVersionProvider = providers.gradleProperty("jnksVersion")
val generateVersionResource =
    tasks.register("generateVersionResource") {
        group = "build"
        description = "Generates jnks-version.properties embedded into the CLI for --version output."
        val versionValue = cliVersionProvider
        val outDir = layout.buildDirectory.dir("generated/jnks-version")
        inputs.property("jnksVersion", versionValue)
        outputs.dir(outDir)
        doLast {
            val dir = outDir.get().asFile
            dir.mkdirs()
            dir.resolve("jnks-version.properties").writeText("version=${versionValue.get()}\n")
        }
    }

// CLI-05: `jnks skill` prints the repository's SKILL.md, so the binary always carries its own version of it.
tasks.named<ProcessResources>("processResources") {
    from(isolated.rootProject.projectDirectory.file("SKILL.md")) {
        rename { "jnks-skill.md" }
    }
}

sourceSets.named("main") {
    resources.srcDir(generateVersionResource.map { layout.buildDirectory.dir("generated/jnks-version").get() })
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
