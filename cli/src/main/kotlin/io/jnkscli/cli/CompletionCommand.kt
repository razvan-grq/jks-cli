package io.jnkscli.cli

import com.github.ajalt.clikt.completion.CompletionGenerator
import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.types.enum
import io.jnkscli.core.model.Spec

internal enum class CompletionShell(val cliName: String) {
    ZSH("zsh"),
    BASH("bash"),
    FISH("fish"),
    POWERSHELL("powershell"),
}

@Spec("CLI-04", "RELEASE-04")
class CompletionCommand : CliktCommand(name = "completion") {
    private val shell by argument(name = "shell", help = "Target shell").enum<CompletionShell>(key = CompletionShell::cliName)

    override fun run() {
        val root = currentContext.parent?.command ?: this
        val script =
            when (shell) {
                CompletionShell.POWERSHELL -> PowerShellCompletionGenerator.generate(root)
                CompletionShell.ZSH,
                CompletionShell.BASH,
                CompletionShell.FISH,
                -> CompletionGenerator.generateCompletionForCommand(root, shell.cliName)
            }
        echo(script, trailingNewline = false)
    }
}
