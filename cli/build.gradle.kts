plugins {
    id("jks.native")
    id("jks.serialization")
}

application {
    mainClass.set("io.jkscli.cli.MainKt")
    applicationDefaultJvmArgs = listOf("--enable-native-access=ALL-UNNAMED")
}

val cliVersionProvider = providers.gradleProperty("jksVersion").orElse("0.1.0-SNAPSHOT")
val generateVersionResource =
    tasks.register("generateVersionResource") {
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
