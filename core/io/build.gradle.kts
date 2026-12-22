plugins {
    id("jnks.library")
    id("jnks.serialization")
}

dependencies {
    api(projects.core.model)
    implementation(libs.kaml)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okio)
}
