package io.jnkscli.jenkins

import io.jnkscli.core.model.Spec
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException

/**
 * The end of a console log, as served by `logText/progressiveText?start=-N` when the request accepts
 * `multipart/form-data` (Jenkins 2.5xx and later). The first part holds the text and the second a JSON
 * description of the byte range it covers.
 */
@Spec("IO-01", "COMMANDS-05")
class ConsoleTail internal constructor(
    val text: ByteArray,
    val logBytes: Long,
    val isWholeLog: Boolean,
    val startsOnNewLine: Boolean,
) {
    @Serializable
    private data class Range(
        val start: Long,
        val end: Long,
        @SerialName("startFromNewLine")
        val startsOnNewLine: Boolean = false,
    )

    internal companion object {
        const val CONTENT_TYPE: String = "multipart/form-data"
        private const val BOUNDARY_PARAMETER = "boundary="
        private const val HEADERS_END = "\r\n\r\n"

        fun boundaryOf(contentType: String?): String? =
            contentType
                ?.takeIf { it.startsWith(CONTENT_TYPE, ignoreCase = true) }
                ?.substringAfter(BOUNDARY_PARAMETER, missingDelimiterValue = "")
                ?.substringBefore(';')
                ?.trim(' ', '"')
                ?.ifEmpty { null }

        fun parse(
            body: ByteArray,
            boundary: String,
        ): ConsoleTail? {
            // Latin-1 maps every byte to one char, so string offsets are byte offsets.
            val raw = body.toString(Charsets.ISO_8859_1)
            val textStart = raw.indexOf(HEADERS_END) + HEADERS_END.length
            val textEnd = raw.lastIndexOf("\r\n--$boundary\r\n")
            if (textStart < HEADERS_END.length || textEnd < textStart) return null
            val json = raw.substring(textEnd).substringAfter(HEADERS_END).substringBefore("\r\n--$boundary")
            val range =
                try {
                    jenkinsJson.decodeFromString(Range.serializer(), json)
                } catch (_: SerializationException) {
                    return null
                }
            return ConsoleTail(
                text = body.copyOfRange(textStart, textEnd),
                logBytes = range.end,
                isWholeLog = range.start == 0L,
                startsOnNewLine = range.startsOnNewLine,
            )
        }
    }
}
