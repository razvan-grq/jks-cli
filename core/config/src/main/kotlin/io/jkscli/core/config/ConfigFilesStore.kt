package io.jkscli.core.config

import io.jkscli.core.io.AtomicFileWriter
import io.jkscli.core.io.FileIo
import io.jkscli.core.io.YamlCodec
import io.jkscli.core.model.IdentifierRules
import io.jkscli.core.model.Origin
import io.jkscli.core.model.Spec
import io.jkscli.core.model.UsageException
import java.nio.file.Path
import kotlin.io.path.isRegularFile

/**
 * Raw YAML reading and comment-preserving atomic writes for `config.yaml`, `profiles/<name>.yaml`,
 * and `profiles/<name>.aliases.yaml` (`CONFIG-01`, `CONFIG-03`, `CONFIG-05`).
 */
@Spec("CONFIG-01", "CONFIG-03", "CONFIG-05")
internal object ConfigFilesStore {
    private val TOP_LEVEL_DEFAULT_PROFILE_REGEX = Regex("""^(default_profile\s*:\s*)([^#]*?)(#.*)?$""")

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

    private fun updateDefaultProfilePreservingComments(
        existingContent: String,
        profileName: String,
    ): String {
        val hasBom = existingContent.startsWith('\uFEFF')
        val body = if (hasBom) existingContent.removePrefix("\uFEFF") else existingContent
        val lineSep = if ("\r\n" in body) "\r\n" else "\n"
        val rawLines = body.split("\r\n", "\n").toMutableList()
        if (rawLines.isNotEmpty() && rawLines.last().isEmpty()) {
            rawLines.removeLast()
        }

        val quotedValue = "\"$profileName\""
        val replacedIndex = findTopLevelDefaultProfileLine(rawLines)
        if (replacedIndex != null) {
            replaceDefaultProfileLine(rawLines, replacedIndex, quotedValue)
        } else {
            val insertAt = findTopLevelInsertIndex(rawLines)
            rawLines.add(insertAt, "default_profile: $quotedValue")
        }
        val prefix = if (hasBom) "\uFEFF" else ""
        return prefix + rawLines.joinToString(lineSep) + lineSep
    }

    private fun replaceDefaultProfileLine(
        rawLines: MutableList<String>,
        replacedIndex: Int,
        quotedValue: String,
    ) {
        val match = TOP_LEVEL_DEFAULT_PROFILE_REGEX.matchEntire(rawLines[replacedIndex])!!
        val valuePart = match.groupValues[2].trim()
        val commentPart = match.groupValues[3]
        val suffix = if (commentPart.isNotEmpty()) " $commentPart" else ""
        rawLines[replacedIndex] = "${match.groupValues[1]}$quotedValue$suffix"
        // CONFIG-05: drop indented continuation lines when replacing a multi-line `default_profile:` scalar.
        if (valuePart.isEmpty() || valuePart.startsWith('|') || valuePart.startsWith('>')) {
            removeIndentedContinuations(rawLines, replacedIndex + 1)
        }
    }

    private fun removeIndentedContinuations(
        lines: MutableList<String>,
        startIndex: Int,
    ) {
        while (startIndex < lines.size) {
            val line = lines[startIndex]
            if (line.isEmpty() || (!line.startsWith(' ') && !line.startsWith('\t'))) break
            if (line.trimStart().startsWith('#')) break
            lines.removeAt(startIndex)
        }
    }

    private fun findTopLevelDefaultProfileLine(lines: List<String>): Int? {
        for (i in lines.indices) {
            val line = lines[i]
            if (isDocumentEndMarker(line)) break
            if (TOP_LEVEL_DEFAULT_PROFILE_REGEX.matches(line)) return i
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
