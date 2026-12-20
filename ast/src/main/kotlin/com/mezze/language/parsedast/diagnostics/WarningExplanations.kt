package com.mezze.language.parsedast.diagnostics

/** Human-readable explanation for each [WarningCode], surfaced by `mez explain`. */
fun WarningCode.explain(): String = when (this) {
    WarningCode.W0101_UNUSED_VARIABLE ->
        "A `let` binds a name that is never used. Remove the binding. If the expression " +
        "must still run for its effect, keep it on its own as a statement: a statement's " +
        "value is dropped and its effects still happen. (`let _ = …` is not a thing: " +
        "`_` is only a pattern wildcard.)"

    WarningCode.W0104_UNUSED_PATTERN_BINDING ->
        "A pattern binds a name that is never used. For a record field, leave the field out " +
        "and end the pattern with `...` (`Ok { ... }`, `{ a, ... }`). For one positional value " +
        "(a list element, a `$(…)` string hole) write `_`. For a list's tail `...rest`, write " +
        "`...` without a name. A name starting with `_` is an ordinary name and is not exempt."

    WarningCode.W0103_UNUSED_PARAMETER ->
        "A lambda's parameter is never used. A parameter is not a free name: a " +
        "lambda's parameters destructure the record its caller passes, so `x` IS " +
        "the field `x`, and renaming it `_x` makes callers pass `_x` instead. " +
        "Remove the parameter if no caller needs to pass it. A lambda whose shape " +
        "is given — a callback, an impl operation, an annotated binding — is never " +
        "warned about, since its parameters are fixed by that shape."

    WarningCode.W0102_UNUSED_IMPORT ->
        "An imported name is never referenced in this module. Remove it from the " +
        "`use` clause to keep imports tidy."

    WarningCode.W0105_UNNECESSARY_IMPORT ->
        "An imported name is in scope without the import: the standard library's prelude brings it into " +
        "every module (its abilities: `Eq`, `Ord`, `Inspect`, the numeric ones, …). Remove it from the " +
        "`use` clause; the name means the same thing without it."

    WarningCode.W0301_DISCARDED_VALUE ->
        "A non-unit expression's result is computed and then thrown away (it's not " +
        "the last expression and isn't bound). This is usually a mistake — bind it " +
        "with `let`, or remove it if it's pure and has no effect."

    WarningCode.W0307_DROPPED_MUST_USE ->
        "A value whose type is marked `#{ must_use: … }` is dropped as a bare statement. For a task's " +
        "`Promise` that means nobody can see how the task ended, so a failure in it is lost. `await` it " +
        "(or keep it and look later), or start the task with `go { f }` to say it runs unwatched on purpose.\n\n" +
        "Mark your own type the same way: `#{ must_use: \"what to do instead\" }` before its declaration."

    WarningCode.W0302_CONSTANT_CONDITION ->
        "The condition of this `if`/`match` is a constant, so one branch can never " +
        "run. Simplify to the branch that always executes."

    WarningCode.W0303_REDUNDANT_BOOLEAN ->
        "A boolean expression can be simplified — e.g. `!(!b)` is `b`, " +
        "`if b then True else False` is `b`, and `x == True` is `x`."

    WarningCode.W0304_FOREIGN_INTERPOLATION ->
        "A string contains `\${…}`, which JavaScript, Kotlin and the shells interpolate. Mezze puts a " +
        "value into a string with `$( … )`: `\"hello $(name)\"`. Written `\${name}`, it is plain text, " +
        "printed as it stands."

    WarningCode.W0305_UNSATISFIABLE_OPERATOR ->
        "An arithmetic operator has a Str literal on the right, and no type's impl of the operator takes a Str " +
        "there: `{ x } -> x * \"x\"` checks (its type asks a caller for `NumMul Str 'a`), but no caller can ever " +
        "satisfy it. Write a number, the name you meant without quotes (`x * x`), or parse the text first " +
        "(`int::from_str { s = text }`)."

    WarningCode.W0306_UNKNOWN_METHOD ->
        "A method is called on a function's parameter under a name no type has, and a method with a name one or two " +
        "letters away exists (`x.too_dbg {}` beside `to_dbg`). Written so, the call is read as a requirement that the " +
        "parameter is a record with a `too_dbg` field holding a function, and every caller passing a number or a " +
        "string is rejected far from the typo. Fix the spelling: `x.to_dbg {}`."

    WarningCode.W0401_UNUSED_HANDLER ->
        "A `perform Handler in body` handles an effect that the body doesn't " +
        "perform. The handler is dead — remove it from the `perform` clause, " +
        "or add an op that uses it."

    WarningCode.W0501_DEPRECATED ->
        "This uses a declaration its author marked `#{ deprecated: True }`. The " +
        "author's `since` and `note` fields, when present, say when and what to use " +
        "instead. It still works; the warning is the author asking you to move off it."

    WarningCode.W0601_IMPORTED_MODULE_INCOMPLETE ->
        "A module this one imports has syntax or type errors. They are reported as errors in that " +
        "module's file, where they are fixed. Until then, what parsed and checked there is imported as " +
        "usual and this module is checked against it; a name whose declaration did not parse or check " +
        "(or uses one that did not) is reported where this module imports it. The check fails " +
        "while the other module has errors."

    WarningCode.W0701_LIKELY_MISSPELLED_TAG ->
        "A tag is written once, and it is one typo away from a constructor the module declares or uses " +
        "elsewhere. Mezze accepts a tag nobody declared — it makes a new variant — so `let c = Gren` beside " +
        "`type C = | Red, Green |` is the one-tag variant `| Gren |`, not a `C`, and the mistake surfaces later " +
        "(or never). Fix the spelling: `let c = Green`. If the new tag is meant, use it more than once or " +
        "declare it in a `type`."

    WarningCode.W0702_LOWERCASE_TYPE_NAME ->
        "A lowercase name in a type is a type VARIABLE: `{ b: bool } -> b` accepts anything and returns it, " +
        "exactly as `{ b: 'a } -> 'a` does. Mezze's types are capitalised — `Bool`, `Int`, `Str`, `Float`, " +
        "`Char` — so write `{ b: Bool }`. To mean a type variable, write it with an apostrophe: `'a`."
}

/** Look up a warning explanation by its display code ("W0101") or full name. */
fun explainWarningCode(codeStr: String): String? {
    val match = WarningCode.entries.firstOrNull {
        it.display().equals(codeStr, ignoreCase = true) || it.name.equals(codeStr, ignoreCase = true)
    } ?: return null
    return "${match.display()} (${match.name.substringAfter('_')}): ${match.explain()}"
}
