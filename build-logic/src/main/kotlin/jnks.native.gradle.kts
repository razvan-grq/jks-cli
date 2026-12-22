import org.gradle.api.artifacts.VersionCatalogsExtension
import org.gradle.jvm.toolchain.JavaLanguageVersion
import org.gradle.jvm.toolchain.JvmVendorSpec
import org.gradle.kotlin.dsl.getByType

plugins {
    id("jnks.kotlin")
    application
    id("org.graalvm.buildtools.native")
}

val libs = extensions.getByType<VersionCatalogsExtension>().named("libs")
val jdkVersion = libs.findVersion("jdk").get().requiredVersion.toInt()

graalvmNative {
    binaries {
        named("main") {
            imageName.set("jnks")
            javaLauncher.set(
                javaToolchains.launcherFor {
                    languageVersion.set(JavaLanguageVersion.of(jdkVersion))
                    vendor.set(JvmVendorSpec.GRAAL_VM)
                },
            )
        }
    }
}
