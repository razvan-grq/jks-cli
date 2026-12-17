package io.jkscli.cli

import com.github.ajalt.clikt.completion.CompletionGenerator
import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.types.choice
import io.jkscli.core.model.Spec

@Spec("CLI-04")
class CompletionCommand : CliktCommand(name = "completion") {
    private val shell by argument(name = "shell", help = "Target shell").choice("zsh", "bash", "fish")

    override fun run() {
        val root = currentContext.parent?.command ?: this
        val script = CompletionGenerator.generateCompletionForCommand(root, shell)
        echo(script, trailingNewline = false)
    }
}
