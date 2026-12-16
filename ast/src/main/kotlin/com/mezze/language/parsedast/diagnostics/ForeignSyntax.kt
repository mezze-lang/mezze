package com.mezze.language.parsedast.diagnostics

/**
 * What P0139 says about another language's `return`, in one place: the parser says it of
 * `return x`, the checker of a `return` written alone, where nothing named `return` is in scope.
 */
object ForeignSyntax {
    const val RETURN_MESSAGE = "Mezze has no `return` keyword: a function's result is the value of its body"

    /** The hint, for `return` followed by [arg] (a name or a literal), or by nothing that reads as a value. */
    fun returnHint(arg: String?): String =
        (if (arg != null) "write `$arg` on its own" else "write the value on its own") +
            " — in a `do` block, the last expression is the block's result. To leave early, " +
            "`std::effects::early_return` has a `return` function: `return { val = ${arg ?: "v"} }`, " +
            "run under `perform EarlyReturn in …`"
}
