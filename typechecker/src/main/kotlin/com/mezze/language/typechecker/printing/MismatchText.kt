package com.mezze.language.typechecker.printing

import com.mezze.language.ast.MezzeType
import com.mezze.language.ast.MezzeType.*
import com.mezze.language.ast.TypeIdentity
import com.mezze.language.ast.holdsTypeVar
import com.mezze.language.ast.prettyPrintType
import com.mezze.language.ast.prettyPrintTypePair
import com.mezze.language.parsedast.diagnostics.ErrorCode
import com.mezze.language.typechecker.context.DeclarationRegistry
import com.mezze.language.typechecker.types.TypeExpansionResult
import com.mezze.language.typechecker.types.expandTypeApplication
import com.mezze.language.typechecker.types.expandTypeApplicationToRecord
import com.mezze.language.typechecker.types.expandTypeApplicationToVariant

/**
 * What about two types differs, as a diagnostic says it: [message] is the
 * innermost difference worded with each place on the way to it, and [type1] /
 * [type2] the pair whose comparison the message is about.
 */
class Mismatch(
    val message: String,
    val type1: MezzeType? = null,
    val type2: MezzeType? = null,
    val code: ErrorCode = ErrorCode.T0201_TYPE_MISMATCH,
)

/** One place on the way from two types to where they differ. */
class MismatchStep(val kind: Kind, val name: String? = null, val index: Int = 0) {
    enum class Kind { PARAM, RETURN, EFFECTS, FIELD, CONSTRUCTOR, ARG, VARIANT_ARG, ASSOCIATED }
    override fun toString(): String = "$kind${name?.let { "($it)" } ?: ""}${if (kind == Kind.ARG || kind == Kind.VARIANT_ARG) "[$index]" else ""}"
}

/**
 * Two types that do not meet, worded by the place they differ at: [path]
 * leads from them to that place, where the difference is of [kind]. The words
 * are the ones a diagnostic has always used for each place and each kind of
 * difference. Null where the place is not one these words reach.
 */
object MismatchText {
    /**
     * [left] and [right] are the two types as they were before the unifier
     * tried them; [leftThen] and [rightThen] the same two as the unifier had
     * them when it gave up — what it had made of the places before the one
     * that failed, as a diagnostic shows each place.
     */
    fun of(
        left: MezzeType, right: MezzeType, path: List<MismatchStep>, kind: String, registry: DeclarationRegistry,
        leftThen: MezzeType = left, rightThen: MezzeType = right,
    ): Mismatch? = walk(left, right, leftThen, rightThen, path, 0, kind, registry)

