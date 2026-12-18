package com.mezze.language.typechecker.validation

/**
 * Names people bring from other languages, and what Mezze calls the same thing.
 *
 * A name in these tables that does not resolve is not a typo of something nearby — `nil` is not a misspelling
 * of `Ok` — so the diagnostic says the Mezze way instead of guessing at spellings.
 */
object ForeignNames {

    /** The Mezze way of writing a value another language spells as [name], or null when [name] is not one of those. */
    fun valueNote(name: String): String? = when (name) {
        "nil", "null", "NULL", "Null", "Nil", "undefined", "nullptr", "Nothing", "none" ->
            "Mezze has no `$name`: a value that may be missing is an `Option` — write `None`, " +
                "or `Some { val = x }` when there is one"
        "self", "this" ->
            "Mezze has no `$name`: a function receives the value it works on as a named parameter, " +
                "and the body uses that name"
        else -> null
    }

    /** The Mezze type another language names [name], when it has one: `String` is `Str`. */
    fun typeFor(name: String): String? = when (name) {
        "String", "string", "str", "Text" -> "Str"
        "Integer", "integer", "int", "Int32", "Int64", "Long", "long", "i32", "i64", "isize", "usize", "u32", "u64",
        "Number", "number", "Short", "short" -> "Int"
        "Boolean", "boolean", "bool" -> "Bool"
        "Double", "double", "float", "f32", "f64", "Float32", "Float64", "Decimal" -> "Float"
        "char", "Character", "character", "rune", "Rune" -> "Char"
        "Optional", "Maybe", "Nullable" -> "Option"
        "Either" -> "Result"
        "Dict", "Dictionary", "HashMap", "dict", "map" -> "Map"
        "HashSet", "set" -> "Set"
        "list", "seq" -> "List"
        "Void", "void", "Unit", "unit", "None" -> "{}"
        else -> null
    }

    /** How [mezze] is written where [name] was: `Str`, or `[T]` for an array. */
    fun typeAdvice(name: String): String? {
        when (name) {
            "Array", "array", "Vec", "ArrayList", "Vector", "vec" ->
                return "Mezze writes a sequence type as `[T]`, e.g. `[Int]`"
        }
        val mezze = typeFor(name) ?: return null
        return if (mezze == "{}") "Mezze's type of \"no value\" is the empty record `{}`"
        else "Mezze's name for this type is `$mezze`"
    }
}
