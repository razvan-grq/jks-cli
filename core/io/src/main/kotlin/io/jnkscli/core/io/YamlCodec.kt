package io.jnkscli.core.io

import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlConfiguration
import com.charleskorn.kaml.YamlException
import io.jnkscli.core.model.RuntimeJnksException
import io.jnkscli.core.model.UsageException
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.SerializationException
import kotlinx.serialization.SerializationStrategy

object YamlCodec {
    private val strictYaml =
        Yaml(
            configuration =
                YamlConfiguration(
                    strictMode = true,
                    encodeDefaults = false,
                ),
        )

    private val lenientYaml =
        Yaml(
            configuration =
                YamlConfiguration(
                    strictMode = false,
                    encodeDefaults = false,
                ),
        )

    /**
     * Decodes YAML text using [deserializer].
     * When [strict] is true (default), unknown keys fail immediately with [UsageException] (exit 10).
     */
    fun <T> decode(
        deserializer: DeserializationStrategy<T>,
        content: String,
        sourceName: String = "<yaml>",
        strict: Boolean = true,
    ): T {
        val engine = if (strict) strictYaml else lenientYaml
        val cleanContent = content.removePrefix("\uFEFF")
        return try {
            engine.decodeFromString(deserializer, cleanContent)
        } catch (e: YamlException) {
            throw UsageException("Invalid YAML in $sourceName: ${e.message}", e)
        } catch (e: SerializationException) {
            throw UsageException("Invalid YAML in $sourceName: ${e.message}", e)
        }
    }

    fun <T> encode(
        serializer: SerializationStrategy<T>,
        value: T,
    ): String =
        try {
            strictYaml.encodeToString(serializer, value) + "\n"
        } catch (e: SerializationException) {
            throw RuntimeJnksException("Failed to encode YAML: ${e.message}", e)
        }

    /** Returns true iff [raw] contains at least one non-blank, non-comment YAML line. */
    fun hasContent(raw: String): Boolean =
        raw.lineSequence().any { line ->
            val trimmed = line.trim()
            trimmed.isNotEmpty() && !trimmed.startsWith("#")
        }
}
