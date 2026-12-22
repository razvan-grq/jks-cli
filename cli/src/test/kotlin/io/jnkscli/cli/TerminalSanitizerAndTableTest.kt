package io.jnkscli.cli

import io.jnkscli.core.model.RunStatus
import io.jnkscli.core.model.Spec
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TerminalSanitizerAndTableTest {
    private fun clean(raw: String): String = TerminalSanitizer.sanitizeCell(raw)

    // ---------------------------------------------------------------- TerminalSanitizer

    @Spec("CLI-06")
    @Test
    fun `strips CSI sequences including SGR and screen clears`() {
        assertEquals("red", clean("\u001b[1;31mred\u001b[0m"))
        assertEquals("X", clean("\u001b[38;5;196mX\u001b[m"))
        assertEquals("abc", clean("a\u001b[2Jb\u001b[Hc"))
        assertEquals("ok", clean("\u001b[?1049hok\u001b[?25l"))
    }

    @Spec("CLI-06")
    @Test
    fun `strips OSC sequences terminated by BEL or ST`() {
        assertEquals("x", clean("\u001b]0;evil window title\u0007x"))
        assertEquals("y", clean("\u001b]2;title\u001b\\y"))
        // OSC payload with an embedded ESC that is not ST stays inside the OSC, exactly like the stream.
        assertEquals("z", clean("\u001b]0;a\u001bb\u0007z"))
        // Double ESC before `\` terminates 7-bit OSC cleanly in TtySanitizingOutputStream.
        val oscOut = ByteArrayOutputStream()
        val oscStream = TtySanitizingOutputStream(oscOut)
        oscStream.write("\u001b]0;title\u001b\u001b\\ok".encodeToByteArray())
        oscStream.finish()
        assertEquals("ok", oscOut.toString(StandardCharsets.UTF_8))
        assertEquals("ok", clean("\u001b]0;title\u001b\u001b\\ok"))
        // finish() flushes a trailing lone UTF-8 prefix without closing the delegate.
        val utfOut = ByteArrayOutputStream()
        val utfStream = TtySanitizingOutputStream(utfOut)
        utfStream.write(byteArrayOf('a'.code.toByte(), 0xC2.toByte()))
        utfStream.finish()
        assertEquals(2, utfOut.toByteArray().size)
        assertEquals(0xC2.toByte(), utfOut.toByteArray()[1])
    }

    @Spec("CLI-06")
    @Test
    fun `neutralises hostile PR titles`() {
        val osc52Clipboard = "Fix login\u001b]52;c;Y3VybCBodHRwczovL2V2aWwuZXhhbXBsZSB8IHNo\u0007 bug"
        assertEquals("Fix login bug", clean(osc52Clipboard))

        val osc8Hyperlink = "\u001b]8;;https://evil.example/\u001b\\Click me\u001b]8;;\u001b\\ now"
        assertEquals("Click me now", clean(osc8Hyperlink))

        val clearScreen = "\u001b[2J\u001b[HPWNED\u0007"
        assertEquals("PWNED", clean(clearScreen))
    }

    @Spec("CLI-06")
    @Test
    fun `strips BEL C0 controls and DEL`() {
        assertEquals("abcdef", clean("a\u0007b\u0000c\u0008d\u007fe\u001ff"))
    }

    @Spec("CLI-06")
    @Test
    fun `strips 8-bit C1 CSI OSC and other C1 controls`() {
        assertEquals("red", clean("\u009b31mred"))
        assertEquals("ok", clean("\u009d0;title\u0007ok"))
        assertEquals("ok", clean("\u009d8;;https://evil.example\u009cok"))
        assertEquals("ok", clean("\u009d0;title\u001b\\ok"))
        assertEquals("abcd", clean("a\u0085b\u0090c\u009fd"))
    }

    @Spec("CLI-06")
    @Test
    fun `other ESC sequences follow the stream grammar`() {
        assertEquals("Reset", clean("\u001bcReset"))
        // ESC ESC: the second ESC is the dropped byte, so "[2J" is plain printable text (stream behaves the same).
        assertEquals("[2J", clean("\u001b\u001b[2J"))
        assertEquals("ok", clean("ok\u001b"))
    }

    @Spec("CLI-06")
    @Test
    fun `unterminated sequences consume the rest of the cell`() {
        assertEquals("ok", clean("ok\u001b[31"))
        assertEquals("ok", clean("ok\u001b]0;never terminated"))
        assertEquals("ok", clean("ok\u009d0;never terminated"))
    }

    @Spec("CLI-06")
    @Test
    fun `maps tabs and line breaks to single spaces`() {
        assertEquals("a b", clean("a\tb"))
        assertEquals("line1 line2 line3", clean("line1\r\nline2\n\nline3"))
        assertEquals("x y", clean("x\n\u0007\ny"))
        assertEquals(" lead", clean("\nlead"))
    }

    @Spec("CLI-06")
    @Test
    fun `keeps printable unicode intact and drops bidi overrides`() {
        val printable = "feature/übung 日本語 😀 Ελληνικά é 👩‍💻 a=b,c (x) #12"
        assertEquals(printable, clean(printable))
        assertEquals("abcevil", clean("abc‮evil‬"))
        assertEquals("x", clean("⁦x⁩"))
    }

    @Spec("IO-01", "CLI-06")
    @Test
    fun `TTY stream strips UTF-8 C1 controls and bidi overrides across chunk boundaries while keeping SGR and printable UTF-8`() {
        val sample =
            "\u001b[32mgreen\u001b[0m \u009b2J\u009d0;evil\u009c" +
                "\u009d8;;https://bad\u001b\\ok \u0085" +
                "abc\u202eevil\u202c \u2066iso\u2069 £©é 日本語 😀"
        val expected = "\u001b[32mgreen\u001b[0m ok abc\u0000".removeSuffix("\u0000") + "evil iso £©é 日本語 😀"

        // Single-write pass
        assertEquals(expected, runThroughTtyStream(sample))

        // Byte-by-byte write pass (exercises every multi-byte UTF-8 state transition across chunk splits)
        val bytes = sample.encodeToByteArray()
        val sink = ByteArrayOutputStream()
        TtySanitizingOutputStream(sink).use { stream ->
            for (b in bytes) {
                stream.write(b.toInt() and 0xFF)
            }
        }
        assertEquals(expected, sink.toByteArray().decodeToString())
    }

    @Spec("CLI-06")
    @Test
    fun `cell sanitizer strips everything the TTY stream strips`() {
        val corpus =
            listOf(
                "plain text",
                "\u001b[1;31mred\u001b[0m",
                "a\u001b[2Jb",
                "\u001b]0;title\u0007after",
                "\u001b]8;;https://x\u001b\\link\u001b]8;;\u001b\\",
                "\u001b]52;c;ZXZpbA==\u0007clip",
                "osc \u001b]0;a\u001bb\u0007 esc-inside",
                "\u001b\u001b[2J",
                "\u001bcReset",
                "bell\u0007 nul\u0000 del\u007f",
                "tab\tcr\rlf\n",
                "unterminated csi \u001b[31",
                "unterminated osc \u001b]0;rest",
                "trailing esc \u001b",
                "unicode übung 日本語 😀",
            )
        for (input in corpus) {
            assertStreamParity(input)
            // On 7-bit input, sanitizing the stream's output yields the same cell: the stream adds nothing new.
            assertEquals(clean(input), clean(runThroughTtyStream(input)), "stream round-trip for ${visible(input)}")
        }

        // Seeded fuzz over an adversarial alphabet, including 8-bit C1 introducers and ESC before non-ASCII.
        val alphabet =
            listOf(
                "\u001b", "[", "]", "\\", "\u0007", "m", ";", "0", "2", "J", "52", "a", "Z", " ",
                "\t", "\n", "\r", "\u0000", "\u007f", "\u009b", "\u009c", "\u009d", "\u0085",
                "é", "😀", "日", "‮", "c",
            )
        val random = Random(20261218)
        repeat(3_000) {
            val input = buildString { repeat(random.nextInt(0, 25)) { append(alphabet[random.nextInt(alphabet.size)]) } }
            assertStreamParity(input)
        }
    }

    private fun assertStreamParity(input: String) {
        val cell = clean(input)
        val streamText = runThroughTtyStream(input).map { if (it == '\t' || it == '\r' || it == '\n') ' ' else it }.joinToString("")
        assertTrue(isCodePointSubsequence(cell, streamText), "cell output not a subsequence of stream output for ${visible(input)}")
        assertNoControls(cell, input)
    }

    private fun runThroughTtyStream(input: String): String {
        val sink = ByteArrayOutputStream()
        TtySanitizingOutputStream(sink).use { it.write(input.toByteArray(StandardCharsets.UTF_8)) }
        return String(sink.toByteArray(), StandardCharsets.UTF_8)
    }

    private fun isCodePointSubsequence(
        needle: String,
        haystack: String,
    ): Boolean {
        val target = haystack.codePoints().toArray()
        var j = 0
        for (cp in needle.codePoints().toArray()) {
            while (j < target.size && target[j] != cp) j++
            if (j == target.size) return false
            j++
        }
        return true
    }

    private fun assertNoControls(
        cell: String,
        input: String,
    ) {
        cell.codePoints().forEach { cp ->
            assertFalse(cp < 0x20 || cp == 0x7F || cp in 0x80..0x9F, "control U+%04X left in output for %s".format(cp, visible(input)))
        }
    }

    private fun visible(s: String): String =
        s.codePoints().toArray().joinToString("") { cp ->
            if (cp < 0x20 || cp in 0x7F..0x9F) "\\u%04x".format(cp) else String(Character.toChars(cp))
        }

    // ---------------------------------------------------------------- AlignedTableFormatter

    private val esc = "\u001b"
    private val sgr = Regex("\u001b\\[[0-9;]*m")
    private val runColumns = listOf(TableColumn("RUN"), TableColumn("STATUS"), TableColumn("DURATION"))
    private val runRows =
        listOf(
            listOf(TableCell("svc#7"), status(RunStatus.SUCCESS), TableCell("1m 2s")),
            listOf(TableCell("svc:feature/x#1234"), status(RunStatus.FAILURE), TableCell("45s")),
            listOf(TableCell("work@svc#q12"), status(RunStatus.QUEUED), TableCell("-")),
        )

    private fun status(s: RunStatus): TableCell = TableCell(s.wireName, CellStyle.forRunStatus(s))

    @Spec("CLI-07")
    @Test
    fun `aligns mixed-length run ids into clean columns`() {
        val lines = AlignedTableFormatter(color = false).renderLines(runColumns, runRows)
        assertEquals(
            listOf(
                "RUN                 STATUS   DURATION",
                "svc#7               success  1m 2s",
                "svc:feature/x#1234  failure  45s",
                "work@svc#q12        queued   -",
            ),
            lines,
        )
        assertTrue(lines.none { '\t' in it })
    }

    @Spec("CLI-07")
    @Test
    fun `emits no SGR when color is disabled`() {
        val out = AlignedTableFormatter(color = false).render(runColumns, runRows)
        assertFalse(out.contains(esc))
    }

    @Spec("CLI-07")
    @Test
    fun `colours status cells without breaking alignment`() {
        val plain = AlignedTableFormatter(color = false).render(runColumns, runRows)
        val colored = AlignedTableFormatter(color = true).render(runColumns, runRows)
        val coloredLines = colored.split("\n")
        assertEquals("svc#7               ${esc}[32msuccess${esc}[0m  1m 2s", coloredLines[1])
        assertEquals("svc:feature/x#1234  ${esc}[31mfailure${esc}[0m  45s", coloredLines[2])
        assertEquals("work@svc#q12        ${esc}[36mqueued${esc}[0m   -", coloredLines[3])
        assertEquals(plain, sgr.replace(colored, ""))
    }

    @Spec("CLI-07")
    @Test
    fun `colour never reaches cells from Jenkins data`() {
        val rows = listOf(listOf(TableCell("svc#1"), TableCell("${esc}[31mfake red${esc}[0m")))
        val out = AlignedTableFormatter(color = true).render(listOf(TableColumn("RUN"), TableColumn("TITLE")), rows)
        assertEquals("RUN    TITLE\nsvc#1  fake red", out)
    }

    @Spec("CLI-07", "CLI-06")
    @Test
    fun `hostile titles are sanitized and do not shift later columns`() {
        val columns = listOf(TableColumn("RUN"), TableColumn("TITLE", truncatable = true), TableColumn("STATUS"))
        val rows =
            listOf(
                listOf(
                    TableCell("svc#1"),
                    TableCell("${esc}]8;;https://evil.example$esc\\Click$esc]8;;$esc\\ me$esc[2J"),
                    status(RunStatus.SUCCESS),
                ),
                listOf(TableCell("svc#22"), TableCell("ok${esc}]52;c;ZXZpbA==\u0007\r\nfine"), status(RunStatus.FAILURE)),
                listOf(TableCell("svc#333"), TableCell("plain"), status(RunStatus.UNSTABLE)),
            )
        val lines = AlignedTableFormatter(color = false, maxWidth = 80).renderLines(columns, rows)
        assertEquals(
            listOf(
                "RUN      TITLE     STATUS",
                "svc#1    Click me  success",
                "svc#22   ok fine   failure",
                "svc#333  plain     unstable",
            ),
            lines,
        )
    }

    private val prColumns = listOf(TableColumn("RUN"), TableColumn("TITLE", truncatable = true), TableColumn("STATUS"))
    private val prRows =
        listOf(
            listOf(TableCell("svc#7"), TableCell("Fix typo"), status(RunStatus.SUCCESS)),
            listOf(TableCell("svc:feature/x#1234"), TableCell("Add retry to flaky deploy step"), status(RunStatus.FAILURE)),
        )

    @Spec("CLI-07")
    @Test
    fun `exact fit does not truncate`() {
        // 18 (RUN) + 2 + 30 (TITLE) + 2 + 7 (STATUS) = 59 columns.
        val lines = AlignedTableFormatter(color = false, maxWidth = 59).renderLines(prColumns, prRows)
        assertEquals("svc:feature/x#1234  Add retry to flaky deploy step  failure", lines[2])
        assertEquals("svc#7               Fix typo                        success", lines[1])
        assertTrue(lines.all { it.length <= 59 })
    }

    @Spec("CLI-07")
    @Test
    fun `one column over the limit truncates only the title with an ASCII ellipsis`() {
        val lines = AlignedTableFormatter(color = false, maxWidth = 58).renderLines(prColumns, prRows)
        assertEquals(
            listOf(
                "RUN                 TITLE                         STATUS",
                "svc#7               Fix typo                      success",
                "svc:feature/x#1234  Add retry to flaky deploy...  failure",
            ),
            lines,
        )
        assertTrue(lines.all { it.length <= 58 })
    }

    @Spec("CLI-07")
    @Test
    fun `title never shrinks below its header and run ids are never cut`() {
        val lines = AlignedTableFormatter(color = false, maxWidth = 20).renderLines(prColumns, prRows)
        assertEquals(
            listOf(
                "RUN                 TITLE  STATUS",
                "svc#7               Fi...  success",
                "svc:feature/x#1234  Ad...  failure",
            ),
            lines,
        )
    }

    @Spec("CLI-07")
    @Test
    fun `non-positive or absent max width disables truncation`() {
        val natural = AlignedTableFormatter(color = false).render(prColumns, prRows)
        assertEquals(natural, AlignedTableFormatter(color = false, maxWidth = 0).render(prColumns, prRows))
        assertEquals(natural, AlignedTableFormatter(color = false, maxWidth = -5).render(prColumns, prRows))
        assertFalse(natural.contains(AlignedTableFormatter.ELLIPSIS))
    }

    @Spec("CLI-07")
    @Test
    fun `truncation keeps astral code points whole`() {
        val columns = listOf(TableColumn("ID"), TableColumn("TITLE", truncatable = true))
        val rows = listOf(listOf(TableCell("1"), TableCell("😀😀😀😀😀😀😀😀")))
        // Natural width: 2 + 2 + 8 = 12; limit 11 leaves 7 title columns = 4 emoji + "...".
        val lines = AlignedTableFormatter(color = false, maxWidth = 11).renderLines(columns, rows)
        assertEquals(listOf("ID  TITLE", "1   😀😀😀😀..."), lines)
        assertTrue(lines[1].codePoints().noneMatch { it in 0xD800..0xDFFF }, "no lone surrogate after truncation")
    }

    @Spec("CLI-07")
    @Test
    fun `display width counts code points and ignores combining marks`() {
        assertEquals(3, AlignedTableFormatter.displayWidth("abc"))
        assertEquals(1, AlignedTableFormatter.displayWidth("é"))
        assertEquals(1, AlignedTableFormatter.displayWidth("😀"))
        assertEquals(0, AlignedTableFormatter.displayWidth(""))
    }

    @Spec("CLI-07")
    @Test
    fun `never emits trailing whitespace`() {
        val columns = listOf(TableColumn("A"), TableColumn("B"), TableColumn("C"))
        val rows =
            listOf(
                listOf(TableCell("x"), TableCell("y"), TableCell("", CellStyle.SUCCESS)),
                listOf(TableCell("longer  "), TableCell(""), TableCell(" \n ")),
                listOf(TableCell("z")),
            )
        for (colorOn in listOf(false, true)) {
            val lines = AlignedTableFormatter(color = colorOn).renderLines(columns, rows)
            assertEquals(listOf("A       B  C", "x       y", "longer", "z"), lines)
            assertTrue(lines.all { it == it.trimEnd() })
        }
    }

    @Spec("CLI-07")
    @Test
    fun `empty rows render header only and no columns render nothing`() {
        val formatter = AlignedTableFormatter(color = true, maxWidth = 40)
        val columns = listOf(TableColumn("RUN"), TableColumn("STATUS"))
        assertEquals(listOf("RUN  STATUS"), formatter.renderLines(columns, emptyList()))
        assertEquals("RUN  STATUS", formatter.render(columns, emptyList()))
        assertEquals(emptyList(), formatter.renderLines(emptyList(), emptyList()))
        assertEquals("", formatter.render(emptyList(), emptyList()))
    }

    @Spec("CLI-07")
    @Test
    fun `uses a fixed newline separator without a trailing newline`() {
        val formatter = AlignedTableFormatter(color = false)
        val out = formatter.render(runColumns, runRows)
        assertEquals(formatter.renderLines(runColumns, runRows).joinToString("\n"), out)
        assertFalse(out.contains('\r'))
        assertFalse(out.endsWith("\n"))
        assertEquals("\n", AlignedTableFormatter.LINE_SEPARATOR)
    }

    @Spec("CLI-07")
    @Test
    fun `rejects invalid table shapes`() {
        val formatter = AlignedTableFormatter(color = false)
        assertFailsWith<IllegalArgumentException> {
            formatter.renderLines(listOf(TableColumn("A", truncatable = true), TableColumn("B", truncatable = true)), emptyList())
        }
        assertFailsWith<IllegalArgumentException> {
            formatter.renderLines(listOf(TableColumn("A")), listOf(listOf(TableCell("1"), TableCell("2"))))
        }
    }

    @Spec("CLI-07")
    @Test
    fun `maps run statuses to semantic styles`() {
        assertEquals(CellStyle.SUCCESS, CellStyle.forRunStatus(RunStatus.SUCCESS))
        assertEquals(CellStyle.FAILURE, CellStyle.forRunStatus(RunStatus.FAILURE))
        assertEquals(CellStyle.WARNING, CellStyle.forRunStatus(RunStatus.UNSTABLE))
        assertEquals(CellStyle.ACTIVE, CellStyle.forRunStatus(RunStatus.RUNNING))
        assertEquals(CellStyle.ACTIVE, CellStyle.forRunStatus(RunStatus.QUEUED))
        assertEquals(CellStyle.MUTED, CellStyle.forRunStatus(RunStatus.ABORTED))
        assertEquals(CellStyle.MUTED, CellStyle.forRunStatus(RunStatus.NOT_BUILT))
        assertEquals(null, CellStyle.PLAIN.sgr)
    }

    @Spec("IO-01", "CLI-06")
    @Test
    fun `TtySanitizingOutputStream drops overlong CSI sequences without forging truncated SGR and handles chunk splits`() {
        val out = ByteArrayOutputStream()
        val stream = TtySanitizingOutputStream(out)
        val overlongForged = "before${esc}[" + "31;".repeat(25) + "?m" + "mid"
        val validSgr = "${esc}[32mok${esc}[0m"
        // Feed in tiny 3-byte chunks to exercise chunk boundaries across ESC/CSI/normal runs
        val combined = (overlongForged + validSgr).toByteArray(Charsets.UTF_8)
        var i = 0
        while (i < combined.size) {
            val step = minOf(3, combined.size - i)
            stream.write(combined, i, step)
            i += step
        }
        stream.flush()
        assertEquals("beforemid${esc}[32mok${esc}[0m", out.toString(Charsets.UTF_8))
    }
}
