package com.mezze.language.cli.spec

/** `mez --help` and `mez <command> [<subcommand>] --help`, written from [Commands]. */
object Help {

    /** `mez --help`: the commands by group, then mez's own options and the configuration flags. */
    fun top(version: String): String = text {
        line("Mezze $version")
        blank()
        line("USAGE: mez <command> [options]")
        for (group in Group.entries) {
            val commands = Commands.ALL.filter { it.group == group && !it.hidden }
            if (commands.isEmpty()) continue
            heading(group.title)
            table(commands.map { it.name to it.summary })
        }
        heading("OPTIONS")
        options(Options.TOP)
        heading("CONFIGURATION (project commands; flag > env > Mezze.toml > default)")
        options(Options.CONFIG)
        blank()
        line("A command's own options: mez <command> --help")
    }

    /** The help of `mez <names>`: `of("search")`, `of("setup", "graalvm")`. For a command that prints its own. */
    fun of(vararg names: String): String {
        val path = mutableListOf(Commands.find(names.first()) ?: error("no command `${names.first()}`"))
        for (name in names.drop(1)) path += path.last().subcommand(name) ?: error("no command `${names.joinToString(" ")}`")
        return command(path)
    }

    /** The help of the command [path] ends at: `[toolchain]`, or `[toolchain, pin]` for a subcommand. */
    fun command(path: List<Command>): String = text {
        val command = path.last()
        val invoked = "mez " + path.joinToString(" ") { it.name }
        val subcommands = command.subcommands.filter { !it.hidden }
        line("USAGE: ${command.usage ?: usage(invoked, command)}")
        blank()
        line(command.summary)
        if (command.description.isNotEmpty()) {
            blank()
            command.description.forEach { line(it) }
        }
        if (subcommands.isNotEmpty()) {
            heading("COMMANDS")
            table(subcommands.map { sub ->
                usage(sub.name, sub) to sub.summary + if (sub.aliases.isEmpty()) "" else " (also ${sub.aliases.joinToString(", ")})"
            })
        }
        if (command.arguments.isNotEmpty()) {
            heading("ARGUMENTS")
            table(command.arguments.map { label(it) to it.help })
        }
        heading("OPTIONS")
        options(command.options + Options.HELP)
        if (command.passesProgramArgs) table(listOf("-- <args>" to "Pass what follows to the program"))
        if (command.examples.isNotEmpty()) {
            heading("EXAMPLES")
            val width = command.examples.maxOf { it.line.length } + 3
            for (e in command.examples) line("  " + if (e.note.isEmpty()) e.line else e.line.padEnd(width) + "# " + e.note)
        }
        for (section in command.notes) {
            heading(section.title)
            section.lines.forEach { line("  $it") }
        }
        if (subcommands.isNotEmpty()) {
            blank()
            line("A subcommand's own options: $invoked <command> --help")
        }
    }

    /** `mez check [options] [<file.mz>]`, from what [command] takes. */
    private fun usage(invoked: String, command: Command): String = buildList {
        add(invoked)
        if (command.subcommands.any { !it.hidden }) add("<command>")
        if (command.options.any { !it.hidden }) add("[options]")
        command.arguments.forEach { add(label(it)) }
    }.joinToString(" ")

    private fun label(a: Argument): String {
        val name = "<${a.placeholder}>" + if (a.many) "..." else ""
        return if (a.required) name else "[$name]"
    }

    /** `-n, --native[=quick|full]`, `--app <name>`, `--count=<N>`. */
    private fun label(o: Option): String {
        val v = o.value
        val written = when (o.takes) {
            Takes.NOTHING -> o.name
            Takes.OPTIONAL_VALUE -> "${o.name}[=${v!!.choices.takeIf { it.isNotEmpty() }?.joinToString("|") ?: "<${v.placeholder}>"}]"
            Takes.JOINED_VALUE -> "${o.name}=<${v!!.placeholder}>"
            Takes.VALUE, Takes.DASHED_VALUE -> "${o.name} <${v!!.placeholder}>"
        }
        return (listOfNotNull(o.short) + written + o.aliases).joinToString(", ")
    }

    // ── layout ─────────────────────────────────────────────────────────────────────────────────────

    private class Text {
        val out = StringBuilder()
        fun line(s: String) { out.append(s).append('\n') }
        fun blank() = line("")
        fun heading(title: String) { blank(); line("$title:") }

        fun options(opts: List<Option>) = table(opts.filter { !it.hidden }.distinct().map { label(it) to it.help })

        /** Two columns, the first as wide as its widest entry up to [MAX_LEFT]; a longer one gets its own line. */
        fun table(rows: List<Pair<String, String>>) {
            if (rows.isEmpty()) return
            val width = minOf(rows.maxOf { it.first.length }, MAX_LEFT) + 2
            for ((left, right) in rows) {
                if (left.length + 2 > width) {
                    line("  $left")
                    line("  " + " ".repeat(width) + right)
                } else line("  " + left.padEnd(width) + right)
            }
        }
    }

    private const val MAX_LEFT = 28

    private fun text(build: Text.() -> Unit): String = Text().apply(build).out.toString().trimEnd()
}
