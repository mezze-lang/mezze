package com.mezze.language.parsedast.diagnostics

import com.mezze.language.parsedast.Loc

/**
 * A span of source a diagnostic points at, with what to say THERE.
 *
 * The diagnostic's headline says what is wrong; its labels say where, and why. A
 * type conflict, for example, has a primary label at the value that is wrong and
 * a secondary label at each place that made the other side what it is:
 *
 *     6 |   let n = "4"
 *       |           --- `n` is Str here
 *     7 |   let total = price { qty = n }
 *       |                             ^ `price` needs `qty` to be Int
 *
 * Rendering (ErrorFormatter):
 * - a [primary] label is underlined `^^^`, a secondary one `---`, each followed by
 *   its [message] (none when blank);
 * - labels of one file share one code frame, their lines in order, the gaps
 *   between them elided; a label in another file gets a frame of its own;
 * - `mez check --json` writes each as `labels[]` with its exact span;
 * - the LSP shows a secondary label as the diagnostic's `relatedInformation`.
 *
 * A diagnostic's own `loc` is its primary span. Give a [primary] label only to say
 * something AT that span (`expected Int, found Str`); one without a message is not
 * needed — the `loc` is underlined anyway. Labels never replace `loc`: every
 * consumer that only knows `loc` keeps working.
 *
 * Write labels short — a clause, not a sentence — in the user's words, naming the
 * user's identifiers: "`n` is Str here", "first declared here", "…because `*` is used on it here".
 */
data class Label(
    /** The span to underline. */
    val loc: Loc,
    /** What to say at it; blank for an underline alone. */
    val message: String = "",
    /** The span that is wrong (`^`), rather than one that explains it (`-`). */
    val primary: Boolean = false,
) {
    companion object {
        /** The span that is wrong, and what is wrong with it there. */
        fun primary(loc: Loc, message: String = ""): Label = Label(loc, message, primary = true)

        /** A span that explains the error: where a type came from, the first declaration of a duplicate. */
        fun secondary(loc: Loc, message: String): Label = Label(loc, message, primary = false)
    }
}
