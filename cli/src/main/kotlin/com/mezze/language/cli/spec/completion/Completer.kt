package com.mezze.language.cli.spec.completion

import com.mezze.language.cli.spec.CommandLine
import com.mezze.language.cli.spec.Commands
import com.mezze.language.cli.spec.Option
import com.mezze.language.cli.spec.Options
import com.mezze.language.cli.spec.Takes
import java.io.File

/** What completes a word: these candidates, or file names, which the shell completes itself. */
sealed interface Answer {
    data class Candidates(val list: List<Candidate>) : Answer
    /** File names; [mzOnly]: `.mz` files (and the directories that lead to them). */
    data class Files(val mzOnly: Boolean) : Answer
    data object Directories : Answer

    companion object {
        val NONE = Candidates(emptyList())
    }
}

data class Candidate(val value: String, val help: String = "")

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
            return if (current.startsWith("-")) optionCandidates(Options.TOP).matching(current)
            else Answer.Candidates(Commands.ALL.filter { !it.hidden }.map { Candidate(it.name, it.summary) }).matching(current)
        }
        val command = Commands.find(before[at]) ?: return Answer.NONE
        val line = CommandLine.read(command, before.drop(at + 1))
        if (line.words.any { it is CommandLine.Word.ProgramArgs }) return Answer.NONE

        // `--app <TAB>`: the value of the option just before.
        line.awaitingValue?.let { return ValueSources.of(it.value!!, cwd).matching(current) }

        // `--app=<TAB>`: the option's values, each written with the option.
        if (current.startsWith("--") && '=' in current) {
            val name = current.substringBefore('=')
            val option = line.accepted.firstOrNull { name in it.names }
            val value = option?.value ?: return Answer.NONE
            return when (val answer = ValueSources.of(value, cwd)) {
                is Answer.Candidates -> Answer.Candidates(answer.list.map { it.copy(value = "$name=${it.value}") }).matching(current)
                else -> answer
            }
        }

        // `--<TAB>`: the command's own options, less those already given once.
        if (current.startsWith("-")) {
            val given = line.options.mapNotNull { it.option }.toSet()
            val offered = (line.command.options + Options.HELP).filter { !it.hidden && (it.repeatable || it !in given) }
            return optionCandidates(offered).matching(current)
        }

        // A subcommand, while none is named; else the next argument the command takes.
        val subcommands = line.command.subcommands.filter { !it.hidden }
        if (subcommands.isNotEmpty()) return Answer.Candidates(subcommands.map { Candidate(it.name, it.summary) }).matching(current)
        val arguments = line.command.arguments
        val next = arguments.getOrNull(line.arguments.size) ?: arguments.lastOrNull()?.takeIf { it.many } ?: return Answer.NONE
        return ValueSources.of(next.kind, cwd).matching(current)
    }

    /** An option as completion writes it: `--count=` for one whose value is joined, so the value follows. */
    private fun optionCandidates(options: List<Option>): Answer.Candidates = Answer.Candidates(options.flatMap { o ->
        val written = if (o.takes == Takes.JOINED_VALUE) "${o.name}=" else o.name
        listOf(Candidate(written, o.help)) + o.aliases.map { Candidate(it, o.help) }
    })

    private fun Answer.matching(prefix: String): Answer =
        if (this is Answer.Candidates) Answer.Candidates(list.filter { it.value.startsWith(prefix) }) else this
}
