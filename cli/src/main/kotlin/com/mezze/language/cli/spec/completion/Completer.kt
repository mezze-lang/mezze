package com.mezze.language.cli.spec.completion

import com.mezze.language.cli.spec.CommandLine
import com.mezze.language.cli.spec.Commands
import com.mezze.language.cli.spec.Option
import com.mezze.language.cli.spec.Options
import com.mezze.language.cli.spec.Takes
import com.mezze.language.cli.spec.excludedBy
import java.io.File

data class Candidate(val value: String, val help: String = "")

/** What completes a word: the candidates mez names, and file names the shell completes itself, or both. */
data class Answer(val candidates: List<Candidate> = emptyList(), val files: Files? = null) {

    /** Which file names: any, `.mz` files (and the directories leading to them), or directories. */
    enum class Files { ANY, MZ, DIRS }

    operator fun plus(other: Answer) = Answer(candidates + other.candidates, files ?: other.files)

    /** The candidates [prefix] could become; file names the shell matches itself. */
    fun matching(prefix: String) = copy(candidates = candidates.filter { it.value.startsWith(prefix) })

    companion object {
        val NONE = Answer()
        fun of(candidates: List<Candidate>) = Answer(candidates)
    }
}

/** The candidates for the word under the cursor, from what the words before it say. */
object Completer {

    /** [words]: the command line after `mez`; [index]: the word being completed (it may be `""`). */
    fun complete(words: List<String>, index: Int, cwd: File): Answer {
        val current = words.getOrElse(index) { "" }
        val before = words.take(index)
        if (before.lastOrNull() == "--explain") return ValueSources.errorCodes().matching(current)

        // Before the command: a command, or one of mez's own options (`+<version>` picks a toolchain).
        val at = before.indexOfFirst { !it.startsWith("-") && !it.startsWith("+") }
        if (at < 0) {
            return if (current.startsWith("-")) options(Options.TOP).matching(current)
            else Answer.of(Commands.ALL.filter { !it.hidden }.map { Candidate(it.name, it.summary) }).matching(current)
        }
        val command = Commands.find(before[at]) ?: return Answer.NONE
        val line = CommandLine.read(command, before.drop(at + 1))
        if (line.words.any { it is CommandLine.Word.ProgramArgs }) return Answer.NONE

        // `--app <TAB>`: the value of the option just before.
        line.awaitingValue?.let { return ValueSources.of(it.value!!, cwd).matching(current) }

        // `--app=<TAB>`: the option's values, each written with the option.
        if (current.startsWith("--") && '=' in current) {
            val name = current.substringBefore('=')
            val value = line.accepted.firstOrNull { name in it.names }?.value ?: return Answer.NONE
            val values = ValueSources.of(value, cwd)
            return values.copy(candidates = values.candidates.map { it.copy(value = "$name=${it.value}") }).matching(current)
        }

        if (current.startsWith("-")) return options(offered(line)).matching(current)

        // What the command takes next: a subcommand while none is named, else its next argument — unless a word
        // given rules it out (`mez check --app-all` takes no file). On an empty word its options too, as cargo
        // and git offer them: `mez check <TAB>` is `--types`, `--app`… and files.
        val subcommands = line.command.subcommands.filter { !it.hidden }
        val next = if (subcommands.isNotEmpty()) {
            Answer.of(subcommands.map { Candidate(it.name, it.summary) })
        } else {
            val arguments = line.command.arguments
            val argument = arguments.getOrNull(line.arguments.size) ?: arguments.lastOrNull()?.takeIf { it.many }
            argument?.takeIf { it !in excluded(line) }?.let { ValueSources.of(it.kind, cwd) } ?: Answer.NONE
        }
        return (if (current.isEmpty()) next + options(offered(line)) else next).matching(current)
    }

    /** The command's own options, less those given once and those a word given rules out. */
    private fun offered(line: CommandLine): List<Option> {
        val given = line.options.mapNotNull { it.option }.toSet()
        val excluded = excluded(line)
        return (line.command.options + Options.HELP).filter { !it.hidden && (it.repeatable || it !in given) && it !in excluded }
    }

    /** What the words given rule out: the other choices of each [com.mezze.language.cli.spec.Grammar.OneOf] they are in. */
    private fun excluded(line: CommandLine) = line.command.grammar.excludedBy(line.given)

    /** Options as completion writes them: `--count=` for one whose value is joined, so the value follows. */
    private fun options(options: List<Option>): Answer = Answer.of(options.flatMap { o ->
        val written = if (o.takes == Takes.JOINED_VALUE) "${o.name}=" else o.name
        listOf(Candidate(written, o.help)) + o.aliases.map { Candidate(it, o.help) }
    })
}
