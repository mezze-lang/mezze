package com.mezze.language.cli.spec

/**
 * What may follow a command's name, composed from three combinators:
 *
 *  - a [Leaf]: an [Option] (`--types`) or an [Argument] (`<file.mz>`);
 *  - [all]: each of its parts may be given (options in any order, arguments in theirs);
 *  - [oneOf]: at most one of its [choices][Grammar.Choice] may be given — the others then cannot be.
 *
 *     all(TYPES, JSON, oneOf(choice("one app", APP), choice("every app", APP_ALL), choice("one file", FILE)))
 *
 * is `mez check`: it knows `--app` and `--app-all` do not go together, nor either with a file. What it
 * knows, everything knows: the usage line ([usage]), the problems with a command line ([conflict]), and
 * what completion still offers once some words are given ([excludedBy]).
 */
sealed interface Grammar {

    /** One word of the command line: an option or an argument. */
    sealed interface Leaf : Grammar

    data class All(val parts: List<Grammar>) : Grammar

    data class OneOf(val choices: List<Choice>) : Grammar

    /** One of a [OneOf]'s choices, and what it is: "one app", "every app". */
    data class Choice(val label: String, val grammar: Grammar)
}

fun all(vararg parts: Grammar): Grammar = Grammar.All(parts.toList())

fun all(parts: List<Grammar>): Grammar = Grammar.All(parts)

fun oneOf(vararg choices: Grammar.Choice): Grammar = Grammar.OneOf(choices.toList())

fun choice(label: String, grammar: Grammar) = Grammar.Choice(label, grammar)

// ── what a grammar says ───────────────────────────────────────────────────────────────────────────

/** Every option and argument, in the order the grammar names them. */
val Grammar.leaves: List<Grammar.Leaf>
    get() = when (this) {
        is Grammar.Leaf -> listOf(this)
        is Grammar.All -> parts.flatMap { it.leaves }
        is Grammar.OneOf -> choices.flatMap { it.grammar.leaves }
    }

val Grammar.options: List<Option> get() = leaves.filterIsInstance<Option>()

/** The positional arguments, in the order the command line gives them. */
val Grammar.arguments: List<Argument> get() = leaves.filterIsInstance<Argument>()

/** The options that stand on their own, in no choice: what a usage line folds into `[options]`. */
val Grammar.standalone: List<Option>
    get() = when (this) {
        is Option -> listOf(this)
        is Argument, is Grammar.OneOf -> emptyList()
        is Grammar.All -> parts.flatMap { it.standalone }
    }

/** The [Grammar.OneOf] in which [a] and [b] are different choices — they cannot both be given — or null. */
fun Grammar.conflict(a: Grammar.Leaf, b: Grammar.Leaf): Grammar.OneOf? = when (this) {
    is Grammar.Leaf -> null
    is Grammar.All -> parts.firstNotNullOfOrNull { it.conflict(a, b) }
    is Grammar.OneOf -> {
        val ca = choices.indexOfFirst { a in it.grammar.leaves }
        val cb = choices.indexOfFirst { b in it.grammar.leaves }
        if (ca >= 0 && cb >= 0 && ca != cb) this
        else choices.firstNotNullOfOrNull { it.grammar.conflict(a, b) }
    }
}

/** The leaves that cannot be given once [given] are: those in another choice of a [Grammar.OneOf]. */
fun Grammar.excludedBy(given: Collection<Grammar.Leaf>): Set<Grammar.Leaf> =
    leaves.filter { leaf -> given.any { conflict(leaf, it) != null } }.toSet()

/**
 * The usage line's part for this grammar: `[--app <name> | --app-all | <file.mz>]`. [collapse]: options
 * that stand alone (in an [Grammar.All], not a choice) are left to an `[options]` the caller writes once.
 */
fun Grammar.usage(collapse: Boolean = false): String = when (this) {
    is Option -> "[$usage]"
    is Argument -> label
    is Grammar.All -> parts
        .filter { !(collapse && it is Option) && !(it is Option && it.hidden) }
        .map { it.usage(collapse) }.filter { it.isNotEmpty() }.joinToString(" ")
    is Grammar.OneOf -> "[" + choices.joinToString(" | ") { it.grammar.written() } + "]"
}

/** A grammar as it reads inside `[ … | … ]`, or in a message: `--app <name>`, `<file.mz>`, without brackets. */
fun Grammar.written(): String = when (this) {
    is Option -> usage
    is Argument -> "<$placeholder>" + if (many) "..." else ""
    else -> usage()
}
