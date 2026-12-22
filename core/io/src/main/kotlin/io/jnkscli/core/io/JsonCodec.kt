package io.jnkscli.core.io

import io.jnkscli.core.model.RuntimeJnksException
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.SerializationException
import kotlinx.serialization.SerializationStrategy
import kotlinx.serialization.json.Json

object JsonCodec {
    private val prettyJson =
        Json {
            prettyPrint = true
            encodeDefaults = true
            ignoreUnknownKeys = true
            explicitNulls = true
        }

    private val compactJson =
        Json {
            prettyPrint = false
            encodeDefaults = true
            ignoreUnknownKeys = true
            explicitNulls = true
        }

    fun <T> encode(
        serializer: SerializationStrategy<T>,
        value: T,
        pretty: Boolean = true,
    ): String {
        val engine = if (pretty) prettyJson else compactJson
        return try {
            escapeUnicodeLineSeparators(engine.encodeToString(serializer, value))
        } catch (e: SerializationException) {
            throw RuntimeJnksException("Failed to encode JSON: ${e.message}", e)
        }
    }

    // CLI-02: escape U+0085 (NEL), U+2028 (LS), and U+2029 (PS) so no terminal/renderer
    // (such as Mordant) can rewrite them into unescaped raw newlines inside JSON string literals.
    private fun escapeUnicodeLineSeparators(raw: String): String {
        if (raw.none { it == '\u0085' || it == '\u2028' || it == '\u2029' }) return raw
        val sb = StringBuilder(raw.length + 16)
        for (ch in raw) {
            when (ch) {
                '\u0085' -> sb.append("\\u0085")
                '\u2028' -> sb.append("\\u2028")
                '\u2029' -> sb.append("\\u2029")
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    fun <T> decode(
        deserializer: DeserializationStrategy<T>,
        content: String,
    ): T =
        try {
            compactJson.decodeFromString(deserializer, content)
        } catch (e: SerializationException) {
            throw RuntimeJnksException("Failed to decode JSON: ${e.message}", e)
        }
}
