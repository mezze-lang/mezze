package com.mezze.language.ast

/**
 * What each built-in type is, in one line, for a reader who meets its name: the type's shape as
 * [TypeDeclText] writes a declaration (`Option 'a : | Some { val: 'a }, None |`), a sentence saying
 * what it holds, and the standard library module whose functions work on it.
 *
 * A built-in type is declared by no `.mz` file, so neither hover nor a diagnostic can show where it
 * is declared; this is what they show instead. Covers every name [BuiltinTypes.reservedTypeNames]
 * reserves (a test holds it to that) and `Nat`, a standard library newtype the compiler keys on.
 */
object BuiltinTypeDocs {
    /** A built-in type: how it reads as a declaration, what it is, and the module of its functions. */
    data class Doc(val shape: String, val what: String, val module: String?)

    private fun doc(name: String, params: List<String>, body: String?, what: String, module: String?) =
        name to Doc(if (body == null) (listOf(name) + params).joinToString(" ") else TypeDeclText.line(name, params, body), what, module)

    private val docs: Map<String, Doc> = mapOf(
        doc("Int", emptyList(), null, "A whole number of any size: `42`, `-7`, `100000000000000000000`. It grows past 64 bits instead of overflowing.", "std::int"),
        doc("Nat", emptyList(), "newtype Int", "A whole number that is never negative: `42n`. An `Int` at run time.", "std::nat"),
        doc("Float", emptyList(), null, "A 64-bit floating-point number: `3.14`, `1e-9`.", "std::float"),
        doc("Frac", emptyList(), null, "An exact fraction of two whole numbers, never rounded.", "std::frac"),
        doc("Str", emptyList(), null, "Text: a sequence of Unicode characters, `\"hello\"`.", "std::str"),
        doc("Char", emptyList(), null, "One Unicode character.", "std::char"),
        doc("Bool", emptyList(), "| True, False |", "A truth value: `True` or `False`.", "std::bool"),
        doc("Bytes", emptyList(), null, "Binary data: a sequence of bytes.", "std::collections::bytes"),
        doc("Option", listOf("'a"), "| Some { val: 'a }, None |", "A value that may be absent: `Some { val = x }` or `None`.", "std::option"),
        doc("Result", listOf("'a", "'e"), "| Ok { val: 'a }, Err { error: 'e } |", "The outcome of something that can fail: `Ok { val = x }` or `Err { error = e }`.", "std::result"),
        doc("Seq", listOf("'a"), null, "An ordered sequence, written `['a]`: `[1, 2, 3]`.", "std::collections::seq"),
        doc("List", listOf("'a"), "| Cons { head: 'a, tail: List 'a }, Nil |", "A linked list: `Cons` cells ending in `Nil`.", "std::collections::list"),
        doc("NonEmptyList", listOf("'a"), null, "A list with at least one element.", "std::collections::nonemptylist"),
        doc("Map", listOf("'k", "'v"), null, "A map from keys to values, in no particular order.", "std::collections::map"),
        doc("Set", listOf("'a"), null, "A set of distinct values, in no particular order.", "std::collections::set"),
        doc("SortedMap", listOf("'k", "'v"), null, "A map from keys to values, kept in key order.", "std::collections::sorted_map"),
        doc("SortedSet", listOf("'a"), null, "A set of distinct values, kept in order.", "std::collections::sorted_set"),
        doc("Deque", listOf("'a"), null, "A double-ended queue: add and take at either end.", "std::collections::deque"),
        doc("Iter", listOf("'a"), null, "A lazy stream of values, each produced when it is asked for.", "std::collections::iter"),
    )

    /** [name]'s doc, or null when [name] is not a built-in type. */
    fun of(name: String): Doc? = docs[name]

    /** Every built-in type named here. */
    val names: Set<String> get() = docs.keys

    /** The built-in constructors, by the type each makes: `Some` → `Option`. A `use` cannot import one either. */
    val constructors: Map<String, String> = mapOf(
        BuiltinTypes.SOME to BuiltinTypes.OPTION, BuiltinTypes.NONE to BuiltinTypes.OPTION,
        BuiltinTypes.OK to BuiltinTypes.RESULT, BuiltinTypes.ERR to BuiltinTypes.RESULT,
        BuiltinTypes.TRUE to BuiltinTypes.BOOL, BuiltinTypes.FALSE to BuiltinTypes.BOOL,
    )
}
