package com.mezze.language.cli.config

/**
 * What an `[[app]]` name may be. It names the app on the command line (`--app web`) and its build output
 * (`.build/web/web`), so it is short, lowercase and plain:
 *
 *  - starts with a lowercase letter `a`–`z`;
 *  - then lowercase letters, digits, and single `-` or `_` between them (no `--`, `__`, `-_`);
 *  - ends with a letter or digit;
 *  - at most [MAX] characters.
 *
 * `-` and `_` are one separator: `my-app` and `my_app` are the same name, so two apps can't be told apart
 * by it alone ([key]).
 */
object AppName {
    const val MAX = 64

    private val SHAPE = Regex("[a-z][a-z0-9]*([-_][a-z0-9]+)*")

    /** What is wrong with [name], said as the rule it breaks; null when it is a valid app name. */
    fun problem(name: String): String? = when {
        name.isEmpty() -> "is empty"
        name.length > MAX -> "is ${name.length} characters long; an app name is at most $MAX"
        name[0] !in 'a'..'z' -> "must start with a lowercase letter (a-z)"
        name.any { it in 'A'..'Z' } -> "must be lowercase"
        name.any { it.isWhitespace() } -> "can't contain spaces; use `-` or `_` between words"
        name.any { !(it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '_') } ->
            "can't contain `${name.first { !(it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '_') }}`: " +
                "only lowercase letters, digits, `-` and `_`"
        name.last() == '-' || name.last() == '_' -> "must end with a letter or digit"
        Regex("[-_]{2,}").containsMatchIn(name) ->
            "has `${Regex("[-_]{2,}").find(name)!!.value}`: use a single `-` or `_` between words"
        !SHAPE.matches(name) -> "is not a valid app name"
        else -> null
    }

    /** The name two apps may not share: `-` and `_` are the same separator. */
    fun key(name: String): String = name.replace('_', '-')

    /** A valid name as close to [bad] as can be: what a fix offers. */
    fun suggest(bad: String): String {
        val s = bad.trim().lowercase()
            .replace(Regex("[^a-z0-9_-]+"), "-")
            .replace(Regex("[-_]{2,}")) { it.value.first().toString() }
            .trimStart { it !in 'a'..'z' }
            .take(MAX)
            .trimEnd('-', '_')
        return s.ifEmpty { "app" }
    }
}
