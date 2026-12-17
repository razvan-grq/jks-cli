plugins {
    id("jks.native")
}

application {
    mainClass.set("io.jkscli.cli.MainKt")
}

dependencies {
    implementation(projects.core.model)
    implementation(projects.core.io)
    implementation(projects.core.config)
    implementation(projects.jenkins)
    implementation(projects.os)
    implementation(libs.clikt)
    runtimeOnly(libs.slf4j.nop)

    testImplementation(testFixtures(projects.jenkins))
}

@Suppress("UnstableApiUsage")
testing {
    suites {
        register<JvmTestSuite>("integrationTest") {
            dependencies {
                implementation(project())
            }
        }
    }
}
