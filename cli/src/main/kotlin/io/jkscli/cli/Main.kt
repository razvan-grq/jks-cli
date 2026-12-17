package io.jkscli.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.main
import com.github.ajalt.clikt.parameters.options.versionOption

class JksCommand : CliktCommand(name = "jks") {
    init {
        versionOption("0.1.0-SNAPSHOT")
    }

    override fun run() {
        echo("jks skeleton ready")
    }
}

fun main(args: Array<String>) = JksCommand().main(args)
