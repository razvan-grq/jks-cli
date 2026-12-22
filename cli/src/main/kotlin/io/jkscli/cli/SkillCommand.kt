package io.jkscli.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.parameters.options.option
import io.jkscli.core.io.AtomicFileWriter
import io.jkscli.core.model.RuntimeJksException
import io.jkscli.core.model.Spec
import java.nio.file.Path

/**
 * Prints the agent skill (`SKILL.md`) built into this binary, so it always matches the installed version.
 * Bytes are written unchanged: shells and consoles must not re-encode it.
 */
@Spec("CLI-05", "IO-01")
class SkillCommand : CliktCommand(name = "skill") {
    private val outputFile by option("-o", "--output", help = "Write the skill to this file")

    override fun help(context: Context): String = "Print the skill that teaches AI agents to use jks safely"

    override fun run() {
        val skill = readSkill()
        val out = outputFile
        if (out == null) {
            val rawOut = requireCliContext().deps.rawOut
            rawOut.write(skill)
            rawOut.flush()
        } else {
            AtomicFileWriter.writeBytes(Path.of(out), skill)
            echo("Saved the agent skill to $out", err = true)
        }
    }

    private fun readSkill(): ByteArray =
        SkillCommand::class.java.getResourceAsStream("/jks-skill.md")?.use { it.readBytes() }
            ?: throw RuntimeJksException("This build of jks does not include the agent skill")
}
