package com.mezze.language.ast

import com.mezze.language.typedast.TypedAliasDef
import com.mezze.language.typedast.TypedNewtypeDef
import com.mezze.language.typedast.TypedRecordDef
import com.mezze.language.typedast.TypedTypeDecl
import com.mezze.language.typedast.TypedVariantDef

/**
 * A type declaration in one line, the way a value's type reads beside it: `Recipe : { name: Str, grams: Int }`,
 * `Pair 'a 'b : { l: 'a, r: Option 'b }`, `Shape : | Circle { r: Int }, Dot |`, `Meters : newtype Float`.
 * `mez check` and the editor's hover both print it from here, so the two read the same.
 */
object TypeDeclText {
    /** `Name 'a 'b : body`. */
    fun line(name: String, params: List<String>, body: String): String =
        (listOf(name) + params.map(::ticked)).joinToString(" ") + " : " + body

    /** `{ f: T, … }`, `, ... }` when open. */
    fun record(fields: List<Pair<String, String>>, open: Boolean): String {
        val parts = fields.map { (n, t) -> "$n: $t" } + (if (open) listOf("...") else emptyList())
        return if (parts.isEmpty()) "{}" else "{ " + parts.joinToString(", ") + " }"
    }

    /** `| A { … }, B |`, `, ... |` when open. */
    fun variant(constructors: List<Pair<String, String?>>, open: Boolean): String {
        val parts = constructors.map { (n, p) -> if (p == null) n else "$n $p" } + (if (open) listOf("...") else emptyList())
        return "| " + parts.joinToString(", ") + " |"
    }

    fun newtype(wrapped: String): String = "newtype $wrapped"

    /** [td]'s line, its variables named as its parameters are written. */
    fun of(td: TypedTypeDecl): String {
        val params = td.typeParams.map { ticked(it.name) }
        val body = when (val def = td.definition) {
            is TypedRecordDef -> record(def.fields.keys.zip(prettyPrintDeclParts(params, def.fields.values.toList())), def.isOpen)
            is TypedVariantDef -> {
                val shown = prettyPrintDeclParts(params, def.constructors.values.filterNotNull()).iterator()
                variant(def.constructors.map { (n, p) -> n to p?.let { shown.next() } }, def.isOpen)
            }
            is TypedNewtypeDef -> newtype(prettyPrintDeclParts(params, listOf(def.wrappedType)).single())
            is TypedAliasDef -> prettyPrintDeclParts(params, listOf(def.aliasedType)).single()
        }
        return line(td.name, params, body)
    }

    private fun ticked(p: String) = if (p.startsWith("'")) p else "'$p"
}
