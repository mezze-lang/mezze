package com.mezze.language.typechecker.printing

import com.mezze.language.ast.MezzeType
import com.mezze.language.ast.holdsTypeVar
import com.mezze.language.ast.prettyPrintType
import com.mezze.language.ast.prettyPrintTypePair

/**
 * Types as a diagnostic's sentence names them. A type is written as the program would write it, with one exception: a
 * function whose type still holds variables is named "a function" with the record it takes — `{ x: 'a } -> 'a` is how
 * the solver holds a lambda nothing has used yet, not anything the reader wrote, and its `'a` reads as jargon.
 */
internal object Shown {
    /** [t] as a sentence names it. */
    fun type(t: MezzeType): String = function(t) ?: prettyPrintType(t)

    /** [expected] and [actual] as one sentence names both: one naming of their variables, so a shared one reads alike. */
    fun pair(expected: MezzeType, actual: MezzeType): Pair<String, String> {
        val (e, a) = prettyPrintTypePair(expected, actual)
        return (function(expected) ?: e) to (function(actual) ?: a)
    }

    /** A function holding variables, named by what it takes: "a function taking `{ x }`"; null for anything else. */
    fun function(t: MezzeType): String? {
        if (t !is MezzeType.FunctionType || !t.holdsTypeVar()) return null
        val p = t.paramType as? MezzeType.RecordType ?: return "a function"
        // What it takes, as written where nothing in it is still to be found.
        if (!p.holdsTypeVar()) return "a function taking `${prettyPrintType(p)}`"
        val names = p.fields.keys.toList() + listOfNotNull(p.rowVar?.let { "..." })
        return if (names.isEmpty()) "a function taking `{}`" else "a function taking `{ ${names.joinToString(", ")} }`"
    }
}
