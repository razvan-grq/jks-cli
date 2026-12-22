package io.jnkscli.core.io

import io.jnkscli.core.model.AuthException
import io.jnkscli.core.model.Spec
import io.jnkscli.core.model.UsageException
import kotlinx.serialization.Serializable
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class CoreIoTest {
    @Serializable
    private data class SampleRecord(
        val name: String,
        val count: Int = 1,
    )

    @Test
    fun `json codec encodes defaults and round-trips`() {
        val sample = SampleRecord("build", 42)
        val encoded = JsonCodec.encode(SampleRecord.serializer(), sample, pretty = true)
        assertTrue(encoded.contains("\"name\": \"build\""))
        assertTrue(encoded.contains("\"count\": 42"))

        val decoded = JsonCodec.decode(SampleRecord.serializer(), encoded)
        assertEquals(sample, decoded)

        val compact = JsonCodec.encode(SampleRecord.serializer(), SampleRecord("default"), pretty = false)
        assertTrue(compact.contains("\"count\":1"))
    }

    @Test
    fun `yaml codec strict mode rejects unknown keys with UsageException`() {
        val valid = "name: work\ncount: 3\n"
        assertEquals(SampleRecord("work", 3), YamlCodec.decode(SampleRecord.serializer(), valid, strict = true))

        val invalid = "name: work\nunknown_field: oops\n"
        assertFailsWith<UsageException> {
            YamlCodec.decode(SampleRecord.serializer(), invalid, sourceName = "test.yaml", strict = true)
        }
        assertEquals(SampleRecord("work", 1), YamlCodec.decode(SampleRecord.serializer(), invalid, strict = false))
    }

    @Test
    fun `atomic file writer and posix security enforce 0600 and reject symlinks`(
        @TempDir tempDir: Path,
    ) {
        val secretFile = tempDir.resolve("nested/credentials.yaml")
        AtomicFileWriter.writeUtf8(secretFile, "profiles: {}\n", ownerOnly = true)
        assertEquals("profiles: {}\n", FileIo.readUtf8(secretFile))

        // Should pass 0600 check
        OwnerOnlyFileSecurity.requireOwnerOnlyPermissions(secretFile)

        // Overwrite via stream
        val written = AtomicFileWriter.writeStream(secretFile, ByteArrayInputStream("updated".toByteArray()), ownerOnly = true)
        assertEquals(7L, written)
        assertEquals("updated", FileIo.readUtf8(secretFile))

        // Symlinked credentials file must be refused explicitly (skipped only on Windows without symlink privilege)
        val symlink = tempDir.resolve("nested/credentials-link.yaml")
        if (tryCreateSymlink(symlink, secretFile)) {
            val symlinkEx =
                assertFailsWith<AuthException> {
                    OwnerOnlyFileSecurity.requireOwnerOnlyPermissions(symlink)
                }
            assertTrue(symlinkEx.message.contains("symbolic links"))
        }

        // Loosening permissions triggers AuthException (exit 11)
        if (secretFile.fileSystem.supportedFileAttributeViews().contains("posix")) {
            Files.setPosixFilePermissions(
                secretFile,
                setOf(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE,
                    PosixFilePermission.GROUP_READ,
                ),
            )
            assertFailsWith<AuthException> {
                OwnerOnlyFileSecurity.requireOwnerOnlyPermissions(secretFile)
            }
        }
    }

    @Test
    fun `safe path resolver accepts nested and dot-prefixed relative paths and blocks traversal and symlinks`(
        @TempDir tempDir: Path,
    ) {
        val ok = SafePathResolver.resolveWithin(tempDir, "reports/unit/output.xml")
        assertEquals(tempDir.toAbsolutePath().normalize().resolve("reports/unit/output.xml"), ok)

        // Benign leading "./" segment from Jenkins plugins is normalized cleanly
        val dotPrefixed = SafePathResolver.resolveWithin(tempDir, "./build-report.txt")
        assertEquals(tempDir.toAbsolutePath().normalize().resolve("build-report.txt"), dotPrefixed)

        assertFailsWith<UsageException> { SafePathResolver.resolveWithin(tempDir, ".") }
        assertFailsWith<UsageException> { SafePathResolver.resolveWithin(tempDir, "./.") }
        assertFailsWith<UsageException> { SafePathResolver.resolveWithin(tempDir, "../escape.txt") }
        assertFailsWith<UsageException> { SafePathResolver.resolveWithin(tempDir, "a/../../escape.txt") }
        assertFailsWith<UsageException> { SafePathResolver.resolveWithin(tempDir, "..\\escape.txt") }
        assertFailsWith<UsageException> { SafePathResolver.resolveWithin(tempDir, "/etc/passwd") }
        assertFailsWith<UsageException> { SafePathResolver.resolveWithin(tempDir, "C:\\Windows\\win.ini") }
        assertFailsWith<UsageException> { SafePathResolver.resolveWithin(tempDir, "foo\u0000bar") }
        assertFailsWith<UsageException> { SafePathResolver.resolveWithin(tempDir, "") }

        // Symlink escape test (skipped only on Windows without symlink privilege)
        val outside = Files.createTempDirectory("jnks-outside")
        try {
            val link = tempDir.resolve("evil-link")
            if (tryCreateSymlink(link, outside)) {
                assertFailsWith<UsageException> {
                    SafePathResolver.resolveWithin(tempDir, "evil-link/secret.txt")
                }
            }
        } finally {
            outside.toFile().deleteRecursively()
        }
    }

    @Test
    @Spec("IO-05")
    fun `atomic file writer handles concurrent multi-threaded writers without corruption`(
        @TempDir tempDir: Path,
    ) {
        val target = tempDir.resolve("concurrent.txt")
        val payloads = (0 until 8).map { id -> "writer-$id:" + "x".repeat(256) + "\n" }
        val errors = java.util.concurrent.CopyOnWriteArrayList<Throwable>()
        val threads =
            payloads.map { payload ->
                Thread {
                    try {
                        repeat(10) {
                            AtomicFileWriter.writeUtf8(target, payload)
                        }
                    } catch (t: Throwable) {
                        errors.add(t)
                    }
                }
            }
        threads.forEach { it.start() }
        threads.forEach { it.join() }

        assertTrue(errors.isEmpty(), "Expected zero concurrent write errors, got: $errors")
        val finalContent = FileIo.readUtf8(target)
        assertTrue(finalContent in payloads, "Expected intact payload after concurrent writes, got: '$finalContent'")
    }

    private fun tryCreateSymlink(
        link: Path,
        target: Path,
    ): Boolean =
        try {
            Files.createSymbolicLink(link, target)
            true
        } catch (_: UnsupportedOperationException) {
            false
        } catch (_: java.nio.file.FileSystemException) {
            false
        }
}