    private fun walk(
        t1: MezzeType, t2: MezzeType, p1: MezzeType, p2: MezzeType,
        path: List<MismatchStep>, i: Int, kind: String, registry: DeclarationRegistry,
    ): Mismatch? {
        if (i == path.size) return leaf(t1, t2, kind, registry)
        val step = path[i]
        return when (step.kind) {
            MismatchStep.Kind.PARAM -> {
                val (a, b) = functions(t1, t2) ?: return null
                val (x, y) = functions(p1, p2) ?: return null
                walk(a.paramType, b.paramType, x.paramType, y.paramType, path, i + 1, kind, registry)
            }
            MismatchStep.Kind.RETURN -> {
                val (x, y) = functions(p1, p2) ?: return null
                walk(x.returnType, y.returnType, x.returnType, y.returnType, path, i + 1, kind, registry)
            }
            MismatchStep.Kind.EFFECTS -> {
                val (x, y) = functions(p1, p2) ?: return null
                val ex = x.effects ?: EffectRow(emptySet())
                val ey = y.effects ?: EffectRow(emptySet())
                walk(ex, ey, ex, ey, path, i + 1, kind, registry)
            }
            MismatchStep.Kind.FIELD -> {
                val a = asRecord(t1, registry) ?: return null
                val b = asRecord(t2, registry) ?: return null
                val k = step.name ?: return null
                val x = asRecord(p1, registry)?.fields?.get(k) ?: return null
                val y = asRecord(p2, registry)?.fields?.get(k) ?: return null
                val inner = walk(x, y, x, y, path, i + 1, kind, registry) ?: return null
                Mismatch(fieldMismatch(k, y, x, inner.message), a, b, inner.code.takeUnless { it == ErrorCode.V0704_UNKNOWN_CONSTRUCTOR } ?: ErrorCode.T0201_TYPE_MISMATCH)
            }
            MismatchStep.Kind.CONSTRUCTOR -> {
                val a = asVariant(t1, registry) ?: return null
                val b = asVariant(t2, registry) ?: return null
                val k = step.name ?: return null
                val x = asVariant(p1, registry)?.constructors?.get(k) ?: return null
                val y = asVariant(p2, registry)?.constructors?.get(k) ?: return null
                val inner = walk(x, y, x, y, path, i + 1, kind, registry) ?: return null
                Mismatch("Constructor '$k' type mismatch: ${inner.message}", a, b, inner.code)
            }
            MismatchStep.Kind.ARG -> {
                if (t1 !is TypeApplication || t2 !is TypeApplication) return null
                val x = (p1 as? TypeApplication)?.args?.getOrNull(step.index) ?: return null
                val y = (p2 as? TypeApplication)?.args?.getOrNull(step.index) ?: return null
                val inner = walk(x, y, x, y, path, i + 1, kind, registry) ?: return null
                Mismatch("Type argument ${step.index} mismatch: ${inner.message}", t1, t2, inner.code)
            }
            MismatchStep.Kind.VARIANT_ARG -> {
                val a = asVariant(t1, registry) ?: return null
                val b = asVariant(t2, registry) ?: return null
                val x = asVariant(p1, registry)?.typeArgs?.getOrNull(step.index) ?: return null
                val y = asVariant(p2, registry)?.typeArgs?.getOrNull(step.index) ?: return null
                val inner = walk(x, y, x, y, path, i + 1, kind, registry) ?: return null
                Mismatch("Type argument ${step.index} mismatch: ${inner.message}", a, b, inner.code)
            }
            MismatchStep.Kind.ASSOCIATED -> {
                if (t1 !is EffectRow || t2 !is EffectRow) return null
                val owner = step.name ?: return null
                val k = path.getOrNull(i + 1)?.name ?: return null
                val x = t1.effectInstances.firstOrNull { it.name == owner }?.associatedTypes?.get(k) ?: return null
                val y = t2.effectInstances.firstOrNull { it.name == owner }?.associatedTypes?.get(k) ?: return null
                val (e, a) = prettyPrintTypePair(y, x)
                Mismatch("Effect '$owner' has incompatible associated type '$k': expected $e but got $a", t1, t2)
            }
        }
    }

    private fun functions(t1: MezzeType, t2: MezzeType): Pair<FunctionType, FunctionType>? =
        if (t1 is FunctionType && t2 is FunctionType) t1 to t2 else null

    private fun asRecord(t: MezzeType, registry: DeclarationRegistry): RecordType? = when (t) {
        is RecordType -> t
        is TypeApplication -> expandTypeApplicationToRecord(t, registry)
        else -> null
    }

    private fun asVariant(t: MezzeType, registry: DeclarationRegistry): VariantType? = when (t) {
        is VariantType -> t
        is TypeApplication -> expandTypeApplicationToVariant(t, registry)
        else -> null
    }

