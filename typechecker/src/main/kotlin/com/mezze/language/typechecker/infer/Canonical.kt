package com.mezze.language.typechecker.infer

import com.mezze.language.ast.MezzeType
import com.mezze.language.ast.RowVar
import com.mezze.language.ast.TypeIdentity
import com.mezze.language.ast.TypeVar

/**
 * A type as text that two equal types — from either core — print identically:
 * variables and rows numbered by first appearance, record fields and variant
 * constructors sorted, effects and ability constraints left out.
 *
 * A declared type prints as its structure the first time along a path and by
 * name inside itself — whether it arrives as a name to expand or already
 * expanded (a variant or record carrying its declared identity). One core may
 * hold `Json` one level more expanded than the other; the text must not care.
 */
object Canonical {
    fun of(t: MezzeType, expand: ((MezzeType.TypeApplication) -> MezzeType?)? = null): String {
        val expanding = HashSet<String>()
        val vars = HashMap<TypeVar, Int>()
        val rows = HashMap<RowVar, Int>()
        val sb = StringBuilder()
        fun row(r: RowVar?) { if (r != null) sb.append(" ..r").append(rows.getOrPut(r) { rows.size }) }
        fun key(i: TypeIdentity): String? = (i as? TypeIdentity.Declared)?.hash?.hex
        lateinit var go: (MezzeType) -> Unit
        fun byName(name: String, args: List<MezzeType>) {
            sb.append("(").append(name); args.forEach { sb.append(" "); go(it) }; sb.append(")")
        }
        /** [body] printed with [key] marked as being expanded — unless it already is, then [name] instead. */
        fun nominal(key: String?, name: String, args: List<MezzeType>, body: () -> Unit) {
            if (key != null && key in expanding) return byName(name, args)
            if (key != null) expanding += key
            body()
            if (key != null) expanding -= key
        }
        go = { x ->
            when (x) {
                MezzeType.IntType -> sb.append("Int")
                MezzeType.FloatType -> sb.append("Float")
                MezzeType.StringType -> sb.append("Str")
                MezzeType.FracType -> sb.append("Frac")
                MezzeType.CharType -> sb.append("Char")
                MezzeType.BytesType -> sb.append("Bytes")
                is MezzeType.VarType -> sb.append("'").append(vars.getOrPut(x.variable) { vars.size })
                is MezzeType.RecordType -> nominal(key(x.identity), x.identity.displayNameOrNull() ?: "", emptyList()) {
                    sb.append("{")
                    x.fields.entries.sortedBy { it.key }.forEachIndexed { i, (k, v) -> if (i > 0) sb.append(", "); sb.append(k).append(": "); go(v) }
                    row(x.rowVar); sb.append("}")
                }
                is MezzeType.VariantType -> nominal(key(x.identity), x.identity.displayNameOrNull() ?: "", x.typeArgs) {
                    sb.append("|")
                    x.constructors.entries.sortedBy { it.key }.forEach { (k, v) -> sb.append(" ").append(k); if (v != null) { sb.append(" "); go(v) } }
                    row(x.rowVar); sb.append(" |")
                }
                is MezzeType.FunctionType -> { sb.append("("); go(x.paramType); sb.append(" -> "); go(x.returnType); sb.append(")") }
                is MezzeType.TypeApplication -> {
                    val k = key(x.identity) ?: x.constructor
                    val name = x.identity.displayNameOrNull() ?: x.constructor
                    val e = if (expand != null && k !in expanding) expand(x) else null
                    // An expansion that carries this identity marks itself (see
                    // nominal); one that does not — an anonymous record — is marked here.
                    val carries = (e as? MezzeType.VariantType)?.identity?.let(::key) == k ||
                        (e as? MezzeType.RecordType)?.identity?.let(::key) == k
                    when {
                        e == null -> byName(name, x.args)
                        carries -> go(e)
                        else -> { expanding += k; go(e); expanding -= k }
                    }
                }
                // A newtype by name, as a name for one prints: the two forms of one type.
                is MezzeType.NewtypeType -> byName(x.identity.displayNameOrNull() ?: x.name, emptyList())
                is MezzeType.EffectRow -> sb.append("<effects>")
            }
        }
        go(t)
        return sb.toString()
    }
}
