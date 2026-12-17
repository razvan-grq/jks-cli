plugins {
    id("jks.library")
    id("jks.serialization")
    `java-test-fixtures`
}

dependencies {
    api(projects.core.model)
    implementation(projects.core.io)
    implementation(libs.bundles.ktor.client)

    testFixturesApi(projects.core.model)
    testFixturesApi(libs.ktor.client.mock)
}