    /** Where the two types differ: [t1] is the one given, [t2] the one asked for. */
    private fun leaf(t1: MezzeType, t2: MezzeType, kind: String, registry: DeclarationRegistry, atPlace: Boolean = true): Mismatch? {
        when {
            t1 is VariantType && t2 is TypeApplication ->
                return expandTypeApplicationToVariant(t2, registry)?.let { leaf(t1, it, kind, registry, atPlace) } ?: Mismatch(incompatible(t1, t2), t1, t2)
            t1 is TypeApplication && t2 is VariantType ->
                return expandTypeApplicationToVariant(t1, registry)?.let { leaf(it, t2, kind, registry, atPlace) } ?: Mismatch(incompatible(t1, t2), t1, t2)
            t1 is RecordType && t2 is TypeApplication -> {
                when (val x = expandTypeApplication(t2, registry)) {
                    is TypeExpansionResult.Record -> return leaf(t1, x.recordType, kind, registry)
                    is TypeExpansionResult.Newtype -> if (x.payloadType != null && x.variantType.rowVar == null) return leaf(t1, x.payloadType!!, kind, registry)
                    else -> Unit
                }
                return Mismatch(incompatible(t1, t2), t1, t2)
            }
            t1 is TypeApplication && t2 is RecordType -> {
                when (val x = expandTypeApplication(t1, registry)) {
                    is TypeExpansionResult.Record -> return leaf(x.recordType, t2, kind, registry)
                    is TypeExpansionResult.Newtype -> if (x.payloadType != null && x.variantType.rowVar == null) return leaf(x.payloadType!!, t2, kind, registry)
                    else -> Unit
                }
                return Mismatch(incompatible(t1, t2), t1, t2)
            }
        }
        return when {
            kind == "infinite" -> {
                val (v, t) = if (t1 is VarType) t1 to t2 else t2 to t1
                Mismatch(
                    "Infinite type: type variable ${prettyPrintType(v)} occurs inside ${prettyPrintType(t)}. " +
                        "This would create an infinitely-nested type — add a type annotation to break the cycle (often a recursive let-binding).",
                    v, t, ErrorCode.T0207_INFINITE_TYPE,
                )
            }
            // A variable stands for any type: what differs is not said by the two as they are written.
            t1 is VarType || t2 is VarType -> null
            t1 is RecordType && t2 is RecordType -> records(t1, t2, registry)
            t1 is VariantType && t2 is VariantType -> variants(t1, t2, kind, atPlace)
            t1 is TypeApplication && t2 is TypeApplication -> when {
                distinct(t1.identity, t2.identity) ->
                    Mismatch("Type constructor mismatch: ${t1.constructor} is a different declaration than ${t2.constructor} (content hash differs)", t1, t2)
                t1.constructor != t2.constructor && !sameDeclared(t1.identity, t2.identity) ->
                    Mismatch("Type constructor mismatch: ${t1.constructor} vs ${t2.constructor}", t1, t2)
                t1.args.size != t2.args.size -> Mismatch("Type argument count mismatch: ${t1.args.size} vs ${t2.args.size}", t1, t2)
                else -> null
            }
            t1 is NewtypeType && t2 is NewtypeType -> {
                val (n1, n2) = prettyPrintTypePair(t1, t2)
                Mismatch(
                    "Type mismatch: $n1 is not the same type as $n2. " +
                        "These are distinct newtypes even if their wrapped types match — " +
                        "unwrap one or convert explicitly.",
                    t1, t2,
                )
            }
            t1 is TypeApplication && t2 is NewtypeType -> Mismatch("Type mismatch: ${t1.constructor} is not the same type as ${t2.name}", t1, t2)
            t1 is NewtypeType && t2 is TypeApplication -> Mismatch("Type mismatch: ${t1.name} is not the same type as ${t2.constructor}", t1, t2)
            t1 is RecordType && t2 is VariantType || t1 is VariantType && t2 is RecordType -> Mismatch(expectedButGot(t2, t1), t1, t2)
            t1 is EffectRow && t2 is EffectRow -> effects(t1, t2)
            t1 is EffectRow || t2 is EffectRow || t1 is FunctionType && t2 is FunctionType -> null
            t1 == t2 -> null
            else -> Mismatch(expectedButGot(t2, t1), t1, t2)
        }
    }

    private fun records(a: RecordType, b: RecordType, registry: DeclarationRegistry): Mismatch? {
        if (distinct(a.identity, b.identity)) return Mismatch("Cannot unify record types: distinct declarations (content hash differs)", a, b)
        val f1 = a.fields.keys
        val f2 = b.fields.keys
        if (a.rowVar != null || b.rowVar != null) {
            for (k in f1 + f2) {
                val missing = (k in f1 && k !in f2 && b.rowVar == null) || (k in f2 && k !in f1 && a.rowVar == null)
                if (missing) return Mismatch("record fields don't match: missing '$k'", a, b)
            }
            shared(a, b, registry)?.let { return it }
            // Two rows a program wrote open: a field one asks for that the other does not say it has.
            val asked = f2.firstOrNull { it !in f1 } ?: return null
            return Mismatch("record fields don't match: missing '$asked' (required by the expected type)", a, b)
        }
        if (f1 == f2) return shared(a, b, registry)
        val parts = ArrayList<String>()
        val missing = f2 - f1
        val extra = f1 - f2
        if (missing.isNotEmpty()) parts += "missing ${missing.joinToString(", ") { "'$it'" }}"
        if (extra.isNotEmpty()) parts += "unexpected ${extra.joinToString(", ") { "'$it'" }}"
        return Mismatch("record fields don't match: ${parts.joinToString("; ")}", a, b)
    }

