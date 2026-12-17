plugins {
    id("jks.library")
}

dependencies {
    api(projects.core.model)
    implementation(projects.core.io)
}
