package io.jnkscli.core.config

import io.jnkscli.core.io.AtomicFileWriter
import io.jnkscli.core.io.FileIo
import io.jnkscli.core.io.YamlCodec
import io.jnkscli.core.model.IdentifierRules
import io.jnkscli.core.model.Origin
import io.jnkscli.core.model.Spec
import io.jnkscli.core.model.UsageException
import java.nio.file.Path
import kotlin.io.path.isRegularFile

/**
 * Raw YAML reading and comment-preserving atomic writes for `config.yaml`, `profiles/<name>.yaml`,
 * and `profiles/<name>.aliases.yaml` (`CONFIG-01`, `CONFIG-03`, `CONFIG-05`).
 */
@Spec("CONFIG-01", "CONFIG-03", "CONFIG-05")
internal object ConfigFilesStore {
    private const val UTF8_BOM = "\uFEFF"
    private const val REPO_MATCH_KEY = "repo_match"
    private val TOP_LEVEL_KEY_REGEX = Regex("""^(?:"[^"]*"|'[^']*'|[a-zA-Z0-9_.-]+)\s*:""")
    private val YAML_KEYWORDS = setOf("null", "true", "false", "yes", "no", "on", "off", "~", "-", "---", "...")
    private val YAML_NUMERIC = Regex("""^[+-]?(?:\d+(?:\.\d*)?|\.\d+)(?:[eE][+-]?\d+)?$|^0x[0-9a-fA-F]+$""")
    private val LINE_SEPARATOR_CHARS = setOf('\u0085', '\u2028', '\u2029')

    fun loadGlobalConfig(configFile: Path): GlobalConfigYaml {
        if (!configFile.isRegularFile()) {
            return GlobalConfigYaml()
        }
        val text = FileIo.readUtf8(configFile)
        if (!YamlCodec.hasContent(text)) {
            return GlobalConfigYaml()
        }
        return YamlCodec.decode(
            GlobalConfigYaml.serializer(),
            text,
            sourceName = configFile.toString(),
            strict = true,
        )
    }

    fun loadProfileYaml(profilePath: Path): ProfileConfigYaml =
        YamlCodec.decode(
            ProfileConfigYaml.serializer(),
            FileIo.readUtf8(profilePath),
            sourceName = profilePath.toString(),
            strict = true,
        )

    fun loadAliasesOverlay(overlayPath: Path): AliasesOverlayYaml {
        val text = FileIo.readUtf8(overlayPath)
        if (!YamlCodec.hasContent(text)) {
            return AliasesOverlayYaml()
        }
        return YamlCodec.decode(
            AliasesOverlayYaml.serializer(),
            text,
            sourceName = overlayPath.toString(),
            strict = true,
        )
    }

    fun saveProfile(
        configDir: Path,
        profileName: String,
        profile: ProfileConfigYaml,
    ) {
        IdentifierRules.validateProfileName(profileName)
        Origin.normalizeBaseUrl(profile.url)
        if (profile.user.isBlank()) {
            throw UsageException("Profile '$profileName' user cannot be blank")
        }
        val profileFile = ConfigPaths.profileFile(ConfigPaths.profilesDir(configDir), profileName)
        AtomicFileWriter.writeUtf8(
            profileFile,
            YamlCodec.encode(ProfileConfigYaml.serializer(), profile),
        )
    }

    fun writeDefaultProfile(
        configDir: Path,
        profileName: String,
    ) {
        val configFile = ConfigPaths.configFile(configDir)
        val updatedContent =
            if (configFile.isRegularFile()) {
                updateDefaultProfilePreservingComments(FileIo.readUtf8(configFile), profileName)
            } else {
                YamlCodec.encode(GlobalConfigYaml.serializer(), GlobalConfigYaml(defaultProfile = profileName))
            }
        AtomicFileWriter.writeUtf8(configFile, updatedContent)
    }

