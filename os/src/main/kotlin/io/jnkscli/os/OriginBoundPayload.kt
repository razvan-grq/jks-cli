package io.jnkscli.os

import io.jnkscli.core.model.AuthException
import io.jnkscli.core.model.Credential
import io.jnkscli.core.model.Origin
import io.jnkscli.core.model.Spec
import kotlin.io.encoding.Base64

/**
 * Single-line Base64 payload encoding `(origin, token)` for OS keychain backends (`AUTH-01`, `AUTH-08`).
 *
 * Single-line ASCII avoids macOS `security find-generic-password -w` hex-encoding on newlines
 * while preserving exact origin-mismatch detection on load.
 */
@Spec("AUTH-01", "AUTH-08")
internal object OriginBoundPayload {
    private val lenientBase64: Base64 = Base64.withPadding(Base64.PaddingOption.PRESENT_OPTIONAL)

    fun encode(credential: Credential): String {
        val plain = "${credential.origin.canonical()}\n${credential.token}"
        return Base64.encode(plain.encodeToByteArray())
    }

    fun decodeAndVerify(
        profileName: String,
        expectedOrigin: Origin,
        encoded: String,
    ): Credential {
        val decodedBytes =
            try {
                lenientBase64.decode(encoded.trim())
            } catch (_: IllegalArgumentException) {
                throw AuthException("Stored keychain credential for profile '$profileName' is corrupted")
            }
        val plain = decodedBytes.decodeToString()
        val newlineIdx = plain.indexOf('\n')
        if (newlineIdx <= 0 || newlineIdx == plain.lastIndex) {
            throw AuthException("Stored keychain credential for profile '$profileName' is missing origin metadata")
        }

        val rawOrigin = plain.substring(0, newlineIdx)
        val token = plain.substring(newlineIdx + 1)
        return Credential.parseAndVerifyOrigin(
            profileName = profileName,
            rawOrigin = rawOrigin,
            expectedOrigin = expectedOrigin,
            token = token,
            sourceLabel = "Stored keychain credential",
        )
    }
}
