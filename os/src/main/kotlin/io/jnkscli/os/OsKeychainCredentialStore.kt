package io.jnkscli.os

import io.jnkscli.core.model.Credential
import io.jnkscli.core.model.CredentialStore
import io.jnkscli.core.model.IdentifierRules
import io.jnkscli.core.model.Origin
import io.jnkscli.core.model.ProcessRunner
import io.jnkscli.core.model.Spec
import java.nio.file.Path

enum class KeychainPlatform {
    MACOS,
    LINUX,
    WINDOWS,
    UNSUPPORTED,
    ;

    companion object {
        fun detect(osName: String = System.getProperty("os.name").orEmpty()): KeychainPlatform {
            val lower = osName.lowercase()
            return when {
                "mac" in lower || "darwin" in lower -> MACOS
                "win" in lower -> WINDOWS
                "linux" in lower -> LINUX
                else -> UNSUPPORTED
            }
        }
    }
}

internal interface NativeKeychainAdapter {
    fun readEncoded(profileName: String): String?

    fun writeEncoded(
        profileName: String,
        encodedPayload: String,
    )

    fun deleteEntry(profileName: String): Boolean
}

/**
 * Native OS credential store (`AUTH-08`, `AUTH-01`) with zero JNI dependencies:
 * - macOS: `/usr/bin/security` (Keychain, secrets written via `-i` stdin)
 * - Linux: `secret-tool` (FreeDesktop Secret Service, secrets written via stdin)
 * - Windows: DPAPI `CurrentUser` encrypted blob via PowerShell stdin under `<configDir>/.keychain/`
 */
@Spec("AUTH-08", "AUTH-01")
class OsKeychainCredentialStore(
    configDir: Path,
    processRunner: ProcessRunner,
    platform: KeychainPlatform = KeychainPlatform.detect(),
    timeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS,
    homeDir: Path = Path.of(System.getProperty("user.home")).toAbsolutePath().normalize(),
) : CredentialStore {
    private val adapter: NativeKeychainAdapter =
        when (platform) {
            KeychainPlatform.MACOS -> MacOsKeychainAdapter(processRunner, timeoutMillis)
            KeychainPlatform.LINUX -> LinuxSecretServiceAdapter(processRunner, timeoutMillis)
            KeychainPlatform.WINDOWS -> WindowsDpapiKeychainAdapter(configDir, homeDir, processRunner, timeoutMillis)
            KeychainPlatform.UNSUPPORTED -> UnsupportedKeychainAdapter
        }

    override fun load(
        profileName: String,
        expectedOrigin: Origin,
    ): Credential? {
        IdentifierRules.validateProfileName(profileName)
        val encoded = adapter.readEncoded(profileName) ?: return null
        return OriginBoundPayload.decodeAndVerify(profileName, expectedOrigin, encoded)
    }

    override fun save(
        profileName: String,
        credential: Credential,
    ) {
        IdentifierRules.validateProfileName(profileName)
        val encoded = OriginBoundPayload.encode(credential)
        adapter.writeEncoded(profileName, encoded)
    }

    override fun delete(profileName: String): Boolean {
        IdentifierRules.validateProfileName(profileName)
        return adapter.deleteEntry(profileName)
    }

    companion object {
        const val DEFAULT_TIMEOUT_MILLIS: Long = 15_000L
    }
}
