package io.jnkscli.jenkins

import io.jnkscli.core.model.RuntimeJnksException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive

internal val jenkinsJson: Json =
    Json {
        ignoreUnknownKeys = true
        isLenient = true
        explicitNulls = false
    }

internal inline fun <reified T> decodeJenkinsJson(
    raw: String,
    endpoint: String,
): T =
    try {
        jenkinsJson.decodeFromString<T>(raw)
    } catch (e: SerializationException) {
        throw RuntimeJnksException("Failed to decode Jenkins JSON from '$endpoint': ${e.message}", e)
    }

internal fun JsonElement?.toScalarStringOrNull(): String? =
    when (this) {
        null, is JsonNull -> null
        is JsonPrimitive -> content
        else -> toString()
    }
