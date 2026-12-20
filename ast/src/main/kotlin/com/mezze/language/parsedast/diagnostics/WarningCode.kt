package com.mezze.language.parsedast.diagnostics

/**
 * Stable identifier for every distinct WARNING the Mezze compiler can emit.
 *
 * Warnings are on by default and non-fatal — they never fail type-checking, but
 * they flag likely mistakes or dead code. This is the linter surface.
 *
 * Codes are `W0xxx`, STATIC — once assigned, never reused or renumbered. New
 * entries are appended; removed warnings are deprecated, not deleted, so a
 * given `W0xxx` always means the same thing across versions.
 *
 * Category ranges:
 * - `W01xx` unused / dead bindings (unused var, unused import)
 * - `W02xx` shadowing — reserved; same-scope shadowing is a hard error
 *   (T0306), and cross-scope shadowing is intentionally allowed, so there is
 *   no shadowing WARNING. Range kept reserved so codes stay stable.
 * - `W03xx` redundant / dead code (constant condition, discarded value, ...)
 * - `W04xx` effect / handler hygiene (unused handler, ...)
 * - `W05xx` author-written (deprecated, ...)
 * - `W06xx` imports (an imported module that is incomplete, ...)
 * - `W07xx` likely misspellings the language accepts (a tag, a lowercase type name)
 */
enum class WarningCode {
    // ─── Unused / dead bindings (W01xx) ──────────────────────────────────
    W0101_UNUSED_VARIABLE,   // a bound name (let / match binding) is never used
    W0102_UNUSED_IMPORT,     // an imported name is never referenced
    W0103_UNUSED_PARAMETER,  // a free-standing lambda's parameter is never used (its name is the field callers pass)
    W0104_UNUSED_PATTERN_BINDING, // a name bound by a match pattern is never used (write `_` instead)
    W0105_UNNECESSARY_IMPORT, // an imported name is in scope without the import (the prelude's)

    // ─── Redundant / dead code (W03xx) ───────────────────────────────────
    W0301_DISCARDED_VALUE,   // a non-unit expression's result is computed then thrown away
    W0302_CONSTANT_CONDITION, // `if True/False then ...` — one branch is dead
    W0303_REDUNDANT_BOOLEAN,  // `!(!b)`, `x == True`, `if b then True else False`
    W0304_FOREIGN_INTERPOLATION, // `"hello ${name}"` — another language's interpolation, which Mezze reads as text; Mezze's is `$(name)`
    W0305_UNSATISFIABLE_OPERATOR, // `{ x } -> x * "x"`: no type's `*` takes a Str on the right, so no call can check
    W0306_UNKNOWN_METHOD,     // `x.too_dbg {}`: no type has the method; one near it does (`to_dbg`)
    W0307_DROPPED_MUST_USE,   // a value of a `#{ must_use: … }` type (a task's Promise) dropped as a bare statement

    // ─── Effect / handler hygiene (W04xx) ────────────────────────────────
    W0401_UNUSED_HANDLER,    // `perform Handler in body` where body performs no op of the handler's effect

    // ─── Author-written (W05xx) ──────────────────────────────────────────
    W0501_DEPRECATED,        // a use of a declaration marked `#{ deprecated: True }`

    // ─── Imports (W06xx) ─────────────────────────────────────────────────
    W0601_IMPORTED_MODULE_INCOMPLETE, // an imported module has syntax or type errors: only what parsed and checked of it is imported

    // ─── Likely misspellings (W07xx) ─────────────────────────────────────
    W0701_LIKELY_MISSPELLED_TAG, // a tag written once, one typo from a declared constructor (`Gren` beside `Green`)
    W0702_LOWERCASE_TYPE_NAME;   // `{ b: bool }`: a lowercase name in a type is a type variable, not `Bool`

    /** The wire code, e.g. "W0101". */
    fun display(): String = name.substringBefore('_')
}
