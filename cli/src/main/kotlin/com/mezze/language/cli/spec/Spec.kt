package com.mezze.language.cli.spec

/*
 * What a `mez` command line may say, declared once ([Commands]) as a [Grammar] per command. The help ([Help]),
 * the check of a command line ([UsageCheck]) and tab completion (completion.Completer) are all derived from
 * it through [CommandLine], so none of them can drift from another — or from what the commands accept.
 */

/** What a value is: what completion offers for it. */
enum class ValueKind { TEXT, NUMBER, CHOICE, APP, MZ_FILE, PATH, DIR, ERROR_CODE, TOOLCHAIN, CONFIG_KEY }

/** The value an option takes. */
data class Value(
    /** How the help writes it: `--app <name>`. */
    val placeholder: String,
    val kind: ValueKind = ValueKind.TEXT,
    /** The values a [ValueKind.CHOICE] may be. */
    val choices: List<String> = emptyList(),
)

/** How an option takes its value. */
enum class Takes {
    /** `--types`: no value. */
    NOTHING,
    /** `--app <name>` or `--app=<name>`. */
    VALUE,
    /** `--count=<N>` only: the command reads it that way. */
    JOINED_VALUE,
    /** `--native` or `--native=full`. */
    OPTIONAL_VALUE,
    /** `--jvm-opt -Xmx2g`: a value that may itself start with `-`. */
    DASHED_VALUE,
}

/** An option: a [Grammar.Leaf], given at most once unless [repeatable]. */
data class Option(
    val name: String,
    val help: String,
    val value: Value? = null,
    val takes: Takes = if (value == null) Takes.NOTHING else Takes.VALUE,
    val short: String? = null,
    val aliases: List<String> = emptyList(),
    val repeatable: Boolean = false,
    /** Accepted, but neither listed in help nor completed: for tools and tests. */
    val hidden: Boolean = false,
    /** A spelling that is gone: refused, saying what replaced it. */
    val retired: Retired? = null,
) : Grammar.Leaf {
    init {
        require((value == null) == (takes == Takes.NOTHING)) { "$name: a value and how it is taken go together" }
    }

    val names: List<String> get() = listOf(name) + aliases + listOfNotNull(short)

    /** The next argument is this option's value (`--app web`), rather than `=`-joined or absent. */
    val valueFollows: Boolean get() = takes == Takes.VALUE || takes == Takes.DASHED_VALUE

    /** `--app <name>`, `--native[=quick|full]`, `--count=<N>`: the option as a usage line writes it. */
    val usage: String
        get() {
            val v = value
            return when (takes) {
                Takes.NOTHING -> name
                Takes.OPTIONAL_VALUE -> "$name[=${v!!.choices.takeIf { it.isNotEmpty() }?.joinToString("|") ?: "<${v.placeholder}>"}]"
                Takes.JOINED_VALUE -> "$name=<${v!!.placeholder}>"
                Takes.VALUE, Takes.DASHED_VALUE -> "$name <${v!!.placeholder}>"
            }
        }

    /** `-n, --native[=quick|full]`: as the help's option list writes it, with its other names. */
    val label: String get() = (listOfNotNull(short) + usage + aliases).joinToString(", ")
}

/** Why an option's spelling is gone ("was renamed"), what to write instead, and anything more to say. */
data class Retired(val why: String, val use: String, val note: String = "")

/** A positional argument: a [Grammar.Leaf], matched to the command line's arguments in grammar order. */
data class Argument(
    val placeholder: String,
    val help: String,
    val kind: ValueKind = ValueKind.TEXT,
    val required: Boolean = false,
    /** Any number of them (`mez fmt a.mz b.mz`). */
    val many: Boolean = false,
) : Grammar.Leaf {
    /** `<file.mz>`, `[<file.mz>]`, `<path>...`: how help writes it. */
    val label: String
        get() {
            val name = "<$placeholder>" + if (many) "..." else ""
            return if (required) name else "[$name]"
        }
}

data class Example(val line: String, val note: String = "")

/** A block of prose a command's help ends with: what JSON locations mean, where output goes. */
data class Section(val title: String, val lines: List<String>)

enum class Group(val title: String) { PROJECT("PROJECT"), TOOLS("TOOLS"), ENVIRONMENT("ENVIRONMENT") }

data class Command(
    val name: String,
    val summary: String,
    val group: Group = Group.PROJECT,
    /** What may follow the command's name: its options and arguments, composed ([Grammar]). */
    val grammar: Grammar = all(),
    val description: List<String> = emptyList(),
    val subcommands: List<Command> = emptyList(),
    val aliases: List<String> = emptyList(),
    val examples: List<Example> = emptyList(),
    val notes: List<Section> = emptyList(),
    /** Accepted, but neither listed in help nor completed. */
    val hidden: Boolean = false,
    /** The configuration flags ([Options.CONFIG]) apply. */
    val takesConfig: Boolean = true,
    /** Its argument is code or a type (`mez eval '-x'`): a `-x` in it is not an option. */
    val freeText: Boolean = false,
    /** False where a caller we do not control adds words of its own (an editor starting `mez lsp`). */
    val checked: Boolean = true,
    /** What follows `--` goes to the program it runs. */
    val passesProgramArgs: Boolean = false,
) {
    val names: List<String> get() = listOf(name) + aliases

    fun subcommand(word: String): Command? = subcommands.firstOrNull { word in it.names }

    val options: List<Option> get() = grammar.options
    val arguments: List<Argument> get() = grammar.arguments

    /** Every option it accepts: its grammar's, the configuration flags when it takes them, and help/verbose. */
    val accepted: List<Option>
        get() = options + (if (takesConfig) Options.CONFIG + Options.RETIRED else emptyList()) + Options.HELP + Options.VERBOSE
}
