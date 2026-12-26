package com.mezze.language.cli.spec

/**
 * A command's words read against its [Grammar]: which subcommand they name, which options they give with
 * which values, which argument each remaining word is. The one reading of a command line that the help,
 * [UsageCheck] and completion share.
 */
class CommandLine private constructor(
    /** The command, then each subcommand named: `mez toolchain pin 0.1` is `[toolchain, pin]`. */
    val path: List<Command>,
    val words: List<Word>,
    /** An option at the very end whose value would come next (`mez check --app`): completion offers it. */
    val awaitingValue: Option?,
) {
    /** One word of the command line, by what it is. */
    sealed interface Word {
        val at: Int

        /** An option given. [option] is null when the command has none of that [name]. */
        data class Opt(override val at: Int, val name: String, val option: Option?, val value: String?, val joined: Boolean) : Word {
            /** As typed: `--app web`, `--count=5`. */
            val typed: String get() = if (value == null) name else if (joined) "$name=$value" else "$name $value"
        }

        data class Subcommand(override val at: Int, val command: Command) : Word

        /** An argument. [argument] is null when the command takes no more of them. */
        data class Arg(override val at: Int, val text: String, val argument: Argument?) : Word

        /** `--`: what follows is the program's. */
        data class ProgramArgs(override val at: Int) : Word
    }

    val command: Command get() = path.last()

    /** Every option the command line may give here: those of the command and of each subcommand named. */
    val accepted: List<Option> get() = path.flatMap { it.accepted }.distinct()

    val options: List<Word.Opt> get() = words.filterIsInstance<Word.Opt>()
    val arguments: List<Word.Arg> get() = words.filterIsInstance<Word.Arg>()

    /** The leaves of [command]'s grammar these words give: what excludes the rest ([excludedBy]). */
    val given: List<Grammar.Leaf>
        get() = options.mapNotNull { it.option } + arguments.mapNotNull { it.argument }

    companion object {

        fun read(command: Command, args: List<String>): CommandLine {
            val path = mutableListOf(command)
            val words = mutableListOf<Word>()
            var awaiting: Option? = null
            var i = 0
            while (i < args.size) {
                val a = args[i]
                val here = path.last()
                when {
                    a == "--" -> { words += Word.ProgramArgs(i); break }
                    isOption(a, path) -> {
                        val name = if (a.startsWith("--")) a.substringBefore('=') else a
                        val option = path.flatMap { it.accepted }.firstOrNull { name in it.names }
                        val joined = a.startsWith("--") && '=' in a
                        var value = if (joined) a.substringAfter('=') else null
                        if (option != null && !joined && option.valueFollows) {
                            val next = args.getOrNull(i + 1)
                            when {
                                next == null -> awaiting = option
                                next != "--" && (option.takes == Takes.DASHED_VALUE || !next.startsWith("-")) -> { value = next; i++ }
                            }
                        }
                        words += Word.Opt(i, name, option, value, joined)
                    }
                    // A subcommand is named before any argument: after one, a word is an argument.
                    words.none { it is Word.Arg } && here.subcommand(a) != null -> {
                        val sub = here.subcommand(a)!!
                        path += sub
                        words += Word.Subcommand(i, sub)
                    }
                    else -> {
                        val taken = words.count { it is Word.Arg }
                        val argument = here.arguments.getOrNull(taken) ?: here.arguments.lastOrNull()?.takeIf { it.many }
                        words += Word.Arg(i, a, argument)
                    }
                }
                i++
            }
            return CommandLine(path, words, awaiting)
        }

        /**
         * `--name` or `--name=v`, a lone `-x`, or any spelling the command declares (`-O2`). Not `-1` or `->`
         * (code, a type), nor any `-x` in a command whose argument is code ([Command.freeText]).
         */
        private fun isOption(word: String, path: List<Command>): Boolean {
            val command = path.last()
            if (command.freeText && !word.startsWith("--")) return false
            return (word.startsWith("--") && word.length > 2) ||
                (word.length == 2 && word[0] == '-' && word[1].isLetter()) ||
                path.any { c -> c.accepted.any { word in it.names } }
        }
    }
}
