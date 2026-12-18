package io.jkscli.cli

import io.jkscli.core.model.RunStatus
import io.jkscli.core.model.Spec

/**
 * Subtle semantic colour for one table cell. It turns into an SGR foreground colour only when the formatter was built
 * with `color = true` (`CLI-07`).
 */
@Spec("CLI-07")
internal enum class CellStyle(
    internal val sgr: String?,
) {
    PLAIN(null),
    SUCCESS("32"),
    FAILURE("31"),
    WARNING("33"),
    ACTIVE("36"),
    MUTED("90"),
    ;

    companion object {
        /** Default status colours: success green, failure red, unstable yellow, queued/running cyan, aborted/not built grey. */
        fun forRunStatus(status: RunStatus): CellStyle =
            when (status) {
                RunStatus.SUCCESS -> SUCCESS
                RunStatus.FAILURE -> FAILURE
                RunStatus.UNSTABLE -> WARNING
                RunStatus.QUEUED, RunStatus.RUNNING -> ACTIVE
                RunStatus.ABORTED, RunStatus.NOT_BUILT -> MUTED
            }
    }
}

/** A column header. At most one column per table may be [truncatable] (e.g. a PR/MR `TITLE`). */
internal data class TableColumn(
    val header: String,
    val truncatable: Boolean = false,
)

/** One raw, possibly untrusted cell value; the formatter sanitizes it. */
internal data class TableCell(
    val text: String,
    val style: CellStyle = CellStyle.PLAIN,
)

/**
 * `gh`-style borderless aligned table for human-mode list output (`CLI-07`).
 *
 * - Pure and deterministic: it never reads env, TTY state or `System`. The caller decides [color]
 *   (stdout is a TTY, no `--no-color`, `NO_COLOR` unset) and [maxWidth] (`null` or `<= 0` means never truncate).
 * - Every header and cell goes through [TerminalSanitizer.sanitizeCell] (`CLI-06`) and is trimmed; widths are measured on that text.
 * - Columns are separated by [COLUMN_GAP]. Lines are joined with a fixed [LINE_SEPARATOR] `\n`, never the platform
 *   separator, and never end in whitespace.
 * - Only the single [TableColumn.truncatable] column shrinks, and never below its header width (minimum 4). Other columns
 *   (run IDs, statuses) are never cut, so IDs stay copy-pasteable and a line may still exceed [maxWidth].
 * - [ELLIPSIS] is ASCII `...`: `U+2026` cannot be encoded in legacy Windows console code pages (CP437/CP850) and prints as `?`.
 * - Width counts code points, combining marks as zero; known limitation: wide CJK/emoji (2 columns) and zero-width format characters (e.g. `U+200B`) count as one.
 * - SGR wraps only non-empty cell text, with padding outside the span, so visible alignment is identical with and without colour.
 * - A row shorter than the columns renders its missing cells empty; a longer row is a programming error.
 * - With no rows only the header line is rendered (callers print their own empty-state message instead); with no columns, nothing.
 */
