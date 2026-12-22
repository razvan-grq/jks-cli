package io.jnkscli.core.io

import io.jnkscli.core.model.RuntimeJnksException
import okio.BufferedSource
import okio.FileSystem
import okio.Path.Companion.toOkioPath
import okio.buffer
import java.io.IOException
import java.nio.file.Path

object FileIo {
    fun readUtf8(path: Path): String =
        try {
            FileSystem.SYSTEM.source(path.toOkioPath()).buffer().use(BufferedSource::readUtf8)
        } catch (e: IOException) {
            throw RuntimeJnksException("Failed to read file '$path': ${e.message}", e)
        }
}
