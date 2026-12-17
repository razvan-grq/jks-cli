package io.jkscli.cli

import io.jkscli.core.model.UsageException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class DurationParserTest {
    @Test
    fun `parses valid duration combinations`() {
        assertEquals(500L, DurationParser.parseMillis("500ms"))
        assertEquals(20_000L, DurationParser.parseMillis("20s"))
        assertEquals(90_000L, DurationParser.parseMillis("1m30s"))
        assertEquals(3_600_000L, DurationParser.parseMillis("1h"))
        assertEquals(3_723_000L, DurationParser.parseMillis("1h2m3s"))
    }

    @Test
    fun `rejects invalid or zero durations`() {
        assertFailsWith<UsageException> { DurationParser.parseMillis("") }
        assertFailsWith<UsageException> { DurationParser.parseMillis("0s") }
        assertFailsWith<UsageException> { DurationParser.parseMillis("-5s") }
        assertFailsWith<UsageException> { DurationParser.parseMillis("20") }
        assertFailsWith<UsageException> { DurationParser.parseMillis("5d") }
    }

    @Test
    fun `formats durations human-readably`() {
        assertEquals("-", DurationParser.formatMillis(null))
        assertEquals("350ms", DurationParser.formatMillis(350L))
        assertEquals("45s", DurationParser.formatMillis(45_000L))
        assertEquals("2m 15s", DurationParser.formatMillis(135_000L))
        assertEquals("1h 2m 3s", DurationParser.formatMillis(3_723_000L))
    }
}
