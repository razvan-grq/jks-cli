plugins {
    `kotlin-dsl`
}

dependencies {
    implementation(libs.kotlin.gradle.plugin)
    implementation(libs.kotlin.serialization.gradle.plugin)
    implementation(libs.graalvm.native.gradle.plugin)
    implementation(libs.detekt.gradle.plugin)
}