    @Spec("CONFIG-07")
    fun upsertJobMapping(
        configDir: Path,
        profileName: String,
        alias: String,
        jobPath: String,
        repoMatch: String?,
    ): Path {
        val validProfile = IdentifierRules.validateProfileName(profileName)
        val validAlias = IdentifierRules.validateJobAlias(alias)
        val cleanPath = io.jnkscli.core.model.JenkinsJobPath.of(jobPath).value
        if (cleanPath.isEmpty()) {
            throw UsageException("Job path cannot be empty")
        }
        val profileFile = ConfigPaths.profileFile(ConfigPaths.profilesDir(configDir), validProfile)
        val existingText = FileIo.readUtf8(profileFile)
        val updatedText = upsertJobMappingPreservingComments(existingText, validAlias, cleanPath, repoMatch)
        // CONFIG-07: validate strict schema before touching disk so an unusual YAML layout can never corrupt the file.
        YamlCodec.decode(
            ProfileConfigYaml.serializer(),
            updatedText,
            sourceName = profileFile.toString(),
            strict = true,
        )
        AtomicFileWriter.writeUtf8(profileFile, updatedText)
        return profileFile
    }

    internal fun upsertJobMappingPreservingComments(
        existingContent: String,
        alias: String,
        jobPath: String,
        repoMatch: String?,
    ): String {
        val (hasBom, lineSep, rawLines) = splitLinesPreservingFormat(existingContent)
        val docEnd = rawLines.indexOfFirst(::isDocumentEndMarker).takeIf { it >= 0 } ?: rawLines.size
        val jobsHeaderIdx = findTopLevelJobsLine(rawLines, docEnd)
        if (jobsHeaderIdx == null) {
            appendNewJobsSection(rawLines, docEnd, alias, jobPath, repoMatch)
        } else {
            applyToExistingJobsSection(rawLines, jobsHeaderIdx, docEnd, alias, jobPath, repoMatch)
        }
        val prefix = if (hasBom) UTF8_BOM else ""
        return prefix + rawLines.joinToString(lineSep) + lineSep
    }

    private fun splitLinesPreservingFormat(existingContent: String): Triple<Boolean, String, MutableList<String>> {
        val hasBom = existingContent.startsWith(UTF8_BOM)
        val body = if (hasBom) existingContent.removePrefix(UTF8_BOM) else existingContent
        val lineSep = if ("\r\n" in body) "\r\n" else "\n"
        val rawLines = body.split("\r\n", "\n").toMutableList()
        if (rawLines.isNotEmpty() && rawLines.last().isEmpty()) {
            rawLines.removeLast()
        }
        return Triple(hasBom, lineSep, rawLines)
    }

    private fun applyToExistingJobsSection(
        rawLines: MutableList<String>,
        jobsHeaderIdx: Int,
        docEnd: Int,
        alias: String,
        jobPath: String,
        repoMatch: String?,
    ) {
        val header = parseMappingLine(rawLines[jobsHeaderIdx])!!
        val (inlineVal, commentPart) = splitValueAndComment(header.rest)
        if (inlineVal.replace(" ", "") == "{}") {
            val suffix = if (commentPart.isNotEmpty()) " $commentPart" else ""
            rawLines[jobsHeaderIdx] = "jobs:$suffix"
            rawLines.addAll(jobsHeaderIdx + 1, buildNewJobEntryLines("  ", alias, jobPath, repoMatch))
            return
        }
        val blockEnd = findBlockEnd(rawLines, jobsHeaderIdx + 1, docEnd, baseIndent = 0)
        val existingEntryRange = findJobEntryRange(rawLines, jobsHeaderIdx + 1, blockEnd, alias)
        if (existingEntryRange != null) {
            updateExistingJobEntry(rawLines, existingEntryRange, jobPath, repoMatch)
        } else {
            val childIndent = detectChildIndent(rawLines, jobsHeaderIdx + 1, blockEnd)
            val insertAt = findEntryInsertIndex(rawLines, jobsHeaderIdx + 1, blockEnd)
            rawLines.addAll(insertAt, buildNewJobEntryLines(childIndent, alias, jobPath, repoMatch))
        }
    }

