plugins {
    id("jks.native")
    id("jks.serialization")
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

tasks.named("check") {
    dependsOn(testing.suites.named("integrationTest"))
}
