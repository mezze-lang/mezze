package com.mezze.language.cli.spec

/*
 * What a `mez` command line may say, declared once ([Commands]). The help ([Help]), the check that refuses an
 * option a command does not have ([OptionCheck]) and tab completion (completion.Completer) all read it through
 * [CommandLine], so none of them can drift from another — or from what the commands themselves accept.
 */

/** What a value is: what completion offers for it. */
enum class ValueKind { TEXT, NUMBER, CHOICE, APP, MZ_FILE, PATH, DIR, ERROR_CODE, TOOLCHAIN, CONFIG_KEY }

/** The value an option or argument takes. */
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
) {
    init {
        require((value == null) == (takes == Takes.NOTHING)) { "$name: a value and how it is taken go together" }
    }

    val names: List<String> get() = listOf(name) + aliases + listOfNotNull(short)

    /** The next argument is this option's value (`--app web`), rather than `=`-joined or absent. */
    val valueFollows: Boolean get() = takes == Takes.VALUE || takes == Takes.DASHED_VALUE
}

data class Argument(
    val placeholder: String,
    val help: String,
    val kind: ValueKind = ValueKind.TEXT,
    val required: Boolean = false,
    /** Any number of them (`mez fmt a.mz b.mz`). */
    val many: Boolean = false,
)

data class Example(val line: String, val note: String = "")

/** A block of prose a command's help ends with: what JSON locations mean, where output goes. */
data class Section(val title: String, val lines: List<String>)

enum class Group(val title: String) { PROJECT("PROJECT"), TOOLS("TOOLS"), ENVIRONMENT("ENVIRONMENT") }

data class Command(
    val name: String,
    val summary: String,
    val group: Group = Group.PROJECT,
    /** The usage line, when the one written from [options] and [arguments] says too little. */
    val usage: String? = null,
    val description: List<String> = emptyList(),
    val options: List<Option> = emptyList(),
    val arguments: List<Argument> = emptyList(),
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
    /** False where a caller we do not control adds options of its own (an editor starting `mez lsp`). */
    val checksOptions: Boolean = true,
    /** What follows `--` goes to the program it runs. */
    val passesProgramArgs: Boolean = false,
) {
    val names: List<String> get() = listOf(name) + aliases

    fun subcommand(word: String): Command? = subcommands.firstOrNull { word in it.names }

    /** Every option it accepts: its own, the configuration flags when it takes them, and help/verbose. */
    val accepted: List<Option>
        get() = options + (if (takesConfig) Options.CONFIG else emptyList()) + Options.HELP + Options.VERBOSE
}