@Spec("CLI-07")
internal class AlignedTableFormatter(
    private val color: Boolean,
    private val maxWidth: Int? = null,
) {
    /** Renders the table as lines joined by `\n`, without a trailing newline, ready for `echo(...)`. */
    fun render(
        columns: List<TableColumn>,
        rows: List<List<TableCell>>,
    ): String = renderLines(columns, rows).joinToString(LINE_SEPARATOR)

    /** Renders the header line followed by one line per row, each without a line separator. */
    fun renderLines(
        columns: List<TableColumn>,
        rows: List<List<TableCell>>,
    ): List<String> {
        if (columns.isEmpty()) return emptyList()
        require(columns.count { it.truncatable } <= 1) { "At most one table column may be truncatable" }
        require(rows.all { it.size <= columns.size }) { "A table row has more cells than the ${columns.size} columns" }

        val header = columns.map { prepare(TableCell(it.header)) }
        val body = rows.map { row -> List(columns.size) { i -> prepare(row.getOrNull(i) ?: EMPTY_CELL) } }
        val truncatableIndex = columns.indexOfFirst { it.truncatable }
        val widths = columnWidths(header, body, truncatableIndex)
        val grid = fitTruncatableColumn(listOf(header) + body, widths, truncatableIndex)
        return grid.map { renderRow(it, widths) }
    }

    private class PreparedCell(
        val text: String,
        val width: Int,
        val style: CellStyle,
    )

    private fun prepare(cell: TableCell): PreparedCell {
        val text = TerminalSanitizer.sanitizeCell(cell.text).trim()
        return PreparedCell(text, displayWidth(text), cell.style)
    }

    /** Truncates the truncatable column to its budget, then tightens that column to its widest remaining cell. */
    private fun fitTruncatableColumn(
        grid: List<List<PreparedCell>>,
        widths: IntArray,
        truncatableIndex: Int,
    ): List<List<PreparedCell>> {
        if (truncatableIndex < 0) return grid
        val limit = widths[truncatableIndex]
        val fitted = grid.map { row -> row.mapIndexed { i, cell -> if (i == truncatableIndex) truncate(cell, limit) else cell } }
        widths[truncatableIndex] = fitted.maxOf { it[truncatableIndex].width }
        return fitted
    }

    private fun truncate(
        cell: PreparedCell,
        limit: Int,
    ): PreparedCell {
        if (cell.width <= limit) return cell
        // CLI-07: limit is always > ELLIPSIS.length here, because a column never shrinks below MIN_TRUNCATED_WIDTH.
        val text = takeColumns(cell.text, limit - ELLIPSIS.length).trimEnd() + ELLIPSIS
        return PreparedCell(text, displayWidth(text), cell.style)
    }

    private fun columnWidths(
        header: List<PreparedCell>,
        body: List<List<PreparedCell>>,
        truncatableIndex: Int,
    ): IntArray {
        val widths = IntArray(header.size) { i -> maxOf(header[i].width, body.maxOfOrNull { it[i].width } ?: 0) }
        val budget = maxWidth?.takeIf { it > 0 }
        if (truncatableIndex < 0 || budget == null) return widths

        val overflow = widths.sum() + COLUMN_GAP.length * (widths.size - 1) - budget
        if (overflow > 0) {
            val natural = widths[truncatableIndex]
            val floor = minOf(natural, maxOf(header[truncatableIndex].width, MIN_TRUNCATED_WIDTH))
            widths[truncatableIndex] = maxOf(floor, natural - overflow)
        }
        return widths
    }

    private fun renderRow(
        cells: List<PreparedCell>,
        widths: IntArray,
    ): String {
        val line = StringBuilder()
        cells.forEachIndexed { i, cell ->
            line.append(styled(cell.text, cell.style))
            if (i < cells.lastIndex) {
                line.append(" ".repeat(widths[i] - cell.width + COLUMN_GAP.length))
            }
        }
        return line.toString().trimEnd()
    }

    private fun styled(
        text: String,
        style: CellStyle,
    ): String =
        when {
            !color || style.sgr == null || text.isEmpty() -> text
            else -> "$SGR_START${style.sgr}m$text$SGR_RESET"
        }

    companion object {
        /** Fixed line separator for every platform (`CLI-07`). */
        const val LINE_SEPARATOR: String = "\n"

        /** Borderless gap between columns. */
        const val COLUMN_GAP: String = "  "

        /** ASCII so it survives legacy Windows console code pages, where `U+2026` would print as `?`. */
        const val ELLIPSIS: String = "..."

        /** Narrowest truncated column: one visible code point plus [ELLIPSIS]. */
        private const val MIN_TRUNCATED_WIDTH: Int = 4
        private const val SGR_START: String = "\u001b["
        private const val SGR_RESET: String = "\u001b[0m"
        private val EMPTY_CELL = TableCell("")

        /** Terminal columns of already-sanitized [text]: one per code point, zero for combining marks. */
        fun displayWidth(text: String): Int {
            var width = 0
            var i = 0
            while (i < text.length) {
                val cp = text.codePointAt(i)
                width += codePointWidth(cp)
                i += Character.charCount(cp)
            }
            return width
        }

        private fun codePointWidth(cp: Int): Int =
            when (Character.getType(cp)) {
                Character.NON_SPACING_MARK.toInt(), Character.ENCLOSING_MARK.toInt() -> 0
                else -> 1
            }

        /** Longest prefix of [text] that fits in [budget] columns, never splitting a code point. */
        private fun takeColumns(
            text: String,
            budget: Int,
        ): String {
            val out = StringBuilder()
            var used = 0
            var i = 0
            while (i < text.length) {
                val cp = text.codePointAt(i)
                val w = codePointWidth(cp)
                if (used + w > budget) break
                out.appendCodePoint(cp)
                used += w
                i += Character.charCount(cp)
            }
            return out.toString()
        }
    }
}
