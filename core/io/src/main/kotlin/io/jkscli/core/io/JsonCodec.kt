package io.jkscli.core.io

import io.jkscli.core.model.JSON_SCHEMA_VERSION
import io.jkscli.core.model.RuntimeJksException
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.SerializationStrategy
import kotlinx.serialization.json.Json

@Serializable
data class VersionedJsonEnvelope<T>(
    @SerialName("schema_version")
    val schemaVersion: Int = JSON_SCHEMA_VERSION,
    val data: T,
)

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
            engine.encodeToString(serializer, value)
        } catch (e: SerializationException) {
            throw RuntimeJksException("Failed to encode JSON: ${e.message}", e)
        }
    }

    fun <T> decode(
        deserializer: DeserializationStrategy<T>,
        content: String,
    ): T =
        try {
            compactJson.decodeFromString(deserializer, content)
        } catch (e: SerializationException) {
            throw RuntimeJksException("Failed to decode JSON: ${e.message}", e)
        }
}
