package io.jkscli.cli

import com.github.ajalt.clikt.testing.test
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class JksCommandTest {
    @Test
    fun `version flag prints version and exits 0`() {
        val result = JksCommand().test("--version")
        assertEquals(0, result.statusCode)
        assertTrue(result.stdout.contains("0.1.0-SNAPSHOT"))
    }
}