    private fun findTopLevelJobsLine(
        lines: List<String>,
        docEnd: Int,
    ): Int? =
        (0 until docEnd).firstOrNull { idx ->
            val parsed = parseMappingLine(lines[idx]) ?: return@firstOrNull false
            parsed.indent.isEmpty() && parsed.unquotedKey == "jobs"
        }

    private fun appendNewJobsSection(
        lines: MutableList<String>,
        docEnd: Int,
        alias: String,
        jobPath: String,
        repoMatch: String?,
    ) {
        val block = mutableListOf<String>()
        if (docEnd > 0 && lines[docEnd - 1].isNotBlank()) {
            block.add("")
        }
        block.add("jobs:")
        block.addAll(buildNewJobEntryLines("  ", alias, jobPath, repoMatch))
        lines.addAll(docEnd, block)
    }

    private fun buildNewJobEntryLines(
        indent: String,
        alias: String,
        jobPath: String,
        repoMatch: String?,
    ): List<String> =
        buildList {
            add("$indent${formatYamlKey(alias)}:")
            add("$indent  path: ${quoteYamlScalar(jobPath)}")
            if (repoMatch != null) {
                add("$indent  repo_match: ${quoteYamlScalar(repoMatch)}")
            }
            add("$indent  triggerable: false")
        }

