package io.jkscli.core.io

import io.jkscli.core.model.RuntimeJksException
import okio.FileSystem
import okio.Path.Companion.toOkioPath
import okio.buffer
import java.io.IOException
import java.nio.file.Path

object FileIo {
    fun readUtf8(path: Path): String =
        try {
            FileSystem.SYSTEM.source(path.toOkioPath()).buffer().use { it.readUtf8() }
        } catch (e: IOException) {
            throw RuntimeJksException("Failed to read file '$path': ${e.message}", e)
        }
}
