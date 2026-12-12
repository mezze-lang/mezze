package com.mezze.language.cli.config

/**
 * Renders [ConfigProblem]s. One block per problem, all of them at once:
 *
 *     ✗ 2 problems in the configuration — nothing was run
 *
 *       Mezze.toml:9  [[app]] "server new" › name = "server new"
 *         is not a valid app name (…)
 *         fix: name = "server-new"
 *
 *       env MEZZE_OUT_DIR = ""
 *         is set but empty
 *         fix: unset it …
 */
object ConfigReport {
    fun render(problems: List<ConfigProblem>, color: Boolean = System.console() != null): String {
        val esc = "\u001B"
        fun red(s: String) = if (color) "$esc[31m$s$esc[0m" else s
        fun bold(s: String) = if (color) "$esc[1m$s$esc[0m" else s
        fun dim(s: String) = if (color) "$esc[2m$s$esc[0m" else s
        val n = problems.size
        return buildString {
            append(red("${com.mezze.language.cli.commands.Glyphs.CROSS} "))
            append(bold(if (n == 1) "1 problem in the configuration — nothing was run" else "$n problems in the configuration — nothing was run"))
            append('\n')
            for (p in problems) {
                append('\n')
                append("  ").append(headline(p)).append('\n')
                append("    ").append(p.message).append('\n')
                if (p.fix != null) append("    ").append(dim("fix: ${p.fix}")).append('\n')
            }
        }.trimEnd()
    }

    /** `Mezze.toml:9  [[app]] "server" › name = "x"`, `env NAME = "v"`, `flag --app = ""`. */
    fun headline(p: ConfigProblem): String {
        val where = when (val s = p.source) {
            is Source.Toml -> s.label + "  "
            is Source.Env -> "env "
            is Source.Flag -> "flag "
            Source.Default -> ""
        }
        val keyName = when (val s = p.source) {
            is Source.Env -> s.name
            is Source.Flag -> s.flag
            else -> p.key
        }
        val scope = p.scope?.let { "$it › " } ?: if (p.source is Source.Toml && p.key.startsWith("paths.")) "[paths] › " else ""
        val shownKey = if (p.source is Source.Toml && p.key.startsWith("paths.")) p.key.removePrefix("paths.") else keyName
        val value = p.value?.let { " = $it" } ?: if (p.source is Source.Toml && p.message.startsWith("is required")) " (missing)" else ""
        return "$where$scope$shownKey$value"
    }
}
