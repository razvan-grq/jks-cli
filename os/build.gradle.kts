plugins {
    id("jks.library")
    id("jks.serialization")
}

dependencies {
    api(projects.core.model)
    implementation(projects.core.io)
}
