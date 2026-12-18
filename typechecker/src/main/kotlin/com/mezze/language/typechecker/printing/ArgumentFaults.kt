package com.mezze.language.typechecker.printing

import com.mezze.language.ast.MezzeType
import com.mezze.language.ast.prettyPrintTypePair
import com.mezze.language.parsedast.Loc
import com.mezze.language.parsedast.ParsedExpr
import com.mezze.language.parsedast.ParsedRecordEntry
import com.mezze.language.parsedast.ParsedRecordLit
import com.mezze.language.parsedast.diagnostics.ErrorCode
import com.mezze.language.typechecker.TypeChecker
import com.mezze.language.typechecker.ErrorType

/**
 * A call's argument that does not fit its parameter, worded at the innermost place the two differ: which argument or
 * field, what was asked against what was given, at the part of the call that place is written in — and, where the
 * type asked was fixed by another argument through a type variable they share, that argument (USER, 2026-12-12).
 * Never the two whole function types.
 */
internal object ArgumentFaults {

    /** Where, below an argument, the two differ, and how. */
    sealed class Difference(val path: List<String>) {
        /** The record given at [path] is closed and lacks [field]. */
        class Missing(path: List<String>, val field: String, val has: Collection<String>) : Difference(path)
        /** The record given at [path] has [fields] the closed record asked does not. */
        class Extra(path: List<String>, val fields: List<String>, val asked: MezzeType) : Difference(path)
        /** At [path], [asked] was asked and [given] given. */
        class Leaf(path: List<String>, val asked: MezzeType, val given: MezzeType) : Difference(path)
    }

    /** The innermost place [asked] and [given] differ, from [path] down; null where nothing here says they do. */
    fun difference(asked: MezzeType, given: MezzeType, path: List<String> = emptyList()): Difference? {
        if (asked is MezzeType.RecordType && given is MezzeType.RecordType &&
            (asked.identity.displayNameOrNull() == null || given.identity.displayNameOrNull() == null || asked.identity == given.identity)
        ) {
            for ((k, t) in asked.fields) {
                val g = given.fields[k]
                if (g == null) {
                    if (given.rowVar == null) return Difference.Missing(path, k, given.fields.keys)
                    continue
                }
                difference(t, g, path + k)?.let { return it }
            }
            if (asked.rowVar == null) {
                val extra = given.fields.keys.filter { it !in asked.fields }
                if (extra.isNotEmpty()) return Difference.Extra(path, extra, asked)
            }
            return null
        }
        if (asked is MezzeType.TypeApplication && given is MezzeType.TypeApplication && asked.constructor == given.constructor && asked.args.size == given.args.size) {
            for (i in asked.args.indices) if (difference(asked.args[i], given.args[i], path) != null) return Difference.Leaf(path, asked, given)
            return null
        }
        if (asked is MezzeType.VarType || given is MezzeType.VarType) return null
        val (a, g) = prettyPrintTypePair(asked, given)
        return if (a != g) Difference.Leaf(path, asked, given) else null
    }

    /** Each place in [t] the variable [id] is written at, from [path] down, records' fields only. */
    fun placesOf(t: MezzeType, id: Int, path: List<String>, into: MutableList<List<String>>) {
        when (t) {
            is MezzeType.VarType -> if (t.variable.id == id) into += path
            is MezzeType.RecordType -> for ((k, v) in t.fields) placesOf(v, id, path + k, into)
            else -> Unit
        }
    }

    /** The variable [t] is at [path], if it is one there. */
    fun variableAt(t: MezzeType, path: List<String>): MezzeType.VarType? {
        var x = t
        for (k in path) x = (x as? MezzeType.RecordType)?.fields?.get(k) ?: return null
        return x as? MezzeType.VarType
    }

    /** The expression written at [path] in the argument [arg], as deep as the call writes it, and the depth reached. */
    private fun writtenAt(arg: ParsedExpr, path: List<String>): Pair<ParsedExpr, Int> {
        var e = arg
        for ((i, k) in path.withIndex()) {
            val lit = e as? ParsedRecordLit ?: return e to i
            val f = lit.entries.firstOrNull { it is ParsedRecordEntry.Field && it.name == k } as? ParsedRecordEntry.Field ?: return e to i
            e = f.value ?: return e to i
        }
        return e to path.size
    }

