plugins {
    id("jnks.library")
    id("jnks.serialization")
}

dependencies {
    api(projects.core.model)
    implementation(projects.core.io)
}
