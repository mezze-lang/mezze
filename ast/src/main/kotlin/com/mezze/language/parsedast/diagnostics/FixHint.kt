package com.mezze.language.parsedast.diagnostics

import com.mezze.language.parsedast.Loc

/**
 * Structured, machine-actionable suggestion for fixing a diagnostic.
 *
 * Lives next to [MezzeDiagnostic] so every error-producing site can
 * attach hints once, and every consumer (LSP code actions, future IDE
 * integrations, terminal interactive fixes) can dispatch by type
 * instead of regex-parsing the user-facing message.
 *
 * Design rules:
 *
 * - Always carry a [Loc] for the text the fix would modify, so the
 *   client doesn't have to re-derive the range from the diagnostic's
 *   primary span (often subtly different — e.g. the diagnostic points
 *   at the whole `let` while the rename should only touch the field
 *   name).
 *
 * - Suggestions are *unordered* and can be many. The client picks
 *   how to rank / display.
 *
 * - Never depend on the message wording. If a wording change would
 *   break code actions, you're routing data through the wrong channel.
 */
sealed class FixHint {
    /** The source span the fix would modify. */
    abstract val loc: Loc

    /**
     * Replace [loc] with one of [candidates]. Used for typos in field
     * access, method calls, variant constructors, variable references,
     * effect names — anywhere the typechecker computed a did-you-mean
     * candidate via Levenshtein.
     */
    data class Rename(
        override val loc: Loc,
        val candidates: List<String>,
    ) : FixHint()

    /**
     * Insert `use module::name` near the top of the current file.
     * [candidateModules] holds the module paths where [name] is
     * defined; client offers one quick fix per module.
     */
    data class Import(
        override val loc: Loc,
        val name: String,
        val candidateModules: List<String>,
    ) : FixHint()

    /**
     * Wrap the diagnostic span in a `perform <Handler> in do … end`
     * block. Used for V0501 (effect not handled) — the typechecker
     * knows which handlers are visible for the unhandled effect.
     */
    data class WrapInPerform(
        override val loc: Loc,
        val effectName: String,
        val candidatePerformers: List<String>,
    ) : FixHint()

    /**
     * Add an effect to a function-type annotation. Used for T0210 when
     * the body performs an effect the annotation forgot to declare.
     * [effectName] is the effect to insert. [insertionLoc] is where —
     * typically just after the return type.
     */
    data class AddEffectToAnnotation(
        override val loc: Loc,
        val effectName: String,
    ) : FixHint()

    /**
     * Add `pub` before a declaration in another module. Used for M0803
     * (not exported). [declModulePath] and [declName] identify the
     * decl to mark public; the LSP resolves the file via the store.
     * [loc] points at the import site (for diagnostic attachment); the
     * actual edit goes to the foreign module.
     */
    data class AddPub(
        override val loc: Loc,
        val declModulePath: String,
        val declName: String,
    ) : FixHint()

    /**
     * Fill in the missing arms of a non-exhaustive `match` (V0601). The
     * MatchValidator already computed [missingConstructors]; the client
     * inserts a `<Ctor> -> ???` arm for each, indented to match the match.
     * [loc] is the whole match expression (for range + indentation).
     */
    data class FillMatchArms(
        override val loc: Loc,
        val missingConstructors: List<String>,
    ) : FixHint()

    /**
     * Delete the text at [loc] outright. Used when the offending span is
     * redundant or unreachable and the fix is simply to remove it:
     * T0304 (a duplicate record field), V0603 (an unreachable match arm).
     * [label] is the human-facing action title ("Remove duplicate field
     * `a`"). The client widens the deletion to swallow a neighbouring
     * separator (trailing comma / blank arm line) so the result stays
     * well-formed.
     */
    data class RemoveRange(
        override val loc: Loc,
        val label: String,
    ) : FixHint()

    /**
     * Wrap the expression at [loc] in a constructor: `expr` → `Ok { expr }` /
     * `Some { expr }`. Used when a value's type mismatches an expected
     * `Result`/`Option` but matches its inner value type — the fix is to lift
     * it into the expected wrapper. [constructor] is `Ok` or `Some`.
     */
    data class WrapInConstructor(
        override val loc: Loc,
        val constructor: String,
    ) : FixHint()

    /**
     * Append a method call to the expression at [loc]: `expr` → `expr.<method> {}`.
     * Used when a value needs a trailing conversion to satisfy the expected type —
     * chiefly T0201 in string interpolation, where a non-`Str` needs `.to_str {}`
     * or `.to_dbg {}`. [methods] holds the candidate method names in
     * preference order; the client offers one quick fix per method.
     */
    data class WrapInMethodCall(
        override val loc: Loc,
        val methods: List<String>,
    ) : FixHint()

    /**
     * A fix written as code: [edits], applied together, with [message] saying
     * what they do. Most fixes are one edit — new text in place of the text at
     * a span (or before / after it) — made with the
     * `Suggestion(loc, newText, message)` constructor; a fix that also needs,
     * say, an import adds that edit with [and].
     *
     * The one fix every consumer shows the same way:
     * - `mez check` prints it as Rust prints a suggestion — `help: <message>`,
     *   then the line(s) as they would read with the fix, the new code marked
     *   `~` (replaced) or `+` (inserted), a deletion `-`;
     * - `mez check --json` writes it under `fixes` as its exact edits;
     * - the LSP offers it as one quick fix titled [message].
     *
     * Use it whenever the fix is knowable as text: a corrected spelling, a
     * conversion (`int::from_str { s = n }`), a missing field, an import line.
     * Write [message] as advice, lowercase, without the code itself — the code
     * is shown below it: "pass it as `name`", "parse the text as a number".
     * The edits must leave code the user can keep: code that checks.
     */
    data class Suggestion(
        val message: String,
        val edits: List<Edit>,
    ) : FixHint() {
        /** One edit: [newText] at [loc], per [at]. */
        constructor(loc: Loc, newText: String, message: String, at: Placement = Placement.REPLACE) :
            this(message, listOf(Edit(loc, newText, at)))

        /** Where the fix is: its first edit's span. */
        override val loc: Loc get() = edits.first().loc

        /** This fix with [edit] made too — an import the new code needs, say. */
        fun and(edit: Edit): Suggestion = copy(edits = edits + edit)
    }

    /** [newText] put at [loc]: in place of it, or just before or after it ([at]). A [Loc]'s span, inclusive. */
    data class Edit(val loc: Loc, val newText: String, val at: Placement = Placement.REPLACE)

    /** Where an [Edit]'s text goes relative to its span. */
    enum class Placement {
        /** In place of the span. An empty text deletes it. */
        REPLACE,
        /** Just before the span's first character. */
        BEFORE,
        /** Just after the span's last character. */
        AFTER,
    }
}