    /**
     * Where the value at [path] in the argument [arg] was made: as [writtenAt], but read on through a name an unannotated
     * `let` bound ([bound], by where the name is read) and through a spread that brings the field — the literal a call
     * passes by name, or as `{ ...r, other = … }`, is written where `r` was bound. The expression, the depth reached,
     * and whether the way there left the call and then took a field written in a literal there — a value made elsewhere
     * as a whole (`let d = pick { … }`, passed as `items = d`) is the call's to have passed, not its maker's.
     */
    fun madeAt(arg: ParsedExpr, path: List<String>, bound: (Loc) -> ParsedExpr?): Triple<ParsedExpr, Int, Boolean> {
        var e = arg
        var i = 0
        var left = false
        var inside = false
        // A name bound to a value written in terms of itself is not followed round: each step reads a `let` written before.
        repeat(256) {
            while (true) {
                e = when (val x = e) {
                    is com.mezze.language.parsedast.ParsedParens -> x.expr
                    is com.mezze.language.parsedast.ParsedIdentifier -> if (x.qualifier == null) bound(x.loc)?.also { left = true } ?: break else break
                    else -> break
                }
            }
            if (i == path.size) return Triple(e, i, inside)
            val lit = e as? ParsedRecordLit ?: return Triple(e, i, inside)
            val k = path[i]
            val f = lit.entries.firstOrNull { it is ParsedRecordEntry.Field && it.name == k } as? ParsedRecordEntry.Field
            if (f != null) {
                // `{ order }` reads the name `order` where the field is written.
                if (left) inside = true
                e = f.value ?: bound(f.loc)?.also { left = true } ?: return Triple(lit, i, inside)
                i++
            } else {
                // A field the literal does not write comes from the last spread before it.
                val spread = lit.entries.lastOrNull { it is ParsedRecordEntry.Spread } as? ParsedRecordEntry.Spread ?: return Triple(lit, i, inside)
                e = spread.expr
                left = true
            }
        }
        return Triple(e, i, inside)
    }

    /** The field entry [name] written in [e], where [e] is a literal that writes it. */
    private fun entry(e: ParsedExpr, name: String): Loc? =
        ((e as? ParsedRecordLit)?.entries?.firstOrNull { it is ParsedRecordEntry.Field && it.name == name } as? ParsedRecordEntry.Field)?.loc

    private fun dotted(path: List<String>) = path.joinToString(".")

    private fun fields(names: Collection<String>) = if (names.isEmpty()) "no fields" else "only " + names.joinToString(", ") { "`$it`" }

    /**
     * The fault for argument [name] of the call to [function] (null when the function has no name), whose written
     * argument record is [call]: [d] is how the two differ below the argument; [shared] the argument places that fixed
     * the type asked at [d]'s place through one type variable, as they were before the call.
     */
    fun fault(
        function: String?, name: String, d: Difference, call: ParsedExpr, fallback: Loc?, shared: List<List<String>>,
        bound: (Loc) -> ParsedExpr? = { null }, reads: Loc? = null,
    ): TypeChecker.TypeCheckError {
        val path = listOf(name) + d.path
        val (at, depth) = writtenAt(call, path)
        val reached = depth == path.size
        val who = function?.let { "`$it`" } ?: "the function"
        return when (d) {
            is Difference.Missing -> {
                // A field the record has under a spelling one or two letters off: the function's read of it is misspelled as like as
                // not (`user.namme`), or the record's field is.
                // Short names are near anything (`age`, `name`): one letter off up to four letters, two beyond; none under three.
                val near = d.has.filter { it != d.field && it.length >= 3 && d.field.length >= 3 }.sorted()
                    .firstOrNull { com.mezze.language.typechecker.util.StringDistance.levenshteinDistance(d.field, it) <= (if (minOf(it.length, d.field.length) <= 4) 1 else 2) }
                // The record is written elsewhere, or the function reads a field none of it has: both are named, either may be the mistake.
                val (made, madeDepth, _) = madeAt(call, path, bound)
                val written = made.loc?.takeIf { made !== at && madeDepth == path.size && made is ParsedRecordLit }
                err(
                    "`${dotted(path)}` has no field `${d.field}`" + (near?.let { ", but it has `$it`, spelled nearly so" } ?: ""),
                    at.loc.takeIf { reached } ?: at.loc ?: fallback,
                    listOfNotNull(
                        "the record given for `${dotted(path)}` has ${fields(d.has)}",
                        "$who needs `${dotted(path)}` to have `${d.field}`",
                        near?.let { "one spelling is a typo: write `${d.field}` in the record, or `$it` where $who reads the field" },
                    ),
                    // Where each side came from: the record, written before the call, and the read that asks for the field.
                    labels = listOfNotNull(
                        written?.let { com.mezze.language.parsedast.diagnostics.Label.secondary(it, "the record given for `${dotted(path)}` is written here") },
                        reads?.let { com.mezze.language.parsedast.diagnostics.Label.secondary(it, "$who reads `${dotted(path)}.${d.field}` here") },
                    ),
                )
            }
            is Difference.Extra -> {
                val loc = if (reached) d.fields.firstNotNullOfOrNull { entry(at, it) } ?: at.loc else at.loc
                err(
                    "`${dotted(path)}` has ${if (d.fields.size == 1) "a field" else "fields"} ${d.fields.joinToString(", ") { "`$it`" }} that $who does not take",
                    loc ?: fallback,
                    listOf("$who takes `${dotted(path)}` as exactly ${Shown.type(d.asked)}"),
                )
            }
            is Difference.Leaf -> {
                val (asked, given) = Shown.pair(d.asked, d.given)
                val other = shared.firstOrNull { it != path }
                // A value the call passes by a name, made by a `let` before it: the fault is where that value is written.
                val (made, madeDepth, left) = madeAt(call, path, bound)
                if (other == null && left && madeDepth == path.size && made.loc != null) return err(
                    "`${dotted(path)}` must be $asked, but this is $given",
                    made.loc,
                    listOfNotNull("$who takes `${dotted(path)}` as $asked", Conversions.hint(d.asked, d.given, made).takeIf { Conversions.fix(d.asked, d.given, made) == null }),
                    listOfNotNull(Conversions.fix(d.asked, d.given, made)),
                )
                if (other != null) err(
                    "`${dotted(path)}` must have the same type as `${dotted(other)}` ($asked), but this is $given",
                    at.loc ?: fallback,
                    listOf("$who takes `${dotted(path)}` and `${dotted(other)}` as one type, so a call cannot make them differ"),
                ) else err(
                    "`${dotted(path)}` must be $asked, but this is $given",
                    at.loc ?: fallback,
                    listOf("$who takes `${dotted(path)}` as $asked") + listOfNotNull(seqOrList(d.asked, d.given),
                        Conversions.hint(d.asked, d.given, at.takeIf { reached }).takeIf { Conversions.fix(d.asked, d.given, at.takeIf { reached }) == null }),
                    listOfNotNull(Conversions.fix(d.asked, d.given, at.takeIf { reached })),
                )
            }
        }
    }

