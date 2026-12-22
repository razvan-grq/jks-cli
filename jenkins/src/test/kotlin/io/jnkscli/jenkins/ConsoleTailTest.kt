package io.jnkscli.jenkins

import io.jnkscli.core.model.Spec
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Spec("IO-01")
class ConsoleTailTest {
    private fun body(
        text: String,
        meta: String,
    ) = "--b\r\nContent-Type: text/plain\r\n\r\n$text\r\n--b\r\nContent-Type: application/json\r\n\r\n$meta\r\n--b--".encodeToByteArray()

    @Test
    fun `keeps the text bytes between the part markers`() {
        val text = "a\r\n\r\nzażółć \u001B[31mred\u001B[0m\r\n--b is not a marker\r\n"

        val tail = assertNotNull(ConsoleTail.parse(body(text, """{"completed":true,"start":0,"end":99,"extra":1}"""), "b"))

        assertContentEquals(text.encodeToByteArray(), tail.text)
        assertEquals(99, tail.logBytes)
        assertTrue(tail.isWholeLog)
    }

    @Test
    fun `rejects cut-off or malformed answers`() {
        val whole = body("text\n", """{"start":1,"end":2}""")
        assertNull(ConsoleTail.parse(ByteArray(0), "b"))
        assertNull(ConsoleTail.parse(whole.copyOf(40), "b"))
        assertNull(ConsoleTail.parse(whole.copyOf(whole.size - 12), "b"))
        assertNull(ConsoleTail.parse(body("text\n", "not json"), "b"))
    }

    @Test
    fun `reads the boundary only from a multipart content type`() {
        assertEquals("x-1", ConsoleTail.boundaryOf("multipart/form-data;boundary=x-1;charset=utf-8"))
        assertEquals("x-1", ConsoleTail.boundaryOf("multipart/form-data; boundary=\"x-1\""))
        assertNull(ConsoleTail.boundaryOf("multipart/form-data"))
        assertNull(ConsoleTail.boundaryOf("text/plain;charset=utf-8"))
        assertNull(ConsoleTail.boundaryOf(null))
    }
}