    /** The first field both records have whose types differ: where the two do. */
    private fun shared(a: RecordType, b: RecordType, registry: DeclarationRegistry): Mismatch? {
        for ((k, x) in a.fields) {
            val y = b.fields[k] ?: continue
            val inner = leaf(x, y, "mismatch", registry, atPlace = false) ?: continue
            return Mismatch(fieldMismatch(k, y, x, inner.message), a, b, inner.code)
        }
        return null
    }

    /** Two rows that differ: the effects one declares and the other does not perform. */
    private fun effects(a: EffectRow, b: EffectRow): Mismatch? {
        val e1 = a.allEffectNames
        val e2 = b.allEffectNames
        fun list(x: Collection<String>) = x.sorted().joinToString(", ")
        fun declared(row: Set<String>, body: Set<String>): Mismatch? {
            val missing = row - body
            if (missing.isEmpty()) return null
            return Mismatch(
                "Effect row mismatch: callback declared row lists <${list(row)}> but the actual body performs only <${list(body)}>. " +
                    "Missing: <${list(missing)}>. Every effect on a declared callback row must be performed by the body.",
                a, b,
            )
        }
        if (a.caughtByAncestor.isNotEmpty() || a.declaredOnCallback) declared(e1, e2)?.let { return it }
        if (b.caughtByAncestor.isNotEmpty() || b.declaredOnCallback) declared(e2, e1)?.let { return it }
        val extra = e1 - e2
        if (extra.isNotEmpty() && b.rowVar == null) {
            return Mismatch(
                "Effect row mismatch: declared effects <${list(e1)}> but actual performs only <${list(e2)}>. " +
                    "Missing: <${list(extra)}>. The callback must perform every effect declared on its row.",
                a, b,
            )
        }
        return null
    }

    private fun variants(a: VariantType, b: VariantType, kind: String, atPlace: Boolean): Mismatch? {
        if (distinct(a.identity, b.identity)) {
            return Mismatch("Cannot unify ${describeVariant(a)} with ${describeVariant(b)} (distinct declarations — content hash differs)", a, b)
        }
        if (kind == "payload") {
            for ((k, x) in a.constructors) if (k in b.constructors && (x == null) != (b.constructors[k] == null)) return Mismatch("Constructor '$k' data mismatch", a, b)
        }
        // A closed group met by constructors it does not hold: the one asked for first, then the one given.
        if (atPlace) for ((closed, other) in listOf(b to a, a to b)) {
            if (closed.rowVar != null) continue
            val extra = other.constructors.keys.filter { it !in closed.constructors }
            if (extra.isNotEmpty()) {
                return Mismatch("Constructor(s) '${extra.sorted().joinToString(", ")}' not found in ${describeVariant(closed)}.", a, b, ErrorCode.V0704_UNKNOWN_CONSTRUCTOR)
            }
        }
        return null
    }

    private fun distinct(x: TypeIdentity, y: TypeIdentity): Boolean = when {
        x is TypeIdentity.Declared && y is TypeIdentity.Declared -> x.hash != y.hash
        x is TypeIdentity.Builtin && y is TypeIdentity.Builtin -> x != y
        else -> false
    }

    private fun sameDeclared(x: TypeIdentity, y: TypeIdentity): Boolean =
        x is TypeIdentity.Declared && y is TypeIdentity.Declared && x.hash == y.hash

    fun describeVariant(v: VariantType): String {
        val arms = v.constructors.keys.sorted().joinToString(", ")
        val armsStr = if (v.rowVar != null) "| $arms, ... |" else "| $arms |"
        val name = v.identity.displayNameOrNull()
        return if (name != null) "$armsStr ($name)" else armsStr
    }

    fun incompatible(actual: MezzeType, expected: MezzeType): String {
        val (a, e) = prettyPrintTypePair(actual, expected)
        return "Type mismatch: $a is not compatible with $e"
    }

    fun expectedButGot(expected: MezzeType, actual: MezzeType): String {
        val (e, a) = prettyPrintTypePair(expected, actual)
        return "Type mismatch: expected $e, but got $a"
    }

    fun fieldMismatch(fieldName: String, expected: MezzeType, actual: MezzeType, inner: String): String {
        val (expectedStr, actualStr) = prettyPrintTypePair(expected, actual)
        val base = "Field '$fieldName' type mismatch: expected $expectedStr, got $actualStr"
        val cleaned = inner.removePrefix("Type mismatch: ").trim()
        val shallow = cleaned.contains(expectedStr) && cleaned.contains(actualStr)
        return if (shallow) base else "$base ($cleaned)"
    }
}