    /** The name of a field entry [name] written in [e], where [e] is a literal that writes it: the field's name alone. */
    private fun nameOf(e: ParsedExpr?, name: String): Loc? =
        e?.let { entry(it, name) }?.let { Loc(it.file, it.startLine, it.startCol, it.startLine, it.startCol + name.length - 1) }

    /**
     * Arguments [extra] passed to [function] (shown as written, e.g. `f`, `map`, `Log.log`), which takes only [params]: [given]
     * are the arguments the call passes. One extra beside one parameter not passed is a misspelling as like as not, and is
     * worded so; else each name the function does not take, with the closest it does. Placed at the first such name.
     */
    fun notTaken(function: String?, extra: List<String>, params: Collection<String>, given: Collection<String>, call: ParsedExpr?, fallback: Loc?): com.mezze.language.typechecker.TypeCheckError {
        val who = function?.let { "`$it`" } ?: "the function"
        val left = params.filter { it !in given }
        val names = extra.joinToString(", ") { "`$it`" }
        val takes = if (params.isEmpty()) "$who takes no arguments" else "$who takes ${params.joinToString(", ") { "`$it`" }}"
        // Only a parameter the call does not pass already can be the one meant.
        val meant = if (extra.size == 1 && left.size == 1) left[0]
            else if (extra.size == 1) com.mezze.language.typechecker.util.StringDistance.findSimilar(extra[0], left, 3, maxResults = 1).firstOrNull()
            else null
        val message = if (extra.size == 1 && left.size == 1) "$who takes `${left[0]}`, not `${extra[0]}`"
        else "$who does not take $names" + (meant?.let { " — did you mean `$it`?" } ?: "")
        val name = nameOf(call, extra[0])
        // `{ nmae }` passes the variable `nmae`: renamed, it is still that variable's value that is passed.
        val punned = ((call as? ParsedRecordLit)?.entries?.firstOrNull { it is ParsedRecordEntry.Field && it.name == extra[0] } as? ParsedRecordEntry.Field)?.value == null
        return com.mezze.language.typechecker.TypeCheckError(
            message, name ?: call?.loc ?: fallback,
            errorType = ErrorType.TYPE_MISMATCH, code = ErrorCode.T0203_RECORD_EXTRA_FIELDS, hints = listOf(takes),
            // The name as the function takes it, in place of the one written.
            fixHints = if (name != null && meant != null) listOf(
                com.mezze.language.parsedast.diagnostics.FixHint.Suggestion(name, if (punned) "$meant = ${extra[0]}" else meant, "pass it as `$meant`"),
            ) else emptyList(),
        )
    }

    /** `[…]` (a Seq) where a List is asked, or the other way: two collections, with no conversion between them made for you. */
    private fun seqOrList(asked: MezzeType, given: MezzeType): String? {
        fun ctor(t: MezzeType) = (t as? MezzeType.TypeApplication)?.constructor
        val seq = com.mezze.language.ast.BuiltinTypes.SEQ
        val list = com.mezze.language.ast.BuiltinTypes.LIST
        return when {
            ctor(asked) == list && ctor(given) == seq -> "`[...]` builds a Seq (`['a]`), not a List: convert with `list::from_seq { xs = … }`, or take `['a]` in place of `List 'a`"
            ctor(asked) == seq && ctor(given) == list -> "this is a List, not a Seq (`['a]`): convert with `list::to_seq { xs = … }`, or take `List 'a` in place of `['a]`"
            else -> null
        }
    }

    private fun err(
        message: String, loc: Loc?, hints: List<String>, fixes: List<com.mezze.language.parsedast.diagnostics.FixHint> = emptyList(),
        labels: List<com.mezze.language.parsedast.diagnostics.Label> = emptyList(),
    ) = TypeChecker.TypeCheckError(
        phase = "Constraint Solving", message = message, loc = loc, errorType = ErrorType.TYPE_MISMATCH,
        code = ErrorCode.T0201_TYPE_MISMATCH, hints = hints, fixHints = fixes, labels = labels,
    )
}
