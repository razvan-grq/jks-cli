package io.jnkscli.cli

import io.jnkscli.core.model.Spec
import io.jnkscli.core.model.UsageException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class DurationParserTest {
    @Test
    @Spec("COMMANDS-06")
    fun `parses valid duration combinations`() {
        assertEquals(500L, DurationParser.parseMillis("500ms"))
        assertEquals(20_000L, DurationParser.parseMillis("20s"))
        assertEquals(90_000L, DurationParser.parseMillis("1m30s"))
        assertEquals(3_600_000L, DurationParser.parseMillis("1h"))
        assertEquals(3_723_000L, DurationParser.parseMillis("1h2m3s"))
        assertEquals(3_723_000L, DurationParser.parseMillis("  1H2M3S  "))
        assertEquals(0L, DurationParser.parseNonNegativeMillis("0s"))
        assertEquals(90_000L, DurationParser.parseMillis("30s1m"))
    }

    @Test
    @Spec("COMMANDS-06")
    fun `rejects invalid zero or overflowing durations and saturates deadline`() {
        assertFailsWith<UsageException> { DurationParser.parseMillis("") }
        assertFailsWith<UsageException> { DurationParser.parseMillis("   ") }
        assertFailsWith<UsageException> { DurationParser.parseMillis("0s") }
        assertFailsWith<UsageException> { DurationParser.parseMillis("-5s") }
        assertFailsWith<UsageException> { DurationParser.parseMillis("20") }
        assertFailsWith<UsageException> { DurationParser.parseMillis("5d") }
        assertFailsWith<UsageException> { DurationParser.parseMillis("10sabc") }
        // Raw digit overflow, scaled multiplication overflow, and multi-unit sum overflow.
        assertFailsWith<UsageException> { DurationParser.parseMillis("99999999999999999999999s") }
        assertFailsWith<UsageException> { DurationParser.parseMillis("9223372036854776s") }
        assertFailsWith<UsageException> { DurationParser.parseMillis("9223372036854775s1000ms") }

        assertEquals(Long.MAX_VALUE, DurationParser.computeDeadlineMillis(Long.MAX_VALUE - 50L, 1_000L))
        assertEquals(1_500L, DurationParser.computeDeadlineMillis(1_000L, 500L))
    }

    @Test
    @Spec("COMMANDS-06")
    fun `formats durations human-readably`() {
        assertEquals("-", DurationParser.formatMillis(null))
        assertEquals("0ms", DurationParser.formatMillis(0L))
        assertEquals("350ms", DurationParser.formatMillis(350L))
        assertEquals("45s", DurationParser.formatMillis(45_000L))
        assertEquals("2m 15s", DurationParser.formatMillis(135_000L))
        assertEquals("1h 2m 3s", DurationParser.formatMillis(3_723_000L))
    }
}
