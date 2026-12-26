package com.mezze.language.cli.spec

import com.mezze.language.cli.config.ConfigProblem
import com.mezze.language.cli.config.Source
import com.mezze.language.cli.config.Suggest

/**
 * The options a command line gives that its command does not have, or gives wrongly — each a [ConfigProblem],
 * reported before anything runs. A command that ignored an option it does not have would run without what
 * was asked of it.
 */
object OptionCheck {

    fun problems(line: CommandLine): List<ConfigProblem> {
        if (!line.path.all { it.checksOptions }) return emptyList()
        val shown = "mez " + line.path.joinToString(" ") { it.name }
        return line.options.mapNotNull { word ->
            val option = word.option ?: return@mapNotNull unknown(word.name, shown, line.accepted)
            when {
                option.takes == Takes.NOTHING && word.joined ->
                    problem(option.name, "`${option.name}` takes no value", "write `${option.name}` on its own")
                option.takes == Takes.JOINED_VALUE && !word.joined ->
                    problem(option.name, "`${option.name}` needs a value", "write `${option.name}=<${option.value!!.placeholder}>`")
                else -> null // A value left out of `--opt <v>` is the command's (or ConfigFlags') to report.
            }
        }
    }

    /** `mez chek`: the command that is not one, with the one it nearly was. */
    fun unknownCommand(word: String): ConfigProblem {
        val near = Suggest.closest(word, Commands.ALL.filter { !it.hidden }.map { it.name })
        return ConfigProblem("mez $word", Source.Default, null, "is not a mez command",
            if (near != null) "did you mean `mez $near`?" else "see `mez --help` for the commands")
    }

    private fun unknown(name: String, shown: String, accepted: List<Option>): ConfigProblem {
        val sameKind = accepted.filter { !it.hidden }.flatMap { it.names }.filter { it.startsWith("--") == name.startsWith("--") }
        val near = Suggest.closest(name, sameKind.distinct())
        return problem(name, "`$shown` has no option `$name`",
            if (near != null) "did you mean `$near`?" else "see `$shown --help` for its options")
    }

    private fun problem(flag: String, message: String, fix: String) = ConfigProblem(flag, Source.Flag(flag), null, message, fix)
}
