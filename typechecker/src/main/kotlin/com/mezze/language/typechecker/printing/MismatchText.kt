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
 *
 * The parts a place's own wording needs are kept apart from the sentence: [place] the fields on the way to the
 * difference (`p.x`), [constructor] the case whose payload holds them, [expected] / [actual] the two types where they
 * differ, [missing] / [extra] the fields one record lacks or adds. [hints] say what to do, or where a side came from —
 * kept out of the headline so a renderer can show each on its own.
 */
class Mismatch(
    val message: String,
    val type1: MezzeType? = null,
    val type2: MezzeType? = null,
    val code: ErrorCode = ErrorCode.T0201_TYPE_MISMATCH,
    val place: List<String> = emptyList(),
    val constructor: String? = null,
    val expected: MezzeType? = null,
    val actual: MezzeType? = null,
    val missing: List<String> = emptyList(),
    val extra: List<String> = emptyList(),
    val hints: List<String> = emptyList(),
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
                at(inner, listOf(k) + inner.place, inner.constructor, a, b)
            }
            MismatchStep.Kind.CONSTRUCTOR -> {
                val a = asVariant(t1, registry) ?: return null
                val b = asVariant(t2, registry) ?: return null
                val k = step.name ?: return null
                val x = asVariant(p1, registry)?.constructors?.get(k) ?: return null
                val y = asVariant(p2, registry)?.constructors?.get(k) ?: return null
                val inner = walk(x, y, x, y, path, i + 1, kind, registry) ?: return null
                // The case nearest the difference names it: `Circle`'s `r`, not the variant holding `Circle`.
                at(inner, inner.place, inner.constructor ?: k, a, b)
            }
            MismatchStep.Kind.ARG -> {
                if (t1 !is TypeApplication || t2 !is TypeApplication) return null
                val x = (p1 as? TypeApplication)?.args?.getOrNull(step.index) ?: return null
                val y = (p2 as? TypeApplication)?.args?.getOrNull(step.index) ?: return null
                val inner = walk(x, y, x, y, path, i + 1, kind, registry) ?: return null
                inside(inner, p1, p2, t1, t2)
            }
            MismatchStep.Kind.VARIANT_ARG -> {
                val a = asVariant(t1, registry) ?: return null
                val b = asVariant(t2, registry) ?: return null
                val x = asVariant(p1, registry)?.typeArgs?.getOrNull(step.index) ?: return null
                val y = asVariant(p2, registry)?.typeArgs?.getOrNull(step.index) ?: return null
                val inner = walk(x, y, x, y, path, i + 1, kind, registry) ?: return null
                inside(inner, p1, p2, a, b)
            }
            MismatchStep.Kind.ASSOCIATED -> {
                if (t1 !is EffectRow || t2 !is EffectRow) return null
                val owner = step.name ?: return null
                val k = path.getOrNull(i + 1)?.name ?: return null
                val x = t1.effectInstances.firstOrNull { it.name == owner }?.associatedTypes?.get(k) ?: return null
                val y = t2.effectInstances.firstOrNull { it.name == owner }?.associatedTypes?.get(k) ?: return null
                val (e, a) = Shown.pair(y, x)
                Mismatch("`$owner`'s `$k` must be $e here, but it is $a", t1, t2, expected = y, actual = x)
            }
        }
    }

    /**
     * A difference inside a type's argument (`[Int]` against `[Str]`): the two whole types say it best — unless the
     * difference is in a record's field, a case or a field set, which is said at that place.
     */
    private fun inside(inner: Mismatch, p1: MezzeType, p2: MezzeType, t1: MezzeType, t2: MezzeType): Mismatch {
        val placed = inner.place.isNotEmpty() || inner.constructor != null || inner.missing.isNotEmpty() || inner.extra.isNotEmpty()
        if (placed || inner.code != ErrorCode.T0201_TYPE_MISMATCH || inner.expected == null) {
            return Mismatch(inner.message, t1, t2, inner.code, inner.place, inner.constructor, inner.expected, inner.actual, inner.missing, inner.extra, inner.hints)
        }
        return Mismatch(expectedButGot(p2, p1), t1, t2, expected = p2, actual = p1)
    }

    /** [m], found in the record written after [constructor]: said as that constructor's field. */
    fun inCase(m: Mismatch, constructor: String): Mismatch {
        if (m.message.isBlank() || m.constructor != null) return m
        return at(m, m.place, constructor, m.type1 ?: return m, m.type2 ?: return m)
    }

    /** [inner] said at [place] (fields from the top), in the payload of [constructor]: the whole pair now [t1] / [t2]. */
    private fun at(inner: Mismatch, place: List<String>, constructor: String?, t1: MezzeType, t2: MezzeType): Mismatch {
        val code = inner.code.takeUnless { it == ErrorCode.V0704_UNKNOWN_CONSTRUCTOR && place.isNotEmpty() } ?: ErrorCode.T0201_TYPE_MISMATCH
        val message = when {
            inner.expected != null && inner.actual != null && inner.missing.isEmpty() && inner.extra.isEmpty() -> {
                val (e, a) = Shown.pair(inner.expected, inner.actual)
                subject(place, constructor)?.let { "$it must be $e, but it is $a" } ?: inner.message
            }
            inner.missing.isNotEmpty() || inner.extra.isNotEmpty() -> fieldSets(place, constructor, inner)
            else -> subject(place, constructor)?.let { "$it: ${inner.message}" } ?: inner.message
        }
        return Mismatch(message, t1, t2, code, place, constructor, inner.expected, inner.actual, inner.missing, inner.extra, inner.hints)
    }

    /** What [place] in [constructor]'s payload is called in a sentence; null for the two types as a whole. */
    fun subject(place: List<String>, constructor: String?): String? = when {
        place.isNotEmpty() && constructor != null -> "`${place.joinToString(".")}` of `$constructor`"
        place.isNotEmpty() -> "`${place.joinToString(".")}`"
        constructor != null -> "the payload of `$constructor`"
        else -> null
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
                return expandTypeApplicationToVariant(t2, registry)?.let { leaf(t1, it, kind, registry, atPlace) } ?: plain(t2, t1)
            t1 is TypeApplication && t2 is VariantType ->
                return expandTypeApplicationToVariant(t1, registry)?.let { leaf(it, t2, kind, registry, atPlace) } ?: plain(t2, t1)
            t1 is RecordType && t2 is TypeApplication -> {
                when (val x = expandTypeApplication(t2, registry)) {
                    is TypeExpansionResult.Record -> return leaf(t1, x.recordType, kind, registry)
                    is TypeExpansionResult.Newtype -> if (x.payloadType != null && x.variantType.rowVar == null) return leaf(t1, x.payloadType!!, kind, registry)
                    else -> Unit
                }
                return plain(t2, t1)
            }
            t1 is TypeApplication && t2 is RecordType -> {
                when (val x = expandTypeApplication(t1, registry)) {
                    is TypeExpansionResult.Record -> return leaf(x.recordType, t2, kind, registry)
                    is TypeExpansionResult.Newtype -> if (x.payloadType != null && x.variantType.rowVar == null) return leaf(x.payloadType!!, t2, kind, registry)
                    else -> Unit
                }
                return plain(t2, t1)
            }
        }
        return when {
            kind == "infinite" -> {
                val (v, t) = if (t1 is VarType) t1 to t2 else t2 to t1
                Mismatch(
                    "this value would have to contain itself: its type would never end",
                    v, t, ErrorCode.T0207_INFINITE_TYPE,
                    hints = listOf("a value is used as a part of itself, e.g. a function given a record that holds that same function; pass something else, or annotate it to say what it is"),
                )
            }
            // A variable stands for any type: what differs is not said by the two as they are written.
            t1 is VarType || t2 is VarType -> null
            t1 is RecordType && t2 is RecordType -> records(t1, t2, registry)
            t1 is VariantType && t2 is VariantType -> variants(t1, t2, kind, atPlace)
            t1 is TypeApplication && t2 is TypeApplication -> when {
                distinct(t1.identity, t2.identity) -> declarations(t1, t2)
                t1.constructor != t2.constructor && !sameDeclared(t1.identity, t2.identity) -> plain(t2, t1)
                t1.args.size != t2.args.size -> plain(t2, t1)
                else -> null
            }
            t1 is NewtypeType && t2 is NewtypeType -> Mismatch(
                expectedButGot(t2, t1), t1, t2, expected = t2, actual = t1,
                hints = listOf("a newtype is a type of its own, even where what it wraps is the same: take the value out with `match x is ${t1.name}.(v) -> …` and build the other"),
            )
            t1 is TypeApplication && t2 is NewtypeType || t1 is NewtypeType && t2 is TypeApplication -> plain(t2, t1)
            t1 is RecordType && t2 is VariantType || t1 is VariantType && t2 is RecordType -> plain(t2, t1)
            t1 is EffectRow && t2 is EffectRow -> effects(t1, t2)
            t1 is EffectRow || t2 is EffectRow || t1 is FunctionType && t2 is FunctionType -> null
            t1 == t2 -> null
            else -> plain(t2, t1)
        }
    }

    /** [expected] asked and [actual] given, said as that. */
    private fun plain(expected: MezzeType, actual: MezzeType): Mismatch =
        Mismatch(expectedButGot(expected, actual), actual, expected, expected = expected, actual = actual)

    /**
     * Two declarations that are not one type. Where a case of the one asked for is spelled nearly as a case of the other,
     * that case is what was written by mistake (`Error { … }` in a match on a `Result`): it is named, with the one meant.
     */
    private fun declarations(given: MezzeType, asked: MezzeType): Mismatch {
        val g = given as? VariantType
        val a = asked as? VariantType
        if (g != null && a != null) {
            for ((written, owner, other) in listOf(Triple(a, a, g), Triple(g, g, a))) {
                val ownerName = owner.identity.displayNameOrNull() ?: continue
                val otherName = other.identity.displayNameOrNull() ?: continue
                for (k in written.constructors.keys.sorted()) {
                    if (k in other.constructors) continue
                    val near = nearest(k, other.constructors.keys) ?: continue
                    return Mismatch(
                        "`$k` is a case of `$ownerName`, not of `$otherName` — did you mean `$near`?", given, asked,
                        hints = listOf("`$otherName`'s cases are ${cases(other)}"),
                    )
                }
            }
        }
        val (e, x) = Shown.pair(asked, given)
        if (e == x) return Mismatch(
            "expected $e, but this is a different type that is also named $x", given, asked, expected = asked, actual = given,
            hints = listOf("two declarations share the name $e; import the one this place needs"),
        )
        return plain(asked, given)
    }

    /** A spelling of [k] among [names] near enough to be what was meant; null where none is. */
    private fun nearest(k: String, names: Collection<String>): String? =
        names.filter { it != k }.map { it to Methods.distance(k, it) }
            .filter { (n, d) -> d <= 2 && d < minOf(n.length, k.length) }
            .minByOrNull { it.second }?.first

    private fun cases(v: VariantType): String = v.constructors.keys.sorted().joinToString(", ") { "`$it`" }

    private fun names(xs: Collection<String>): String = xs.joinToString(", ") { "`$it`" }

    private fun records(a: RecordType, b: RecordType, registry: DeclarationRegistry): Mismatch? {
        if (distinct(a.identity, b.identity)) return declarations(a, b)
        val f1 = a.fields.keys
        val f2 = b.fields.keys
        if (a.rowVar != null || b.rowVar != null) {
            for (k in f1 + f2) {
                if (k in f1 && k !in f2 && b.rowVar == null) return sets(a, b, missing = emptyList(), extra = listOf(k))
                if (k in f2 && k !in f1 && a.rowVar == null) return sets(a, b, missing = listOf(k), extra = emptyList())
            }
            shared(a, b, registry)?.let { return it }
            // Two rows a program wrote open: a field one asks for that the other does not say it has.
            val asked = f2.firstOrNull { it !in f1 } ?: return null
            return sets(a, b, missing = listOf(asked), extra = emptyList())
        }
        if (f1 == f2) return shared(a, b, registry)
        return sets(a, b, missing = (f2 - f1).toList(), extra = (f1 - f2).toList())
    }

    /** [given] lacks [missing], which [asked] has, or has [extra], which [asked] does not. */
    private fun sets(given: RecordType, asked: RecordType, missing: List<String>, extra: List<String>): Mismatch {
        val m = Mismatch("", given, asked, missing = missing, extra = extra, expected = asked, actual = given)
        return Mismatch(fieldSets(emptyList(), null, m), given, asked, missing = missing, extra = extra, expected = asked, actual = given, hints = fieldSetHints(m))
    }

    /**
     * Two field sets that differ, at [place]: the one given lacks fields the one asked has, or has fields it has not. A
     * record the program reads fields of (open) that the one asked has not, is the one asked that lacks them.
     */
    private fun fieldSets(place: List<String>, constructor: String?, m: Mismatch): String {
        val given = m.actual as? RecordType
        val asked = m.expected
        val who = subject(place, constructor)
        val askedShown = asked?.let { Shown.type(it) }
        val askedFields = (asked as? RecordType)?.fields?.keys.orEmpty()
        return when {
            m.missing.isNotEmpty() -> {
                val near = if (m.missing.size == 1 && given != null) nearest(m.missing[0], given.fields.keys) else null
                (who ?: "this record") + " has no field${if (m.missing.size == 1) "" else "s"} ${names(m.missing)}" +
                    (near?.let { ", but it has `$it` — did you mean `${m.missing[0]}`?" } ?: "")
            }
            given?.rowVar != null && askedShown != null -> {
                // The fields are read off a value whose type says it has not got them.
                val near = if (m.extra.size == 1) nearest(m.extra[0], askedFields) else null
                (who?.let { "$it is $askedShown, which" } ?: askedShown) + " has no field${if (m.extra.size == 1) "" else "s"} ${names(m.extra)}" +
                    (near?.let { " — did you mean `$it`?" } ?: "")
            }
            else -> (who ?: "this record") + " has ${if (m.extra.size == 1) "a field" else "fields"} ${names(m.extra)} that " +
                (askedShown?.let { "$it does not have" } ?: "is not expected")
        }
    }

    private fun fieldSetHints(m: Mismatch): List<String> {
        val asked = m.expected as? RecordType ?: return emptyList()
        if (asked.fields.isEmpty()) return emptyList()
        val all = asked.fields.keys.joinToString(", ") { "`$it`" }
        return listOf("${if (asked.identity.displayNameOrNull() != null) "`${Shown.type(asked)}`" else "the record expected"} has $all${if (asked.rowVar != null) ", and maybe more" else ""}")
    }

    /** The first field both records have whose types differ: where the two do. */
    private fun shared(a: RecordType, b: RecordType, registry: DeclarationRegistry): Mismatch? {
        for ((k, x) in a.fields) {
            val y = b.fields[k] ?: continue
            val inner = leaf(x, y, "mismatch", registry, atPlace = false) ?: continue
            return at(inner, listOf(k) + inner.place, inner.constructor, a, b)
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
                "this callback's row declares <${list(missing)}>, but its body never performs ${if (missing.size == 1) "it" else "them"}",
                a, b,
                hints = listOf(
                    "the body performs <${list(body)}>; every effect a callback's row names must be performed by its body — remove <${list(missing)}> from the row",
                ),
            )
        }
        if (a.caughtByAncestor.isNotEmpty() || a.declaredOnCallback) declared(e1, e2)?.let { return it }
        if (b.caughtByAncestor.isNotEmpty() || b.declaredOnCallback) declared(e2, e1)?.let { return it }
        // The function given performs effects the place it goes does not let it.
        val extra = e1 - e2
        if (extra.isNotEmpty() && b.rowVar == null) {
            return Mismatch(
                "this function performs <${list(extra)}>, but where it goes " +
                    (if (e2.isEmpty()) "a function performing no effects is taken" else "a function performing only <${list(e2)}> is taken"),
                a, b,
                hints = listOf("handle <${list(extra)}> inside the function with `perform <Performer> in …`, or let the place take it by adding <${list(extra)}> to its row"),
            )
        }
        return null
    }

    private fun variants(a: VariantType, b: VariantType, kind: String, atPlace: Boolean): Mismatch? {
        if (distinct(a.identity, b.identity)) return declarations(a, b)
        if (kind == "payload") {
            for ((k, x) in a.constructors) if (k in b.constructors && (x == null) != (b.constructors[k] == null)) {
                return Mismatch("`$k` is used both with a payload and without one", a, b)
            }
        }
        // A closed group met by constructors it does not hold: the one asked for first, then the one given.
        if (atPlace) for ((closed, other) in listOf(b to a, a to b)) {
            if (closed.rowVar != null) continue
            val extra = other.constructors.keys.filter { it !in closed.constructors }.sorted()
            if (extra.isNotEmpty()) return notACase(extra, closed, a, b)
        }
        return null
    }

    /** Cases [extra] met by the closed group [closed], which does not hold them: each a misspelling as like as not. */
    private fun notACase(extra: List<String>, closed: VariantType, a: VariantType, b: VariantType): Mismatch {
        val name = closed.identity.displayNameOrNull()
        val near = if (extra.size == 1) nearest(extra[0], closed.constructors.keys) else null
        val what = if (extra.size == 1) "`${extra[0]}` is not a case of" else "${names(extra)} are not cases of"
        val message = (if (name != null) "$what `$name`" else "$what ${describeVariant(closed)}") + (near?.let { " — did you mean `$it`?" } ?: "")
        return Mismatch(
            message, a, b, ErrorCode.V0704_UNKNOWN_CONSTRUCTOR,
            hints = listOf("${name?.let { "`$it`'s cases are" } ?: "the cases are"} ${cases(closed)}"),
        )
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

    fun incompatible(actual: MezzeType, expected: MezzeType): String = expectedButGot(expected, actual)

    fun expectedButGot(expected: MezzeType, actual: MezzeType): String {
        val (e, a) = Shown.pair(expected, actual)
        return "expected $e, but this is $a"
    }
}
