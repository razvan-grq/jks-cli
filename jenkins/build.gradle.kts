plugins {
    id("jnks.library")
    id("jnks.serialization")
    `java-test-fixtures`
}

dependencies {
    api(projects.core.model)
    implementation(projects.core.io)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.bundles.ktor.client)

    testFixturesApi(projects.core.model)
    testFixturesApi(libs.ktor.client.mock)
    testFixturesImplementation(libs.kotlinx.serialization.json)
}
