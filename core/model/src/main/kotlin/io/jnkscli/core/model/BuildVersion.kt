package io.jnkscli.core.model

import io.jnkscli.core.text.nullIfBlank
import java.io.InputStream
import java.util.Properties

/** The version this build was made with, from the `jnks-version.properties` that the `:cli` build generates (`RELEASE-03`). */
@Spec("RELEASE-03")
object BuildVersion {
    const val UNKNOWN: String = "unknown"

    val current: String by lazy { read(BuildVersion::class.java.getResourceAsStream("/jnks-version.properties")) }

    internal fun read(properties: InputStream?): String =
        properties?.use { Properties().apply { load(it) } }
            ?.getProperty("version")
            ?.trim()
            .nullIfBlank()
            ?: UNKNOWN
}
