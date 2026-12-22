import org.gradle.api.artifacts.VersionCatalogsExtension
import org.gradle.api.plugins.jvm.JvmTestSuite
import org.gradle.kotlin.dsl.getByType
import org.gradle.kotlin.dsl.withType

plugins {
    `jvm-test-suite`
    jacoco
    id("org.jetbrains.kotlin.jvm")
    id("dev.detekt")
}

group = "io.jnkscli"
version = providers.gradleProperty("jnksVersion").get()

val libs = extensions.getByType<VersionCatalogsExtension>().named("libs")
val jdkVersion = libs.findVersion("jdk").get().requiredVersion.toInt()

kotlin {
    jvmToolchain(jdkVersion)
    compilerOptions {
        extraWarnings = true
        allWarningsAsErrors = true
    }
}

@Suppress("UnstableApiUsage")
detekt {
    buildUponDefaultConfig = true
    allRules = false
    config.setFrom(isolated.rootProject.projectDirectory.file("config/detekt/detekt.yml"))
    parallel = true
    ignoreFailures = false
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