    private fun findBlockEnd(
        lines: List<String>,
        startIdx: Int,
        docEnd: Int,
        baseIndent: Int,
    ): Int {
        var idx = startIdx
        while (idx < docEnd) {
            val line = lines[idx]
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith('#')) {
                idx++
                continue
            }
            val indent = leadingSpaces(line)
            if (indent <= baseIndent && (baseIndent > 0 || TOP_LEVEL_KEY_REGEX.containsMatchIn(line))) {
                return idx
            }
            idx++
        }
        return docEnd
    }

    private fun findEntryInsertIndex(
        lines: List<String>,
        startIdx: Int,
        blockEnd: Int,
    ): Int {
        var idx = blockEnd
        while (idx > startIdx && lines[idx - 1].isBlank()) {
            idx--
        }
        return idx
    }

    private fun detectChildIndent(
        lines: List<String>,
        startIdx: Int,
        blockEnd: Int,
    ): String {
        for (idx in startIdx until blockEnd) {
            val trimmed = lines[idx].trim()
            if (trimmed.isEmpty() || trimmed.startsWith('#')) continue
            return " ".repeat(leadingSpaces(lines[idx]).coerceAtLeast(2))
        }
        return "  "
    }

    private fun findJobEntryRange(
        lines: List<String>,
        startIdx: Int,
        blockEnd: Int,
        alias: String,
    ): IntRange? {
        val childIndent = detectChildIndent(lines, startIdx, blockEnd).length
        var idx = startIdx
        while (idx < blockEnd) {
            val line = lines[idx]
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith('#')) {
                idx++
                continue
            }
            if (leadingSpaces(line) == childIndent && matchesYamlKey(trimmed, alias)) {
                val entryEnd = findBlockEnd(lines, idx + 1, blockEnd, baseIndent = childIndent)
                return idx until entryEnd
            }
            idx++
        }
        return null
    }

    private fun matchesYamlKey(
        trimmedLine: String,
        expectedKey: String,
    ): Boolean {
        val parsed = parseMappingLine(trimmedLine) ?: return false
        return parsed.unquotedKey == expectedKey
    }

    private data class JobEntryFields(
        val fieldIndent: String,
        val pathLineIdx: Int?,
        val repoMatchLineIdx: Int?,
    )

    private fun updateExistingJobEntry(
        lines: MutableList<String>,
        entryRange: IntRange,
        jobPath: String,
        repoMatch: String?,
    ) {
        val headerIdx = entryRange.first
        val entryIndent = leadingSpaces(lines[headerIdx])
        val fields = locateJobEntryFields(lines, entryRange, entryIndent)
        val fieldIndent = fields.fieldIndent
        val (effectivePathIdx, repoShift) = upsertPathField(lines, headerIdx, fieldIndent, fields.pathLineIdx, jobPath)
        val adjustedRepoIdx = fields.repoMatchLineIdx?.let { if (fields.pathLineIdx == null || it > fields.pathLineIdx) it + repoShift else it }
        upsertRepoMatchField(lines, effectivePathIdx, fieldIndent, adjustedRepoIdx, repoMatch)
    }

    private fun locateJobEntryFields(
        lines: List<String>,
        entryRange: IntRange,
        entryIndent: Int,
    ): JobEntryFields {
        val candidateLines =
            ((entryRange.first + 1)..entryRange.last).filter { idx ->
                val trimmed = lines[idx].trim()
                trimmed.isNotEmpty() && !trimmed.startsWith('#') && leadingSpaces(lines[idx]) > entryIndent
            }
        val fieldIndentLen =
            candidateLines.firstOrNull()?.let { leadingSpaces(lines[it]) }
                ?: return JobEntryFields(" ".repeat(entryIndent + 2), null, null)
        var pathLineIdx: Int? = null
        var repoMatchLineIdx: Int? = null
        for (idx in candidateLines) {
            if (leadingSpaces(lines[idx]) != fieldIndentLen) continue
            val key = parseMappingLine(lines[idx])?.unquotedKey
            if (key == "path") pathLineIdx = idx
            if (key == REPO_MATCH_KEY) repoMatchLineIdx = idx
        }
        return JobEntryFields(" ".repeat(fieldIndentLen), pathLineIdx, repoMatchLineIdx)
    }

    private fun upsertPathField(
        lines: MutableList<String>,
        headerIdx: Int,
        fieldIndent: String,
        pathLineIdx: Int?,
        jobPath: String,
    ): Pair<Int, Int> {
        if (pathLineIdx != null) {
            val removed = replaceFieldValueAndContinuations(lines, pathLineIdx, "path", jobPath)
            return pathLineIdx to -removed
        }
        lines.add(headerIdx + 1, "${fieldIndent}path: ${quoteYamlScalar(jobPath)}")
        return (headerIdx + 1) to 1
    }

    private fun upsertRepoMatchField(
        lines: MutableList<String>,
        pathLineIdx: Int,
        fieldIndent: String,
        repoMatchLineIdx: Int?,
        repoMatch: String?,
    ) {
        when {
            repoMatch != null && repoMatchLineIdx != null ->
                replaceFieldValueAndContinuations(lines, repoMatchLineIdx, REPO_MATCH_KEY, repoMatch)
            repoMatch != null ->
                lines.add(pathLineIdx + 1, "$fieldIndent$REPO_MATCH_KEY: ${quoteYamlScalar(repoMatch)}")
            repoMatchLineIdx != null -> {
                val parsed = parseMappingLine(lines[repoMatchLineIdx])
                val (valPart, _) = splitValueAndComment(parsed?.rest.orEmpty())
                lines.removeAt(repoMatchLineIdx)
                if (isBlockScalarIndicator(valPart)) {
                    removeIndentedContinuations(lines, repoMatchLineIdx)
                }
            }
        }
    }

    private fun replaceFieldValueAndContinuations(
        lines: MutableList<String>,
        lineIdx: Int,
        key: String,
        newValue: String,
    ): Int {
        val parsed = parseMappingLine(lines[lineIdx])!!
        val (valuePart, commentPart) = splitValueAndComment(parsed.rest)
        val suffix = if (commentPart.isNotEmpty()) " $commentPart" else ""
        lines[lineIdx] = "${parsed.indent}$key${parsed.separator}${quoteYamlScalar(newValue)}$suffix"
        return if (isBlockScalarIndicator(valuePart)) {
            removeIndentedContinuations(lines, lineIdx + 1)
        } else {
            0
        }
    }

    private data class MappingLine(
        val indent: String,
        val unquotedKey: String,
        val separator: String,
        val rest: String,
    )

    private fun parseMappingLine(line: String): MappingLine? {
        val indentLen = leadingSpaces(line)
        val body = line.substring(indentLen)
        if (body.isEmpty() || body.startsWith('#')) return null
        val colonIdx = findMappingColonIndex(body) ?: return null
        val rawKey = body.substring(0, colonIdx).trimEnd()
        val unquoted = unquoteYamlKey(rawKey) ?: return null
        val afterColon = body.substring(colonIdx + 1)
        val wsAfterColon = afterColon.takeWhile { it == ' ' || it == '\t' }
        return MappingLine(
            indent = line.substring(0, indentLen),
            unquotedKey = unquoted,
            separator = body.substring(rawKey.length, colonIdx + 1) + wsAfterColon,
            rest = afterColon.substring(wsAfterColon.length),
        )
    }

    private fun findMappingColonIndex(body: String): Int? {
        val first = body[0]
        return if (first == '"' || first == '\'') {
            findQuotedKeyColonIndex(body, first)
        } else {
            findUnquotedKeyColonIndex(body)
        }
    }

    private fun findQuotedKeyColonIndex(
        body: String,
        quote: Char,
    ): Int? {
        val closeIdx = findClosingQuoteIndex(body, quote) ?: return null
        var j = closeIdx + 1
        while (j < body.length && (body[j] == ' ' || body[j] == '\t')) j++
        return j.takeIf { it < body.length && body[it] == ':' }
    }

    private fun findClosingQuoteIndex(
        body: String,
        quote: Char,
    ): Int? {
        var i = 1
        while (i < body.length) {
            val ch = body[i]
            val skip = quoteSkipLength(body, i, ch, quote)
            if (skip > 0) {
                i += skip
                continue
            }
            if (ch == quote) return i
            i++
        }
        return null
    }

    private fun quoteSkipLength(
        body: String,
        idx: Int,
        ch: Char,
        quote: Char,
    ): Int =
        when {
            quote == '"' && ch == '\\' -> 2
            quote == '\'' && ch == '\'' && idx + 1 < body.length && body[idx + 1] == '\'' -> 2
            else -> 0
        }

    private fun findUnquotedKeyColonIndex(body: String): Int? =
        body.indices.firstOrNull { i -> body[i] == ':' && isWhitespaceOrEnd(body, i + 1) }

    private fun isWhitespaceOrEnd(
        text: String,
        index: Int,
    ): Boolean = index == text.length || text[index] == ' ' || text[index] == '\t'

    private fun unquoteYamlKey(rawKey: String): String? {
        if (rawKey.isEmpty()) return null
        return when {
            rawKey.length >= 2 && rawKey.startsWith('"') && rawKey.endsWith('"') -> rawKey.substring(1, rawKey.length - 1)
            rawKey.length >= 2 && rawKey.startsWith('\'') && rawKey.endsWith('\'') -> rawKey.substring(1, rawKey.length - 1).replace("''", "'")
            rawKey.startsWith('"') || rawKey.startsWith('\'') -> null
            else -> rawKey
        }
    }

    private fun splitValueAndComment(rest: String): Pair<String, String> {
        var activeQuote: Char? = null
        var i = 0
        while (i < rest.length) {
            val ch = rest[i]
            if (activeQuote == null && isCommentStart(rest, i, ch)) {
                return rest.substring(0, i).trim() to rest.substring(i).trimEnd()
            }
            val (nextQuote, step) = advanceQuoteState(rest, i, ch, activeQuote)
            activeQuote = nextQuote
            i += step
        }
        return rest.trim() to ""
    }

    private fun advanceQuoteState(
        rest: String,
        idx: Int,
        ch: Char,
        activeQuote: Char?,
    ): Pair<Char?, Int> {
        if (activeQuote == null) {
            return (ch.takeIf { it == '"' || it == '\'' }) to 1
        }
        val skip = quoteSkipLength(rest, idx, ch, activeQuote)
        if (skip > 0) return activeQuote to skip
        return (if (ch == activeQuote) null else activeQuote) to 1
    }

    private fun isCommentStart(
        text: String,
        index: Int,
        ch: Char,
    ): Boolean = ch == '#' && (index == 0 || text[index - 1] == ' ' || text[index - 1] == '\t')

    private fun isBlockScalarIndicator(valuePart: String): Boolean =
        valuePart.isEmpty() || valuePart.startsWith('|') || valuePart.startsWith('>')

    private fun formatYamlKey(key: String): String {
        val lower = key.lowercase()
        val needsQuoting = lower in YAML_KEYWORDS || YAML_NUMERIC.matches(key) || key.any { it in ":{}[],&*#?|-<>=!%@`\"'\\ " }
        return if (needsQuoting) quoteYamlScalar(key) else key
    }

    private fun leadingSpaces(line: String): Int = line.takeWhile { it == ' ' }.length

    private fun quoteYamlScalar(value: String): String =
        buildString(value.length + 2) {
            append('"')
            value.forEach { append(escapeYamlChar(it)) }
            append('"')
        }

    private fun escapeYamlChar(ch: Char): String =
        when (ch) {
            '\\' -> "\\\\"
            '"' -> "\\\""
            '\n' -> "\\n"
            '\r' -> "\\r"
            '\t' -> "\\t"
            else -> if (needsUnicodeEscape(ch)) "\\u${ch.code.toString(16).padStart(4, '0')}" else ch.toString()
        }

    private fun needsUnicodeEscape(ch: Char): Boolean =
        ch.code < 0x20 || ch.code == 0x7F || ch in LINE_SEPARATOR_CHARS

    private fun updateDefaultProfilePreservingComments(
        existingContent: String,
        profileName: String,
    ): String {
        val (hasBom, lineSep, rawLines) = splitLinesPreservingFormat(existingContent)
        val quotedValue = "\"$profileName\""
        val replacedIndex = findTopLevelDefaultProfileLine(rawLines)
        if (replacedIndex != null) {
            replaceDefaultProfileLine(rawLines, replacedIndex, quotedValue)
        } else {
            val insertAt = findTopLevelInsertIndex(rawLines)
            rawLines.add(insertAt, "default_profile: $quotedValue")
        }
        val prefix = if (hasBom) UTF8_BOM else ""
        return prefix + rawLines.joinToString(lineSep) + lineSep
    }

    private fun replaceDefaultProfileLine(
        rawLines: MutableList<String>,
        replacedIndex: Int,
        quotedValue: String,
    ) {
        val parsed = parseMappingLine(rawLines[replacedIndex])!!
        val (valuePart, commentPart) = splitValueAndComment(parsed.rest)
        val suffix = if (commentPart.isNotEmpty()) " $commentPart" else ""
        rawLines[replacedIndex] = "${parsed.indent}default_profile${parsed.separator}$quotedValue$suffix"
        // CONFIG-05: drop indented continuation lines when replacing a multi-line `default_profile:` scalar.
        if (isBlockScalarIndicator(valuePart)) {
            removeIndentedContinuations(rawLines, replacedIndex + 1)
        }
    }

    private fun removeIndentedContinuations(
        lines: MutableList<String>,
        startIndex: Int,
    ): Int {
        var removed = 0
        while (startIndex < lines.size) {
            val line = lines[startIndex]
            if (line.isEmpty() || (!line.startsWith(' ') && !line.startsWith('\t'))) break
            if (line.trimStart().startsWith('#')) break
            lines.removeAt(startIndex)
            removed++
        }
        return removed
    }

    private fun findTopLevelDefaultProfileLine(lines: List<String>): Int? {
        for (i in lines.indices) {
            val line = lines[i]
            if (isDocumentEndMarker(line)) break
            val parsed = parseMappingLine(line) ?: continue
            if (parsed.indent.isEmpty() && parsed.unquotedKey == "default_profile") return i
        }
        return null
    }

    private fun isDocumentEndMarker(line: String): Boolean {
        val trimmed = line.trimEnd()
        return trimmed == "..." || trimmed.startsWith("... ") || trimmed.startsWith("...\t") || trimmed.startsWith("...#")
    }

    private fun findTopLevelInsertIndex(lines: List<String>): Int {
        var idx = 0
        while (idx < lines.size) {
            val trimmed = lines[idx].trim()
            when {
                trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("%") -> idx += 1
                trimmed == "---" || trimmed.startsWith("--- ") -> return idx + 1
                else -> return idx
            }
        }
        return idx
    }
}
