import org.gradle.api.artifacts.VersionCatalogsExtension
import org.gradle.api.plugins.jvm.JvmTestSuite
import org.gradle.kotlin.dsl.getByType
import org.gradle.kotlin.dsl.withType

plugins {
    `jvm-test-suite`
    jacoco
    id("org.jetbrains.kotlin.jvm")
}

group = "io.jkscli"
version = "0.1.0-SNAPSHOT"

val libs = extensions.getByType<VersionCatalogsExtension>().named("libs")
val jdkVersion = libs.findVersion("jdk").get().requiredVersion.toInt()

kotlin {
    jvmToolchain(jdkVersion)
}

@Suppress("UnstableApiUsage")
testing {
    suites {
        withType<JvmTestSuite>().configureEach {
            useJUnitJupiter(libs.findVersion("junit").get().requiredVersion)
            dependencies {
                implementation(libs.findLibrary("kotlin-test-junit5").get())
            }
        }
    }
}
