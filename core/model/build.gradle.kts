plugins {
    id("jnks.library")
    id("jnks.serialization")
}

dependencies {
    api(libs.kotlinx.serialization.core)
}
