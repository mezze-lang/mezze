package com.mezze.language.cli.spec

import com.mezze.language.cli.config.ConfigProblem
import com.mezze.language.cli.config.Source
import com.mezze.language.cli.config.Suggest

/**
 * What in a command line its command's [Grammar] does not allow — each a [ConfigProblem], reported before
 * anything runs: an option it does not have, one given its value wrongly, words that cannot go together, an
 * argument too many, a subcommand that is not one. Nothing here knows a command by name: it is all read off
 * the grammar.
 */
object UsageCheck {

    fun problems(line: CommandLine): List<ConfigProblem> {
        if (!line.path.all { it.checked }) return emptyList()
        val invoked = "mez " + line.path.joinToString(" ") { it.name }
        return line.options.mapNotNull { optionProblem(it, invoked, line) } +
            line.arguments.mapNotNull { argumentProblem(it, invoked, line.command) } +
            conflicts(line, invoked)
    }

    /** `mez chek`: the command that is not one, with the one it nearly was. */
    fun unknownCommand(word: String): ConfigProblem = notACommand(word, "mez", Commands.ALL)

    private fun optionProblem(word: CommandLine.Word.Opt, invoked: String, line: CommandLine): ConfigProblem? {
        val option = word.option ?: return unknownOption(word.name, invoked, line.accepted)
        option.retired?.let { return flag(option.name, null, "`${option.name}` ${it.why}", "use `${it.use}`${it.note}") }
        return when {
            option.takes == Takes.NOTHING && word.joined ->
                flag(option.name, null, "`${option.name}` takes no value", "write `${option.name}` on its own")
            option.takes == Takes.JOINED_VALUE && !word.joined ->
                flag(option.name, null, "`${option.name}` needs a value", "write `${option.usage}`")
            else -> null // A value left out of `--opt <v>` is the command's (or ConfigFlags') to report.
        }
    }

    /** An option the command does not have: the nearest it does, and the commands that have this one. */
    private fun unknownOption(name: String, invoked: String, accepted: List<Option>): ConfigProblem {
        val sameKind = accepted.filter { !it.hidden }.flatMap { it.names }.filter { it.startsWith("--") == name.startsWith("--") }
        val near = Suggest.closest(name, sameKind.distinct())
        val elsewhere = Commands.having(name).map { "`mez ${it.name}`" }
        return flag(name, null,
            "`$invoked` has no option `$name`" + if (elsewhere.isEmpty()) "" else "; it is for ${elsewhere.listed()}",
            if (near != null) "did you mean `$near`?" else "see `$invoked --help` for its options")
    }

    /** A word where the command takes no (more) arguments: a subcommand that is not one, or one too many. */
    private fun argumentProblem(word: CommandLine.Word.Arg, invoked: String, command: Command): ConfigProblem? {
        if (word.argument != null) return null
        if (command.subcommands.isNotEmpty()) return notACommand(word.text, invoked, command.subcommands)
        val takes = command.arguments
        return ConfigProblem(word.text, Source.Default, null,
            if (takes.isEmpty()) "`$invoked` takes no arguments" else "is an argument too many: `$invoked` takes ${takes.joinToString(" ") { it.label }}",
            "see `$invoked --help`")
    }

    /** Two words of different choices of one [Grammar.OneOf]: the later can't be used with the earlier. */
    private fun conflicts(line: CommandLine, invoked: String): List<ConfigProblem> {
        val given = line.words.mapNotNull { w -> leafOf(w)?.let { w to it } }
        val grammar = line.command.grammar
        return given.mapIndexedNotNull { i, (later, leaf) ->
            val (earlier, oneOf) = given.take(i).firstNotNullOfOrNull { (w, l) -> grammar.conflict(l, leaf)?.let { w to it } }
                ?: return@mapIndexedNotNull null
            val takes = oneOf.choices.map { "${it.label} (`${it.grammar.written()}`)" }.listed(" or ")
            val message = "can't be used with `${typed(earlier)}`: `$invoked` takes one of $takes"
            val fix = "run `$invoked ${typed(earlier)}`, or `$invoked ${typed(later)}`"
            when (later) {
                is CommandLine.Word.Opt -> flag(later.name, later.value?.let { "\"$it\"" }, message, fix)
                else -> ConfigProblem(typed(later), Source.Default, null, message, fix)
            }
        }
    }

    private fun leafOf(word: CommandLine.Word): Grammar.Leaf? = when (word) {
        is CommandLine.Word.Opt -> word.option
        is CommandLine.Word.Arg -> word.argument
        else -> null
    }

    private fun typed(word: CommandLine.Word): String = when (word) {
        is CommandLine.Word.Opt -> word.typed
        is CommandLine.Word.Arg -> word.text
        is CommandLine.Word.Subcommand -> word.command.name
        is CommandLine.Word.ProgramArgs -> "--"
    }

    private fun notACommand(word: String, invoked: String, commands: List<Command>): ConfigProblem {
        val near = Suggest.closest(word, commands.filter { !it.hidden }.map { it.name })
        return ConfigProblem("$invoked $word", Source.Default, null, "is not a${if (invoked == "mez") "" else " `$invoked`"} command",
            if (near != null) "did you mean `$invoked $near`?" else "see `$invoked --help` for the commands")
    }

    private fun flag(name: String, value: String?, message: String, fix: String) = ConfigProblem(name, Source.Flag(name), value, message, fix)

    /** `a`, `a and b`, `a, b and c`. */
    private fun List<String>.listed(last: String = " and "): String =
        if (size <= 1) joinToString("") else dropLast(1).joinToString(", ") + last + last()
}
