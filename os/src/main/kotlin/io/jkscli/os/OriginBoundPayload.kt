package io.jkscli.os

import io.jkscli.core.model.AuthException
import io.jkscli.core.model.Credential
import io.jkscli.core.model.Origin
import io.jkscli.core.model.Spec
import java.nio.charset.StandardCharsets
import java.util.Base64

/**
 * Single-line Base64 payload encoding `(origin, token)` for OS keychain backends (`AUTH-01`, `AUTH-08`).
 *
 * Single-line ASCII avoids macOS `security find-generic-password -w` hex-encoding on newlines
 * while preserving exact origin-mismatch detection on load.
 */
@Spec("AUTH-01", "AUTH-08")
internal object OriginBoundPayload {
    fun encode(credential: Credential): String {
        val plain = "${credential.origin.canonical()}\n${credential.token}"
        return Base64.getEncoder().encodeToString(plain.toByteArray(StandardCharsets.UTF_8))
    }

    fun decodeAndVerify(
        profileName: String,
        expectedOrigin: Origin,
        encoded: String,
    ): Credential {
        val decodedBytes =
            try {
                Base64.getDecoder().decode(encoded.trim())
            } catch (_: IllegalArgumentException) {
                throw AuthException("Stored keychain credential for profile '$profileName' is corrupted")
            }
        val plain = String(decodedBytes, StandardCharsets.UTF_8)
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
