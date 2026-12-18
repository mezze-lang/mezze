package com.mezze.language.typechecker.core

import com.mezze.language.ast.MezzeType
import com.mezze.language.ast.MezzeType.*
import com.mezze.language.ast.ModulePath
import com.mezze.language.ast.RowVar
import com.mezze.language.ast.TypeVar
import com.mezze.language.ast.holdsTypeVar
import com.mezze.language.parsedast.*
import com.mezze.language.parsedast.diagnostics.ErrorCode
import com.mezze.language.typechecker.TypeChecker
import com.mezze.language.typechecker.printing.ErrorMessageBuilder
import com.mezze.language.typechecker.printing.MismatchStep
import com.mezze.language.typechecker.printing.MismatchText
import com.mezze.language.typechecker.printing.Mismatch
import com.mezze.language.typechecker.printing.SolveFault
import com.mezze.language.typechecker.printing.AbilityFaults
import com.mezze.language.typechecker.printing.abilityImplsFor
import com.mezze.language.typechecker.printing.closeOpenRecords
import com.mezze.language.typechecker.printing.functionOperandHasNoImpl
import com.mezze.language.typechecker.printing.isConcreteType
import com.mezze.language.typechecker.printing.classifyFault
import com.mezze.language.typechecker.types.ErrorContext
import com.mezze.language.typechecker.types.UndefinedVariable
import com.mezze.language.typechecker.types.argumentNameOf
import com.mezze.language.typechecker.validation.AnnotationAsWritten

/**
 * Where two types are made equal and why: what a mismatch there is reported
 * with. [flip] says the types reach the unifier the other way round from how
 * the diagnostic reads them — value first, then what was asked of it.
 */
internal class Site(
    val loc: Loc?,
    val context: String?,
    val errorContext: ErrorContext? = null,
    val flip: Boolean = false,
    /** The two types the diagnostic shows, where they are more than the two being unified. */
    val left: MezzeType? = null,
    val right: MezzeType? = null,
    /** The way from those two to the two being unified. */
    val prefix: List<MismatchStep> = emptyList(),
    /** The operator whose right side is being met with what its left side's impl takes, and the left side's type. */
    val operator: Pair<ParsedBinaryOp, MezzeType>? = null,
    /** The expression written at [loc], where a fault inside its type can be placed at the part of it that writes that place. */
    val expr: ParsedExpr? = null,
    /**
     * Where the side the value is set against was written, and how it is named there (`the \`then\` branch`): labelled
     * "<name> is <its type>" in the diagnostic, the why of the conflict ([Diagnosis.provenance]).
     */
    val against: Pair<Loc, String>? = null,
) {
    /** This site with the two types read the other way round. */
    fun flipped(): Site = Site(loc, context, errorContext, !flip, left, right, prefix, operator, expr, against)

    /** This site, the side it is set against written at [loc] and named [who] there; as it is where [loc] is not known. */
    fun against(loc: Loc?, who: String): Site =
        if (loc == null || loc == this.loc) this else Site(this.loc, context, errorContext, flip, left, right, prefix, operator, expr, loc to who)
}

/** How a `match` arm whose body is [body] is named where it is set against another: by its constructor, else by its place. */
internal fun armName(m: ParsedMatch, body: ParsedExpr?): String {
    val i = m.cases.indexOfFirst { it.body === body }
    val ctor = (m.cases.getOrNull(i)?.patterns?.firstOrNull() as? ParsedConstructorPattern)?.constructor
    return if (ctor != null) "the `$ctor` arm" else "arm ${i + 1}"
}

/** Where a meta variable was bound while a module was diagnosed: the place in the program, and the meeting that bound it. */
internal class Made(val loc: Loc, val site: Site?)

/** What a rejected module is reported with, in the order its diagnostics are listed. */
class Rejection(
    /** Faults that end the typing of their declaration. */
    val typing: List<TypeChecker.TypeCheckError>,
    /** Types that do not meet, each where it was found; the rest of the declaration was typed on. */
    val solving: List<TypeChecker.TypeCheckError>,
    /** Names nothing defines: worded where the module's imports are known. */
    val undefined: List<UndefinedVariable>,
    /** Every top-level name of the module: what an undefined name may have been meant as. */
    val peers: List<String>,
    /** Faults found once every declaration is typed. */
    val after: List<TypeChecker.TypeCheckError>,
    /** The module's tree as far as it could be built: what an editor reads types off while the module does not check. */
    val partial: CoreOutput? = null,
    /** What each expression was asked to be, where something asked: an editor offers what fits. */
    val expectedTypeAt: Map<Loc, MezzeType> = emptyMap(),
    /** The kinds of place its faults were found at. */
    val families: Set<String> = emptySet(),
)

/** Thrown out of a diagnosing check once every declaration is walked: what was found is the [Diagnosis]'s. */
internal object Diagnosed : RuntimeException(null, null, false, false) {
    private fun readResolve(): Any = Diagnosed
}

/**
 * A second walk over a module the first walk rejected, made to report it. The
 * first walk stops at the first fault and keeps nothing a diagnostic needs;
 * this one notes every binding so that a unification that fails is taken back
 * whole, carries on past each fault, and words what it finds.
 */
internal class Diagnosis(private val c: Checker) {
    private val s get() = c.s

    /**
     * A fault found. [function] and [use]: for a call's argument, the function called and where the call is; [same]
     * what makes it one fault with another call's — reported once ([merged]).
     */
    private class Entry(
        val group: Int, val rank: Int, val seq: Int, val error: TypeChecker.TypeCheckError,
        val function: String? = null, val use: Loc? = null, val same: Any? = null,
    )

    private val typing = ArrayList<Entry>()
    private val solving = ArrayList<Entry>()

    /** The misspellings a fault far from them may come from ([Blame]). */
    val blame = Blame(c)

    /** A field read off a value that is no record: reported, and typing goes on past it. */
    fun fieldOff(message: String, loc: Loc?, hints: List<String> = emptyList(), fixes: List<com.mezze.language.parsedast.diagnostics.FixHint> = emptyList(),
        code: com.mezze.language.parsedast.diagnostics.ErrorCode = com.mezze.language.parsedast.diagnostics.ErrorCode.T0205_FIELD_NOT_FOUND) {
        family("member")
        solving += Entry(group, 0, seq++, TypeChecker.TypeCheckError(
            phase = "Constraint Solving", message = message, loc = loc, hints = hints, fixHints = fixes,
            code = code,
        ))
    }

    /** A fault worded where it was found, of the [kind] of place named: reported, and typing goes on past it. */
    fun noted(fault: com.mezze.language.typechecker.TypeCheckError, kind: String) {
        val f = TypeChecker.TypeCheckError(
            phase = "Constraint Solving", message = fault.message, loc = fault.loc, errorType = fault.errorType,
            code = fault.code, hints = fault.hints, fixHints = fault.fixHints, labels = fault.labels,
        )
        inOperation(f, f.loc)?.let { throw it }
        family(kind)
        solving += Entry(group, 0, seq++, f)
    }

    /** Calls given only some of their function's arguments, by where each is written: what each still needs, and gives once it has it. */
    private val partials = HashMap<Loc, Pair<String, Pair<List<String>, MezzeType>>>()

    /** Places a value is used at, by the place of the call it is — an operator's, by its left operand's. */
    private val usedAs = HashMap<Loc, Loc>()

    /** [call] passes only some of its function's arguments: it is the function of [missing], which gives [result] (currying). */
    fun partial(call: ParsedFunctionCall, missing: List<String>, result: MezzeType) {
        val loc = call.loc ?: return
        val name = c.origins.name(call) ?: return
        val shown = if ((call.arguments as? ParsedRecordLit)?.entries?.isEmpty() == true) "$name {}" else "$name { … }"
        partials[loc] = shown to (missing to result)
        // An operation called through its ability or type without the value it works on: that value is what is missing.
        val op = c.origins[call] as? Origin.Operation
        if (op != null && op.through != Origin.Through.EFFECT && com.mezze.language.ast.Keywords.IT in missing) receivers[loc] = op.member
    }

    /** Of [partials], the operations whose receiver (`it`) is among what they still need: the operation's name, by place. */
    private val receivers = HashMap<Loc, String>()

    /** The value whose place is [value] is used where [at] is: an operator's left operand, as the operator is. */
    fun usedAt(at: Loc?, value: Loc?) { if (at != null && value != null) usedAs[at] = value }

    /** What to say of a function value used at [at] as the result it would give: it is a call that still needs arguments. */
    private fun curried(at: Loc?): String? {
        val place = (if (partials.containsKey(at ?: return null)) at else usedAs[at]) ?: return null
        val (written, rest) = partials[place] ?: return null
        val (missing, result) = rest
        val names = missing.joinToString(", ") { "`$it`" }
        val type = com.mezze.language.ast.prettyPrintType(shown(result))
        val said = "`$written` is missing $names, so it is still a function (curried); pass $names to get the $type"
        // The receiver missing: the value the operation works on, which the method form writes before the dot.
        val op = receivers[place] ?: return said
        return "$said — `it` is the value the operation works on; or call it on that value: `value.$op { … }`"
    }

    /** Whether a fault of the group being typed is already reported: what it left half-typed says nothing more. */
    fun faulted(): Boolean = solving.any { it.group == group } || typing.any { it.group == group }

    /** Nothing found at fault yet. */
    fun clean(): Boolean = solving.isEmpty() && typing.isEmpty() && undefined.isEmpty() && after.isEmpty()
    private val undefined = ArrayList<UndefinedVariable>()
    private val after = ArrayList<TypeChecker.TypeCheckError>()
    private var seq = 0

    /** The group being typed, as a count of groups; and whether it is one of `let`s — an impl's or a performer's faults are worded as its own. */
    var group = 0
    internal var inLets = true
        private set

    var partial: CoreOutput? = null
    private val expectedAt = HashMap<Loc, MezzeType>()

    /**
     * Constructors [ctors] asked of a value of type [ty] at [at]: when that is
     * no variant, each is reported, and the value is not made one.
     */
    fun notAVariant(ctors: List<String>, ty: MezzeType, at: Loc?): Boolean {
        val t = shown(ty)
        if (t is VarType || t is VariantType || t is TypeApplication || t is EffectRow || (t !is FunctionType && t.holdsTypeVar())) return false
        family("constructor")
        for (k in ctors) solving += Entry(group, 0, seq++, classifyFault(SolveFault(
            com.mezze.language.typechecker.printing.Faults.constructorOnNonVariant(k, t), at, ErrorCode.V0704_UNKNOWN_CONSTRUCTOR,
        )))
        return true
    }

    /**
     * An `if` condition of type [ty] at [at] that is no Bool, nor anything that may yet be one: reported once, at the
     * condition. An `if` is a match on `True` and `False`, and was reported as each constructor asked of a non-variant.
     */
    fun notABool(ty: MezzeType, at: Loc?): Boolean {
        val t = shown(ty)
        if (t is VarType || t is VariantType || t is TypeApplication || t is EffectRow || (t !is FunctionType && t.holdsTypeVar())) return false
        family("IfCondition")
        solving += Entry(group, 0, seq++, TypeChecker.TypeCheckError(
            phase = "Constraint Solving", message = com.mezze.language.typechecker.printing.Faults.conditionNotBool(t), loc = at,
            code = ErrorCode.T0201_TYPE_MISMATCH,
            hints = listOf("an `if` takes a Bool: compare the value to get one, e.g. `n > 0`"),
        ))
        return true
    }

    /** A closed record pattern [p] over a value of type [ty]: the fields it leaves out, when the value's are known. */
    fun recordPattern(p: ParsedRecordPattern, ty: MezzeType) {
        val t = shown(ty)
        val r = (t as? RecordType) ?: (t as? TypeApplication)?.let { com.mezze.language.typechecker.types.expandTypeApplicationToRecord(it, c.registry) } ?: return
        val named = p.entries.map { it.name }
        val uncovered = r.fields.keys - named.toSet()
        if (uncovered.isEmpty() || named.any { it !in r.fields }) return
        family("record-pattern")
        throw com.mezze.language.typechecker.TypeCheckError(
            com.mezze.language.typechecker.printing.Faults.nonExhaustiveRecordPatternMessage(uncovered, named),
            // A top-level `let` taking a record apart is reported at the value it takes apart; a match arm's pattern, at the pattern.
            (if (current is ParsedMatch) p.loc else null) ?: current?.loc ?: top?.decl?.value?.loc ?: p.loc, code = ErrorCode.V0602_NON_EXHAUSTIVE_RECORD_PATTERN,
        )
    }

    /** Constructor [e] built with record literal [value] where its payload is [payload]: the fields must be the payload's. */
    fun constructed(e: ParsedVariantConstruct, value: ParsedRecordLit, payload: MezzeType?) {
        if (value.entries.any { it !is ParsedRecordEntry.Field }) return
        val r = payload?.let { s.prune(it) } as? RecordType ?: return
        if (r.rowVar != null) return
        val given = value.entries.mapTo(LinkedHashSet()) { (it as ParsedRecordEntry.Field).name }
        com.mezze.language.typechecker.printing.Faults.variantConstructorArity(e.constructor, r.fields.keys, given, e.loc, value)?.let { family("constructor"); throw it }
    }

    fun rejection(): Rejection = Rejection(
        typing.map { it.error },
        merged(solving.sortedWith(compareBy<Entry> { it.group }.thenBy { it.rank }.thenBy { it.seq })),
        undefined, c.tops.keys.filterNot { it.startsWith("_") },
        after,
        partial, expectedAt.mapValues { shown(it.value) }, families,
    )

    private val families = LinkedHashSet<String>()

    /**
     * [entries]' faults, one for each that several calls of one function share — a value made once and passed by each, or
     * a field the function reads that none of them has: reported once, where the first is, saying the other calls. A fault
     * placed where the value passed was made, not at the call, says every call it was passed by.
     */
    private fun merged(entries: List<Entry>): List<TypeChecker.TypeCheckError> {
        val byKey = LinkedHashMap<Any, MutableList<Entry>>()
        for ((i, x) in entries.withIndex()) {
            val e = x.error
            val key: Any = x.same ?: i
            byKey.getOrPut(key) { ArrayList() } += x
        }
        return byKey.values.map { same ->
            val first = same[0]
            val e = first.error
            val fn = first.function ?: return@map e
            everyCall(same, fn)?.let { return@map it }
            val uses = same.mapNotNull { it.use }.distinct()
            val elsewhere = e.loc != null && uses.none { u -> e.loc!!.startLine >= u.startLine && e.loc!!.endLine <= u.endLine }
            val note = when {
                elsewhere -> "passed to `$fn` at ${lines(uses)}"
                uses.size > 1 -> "the same at ${uses.size - 1} other call${if (uses.size > 2) "s" else ""} of `$fn`: ${lines(uses.drop(1))}"
                else -> return@map e
            }
            e.copy(hints = e.hints + note)
        }
    }

    /**
     * [same], one fault at each of several calls of [fn], each what [fn]'s body made of a parameter (`x > "x"` made `x` a
     * Str) against what the call passes: where EVERY call of [fn] passes the same other type, the body is what to change —
     * reported there, each call labelled with what it passes. Null where some call fits, or there is one call.
     */
    private fun everyCall(same: List<Entry>, fn: String): TypeChecker.TypeCheckError? {
        if (same.size < 2 || (same[0].same as? List<*>)?.lastOrNull() != "body") return null
        val total = calls.values.count { (it.function as? ParsedIdentifier)?.let { f -> f.qualifier == null && f.localName == fn } == true }
        if (total != same.size) return null
        val e = same[0].error
        val uses = same.mapNotNull { it.use }
        val body = e.labels.firstOrNull { l -> !l.primary && uses.none { overlaps(l.loc, it) } } ?: return null
        // `x` must be Str, but this is Int: the parameter, the type the body makes it, and the one every call passes.
        val m = Regex("^`([^`]+)` must be (.+), but this is (.+)$").find(e.message) ?: return null
        val (param, asked, given) = m.destructured
        val atCalls = same.mapNotNull { it.error.loc }.distinct()
        return e.copy(
            message = "Every call of `$fn` passes `$param` as $given, but its body uses `$param` as $asked",
            loc = body.loc,
            labels = listOf(com.mezze.language.parsedast.diagnostics.Label.primary(body.loc, "here `$param` is used as $asked")) +
                atCalls.take(2).map { com.mezze.language.parsedast.diagnostics.Label.secondary(it, "$given here") },
            hints = listOf("change the body to use `$param` as $given, or change every call to pass $asked"),
        )
    }

    private fun lines(locs: List<Loc>): String {
        val ns = locs.map { it.startLine }.distinct()
        return if (ns.size == 1) "line ${ns[0]}" else "lines " + ns.dropLast(1).joinToString(", ") + " and " + ns.last()
    }

    /**
     * Where top-level function [function], unannotated, reads `[path].[field]` of its parameter: the first such read in
     * its body, written as a chain of field reads from the parameter's name.
     */
    private fun readOf(function: String?, path: List<String>, field: String): Loc? {
        val t = c.tops[function ?: return null] ?: return null
        if (t.annotated) return null
        val lambda = t.decl.value as? ParsedLambda ?: return null
        val chain = path + field
        var found: Loc? = null
        fun walk(e: ParsedExpr) {
            if (found != null) return
            if (e is ParsedMemberAccess) {
                val names = ArrayList<String>()
                var x: ParsedExpr = e
                while (x is ParsedMemberAccess) { names.add(0, x.member); x = x.receiver }
                if (x is ParsedIdentifier && x.qualifier == null) { names.add(0, x.localName); if (names == chain) { found = e.loc; return } }
            }
            e.forEachChild(::walk)
        }
        walk(lambda.body)
        return found
    }

    /** The kinds of place faults were found at. */
    private fun family(name: String) { families += name }

    // ---- types as a diagnostic shows them ---------------------------------------

    private val shownVars = HashMap<Int, VarType>()
    private val shownRows = HashMap<RowVar, RowVar>()

    /**
     * [t] as the printers read it: bound variables replaced, each unbound one a
     * variable of its own, and a row inference made written as one the printers
     * close — unless the program wrote it open.
     */
    fun shown(t: MezzeType): MezzeType {
        val outer = walk
        walk = com.mezze.language.ast.SharedWalk()
        try { return show(s.resolve(t)) } finally { walk = outer }
    }

    /** This [shown]'s parts already shown: a type built as a graph holds a part at many places, and stays a graph. */
    private var walk: com.mezze.language.ast.SharedWalk<MezzeType>? = null

    private fun row(r: RowVar?): RowVar? {
        if (r == null || !s.isMeta(r)) return r
        return shownRows.getOrPut(r) { if (s.rowIsInferred(r)) RowVar.fresh() else RowVar.userOpen() }
    }

    private fun show(x: MezzeType): MezzeType {
        if (x is VarType) return showOnce(x)
        val w = walk ?: return showOnce(x)
        w.get(x)?.let { return it }
        return w.put(x, showOnce(x))
    }

    private fun showOnce(x: MezzeType): MezzeType = when (x) {
        IntType, FloatType, StringType, FracType, CharType, BytesType -> x
        is VarType -> if (x.variable.id < 0) shownVars.getOrPut(x.variable.id) { VarType(TypeVar.fresh()) } else x
        is RecordType -> RecordType(x.fields.mapValues { show(it.value) }, row(x.rowVar), x.identity, x.typeArgs.map(::show), x.outgrown)
        is VariantType -> VariantType(x.constructors.mapValues { it.value?.let(::show) }, row(x.rowVar), x.typeArgs.map(::show), x.identity, x.ascriptionWall)
        is NewtypeType -> x.copy(wrappedType = show(x.wrappedType))
        is TypeApplication -> TypeApplication(x.constructor, x.args.map(::show), x.identity)
        is FunctionType -> FunctionType(show(x.paramType), show(x.returnType), x.effects?.let { showRow(it) }, x.abilityConstraints.map { k ->
            k.copy(typeArgs = k.typeArgs.map(::show), associatedTypeBindings = k.associatedTypeBindings.mapValues { show(it.value) })
        })
        is EffectRow -> showRow(x) ?: EffectRow(emptySet())
    }

    /** A function's row as it is written: none when it is closed and empty and nothing marks it. */
    private fun showRow(e: EffectRow): EffectRow? {
        val r = s.effects(e)
        val tail = r.rowVar?.let { if (s.isMeta(it)) (if (s.rowIsInferred(it)) null else shownRows.getOrPut(it) { RowVar.userOpen() }) else it }
        if (r.effects.isEmpty() && r.effectInstances.isEmpty() && tail == null && !r.performed && !e.declaredOnCallback) return null
        return r.copy(
            effectInstances = r.effectInstances.mapTo(LinkedHashSet()) { i -> i.copy(associatedTypes = i.associatedTypes.mapValues { show(it.value) }) },
            rowVar = tail,
        )
    }

    // ---- unification ------------------------------------------------------------

    /** [a] and [b] made equal; where they cannot be, nothing of the attempt is kept and the fault is noted at [site]. */
    fun unify(a: MezzeType, b: MezzeType, site: Site) {
        val mark = s.mark()
        val woken = s.wokenCount
        val was = making
        making = site
        try { s.unify(a, b) } catch (x: TypeError) { val then = then(a, b, site); s.rollback(mark, woken); mismatch(a, b, site, x, then) }
        finally { making = was }
    }

    // ---- where each type came from ------------------------------------------------

    /** The meeting being made, while one is: a variable it binds was made what it is there. */
    private var making: Site? = null

    /** Where each meta variable was last bound, by its index ([Store.onBind]). */
    private val boundAt = HashMap<Int, Made>()

    /** The parameters of each lambda by their variable's index, and of each top-level function by its name: what a variable is named. */
    private val paramNames = HashMap<Int, String>()
    private val topParams = HashMap<String, HashMap<String, MezzeType>>()

    /** A lambda's parameter [name] is typed as [v]; [function] is the top-level binding whose value the lambda is, if it is one. */
    fun param(name: String, v: MezzeType, function: String?) {
        (v as? VarType)?.let { s.indexOf(it) }?.takeIf { it >= 0 }?.let { paramNames[it] = name }
        if (function != null) topParams.getOrPut(function) { HashMap() }.putIfAbsent(name, v)
    }

    private fun noteBind(k: Int) {
        val site = making
        val at = site?.operator?.first?.loc ?: site?.loc ?: current?.loc ?: return
        boundAt[k] = Made(at, site)
    }

    /**
     * Where [t] was made what it is: the place the last variable on the way to it was bound, and the parameter that way
     * passes through, if one does.
     */
    private fun madeAt(t: MezzeType): Pair<Made, String?>? {
        var x: MezzeType? = t
        var last: Made? = null
        var name: String? = null
        var steps = 0
        while (x is VarType && x.variable.id < 0 && steps++ < 64) {
            val k = s.indexOf(x)
            if (name == null) name = paramNames[k]
            val next = s.link(x) ?: break
            boundAt[k]?.let { last = it }
            x = next
        }
        // Still a variable at the end of the way: nothing made it a type.
        if (x == null || x is VarType) return null
        return last?.let { it to name }
    }

    /** Whether [inner] lies within [outer]. */
    private fun within(inner: Loc, outer: Loc): Boolean =
        (inner.startLine > outer.startLine || (inner.startLine == outer.startLine && inner.startCol >= outer.startCol)) &&
            (inner.endLine < outer.endLine || (inner.endLine == outer.endLine && inner.endCol <= outer.endCol))

    private fun overlaps(a: Loc, b: Loc): Boolean = within(a, b) || within(b, a)

    /** A label at where [t] was made what it is — [what] is named there, or the parameter the way passes — unless that is at or around [primary]. */
    private fun madeLabel(t: MezzeType, what: String?, primary: Loc?): com.mezze.language.parsedast.diagnostics.Label? {
        val (m, param) = madeAt(t) ?: return null
        if (m.loc.endLine - m.loc.startLine > 1) return null
        if (primary != null && overlaps(m.loc, primary)) return null
        val shownType = prettyPrint(shown(t))
        if (shownType.contains('\'')) return null
        val who = what ?: param?.let { "`$it`" } ?: return com.mezze.language.parsedast.diagnostics.Label.secondary(m.loc, "this makes it $shownType")
        return com.mezze.language.parsedast.diagnostics.Label.secondary(m.loc, "$who is $shownType here")
    }

    /**
     * Why a use's result [t] is the type it is: the other arm or branch it was set against, where a join made it so; else the
     * place its variable was made that type. None at or around [primary].
     */
    fun resultLabels(t: MezzeType, primary: Loc?): List<com.mezze.language.parsedast.diagnostics.Label> {
        val (m, _) = madeAt(t) ?: return emptyList()
        val shownType = prettyPrint(shown(t))
        if (shownType.contains('\'')) return emptyList()
        m.site?.against?.let { (loc, who) ->
            if (primary == null || !overlaps(loc, primary)) return listOf(com.mezze.language.parsedast.diagnostics.Label.secondary(loc, "$who $shownType"))
        }
        return listOfNotNull(madeLabel(t, null, primary))
    }

    /** A label at the value a `let` gave the name written at [at], when it is one, saying it is [type] there. */
    private fun letLabel(at: Loc?, type: MezzeType, primary: Loc?, named: String? = null): com.mezze.language.parsedast.diagnostics.Label? {
        val value = valueOf(at ?: return null) ?: return null
        val loc = value.loc ?: return null
        if (primary != null && overlaps(loc, primary)) return null
        if (loc.endLine - loc.startLine > 1) return null
        val name = named ?: nameAt(at) ?: return null
        val shownType = prettyPrint(type)
        if (shownType.contains('\'')) return null
        return com.mezze.language.parsedast.diagnostics.Label.secondary(loc, "`$name` is $shownType here")
    }

    /** Record literals typed, by where each is written, with the type each was given: a conflict in one is placed at its field. */
    private val records = HashMap<Loc, Pair<ParsedRecordLit, MezzeType>>()

    /** Record literals written as a constructor's payload, by where each is written: the constructor. */
    private val payloads = HashMap<Loc, String>()

    /** [value] is the record literal [e] builds for constructor [constructor]. */
    fun payload(value: ParsedRecordLit, constructor: String) { value.loc?.let { payloads[it] = constructor } }

    /**
     * A conflict at [site] whose two types differ only in a field ([path] all field steps) of a record literal written at
     * [Site.loc]: placed at that field's value, named by the field, with a label where the field's type was declared —
     * one bad field of a record, of a constructor's payload, of a list's element, is one error at the field.
     */
    private fun narrowed(site: Site, path: List<MismatchStep>, x: TypeError, value: MezzeType, demand: MezzeType): TypeChecker.TypeCheckError? {
        val (lit, litTy) = records[site.loc ?: return null] ?: return null
        if (path.isEmpty() || path.any { it.kind != MismatchStep.Kind.FIELD || it.name == null }) return null
        val fields = path.map { it.name!! }
        var e = lit
        var entry: ParsedRecordEntry.Field? = null
        for ((i, f) in fields.withIndex()) {
            entry = e.entries.filterIsInstance<ParsedRecordEntry.Field>().firstOrNull { it.name == f } ?: return null
            if (i < fields.size - 1) e = entry.value as? ParsedRecordLit ?: return null
        }
        val written = entry ?: return null
        val at = written.value?.loc ?: written.loc ?: return null
        val given = shown(fieldOf(litTy, fields) ?: return null)
        val l = shown(x.left ?: return null)
        val r = shown(x.right ?: return null)
        val asked = when (given) { l -> r; r -> l; else -> return null }
        if (asked is VarType || given is VarType) return null
        val (a, g) = com.mezze.language.ast.prettyPrintTypePair(asked, given)
        val name = fields.joinToString(".")
        // A constructor's payload field is named with its constructor: `r` of `Circle`.
        val named = payloads[lit.loc]?.let { "`$name` of `$it`" } ?: "`$name`"
        val labels = ArrayList<com.mezze.language.parsedast.diagnostics.Label>()
        declaredField(lit, value, demand, fields)?.let { (loc, owner) -> labels += com.mezze.language.parsedast.diagnostics.Label.secondary(loc, "$owner declares `$name` as $a here") }
        if (labels.isEmpty()) site.against?.let { (loc, who) ->
            // Set against another record literal (an earlier element): the same field there.
            val other = records[loc]?.first?.let { o -> fieldEntry(o, fields) }
            val otherAt = other?.let { it.value?.loc ?: it.loc }
            if (otherAt != null) { if (!overlaps(otherAt, at)) labels += com.mezze.language.parsedast.diagnostics.Label.secondary(otherAt, "`$name` is $a here") }
            else if (!overlaps(loc, at)) labels += com.mezze.language.parsedast.diagnostics.Label.secondary(loc, "$who ${prettyPrint(shown(demand))}")
        }
        letLabel(written.value?.let { (it as? ParsedIdentifier)?.loc } ?: written.loc.takeIf { written.value == null }, given, at,
            (written.value as? ParsedIdentifier)?.localName ?: written.name.takeIf { written.value == null })?.let { labels += it }
        val hints = ArrayList<String>()
        if (given == StringType && asked in listOf(IntType, FloatType)) hints += "to use the text as a number, parse the text: `${if (asked == IntType) "int" else "float"}::from_str { s = … }`"
        if (site.errorContext is ErrorContext.TypeAnnotation) hints += "give `$name` a value of the annotated type, or change the annotation"
        return TypeChecker.TypeCheckError(
            phase = "Constraint Solving", loc = at, hints = hints, labels = labels.take(3),
            // Against an annotation, the annotation's mismatch, named so.
            message = (site.errorContext as? ErrorContext.TypeAnnotation)?.let { "`$name` must be $a, as the annotation of `${it.bindingName}` says, but this is $g" }
                ?: "$named must be $a, but this is $g",
            code = if (site.errorContext is ErrorContext.TypeAnnotation) ErrorCode.T0210_ANNOTATION_VS_BODY_MISMATCH else ErrorCode.T0201_TYPE_MISMATCH,
            fixHints = if ((written.value as? ParsedStringLit)?.parts?.singleOrNull() is ParsedStringPart.Literal && asked in listOf(IntType, FloatType)) {
                // A number written in quotes: the number itself.
                val text = ((written.value as ParsedStringLit).parts.single() as ParsedStringPart.Literal).value
                val ok = if (asked == IntType) text.toLongOrNull() != null else text.toDoubleOrNull() != null
                if (ok) listOf(com.mezze.language.parsedast.diagnostics.FixHint.Suggestion(at, text, "write the number without quotes")) else emptyList()
            } else emptyList(),
        )
    }

    /**
     * The occurs check failing at a field of a record literal written at [site] — the field asks for a type that holds the
     * value's own type (`left: Tree 'a` given `val`, an `'a`): placed at the field, worded as the value being one of the
     * things the field's type holds; where another field of the literal is given this field's name, the two are swapped.
     */
    private fun holdsItself(site: Site, x: TypeError): TypeChecker.TypeCheckError? {
        val (lit, _) = records[site.loc ?: return null] ?: return null
        val path = site.prefix + x.path
        if (path.isEmpty() || path.any { it.kind != MismatchStep.Kind.FIELD || it.name == null }) return null
        val fields = path.map { it.name!! }
        val entry = fieldEntry(lit, fields) ?: return null
        val at = entry.value?.loc ?: entry.loc ?: return null
        val holder = shown(x.right ?: return null)
        val name = fields.joinToString(".")
        val given = (entry.value as? ParsedIdentifier)?.localName ?: entry.name.takeIf { entry.value == null }
        // `left = val, val = left`: each field given the other's name.
        val other = lit.entries.filterIsInstance<ParsedRecordEntry.Field>().firstOrNull { o ->
            o !== entry && given != null && o.name == given && (o.value as? ParsedIdentifier)?.localName == fields.last()
        }
        val h = prettyPrint(holder)
        return TypeChecker.TypeCheckError(
            phase = "Constraint Solving", loc = at, code = ErrorCode.T0201_TYPE_MISMATCH,
            message = "`$name` must be a whole $h, but ${given?.let { "`$it`" } ?: "this"} is one of the values a $h holds",
            labels = listOfNotNull(other?.let { o -> (o.value?.loc ?: o.loc)?.let { com.mezze.language.parsedast.diagnostics.Label.secondary(it, "and `${o.name}` is given `${fields.last()}`") } }),
            hints = if (other != null) listOf("`$name` and `${other.name}` look swapped") else emptyList(),
            fixHints = if (other != null && given != null) listOf(
                com.mezze.language.parsedast.diagnostics.FixHint.Suggestion(at, fields.last(), "swap the two values")
                    .and(com.mezze.language.parsedast.diagnostics.FixHint.Edit(other.value?.loc ?: other.loc!!, given)),
            ) else emptyList(),
        )
    }

    /** The entry of record literal [lit] that writes the field [fields] down, through record literals. */
    private fun fieldEntry(lit: ParsedRecordLit, fields: List<String>): ParsedRecordEntry.Field? {
        var e = lit
        var entry: ParsedRecordEntry.Field? = null
        for ((i, f) in fields.withIndex()) {
            entry = e.entries.filterIsInstance<ParsedRecordEntry.Field>().firstOrNull { it.name == f } ?: return null
            if (i < fields.size - 1) e = entry.value as? ParsedRecordLit ?: return null
        }
        return entry
    }

    /** Where the field [fields] of the type the literal [lit] is set against was declared, and how the declaration is named. */
    private fun declaredField(lit: ParsedRecordLit, value: MezzeType, demand: MezzeType, fields: List<String>): Pair<Loc, String>? {
        val first = fields.first()
        payloads[lit.loc]?.let { ctor ->
            for (d in c.registry.typeDeclarations.values) {
                val def = d.definition as? ParsedVariantDef ?: continue
                val k = def.constructors.firstOrNull { it.name == ctor } ?: continue
                val entry = (k.dataType as? com.mezze.language.parsedast.ParsedRecordType)?.entries?.firstOrNull { it.name == first } ?: return null
                return entry.type.loc to "`$ctor`"
            }
            return null
        }
        for (t in listOf(demand, value)) {
            val shownT = shown(t)
            val decl = c.registry.declOf(shownT as? TypeApplication ?: continue) ?: continue
            val def = decl.definition as? ParsedRecordDef ?: continue
            val f = def.fields.firstOrNull { it.name == first } ?: continue
            return f.type.loc to "`${decl.name}`"
        }
        return null
    }

    /**
     * The expression the name written at [at] was given by a `let` without an annotation: a local one's, or a top-level
     * value's (not a function's) where the name is the top-level binding.
     */
    private fun valueOf(at: Loc): ParsedExpr? = c.boundTo[at]
        ?: references[at]?.let { n -> c.tops[n]?.takeIf { it.decl.isSimpleBinding && it.decl.typeAnnotation == null && it.decl.value !is ParsedLambda }?.decl?.value }

    /** Whether the code at [span] names a top-level binding whose declaration was found at fault: what it gives is not known. */
    fun mentionsFaulted(span: Loc?): Boolean = span != null && faulted.isNotEmpty() && references.any { (at, n) -> n in faulted && within(at, span) }

    /** Identifiers seen while typing, by where each is written: what a place names. */
    private val names = HashMap<Loc, String>()
    private fun nameAt(at: Loc): String? = names[at]

    /** The why of a conflict between [value] (at the site) and [demand]: where each side came from — at most three, none at the primary span. */
    private fun provenance(site: Site, value: MezzeType?, demand: MezzeType?, valueShown: MezzeType, demandShown: MezzeType, primary: Loc?): List<com.mezze.language.parsedast.diagnostics.Label> {
        val out = ArrayList<com.mezze.language.parsedast.diagnostics.Label>()
        site.against?.let { (loc, who) ->
            val shownType = prettyPrint(demandShown)
            if ((primary == null || !overlaps(loc, primary)) && !shownType.contains('\''))
                out += com.mezze.language.parsedast.diagnostics.Label.secondary(loc, "$who $shownType")
        }
        letLabel(site.loc, valueShown, primary)?.let { out += it }
        if (out.size < 2 && value != null) madeLabel(value, null, primary)?.let { l -> if (out.none { it.loc == l.loc }) out += l }
        if (site.against == null && demand != null) madeLabel(demand, null, primary)?.let { l -> if (out.none { it.loc == l.loc }) out += l }
        return out.take(3)
    }

    /** Whether [value] would go where [demand] is asked; nothing of the attempt is kept, and nothing is noted. */
    fun fits(demand: MezzeType, value: MezzeType): Boolean {
        val mark = s.mark()
        val woken = s.wokenCount
        return try { s.into(demand, value); true } catch (x: TypeError) { false } finally { s.rollback(mark, woken) }
    }

    /**
     * Of [types], the indices in [among] that are one type with [types] at [start] and with each other, taken in order;
     * nothing of the attempt is kept, and nothing is noted.
     */
    fun agreeing(types: List<MezzeType>, start: Int, among: List<Int>): List<Int> {
        val mark = s.mark()
        val woken = s.wokenCount
        try {
            val members = arrayListOf(start)
            for (j in among) {
                if (j == start) continue
                val m = s.mark()
                val w = s.wokenCount
                try { s.unify(types[start], types[j]); members += j } catch (x: TypeError) { s.rollback(m, w) }
            }
            return members.sorted()
        } finally { s.rollback(mark, woken) }
    }

    fun into(demand: MezzeType, value: MezzeType, site: Site) {
        val mark = s.mark()
        val woken = s.wokenCount
        val was = making
        making = site
        try { s.into(demand, value) } catch (x: TypeError) { val then = then(demand, value, site); s.rollback(mark, woken); mismatch(demand, value, site, x, then) }
        finally { making = was }
    }

    /**
     * One argument of [call]: [value] given where its parameter [name] asks [demand]; [params] is the whole parameter
     * record as it was before any argument met it. True where it fits, false where it does not and its fault is noted —
     * the innermost place the two differ, at the part of the call that place is written in, and the argument that fixed
     * the type asked there through a variable they share. Null where nothing of that is to be said: taken back, for the
     * call as a whole to report.
     */
    fun argument(call: com.mezze.language.parsedast.ParsedFunctionCall, name: String, demand: MezzeType, value: MezzeType, params: MezzeType): Boolean? {
        val mark = s.mark()
        val woken = s.wokenCount
        try { s.into(demand, value); return true } catch (x: TypeError) {
            if (x.said || x.kind == "infinite") { s.rollback(mark, woken); return null }
            val asked = shown(demand)
            val given = shown(value)
            s.rollback(mark, woken)
            val d = com.mezze.language.typechecker.printing.ArgumentFaults.difference(asked, given) ?: return null
            val shared = ArrayList<List<String>>()
            if (d is com.mezze.language.typechecker.printing.ArgumentFaults.Difference.Leaf) {
                com.mezze.language.typechecker.printing.ArgumentFaults.variableAt(params, listOf(name) + d.path)?.takeIf { it.variable.id < 0 }?.let { v ->
                    com.mezze.language.typechecker.printing.ArgumentFaults.placesOf(params, v.variable.id, emptyList(), shared)
                }
            }
            val function = c.origins.name(call)
            // A function whose own declaration was found at fault has the type its fault left it: a call it then does not fit is that fault's echo.
            if (function != null && function in faulted && (call.function as? ParsedIdentifier)?.qualifier == null && c.tops.containsKey(function)) return false
            if (d is com.mezze.language.typechecker.printing.ArgumentFaults.Difference.Leaf) misspelled(d.asked, d.given, call.loc)?.let { f ->
                family("misspelled")
                solving += Entry(group, 0, seq++, f, function, call.loc, listOf("misspelled", f.loc, f.message))
                return false
            }
            val reads = (d as? com.mezze.language.typechecker.printing.ArgumentFaults.Difference.Missing)?.let { readOf(function, listOf(name) + d.path, it.field) }
            val fault = com.mezze.language.typechecker.printing.ArgumentFaults.fault(function, name, d, call.arguments, call.loc, shared, { valueOf(it) }, reads)
                .let { f -> if (d is com.mezze.language.typechecker.printing.ArgumentFaults.Difference.Leaf && d.given is FunctionType) curried(f.loc)?.let { f.copy(hints = f.hints + it) } ?: f else f }
                .let { f -> argumentLabels(f, function, name, d, call) }
            inOperation(fault, fault.loc)?.let { throw it }
            family("FunctionArgument")
            // What the function's body made of the parameter, every call failing it alike: one fault, at the first call.
            val fromBody = fault.labels.any { it.message.startsWith("`$name` is ") && call.loc?.let { at -> !overlaps(it.loc, at) } == true }
            // A field the function reads itself, missing at each call, is one fault; so is a value made once and passed by each.
            val same = if (function == null) null else if (reads != null) listOf(function, reads, (d as com.mezze.language.typechecker.printing.ArgumentFaults.Difference.Missing).field)
                else if (fromBody) listOf(function, fault.code, fault.message, "body")
                else listOf(function, fault.code, fault.message, fault.loc)
            solving += Entry(group, 0, seq++, fault, function, call.loc, same)
            return false
        }
    }

    /**
     * The misspelling behind a conflict between [asked] and [given] met at [at]: a tag nothing declares that is near a declared
     * constructor, a method no type has that is near one some type has. Placed where it is written, with a label where it met.
     */
    private fun misspelled(asked: MezzeType, given: MezzeType, at: Loc?): TypeChecker.TypeCheckError? {
        val (fault, other) = blame.cause(given, "")?.let { it to asked } ?: blame.cause(asked, "")?.let { it to given } ?: return null
        val labels = fault.labels.toMutableList()
        if (at != null && fault.loc != null && !overlaps(at, fault.loc!!)) {
            val o = prettyPrint(other)
            if (!o.contains('\'')) labels += com.mezze.language.parsedast.diagnostics.Label.secondary(at, "here it meets $o")
        }
        return TypeChecker.TypeCheckError(
            phase = "Constraint Solving", message = fault.message, loc = fault.loc, code = fault.code, hints = fault.hints,
            fixHints = fault.fixHints, labels = labels,
        )
    }

    /** The type a field [path] down from [t] has, as it was made: each step through a record. */
    private fun fieldOf(t: MezzeType, path: List<String>): MezzeType? {
        var x = t
        for (p in path) x = (s.prune(x) as? RecordType)?.let { s.record(it).fields[p] } ?: return null
        return x
    }

    /**
     * [f], a call's argument fault, with where each side came from: the place in [function]'s body that made the
     * parameter what it asks, and the `let` that made the value passed. A field the function reads off the parameter
     * under a spelling one or two letters from one the record has is the read's fault: placed there, with the record labelled.
     */
    private fun argumentLabels(
        f: TypeChecker.TypeCheckError, function: String?, name: String,
        d: com.mezze.language.typechecker.printing.ArgumentFaults.Difference, call: ParsedFunctionCall,
    ): TypeChecker.TypeCheckError {
        val labels = ArrayList(f.labels)
        val given = (call.arguments as? ParsedRecordLit)?.entries?.filterIsInstance<ParsedRecordEntry.Field>()?.firstOrNull { it.name == name }
        val passed = given?.value
        when (d) {
            is com.mezze.language.typechecker.printing.ArgumentFaults.Difference.Leaf -> {
                val param = function?.let { topParams[it]?.get(name) }?.let { fieldOf(it, d.path) }
                param?.let { madeLabel(it, "`${(listOf(name) + d.path).joinToString(".")}`", f.loc) }?.let { labels += it }
                val passedAt = (passed as? ParsedIdentifier)?.takeIf { it.qualifier == null }?.loc ?: given?.takeIf { it.value == null }?.loc
                if (d.path.isEmpty() && passedAt != null) letLabel(passedAt, d.given, f.loc, (passed as? ParsedIdentifier)?.localName ?: name)?.let { l -> if (labels.none { it.loc == l.loc }) labels += l }
            }
            is com.mezze.language.typechecker.printing.ArgumentFaults.Difference.Missing -> {
                val path = listOf(name) + d.path
                val read = readOf(function, path, d.field) ?: return f
                val near = d.has.sorted().firstOrNull { Blame.near(d.field, it) }
                    ?: return if (labels.any { overlaps(it.loc, read) }) f
                        else f.copy(labels = labels + com.mezze.language.parsedast.diagnostics.Label.secondary(read, "`$function` reads `${d.field}` here"))
                // The function reads a field the record has under a near spelling: the read is the typo, the record what has the field.
                val record = f.loc
                val fixed = (path + near).joinToString(".")
                return f.copy(
                    loc = read,
                    labels = labels.filter { it.loc != read } + listOfNotNull(
                        com.mezze.language.parsedast.diagnostics.Label.primary(read, "`${path.joinToString(".")}` has no field `${d.field}`"),
                        // Where the record was written is labelled already, when it is known.
                        record?.takeIf { labels.none { l -> l.message.startsWith("the record given") } }
                            ?.let { com.mezze.language.parsedast.diagnostics.Label.secondary(it, "the record passed as `${path.joinToString(".")}` has `$near`") },
                    ),
                    fixHints = f.fixHints + com.mezze.language.parsedast.diagnostics.FixHint.Suggestion(read, fixed, "read the field the record has"),
                )
            }
            else -> {}
        }
        return if (labels.size == f.labels.size) f else f.copy(labels = labels.take(f.labels.size + 3))
    }

    /** The two types a diagnostic shows, as the unifier had them when it gave up: taken before what it bound is undone. */
    fun then(a: MezzeType, b: MezzeType, site: Site): Pair<MezzeType, MezzeType> =
        shown(site.left ?: if (site.flip) b else a) to shown(site.right ?: if (site.flip) a else b)

    fun mismatch(a: MezzeType, b: MezzeType, site: Site, x: TypeError, then: Pair<MezzeType, MezzeType>? = null) {
        fixed(x)?.let { throw it }
        skolem(x)?.let { throw it }
        callerRowsJoined(x, site)?.let { throw it }
        site.operator?.let { (op, left) -> if (x.kind == "mismatch" && operatorSides(op, left, shown(site.left ?: if (site.flip) b else a))) return }
        // A field of a record literal given a value its type would have to hold inside itself (`left = val` in a tree): the field's fault.
        if (x.kind == "infinite") holdsItself(site, x)?.let { f ->
            inOperation(f, f.loc)?.let { throw it }
            family("RecordField")
            solving += Entry(group, 0, seq++, f)
            return
        }
        infinite(x, site)?.let { fault ->
            inOperation(fault, site.loc)?.let { throw it }
            family(site.errorContext?.let { it::class.simpleName } ?: (site.context ?: "?").substringBefore(" '").substringBefore(" for ").substringBefore(" on ").take(48))
            solving += Entry(group, 0, seq++, fault)
            return
        }
        val left = shown(site.left ?: if (site.flip) b else a)
        val right = shown(site.right ?: if (site.flip) a else b)
        // A misspelled tag or method behind either side: that, where it is written.
        if (!x.said) misspelled(right, left, site.loc)?.let { f ->
            inOperation(f, f.loc)?.let { throw it }
            family("misspelled")
            solving += Entry(group, 0, seq++, f, null, null, listOf("misspelled", f.loc, f.message))
            return
        }
        // One field of a record literal that differs: the field's fault, at the field.
        if (!x.said && site.left == null && site.right == null && x.kind == "mismatch") narrowed(site, site.prefix + x.path, x, if (site.flip) b else a, if (site.flip) a else b)?.let { f ->
            inOperation(f, f.loc)?.let { throw it }
            family("RecordField")
            solving += Entry(group, 0, seq++, f)
            return
        }
        // What about the two types differs: the place the unifier found them to differ, as the types are written out.
        val failure = x.takeIf { it.said }?.let { Mismatch(it.message!!, left, right, it.code!!) }
            ?: hermetic(x)?.let { Mismatch(it.message, left, right, it.code) }
            ?: MismatchText.of(left, right, site.prefix + x.path, x.kind, c.registry, then?.first ?: left, then?.second ?: right)
            // No place the two are written to differ at: the two as they are, one asked for and one given.
            ?: Mismatch(MismatchText.expectedButGot(right, left), left, right)
        // A raise site that worded the fault for a reader said all of it; else the place the two met words it.
        val worded = if (x.said) ErrorMessageBuilder.Worded(failure.message) else ErrorMessageBuilder.word(left, right, site.context, site.errorContext, failure)
        // A difference inside a literal the site writes is reported at the part of it that writes that place.
        val inside = com.mezze.language.typechecker.printing.Places.of(site.expr, failure)
        val message = if (inside != null) com.mezze.language.typechecker.printing.Places.here(worded.message, failure) else worded.message
        val fault = classifyFault(SolveFault(message, inside ?: site.loc, failure.code, hints = x.hints.takeIf { x.said }.orEmpty() + worded.hints, left = left, right = right, errorContext = site.errorContext))
            .let { f -> if (left is FunctionType) curried(site.loc)?.let { f.copy(hints = listOf(it) + f.hints) } ?: f else f }
            .let { f ->
                // Where each side came from: the value's binding, the other branch, the place a variable was made what it is.
                val value = if (site.left != null) null else if (site.flip) b else a
                val demand = if (site.right != null) null else if (site.flip) a else b
                val why = provenance(site, value, demand, left, right, f.loc)
                if (why.isEmpty()) f else f.copy(labels = f.labels + why)
            }
        // What an impl's operation returns against what its ability declares is worded as that already, where it is returned.
        if (site.errorContext is ErrorContext.ImplOperationResult) throw com.mezze.language.typechecker.TypeCheckError(
            fault.message, fault.loc, errorType = fault.errorType, code = fault.code, hints = fault.hints, fixHints = fault.fixHints, labels = fault.labels,
        )
        // An operation's body is typed alone, and its first fault reported as the operation's.
        inOperation(fault, site.loc)?.let { throw it }
        family(site.errorContext?.let { it::class.simpleName } ?: (site.context ?: "?").substringBefore(" '").substringBefore(" for ").substringBefore(" on ").take(48))
        solving += Entry(group, 0, seq++, fault)
    }

    /**
     * The occurs check: a variable would have to be a type that contains it — `{x} -> x { x = x }` makes `x`'s
     * type `'a` a function taking `{ x: 'a }`. Worded as that, naming the variable, rather than as the mismatch
     * between the two (`expected 'a but got { x: 'a } -> 'b`), which reads as if either side could be changed.
     */
    private fun infinite(x: TypeError, site: Site): TypeChecker.TypeCheckError? {
        if (x.kind != "infinite" || x.code != null) return null
        val v = shown(x.left ?: return null)
        val t = shown(x.right ?: return null)
        val (vs, ts) = com.mezze.language.ast.prettyPrintTypePair(v, t)
        return TypeChecker.TypeCheckError(
            phase = "Constraint Solving",
            message = "Infinite type: $vs would have to be $ts, which contains $vs itself. No type is equal to a type built from it.",
            loc = site.loc,
            code = ErrorCode.T0207_INFINITE_TYPE,
            hints = listOf("a value is being used as a part of itself, e.g. a function applied to a record holding that same function; pass something else, or give it its own parameter"),
        )
    }

    /** A fault in an impl's or a performer's operation, worded as that operation's. */
    private fun inOperation(fault: TypeChecker.TypeCheckError, at: Loc?): com.mezze.language.typechecker.TypeCheckError? {
        if (inLets) return null
        val o = op
        if (impl != null && o != null) return com.mezze.language.typechecker.printing.Faults.inAbilityOperation(ability, o.name, fault.message, o.loc)
        val p = performerOp ?: return null
        return com.mezze.language.typechecker.printing.Faults.inPerformerOperation(performerName, p.name, fault.message, at ?: p.implementation.loc, fault.code, fault.hints)
    }

    /** The top-level binding being typed. */
    var top: Top? = null

    /**
     * A variable the declaration's annotation writes met a type, or another of
     * its variables, in the body: the annotation promises more than the body
     * does. Found by looking once the body is typed.
     */
    private fun skolem(x: TypeError): com.mezze.language.typechecker.TypeCheckError? {
        if (x.kind != "mismatch" || !inLets || impl != null) return null
        val t = top ?: return null
        if (!t.annotated) return null
        val written = LinkedHashSet<TypeVar>().also { com.mezze.language.ast.collectTypeVariables(t.type, it) }
        val constrained = HashSet<TypeVar>()
        for (k in (t.type as? FunctionType)?.abilityConstraints.orEmpty()) for (a in k.typeArgs) com.mezze.language.ast.collectTypeVariables(a, constrained)
        fun own(m: MezzeType?): TypeVar? = (m as? VarType)?.variable?.takeIf { it.id >= 0 && it in written }
        val l = own(x.left)
        val r = own(x.right)
        val name = t.name
        val at = t.decl.value.loc
        if (l != null && r != null) {
            if (l.name.removePrefix("'") == r.name.removePrefix("'")) return null
            val (first, second) = if (written.indexOf(l) <= written.indexOf(r)) l to r else r to l
            return com.mezze.language.typechecker.printing.Faults.annotationVariablesJoined(name, first.name.removePrefix("'"), second.name.removePrefix("'"), at)
        }
        val v = l ?: r ?: return null
        if (v in constrained) return null
        val other = shown((if (l != null) x.right else x.left) ?: return null)
        if (other.holdsTypeVar()) return null
        return com.mezze.language.typechecker.printing.Faults.annotationVariableFixed(name, v.name, other, at)
    }

    /**
     * Two rows one signature's callers supply, made one by the body ([Store.TWO_CALLER_ROWS]): the declaration's fault, as two
     * of its written variables made one are ([skolem]) — what else its body would need, a `with` it does not write among it,
     * follows from a type it cannot have. Met where the body's type meets the annotation, it is that mismatch, as before.
     */
    private fun callerRowsJoined(x: TypeError, site: Site): com.mezze.language.typechecker.TypeCheckError? =
        if (x.kind != Store.TWO_CALLER_ROWS || site.errorContext is ErrorContext.TypeAnnotation) null
        else com.mezze.language.typechecker.TypeCheckError(x.message ?: x.kind, site.loc ?: current?.loc, code = x.code ?: ErrorCode.T0201_TYPE_MISMATCH, hints = x.hints)

    // ---- abilities --------------------------------------------------------------

    init {
        c.s.explaining = true
        c.s.onBind = ::noteBind
        c.abilities.realCause = { t, ability -> blame.cause(shown(t), ability) }
        c.abilities.decided = ::decided
        c.abilities.unmet = ::unmet
    }

    private fun decided(o: Obligation, name: String, v: MezzeType, type: MezzeType) {
        val head = s.prune(v)
        if (head is VarType && s.isUnbound(head)) { s.unify(head, type); return }
        // How the result is used has decided it already.
        val mark = s.mark()
        val woken = s.wokenCount
        try { s.unify(v, type) } catch (x: TypeError) { s.rollback(mark, woken); associated(o, name, type, v) }
    }

    private fun associated(o: Obligation, name: String, expected: MezzeType, got: MezzeType) {
        family("AssociatedType")
        val e = shown(expected)
        val g = shown(got)
        val code = ErrorCode.T0201_TYPE_MISMATCH
        solving += Entry(group, 3, seq++, TypeChecker.TypeCheckError(
            phase = "Constraint Solving", message = com.mezze.language.typechecker.printing.Faults.associatedType(name, e, g), loc = o.site, code = code,
        ))
    }

    /**
     * A use of an ability no impl fits (V0402; V0408 for a written constraint):
     * with every argument known, or with a function no impl takes at its slot, as
     * asked; with an open record among them, once the record is closed.
     */
    private fun unmetFault(asked: Obligation): SolveFault? {
        val faults = AbilityFaults(c.registry) { abilityImplsFor(c.context, c.registry, it) }
        fun theirs(o: Obligation): Boolean {
            val hash = o.ability.hash ?: c.registry.resolveAbilityHash(o.ability.name)
            // A codec's impls are derived for the shapes asked of it, and every value can be inspected: neither is reported here.
            return com.mezze.language.typechecker.WellKnownHashConstants.isInspect(hash) ||
                com.mezze.language.typechecker.WellKnownHashConstants.isCodecAbility(hash)
        }
        if (theirs(asked)) return null
        // What an impl requires of its arguments is reported as the use that chose the impl.
        var o = asked
        while (true) o = o.parent ?: break
        if (theirs(o)) return null
        val args = o.args.map { shown(it) }
        if (args.none { it is FunctionType } && args.any { it.holdsTypeVar() }) return null
        // Over a record whose row a parameter writes (`{ name: Str, ... }`), as over `'a`: the caller's record chooses, or the
        // annotation fails to ask for it — never a fault of the listed fields alone.
        if (args.none { it is FunctionType } && o.args.any { s.holdsCallerWrittenRow(it) }) return null
        val name = o.ability.name
        // Which impl is missing: an importer of a module whose impl failed to check is told that instead.
        val missing = mapOf(com.mezze.language.typechecker.module.FailedDeclarations.MISSING_IMPL to
            com.mezze.language.typechecker.module.MissingImpl.of(name, args.lastOrNull()))
        val fault = if (args.all(::isConcreteType) || functionOperandHasNoImpl(c.context, c.registry, name, args, o.ability.hash)) {
            val (hints, fixes) = faults.abilityImportAdvice(name, args, o.site)
            // A constraint written with types for arguments is asked before solving starts: V0408 there.
            val code = if (o.written) ErrorCode.V0408_NO_IMPLEMENTATION else ErrorCode.V0402_ABILITY_NOT_SATISFIED
            SolveFault(faults.generateAbilityErrorMessage(name, args, operators[o.site]?.op?.symbol), o.site, code, listOfNotNull(curried(o.site)) + hints, fixes,
                fallbackCode = ErrorCode.V0408_NO_IMPLEMENTATION, metadata = missing)
        } else {
            val closed = args.map(::closeOpenRecords)
            if (!closed.all(::isConcreteType)) return null
            val (hints, fixes) = faults.abilityImportAdvice(name, closed, o.site)
            // Found once solving is done, with no constraint of its own to show: it is given a placeholder one. An open record is
            // printed as it is, `{ name: Str, ... }`: closed, it read as a record of the listed fields alone, which it is not.
            SolveFault(faults.generateAbilityErrorMessage(name, args, operators[o.site]?.op?.symbol), o.site, ErrorCode.V0402_ABILITY_NOT_SATISFIED, hints, fixes,
                left = IntType, right = IntType, metadata = missing)
        }
        return fault
    }

    // ---- operators --------------------------------------------------------------

    /** The binary operators of the module, by where each is written: a use of its ability there is the operator's. */
    private val operators = HashMap<Loc, ParsedBinaryOp>()

    /** What is reported of each operator so far: one fault an operator, whichever way it is found. */
    private val operatorFaults = HashMap<Loc, Entry>()

    /** The top-level binding each operator is written in. */
    private val operatorIn = HashMap<Loc, String>()

    /** The calls of a function by its name, by where the name is written: a use its constraint asks there is that call's. */
    private val calls = HashMap<Loc, ParsedFunctionCall>()

    /** [e] is typed: what its ability says of it is worded as the operator. */
    fun operator(e: ParsedBinaryOp) {
        operators[e.loc] = e
        top?.name?.let { operatorIn[e.loc] = it }
    }

    /** [e] is typed: a function it calls by name may ask, at that name, what an operator in its body needs. */
    fun called(e: ParsedFunctionCall) {
        val f = e.function as? ParsedIdentifier ?: return
        calls[f.loc] = e
    }

    /**
     * A use of an operator's ability, asked where a top-level function is called ([o] at the call's name): the function's
     * body uses the operator on what it is given — `f = { a: 'a } -> a + 1` called with a Str. Worded as that operator,
     * at the argument that its left side is, when it is one of the function's parameters by name.
     */
    private fun operatorThroughCall(o: Obligation, args: List<MezzeType>): Boolean {
        if (!com.mezze.language.typechecker.WellKnownHashConstants.isOperatorAbility(o.ability.hash)) return false
        val call = calls[o.site]
        val name = (call?.function as? ParsedIdentifier)?.localName ?: references[o.site] ?: return false
        val classParams = args.size - 1
        val (owner, op) = operatorOf(name, o.ability.name) ?: return false
        // A function where the operator takes a value: the side it is on, and the argument that side is, when one is.
        val fnSide = when {
            args.last() is FunctionType -> op.left
            classParams > 0 && args.first() is FunctionType -> op.right
            else -> null
        }
        if (fnSide != null) {
            val p = (fnSide as? ParsedIdentifier)?.localName
            val g = (call?.arguments as? ParsedRecordLit)?.entries?.filterIsInstance<ParsedRecordEntry.Field>()?.firstOrNull { it.name == p }
            // A function shown by what it is called with (`{ x }`), never by the type variables of its type.
            val fnType = if (fnSide === op.left) args.last() else args.first()
            val takes = ((fnType as? FunctionType)?.paramType as? RecordType)?.fields?.keys
            val fn = if (takes != null) "one called as `${if (takes.isEmpty()) "f {}" else "f { ${takes.joinToString(", ") { "$it = …" }} }"}`"
                else prettyPrint(fnType).let { t -> if (t.contains('\'')) "not a value" else t }
            val via = if (owner == name) "`$name` uses" else "`$name` is `$owner` given some of its arguments, and `$owner` uses"
            val side = if (fnSide === op.left) "left" else "right"
            val what = if (g != null) "`$p`" else "its $side side"
            family("Ability")
            solving += Entry(group, 3, seq++, TypeChecker.TypeCheckError(
                phase = "Constraint Solving",
                message = "Cannot use '${op.op.symbol}' on a function: $via `${op.op.symbol}`${if (g != null) " on `$p`" else ""} " +
                    "(line ${op.loc.startLine}, col ${op.loc.startCol}), and here $what is a function, $fn.",
                loc = g?.value?.loc ?: call?.loc ?: o.site, code = ErrorCode.V0402_ABILITY_NOT_SATISFIED,
                labels = listOf(com.mezze.language.parsedast.diagnostics.Label.secondary(op.loc, "`${op.op.symbol}` is used here")),
                hints = listOf("`${op.op.symbol}` takes values, not functions: call the function to get its result (`f { … }`), or pass a value"),
            ))
            return true
        }
        val worded =operatorFaults().fault(op, o.ability.name, classParams, args.last(), if (classParams > 0) args.first() else null,
            leftLacks = if (classParams == 0) true else null) ?: return false
        val (head, reason) = worded.message.split(": ", limit = 2).let { it[0] to it.getOrElse(1) { "" } }
        if (owner == name) labelledThroughCall(call, name, op, classParams, args, head, reason, worded.hints, worded.code, worded.loc)?.let { error ->
            family("Ability")
            // A fault of the body itself is one, however many calls meet it.
            solving += Entry(group, 3, seq++, error, name, call?.loc, if (error.loc == worded.loc) listOf("operator", op.loc, error.message) else null)
            return true
        }
        val param = (op.left as? ParsedIdentifier)?.localName
        val given = (call?.arguments as? ParsedRecordLit)?.entries?.filterIsInstance<ParsedRecordEntry.Field>()?.firstOrNull { it.name == param }
        // A function that is another one given some of its arguments (`let add_five = add { x = 5 }`) uses that one's operator.
        val via = if (owner == name) "`$name` uses" else "`$name` is `$owner` given some of its arguments, and `$owner` uses"
        val uses = if (given != null) "$via `${op.op.symbol}` on `$param` (line ${op.loc.startLine}, col ${op.loc.startCol}), and here `$param` is"
            else if (call == null || owner != name) "$via `${op.op.symbol}` (line ${op.loc.startLine}, col ${op.loc.startCol}), and here its left side is"
            else "$via `${op.op.symbol}` on what it is given (line ${op.loc.startLine}, col ${op.loc.startCol}), and here what it is given is"
        val message = "$head: $uses ${prettyPrint(args.last())}. " +
            // What the left side is was just said.
            reason.replace(Regex(", and the left side is .*\\.$"), ".").replaceFirstChar { it.uppercase() }
        family("Ability")
        solving += Entry(group, 3, seq++, TypeChecker.TypeCheckError(
            phase = "Constraint Solving", message = message, loc = given?.value?.loc ?: call?.loc ?: o.site, code = worded.code, hints = worded.hints,
        ))
        return true
    }

    /**
     * [operatorThroughCall]'s fault where a side of [op] is a parameter that [call] passes by name: headlined as the
     * operator ([head] of what [OperatorFaults] words), placed at the argument, with labels at where the argument's
     * value is made and where [name]'s body uses it ([reason] there) — and, for text where a number is asked, the
     * parse that makes one. Null when no side of [op] is a parameter the call passes.
     */
    private fun labelledThroughCall(
        call: ParsedFunctionCall?, name: String, op: ParsedBinaryOp, classParams: Int, args: List<MezzeType>,
        head: String, reason: String, hints: List<String>, code: ErrorCode, faulty: Loc? = null,
    ): TypeChecker.TypeCheckError? {
        val fields = (call?.arguments as? ParsedRecordLit)?.entries?.filterIsInstance<ParsedRecordEntry.Field>() ?: return null
        fun passed(side: ParsedExpr) = (side as? ParsedIdentifier)?.takeIf { it.qualifier == null }?.localName
            ?.let { p -> fields.firstOrNull { it.name == p } }
        val sym = op.op.symbol
        // The side the operator has nothing for is the one to change: the right, where the left's type has `sym` for other right sides.
        val rightAtFault = classParams > 0 && faulty != null && faulty == op.right.loc
        if (rightAtFault && passed(op.right) == null) {
            // What the body itself writes on the right (`x * "x"`) is the fault, whatever the call passes for the left: reported in the body.
            val left = passed(op.left)
            val leftShown = prettyPrint(args.last())
            return TypeChecker.TypeCheckError(
                phase = "Constraint Solving", message = head, loc = op.right.loc, code = code, hints = hints,
                labels = listOfNotNull(
                    com.mezze.language.parsedast.diagnostics.Label.primary(op.right.loc, "this is ${prettyPrint(args.first())}" +
                        (reason.substringBefore(", and the").takeIf { it != reason && it.isNotBlank() }?.let { ", but $it" } ?: "")),
                    left?.let { com.mezze.language.parsedast.diagnostics.Label.secondary(it.value?.loc ?: it.loc, "`${it.name}` is $leftShown here") }
                        ?: call?.loc?.let { com.mezze.language.parsedast.diagnostics.Label.secondary(it, "`$name` is called here") },
                ),
            )
        }
        val onLeft = if (rightAtFault) null else passed(op.left)
        val given = onLeft ?: (if (classParams > 0) passed(op.right) else null) ?: return null
        // The ability's own type is the left side's; its one class parameter the right side's.
        val givenType = if (onLeft != null) args.last() else args.first()
        val otherType = if (onLeft != null) args.first() else args.last()
        val at = given.value?.loc ?: given.loc
        val shown = prettyPrint(givenType)
        // A value passed by a name a `let` bound: where that value is written.
        val variable = (given.value as? ParsedIdentifier)?.takeIf { it.qualifier == null }
        val made = variable?.let { valueOf(it.loc) }?.loc
        // `Int * …` takes Float, Int or Nat on the right: what the operator takes, said where it is used.
        val takes = reason.substringBefore(", and the").takeIf { it != reason && it.isNotBlank() }
        val labels = listOfNotNull(
            com.mezze.language.parsedast.diagnostics.Label.primary(
                at, if (made != null) "`$name` uses `${given.name}` with `$sym`" else "this is $shown, and `$name` uses `${given.name}` with `$sym`",
            ),
            made?.let { com.mezze.language.parsedast.diagnostics.Label.secondary(it, "`${variable.localName}` is $shown here") },
            com.mezze.language.parsedast.diagnostics.Label.secondary(op.loc, takes?.let { "here $it" } ?: "`$sym` is used here"),
        )
        // Text where a number is asked: parse it, a number's module's `from_str` — none when the text is not one.
        val number = mapOf("Int" to "int", "Float" to "float", "Nat" to "nat")[prettyPrint(otherType)]
        val fix = if (givenType == MezzeType.StringType && number != null && variable != null) {
            val parse = com.mezze.language.parsedast.diagnostics.FixHint.Suggestion(
                at, "$number::from_str { s = ${variable.localName} }.get_or { def = 0 }",
                "if `${variable.localName}` holds a number, parse it (here 0 when it does not)",
            )
            // `int::…` names the module only where it is imported: the import, after the module's last, when it is not.
            val uses = c.input.module.decls.filterIsInstance<ParsedUseDecl>()
            val module = "std::$number"
            val last = uses.maxWithOrNull(compareBy({ it.loc.endLine }, { it.loc.endCol }))
            listOf(when {
                uses.any { (it.path as? ParsedUsePath.Module)?.path?.toString() == module } -> parse
                last != null -> parse.and(com.mezze.language.parsedast.diagnostics.FixHint.Edit(
                    last.loc, "\nuse $module", com.mezze.language.parsedast.diagnostics.FixHint.Placement.AFTER))
                else -> parse.and(com.mezze.language.parsedast.diagnostics.FixHint.Edit(
                    Loc(at.file, 1, 1, 1, 1), "use $module\n", com.mezze.language.parsedast.diagnostics.FixHint.Placement.BEFORE))
            })
        } else emptyList()
        return TypeChecker.TypeCheckError(
            phase = "Constraint Solving", message = head, loc = at, code = code, hints = hints, labels = labels, fixHints = fix,
        )
    }

    /** Top-level functions named where they are written as values, not called (`g = add`): by where each is written. */
    private val references = HashMap<Loc, String>()

    /** [e] names the top-level binding [e]'s name: a use its constraint asks there is that binding's. */
    fun referenced(e: ParsedIdentifier) { if (e.qualifier == null) references[e.loc] = e.localName }

    /**
     * The first operator of ability [ability] written in the top-level binding [name], and the binding it is written in:
     * [name]'s own, else — where [name] is another top-level function given some of its arguments — that function's.
     */
    private fun operatorOf(name: String, ability: String): Pair<String, ParsedBinaryOp>? {
        var n = name
        repeat(8) {
            operators.entries.filter { (at, op) -> operatorIn[at] == n && op.op.resolved?.ability?.name == ability }
                .map { it.value }.minWithOrNull(compareBy({ it.loc.startLine }, { it.loc.startCol }))?.let { return n to it }
            var v = c.tops[n]?.decl?.value ?: return null
            while (v is ParsedParens) v = v.expr
            n = ((v as? ParsedFunctionCall)?.function as? ParsedIdentifier)?.takeIf { it.qualifier == null }?.localName ?: return null
        }
        return null
    }

    private fun prettyPrint(t: MezzeType) = com.mezze.language.ast.prettyPrintType(t)

    private fun operatorFaults() = com.mezze.language.typechecker.printing.OperatorFaults(c.registry) { abilityImplsFor(c.context, c.registry, it) }

    /**
     * An operator of a one-type ability (`==`, `<`, `&&`) whose right side [right] is not of the left side's type [left]:
     * reported at the right side, as the operator — unless the left side's own fault is reported already, which is the one.
     */
    private fun operatorSides(op: ParsedBinaryOp, left: MezzeType, right: MezzeType): Boolean {
        if (op.loc in operatorFaults) return true
        val a = op.op.resolved?.ability ?: return false
        val worded = operatorFaults().fault(op, a.name, 0, shown(left), right, leftLacks = false) ?: return false
        val error = operatorError(worded)
        // In an impl's or a performer's operation, as any mismatch there: the operation's fault.
        inOperation(error, error.loc)?.let { throw it }
        family("BinaryOperation")
        val entry = Entry(group, 0, seq++, error)
        solving += entry
        operatorFaults[op.loc] = entry
        return true
    }

    /**
     * A use of an operator's ability no impl meets ([o] rooted at the operator [op]), with the ability's arguments [args] in
     * its declaration's order — the right side's type first for `NumAdd 'r for 'l`, the left side's last. It takes the place
     * of what its right side was found to be: a left side the operator has nothing for is the fault, not the right side.
     */
    private fun operatorUnmet(op: ParsedBinaryOp, o: Obligation, args: List<MezzeType>): Boolean {
        val left = args.lastOrNull() ?: return false
        val classParams = args.size - 1
        val right = if (classParams > 0) args.first() else null
        val worded = operatorFaults().fault(op, o.ability.name, classParams, left, right, leftLacks = if (classParams == 0) true else null) ?: return false
        operatorFaults.remove(op.loc)?.let { solving.remove(it) }
        family("Ability")
        // Where the side at fault was made what it is: the `let` that bound it, or the place its variable was made a type.
        val error = operatorError(worded)
        val side = if (worded.loc == op.right.loc && right != null) op.right to right else op.left to left
        val raw = if (side.first === op.left) o.args.lastOrNull() else o.args.firstOrNull()
        val why = listOfNotNull(
            letLabel(side.first.loc, side.second, error.loc, (side.first as? ParsedIdentifier)?.takeIf { it.qualifier == null }?.localName)
                ?: raw?.let { madeLabel(it, (side.first as? ParsedIdentifier)?.let { i -> "`${i.localName}`" }, error.loc) },
        )
        val entry = Entry(group, 3, seq++, if (why.isEmpty()) error else error.copy(labels = error.labels + why))
        solving += entry
        operatorFaults[op.loc] = entry
        return true
    }

    private fun operatorError(w: com.mezze.language.typechecker.printing.OperatorFaults.Worded) = TypeChecker.TypeCheckError(
        phase = "Constraint Solving", message = w.message, loc = w.loc, code = w.code, hints = w.hints,
    )

    /** The group an unmet use was last reported in: only the first of a declaration's is reported. */
    private var unmetIn = -1

    /** Each variable an interpolation made Str, by its id: the interpolated expression's type, unknown until then. */
    private val interpolatedAt = HashMap<Int, Site>()

    /** [expr], an interpolated expression's type, met the interpolation's Str at [site]: what was unknown of it is the interpolation's. */
    fun interpolating(expr: MezzeType, site: () -> Site, meet: () -> Unit) {
        val v = s.prune(expr).takeIf { s.isUnbound(it) } as VarType?
        meet()
        if (v != null && s.prune(v) == StringType) interpolatedAt[v.variable.id] = site()
    }

    /** The interpolation that made [t] Str, when one did: [t] is linked to the variable it met. */
    private fun interpolatedAs(t: MezzeType): Site? {
        var x: MezzeType? = t
        while (x is VarType && x.variable.id < 0) { interpolatedAt[x.variable.id]?.let { return it }; x = s.link(x) }
        return null
    }

    /**
     * A use whose result an interpolation made Str (`{ n } -> "$(n * 2)"`), with no impl of its ability giving a Str: the
     * interpolation's fault, worded as an interpolation's is, at the interpolated expression.
     */
    private fun interpolatedUnmet(o: Obligation): Boolean {
        val site = o.assoc.values.firstNotNullOfOrNull(::interpolatedAs) ?: return false
        family("StringInterpolation")
        solving += Entry(group, 0, seq++, classifyFault(SolveFault(
            "String interpolation requires String type, but this expression is a result of '${o.ability.name}', and no impl of '${o.ability.name}' gives a Str",
            site.loc, ErrorCode.T0201_TYPE_MISMATCH, errorContext = site.errorContext,
        )))
        return true
    }

    private fun unmet(o: Obligation): Boolean {
        val fault = unmetFault(o) ?: return interpolatedUnmet(o)
        var root = o
        while (true) root = root.parent ?: break
        if (interpolatedUnmet(root)) return true
        operators[root.site]?.let { op -> if (operatorUnmet(op, root, root.args.map { shown(it) })) return true }
        if (operatorThroughCall(root, root.args.map { shown(it) })) return true
        if (fault.code != ErrorCode.V0408_NO_IMPLEMENTATION) {
            if (unmetIn == group) return true
            unmetIn = group
        }
        family("Ability")
        // Where each type the use is asked at was made what it is: `a` made Int by an `else 0`, so `a.area {}` needs `Area` for Int.
        val error = classifyFault(fault)
        val why = root.args.mapNotNull { madeLabel(it, null, error.loc) }.distinctBy { it.loc }.take(2)
        solving += Entry(group, 3, seq++, if (why.isEmpty()) error else error.copy(labels = error.labels + why))
        return true
    }

    /**
     * A field read off a record whose fields are known where the read is met
     * — a name's, or another field's — and that lacks it: found by looking.
     */
    fun member(e: ParsedMemberAccess, recv: D) {
        // A performer's operation reads a field as a `let` does, and is reported so.
        if (recv.open || (!inLets && performerOp == null)) return
        val t = s.prune(recv.ty)
        val (names, open) = when {
            t is RecordType && (e.receiver is ParsedIdentifier || e.receiver is ParsedMemberAccess) -> s.record(t).let {
                // Fields only its uses have named so far: the read is not judged here.
                if (s.rowIsInferred(it.rowVar)) return
                it.fields.keys to (it.rowVar != null)
            }
            t is TypeApplication && e.receiver is ParsedIdentifier ->
                (c.registry.declOf(t)?.definition as? ParsedRecordDef)?.let { def -> def.fields.map { it.name }.toSet() to def.isOpen } ?: return
            else -> return
        }
        if (e.member in names) return
        if (inLets) family("member") else families += "member"
        throw com.mezze.language.typechecker.printing.Faults.fieldNotFound(e, names, open, receiver = t)
    }

    /** A declaration's value against what its annotation writes, by shape alone, before its types are compared. */
    fun annotation(d: ParsedLetDecl, written: MezzeType, inferred: MezzeType) {
        val a = d.typeAnnotation ?: return
        AnnotationAsWritten(c.registry).validateAnnotationAgainstExpression(d, written, a, d.value, shown(inferred))
    }

    private var impl: ParsedImplAbilityDecl? = null
    private var op: ParsedImplOp? = null
    private var ability = ""
    private var performerOp: ParsedPerformerOp? = null
    private var performerName = ""

    /** An ability impl's operation is about to be typed. */
    fun operation(d: ParsedImplAbilityDecl, o: ParsedImplOp, abilityName: String) { impl = d; op = o; ability = abilityName }

    private var inherentOp: ParsedImplOp? = null
    private var scoped = false

    /** A performer's operation is about to be typed. */
    fun operation(d: ParsedPerformerDecl, o: ParsedPerformerOp) {
        performerOp = o; performerName = d.performerName
        scoped = d.operations.any { it.name == com.mezze.language.ast.ScopedEffectConstants.INITIALIZE_SCOPE }
    }

    /** An inherent impl's operation is about to be typed. */
    private var inherentVars: Set<String> = emptySet()
    fun inherent(o: ParsedImplOp, vars: Set<String> = emptySet()) { inherentOp = o; inherentVars = vars }

    /** A name nothing defines in an operation's body: reported as the operation's, and no more of the body is typed. */
    private fun undefinedInOperation(name: String, at: Loc?): com.mezze.language.typechecker.TypeCheckError? {
        val o = op
        if (impl != null && o != null) return com.mezze.language.typechecker.printing.Faults.undefinedInOperation("ability '$ability'", o.name, name, at)
        inherentOp?.let { i ->
            if (name == com.mezze.language.ast.Keywords.IT) return com.mezze.language.typechecker.printing.Faults.undeclaredReceiver(i.name, at)
            return com.mezze.language.typechecker.printing.Faults.undefinedInOperation("inherent impl", i.name, name, at)
        }
        val p = performerOp ?: return null
        if (name == com.mezze.language.ast.ScopedEffectConstants.SCOPE) {
            return com.mezze.language.typechecker.printing.Faults.scopeUnavailable(p.name, p.name == com.mezze.language.ast.ScopedEffectConstants.INITIALIZE_SCOPE, scoped, at)
        }
        return com.mezze.language.typechecker.printing.Faults.undefinedInOperation("impl '$performerName'", p.name, name, at)
    }

    /**
     * An impl's own variable met a type, or another of its variables, while one
     * of its operations was typed: the impl is written for every type there, and
     * the operation is not.
     */
    private fun fixed(x: TypeError): com.mezze.language.typechecker.TypeCheckError? {
        // An inherent impl's variables are held to the same rule as an ability impl's.
        val o = (if (impl != null) op else null) ?: inherentOp ?: return null
        if (x.kind != "mismatch") return null
        val own = impl?.forallVars?.mapTo(HashSet()) { it.removePrefix("'") } ?: inherentVars
        fun written(t: MezzeType?): String? = (t as? VarType)?.takeIf { it.variable.id >= 0 }?.variable?.name?.removePrefix("'")?.takeIf { it in own }
        val l = written(x.left)
        val r = written(x.right)
        val label = if (impl != null) "ability '$ability'" else "inherent impl"
        return when {
            l != null && r != null && l != r -> com.mezze.language.typechecker.printing.Faults.implJoinsVariables(o.name, label, l, r, o.loc)
            l != null && r == null && x.right !is VarType -> com.mezze.language.typechecker.printing.Faults.implFixesVariable(o.name, label, l, shown(x.right!!), o.loc)
            r != null && l == null && x.left !is VarType -> com.mezze.language.typechecker.printing.Faults.implFixesVariable(o.name, label, r, shown(x.left!!), o.loc)
            else -> null
        }
    }

    // ---- walking ----------------------------------------------------------------

    /** [e] typed; a fault that ends only this expression is noted, and the expression stands for a value of any type. */
    fun infer(e: ParsedExpr, env: Checker.Env, expected: MezzeType?): D {
        val outer = current
        current = e
        if (expected != null) expectedAt[e.loc] = expected
        // A name's constraints are asked where the name is written.
        if (e is ParsedIdentifier) { c.abilities.site = e.loc; if (e.qualifier == null) names[e.loc] = e.localName }
        try {
            return c.inferNode(e, env, expected).also { d -> if (e is ParsedRecordLit) e.loc?.let { records[it] = e to d.ty } }
        } catch (x: TypeError) {
            if (x.node == null) x.node = e
            if (x.kind == "unknown-name" && e is ParsedIdentifier && x.node === e && !inLets && e.qualifier == null) {
                undefinedInOperation(e.localName, e.loc)?.let { throw it }
            }
            if (x.kind == "unknown-name" && e is ParsedIdentifier && x.node === e && inLets) {
                family("undefined")
                val name = e.qualifier?.let { "${it.segments.joinToString("::")}::${e.localName}" } ?: e.localName
                undefined += UndefinedVariable(name, e.loc, e.qualifier?.let { ModulePath(it.segments) }, e.qualifier != null,
                    called = (outer as? ParsedFunctionCall)?.function === e)
                return DVar(e.localName, e.qualifier, e.loc, s.fresh()).also { it.open = true; it.undefined = true }
            }
            // An ability or an effect named where a value goes: reported with the names nothing defines.
            if (x.kind == "unknown-name" && e is ParsedVariantConstruct && e.value == null && x.node === e && inLets) {
                family("undefined")
                undefined += UndefinedVariable(e.constructor, e.loc)
                return DVar(e.constructor, null, e.loc, s.fresh()).also { it.open = true; it.undefined = true }
            }
            throw x
        } finally {
            current = outer
        }
    }

    /** The innermost expression being typed. */
    var current: ParsedExpr? = null
        private set

    /** A fresh variable as a diagnostic shows one. */
    fun unknown(): MezzeType = VarType(TypeVar.fresh())

    /** One group typed; a fault that ends it is noted, and its bindings stand for values of any type from then on. */
    fun group(members: List<ParsedDecl>, type: () -> Unit) {
        group++
        inLets = members.all { it is ParsedLetDecl }
        impl = null
        op = null
        performerOp = null
        inherentOp = null
        top = null
        val level = s.level
        val opened = c.abilities.open.size
        val solved = solving.size
        val named = undefined.size
        try {
            type()
            if (faulted()) faulty(members)
            return
        } catch (x: TypeError) {
            raised(x, members.firstOrNull())
        } catch (x: com.mezze.language.typechecker.TypeCheckError) {
            thrown(x, members.firstOrNull())
        } finally {
            // What is typed after a group — the next declaration, the module's own expression, what the module's end
            // settles — is not in that group's operation: a fault there is not worded as the last impl's.
            left()
        }
        faulty(members)
        // A declaration's typing stops at such a fault: what was found in it before is not reported beside it.
        while (solving.size > solved) solving.removeAt(solving.size - 1)
        while (undefined.size > named) undefined.removeAt(undefined.size - 1)
        s.level = level
        // Nor what its uses wait on: a use woken later would be asked of a declaration no longer being typed.
        while (c.abilities.open.size > opened) c.abilities.open.removeAt(c.abilities.open.size - 1).resolved = true
        c.abandon(members)
    }

    /** No impl's or performer's operation is being typed. */
    private fun left() {
        inLets = true
        impl = null
        op = null
        performerOp = null
        inherentOp = null
    }

    /** The top-level names whose declarations were found at fault: what is known of them is not what they were written to be. */
    val faulted = HashSet<String>()
    private fun faulty(members: List<ParsedDecl>) { for (m in members) if (m is ParsedLetDecl) faulted += m.pattern.extractBindings() }

    /** A fault met outside any group: before the first, or in the module's own expression. */
    fun outside(x: TypeError) { inLets = true; raised(x, null) }

    /** A diagnostic thrown as one already: it is its declaration's, placed there when it names no place of its own. */
    fun thrown(x: com.mezze.language.typechecker.TypeCheckError, decl: ParsedDecl? = null) {
        family("thrown")
        // A use at a type nothing determines, over an expression that holds a misspelling: the misspelling is the fault.
        for (e in x.all().map { e -> if (e.code == ErrorCode.T0215_AMBIGUOUS_ABILITY_TYPE) blame.within(e.loc) ?: e else e }) typing += Entry(group, 0, seq++, TypeChecker.TypeCheckError(
            phase = "Type Checking", message = e.message, loc = e.loc ?: decl?.loc, errorType = e.errorType, metadata = e.metadata,
            code = e.code, hints = e.hints, fixHints = e.fixHints, labels = e.labels,
        ))
    }

    /** A fault whose raise site gives no wording of its own: the two types that did not meet, or what the raise site said. */
    private fun plain(x: TypeError, decl: ParsedDecl?): com.mezze.language.typechecker.TypeCheckError {
        val at = (x.node as? ParsedExpr)?.loc ?: (x.node as? ParsedPattern)?.loc ?: (x.node as? Loc) ?: current?.loc ?: decl?.loc
        hermetic(x)?.let { return it }
        inherentOp?.takeIf { x.kind == "pinned-variable" }?.let { o ->
            return com.mezze.language.typechecker.TypeCheckError(
                "Operation '${o.name}' of this inherent impl only works when the impl's type variable is one particular type, but the impl is written " +
                    "for every type. Its operations must work for all of them.",
                o.loc, code = ErrorCode.T0210_ANNOTATION_VS_BODY_MISMATCH,
                hints = listOf("write the impl for the type the body needs, or change the body so it does not depend on what the variable is"),
            )
        }
        val l = x.left?.let(::shown)
        val r = x.right?.let(::shown)
        val m = if (l != null && r != null) MismatchText.of(l, r, x.path, x.kind, c.registry) ?: Mismatch(MismatchText.expectedButGot(r, l), l, r) else null
        // What an annotation writes or leaves out is the annotated declaration's fault, reported at its value.
        val annotation = top?.takeIf { x.kind == "assoc" || x.kind == "unasked-ability" }
        val said = (x.message ?: x.kind).replaceFirstChar { it.uppercase() }
        // A difference inside the literal the fault was raised at is reported at the part that writes that place.
        val inside = if (m != null && !x.said) com.mezze.language.typechecker.printing.Places.of(x.node as? ParsedExpr, m) else null
        val message = when {
            // What the unifier says of two types is for a log; a raise site that names a code words its own.
            m != null && !x.said -> if (inside != null) com.mezze.language.typechecker.printing.Places.here(m.message, m) else m.message
            // A value's annotation has nowhere to ask an ability of its variable: nothing determines the type the use is at.
            annotation != null && x.kind == "unasked-ability" && x.use != null && annotation.type !is FunctionType -> {
                val o = x.use!!
                return com.mezze.language.typechecker.printing.Faults.ambiguousAbilityType(
                    o.ability.name, o.static, com.mezze.language.ast.prettyPrintType(shown(o.args.firstOrNull { shown(it).holdsTypeVar() } ?: o.args.last())), o.site ?: annotation.decl.value.loc,
                )
            }
            annotation != null && x.kind == "unasked-ability" && x.use != null && annotation.type is FunctionType -> {
                val o = x.use!!
                val written = annotation.type as FunctionType
                val inferred = written.copy(abilityConstraints = written.abilityConstraints + FunctionAbilityConstraint(o.ability.name, o.args.map(::shown), abilityHash = o.ability.hash))
                val (a, i) = com.mezze.language.ast.prettyPrintTypePair(written, inferred)
                "Type annotation for '${annotation.name}' doesn't match inferred type: annotation says $a, but inferred $i " +
                    "(the body needs `with ${o.ability.name}`, which the annotation does not declare)"
            }
            annotation != null -> "Type annotation ${if (x.kind == "assoc") "for" else "mismatch for"} '${annotation.name}': ${x.message}"
            else -> said
        }
        return com.mezze.language.typechecker.TypeCheckError(
            message, annotation?.decl?.value?.loc ?: inside ?: at, code = x.code ?: m?.code ?: CODES[x.kind] ?: ErrorCode.T0201_TYPE_MISMATCH,
            hints = x.hints + (if (m != null && !x.said) m.hints else emptyList()),
        )
    }

    /** Two rows that differ where one performs the hermetic mutation effect and the other does not take it. */
    private fun hermetic(x: TypeError): com.mezze.language.typechecker.TypeCheckError? {
        if (x.kind != "effects") return null
        val l = x.left as? EffectRow ?: return null
        val r = x.right as? EffectRow ?: return null
        fun mut(e: EffectRow) = e.allEffectNames.firstOrNull { com.mezze.language.typechecker.WellKnownHashConstants.isMut(e.effectHashes[it] ?: c.registry.resolveEffectHash(it)) }
        val (name, other) = mut(l)?.let { it to r } ?: mut(r)?.let { it to l } ?: return null
        if (mut(other) != null) return null
        val taken = if (other.allEffectNames.isEmpty()) "no effects" else "<${other.allEffectNames.sorted().joinToString(", ")}>"
        return com.mezze.language.typechecker.TypeCheckError(
            "$name effect is hermetic: a function that performs it cannot be passed where one performing $taken is taken. " +
                "$name must be the only effect in scope to prevent data races. Either handle it inside the function " +
                "(`perform LocalMut in …`), or restructure the code to separate mutation from other effectful operations.",
            (x.node as? ParsedExpr)?.loc ?: current?.loc, code = ErrorCode.V0504_HERMETIC_EFFECT_CONFLICT,
        )
    }

    /** [fault] met in an impl's or a performer's operation, worded as that operation's. */
    private fun inOperation(fault: com.mezze.language.typechecker.TypeCheckError): com.mezze.language.typechecker.TypeCheckError? {
        if (inLets) return null
        val o = op
        if (impl != null && o != null) return com.mezze.language.typechecker.printing.Faults.inAbilityOperation(ability, o.name, fault.message, o.loc)
        val p = performerOp ?: return null
        return com.mezze.language.typechecker.printing.Faults.inPerformerOperation(performerName, p.name, fault.message, fault.loc ?: p.implementation.loc, fault.code, fault.hints)
    }

    /** A fault that ended a declaration's typing: worded by its raise site, where that knows how. */
    private fun raised(x: TypeError, decl: ParsedDecl?) {
        fixed(x)?.let { thrown(it, decl); return }
        skolem(x)?.let { thrown(it, decl); return }
        val fault = x.worded?.invoke() ?: plain(x, decl)
        thrown(inOperation(fault) ?: fault, decl)
        families += x.kind
    }
}

// ---- where types meet, each place named for the diagnostic ---------------------

internal fun interpolated(e: ParsedStringLit, p: ParsedStringPart.Interpolation): Site {
    val index = e.parts.filterIsInstance<ParsedStringPart.Interpolation>().indexOfFirst { it === p }
    return Site(p.expr.loc, "String interpolation requires String type", ErrorContext.StringInterpolation(index))
}

internal fun element(e: ParsedSeqLit, el: ParsedSeqElement): Site {
    val index = e.elements.indexOfFirst { it === el }
    return when (el) {
        is ParsedSeqElement.Regular -> Site(el.expr.loc, "Seq elements join into one element type", ErrorContext.SeqElement(index), expr = el.expr)
        is ParsedSeqElement.Spread -> Site(el.expr.loc, "Spread element must be a seq", ErrorContext.SeqElement(index))
    }
}

/** A call's argument against the function's parameters: by the whole function where it performs nothing. */
internal fun Checker.called(e: ParsedFunctionCall, fn: MezzeType, arg: MezzeType, whole: Boolean = false): Site {
    val name = (e.function as? ParsedIdentifier)?.localName
    val context = ErrorContext.FunctionArgument(name, argumentNameOf(e.arguments), 0)
    val ft = s.prune(fn)
    val row = (ft as? FunctionType)?.effects
    if (ft is FunctionType && row != null && (row.effects.isNotEmpty() || row.effectInstances.isNotEmpty() || row.rowVar != null || row.performed)) {
        return Site(e.loc, "Function application argument", context, left = arg, right = ft.paramType)
    }
    val result = if (ft is FunctionType && !s.mentionsMeta(ft.returnType) && !s.resolve(ft.returnType).holdsTypeVar()) ft.returnType else diag!!.unknown()
    val calleeRow = if (ft is FunctionType) null else EffectRow(emptySet(), rowVar = RowVar.userOpen())
    return Site(e.loc, "Function application", context, left = FunctionType(arg, result, calleeRow), right = fn,
        prefix = if (whole) emptyList() else listOf(MismatchStep(MismatchStep.Kind.PARAM)))
}

/** The branches of an `if` or a `match`, each against what the others gave. */
internal fun arms(e: ParsedExpr): Site = Site(e.loc, "Match case must have same type as other cases", flip = true)

/** The expression a branch's value is written as: a block's last, through parentheses. */
internal fun resultOf(e: ParsedExpr): ParsedExpr = when (e) {
    is ParsedDo -> resultOf(e.result)
    is ParsedParens -> resultOf(e.expr)
    else -> e
}

/**
 * A `match` arm whose body is [body], against the arms before it — or, [outside], against what the place the `match` is written in asks;
 * or against [others], where what it is set against is named otherwise (an annotation, the arms most of the others agree on), the arm then named [which].
 */
internal fun arm(body: ParsedExpr, outside: Boolean, others: String? = null, which: String = "this arm"): Site = Site(
    resultOf(body).loc, "Match case must have same type as other cases",
    ErrorContext.Branch(which, others ?: if (outside) "this `match` must give" else "the arms before it are",
        "every arm of a `match` gives the value of the whole `match`, so all its arms must be one type"),
    flip = true,
)

/** A branch [which] (`then`, `else`) of an `if` whose value is [body], against the other — or, [outside], against what the place the `if` is written in asks; or against [others], where that is named otherwise (an annotation). */
internal fun branch(body: ParsedExpr, which: String, outside: Boolean, others: String? = null): Site = Site(
    resultOf(body).loc, "Match case must have same type as other cases",
    ErrorContext.Branch("the `$which` branch", others ?: if (outside) "this `if` must give" else "the `then` branch is",
        "both branches of an `if` give the value of the whole `if`, so they must be one type"),
    flip = true,
)

internal fun guarded(g: ParsedExpr): Site = Site(
    g.loc, "Match guard must be Bool",
    right = VariantType(linkedMapOf(com.mezze.language.ast.BuiltinTypes.TRUE to null, com.mezze.language.ast.BuiltinTypes.FALSE to null)),
)

/** A pattern against what it is matched with, placed at the `match` it belongs to. */
internal fun Checker.matched(p: ParsedPattern, context: String): Site = Site(diag?.current?.loc ?: p.loc, context)

/** A value against its declaration's annotation: the value's type carries the constraints the annotation writes. */
internal fun Checker.annotated(d: ParsedLetDecl, inferred: MezzeType, written: MezzeType): Site {
    val value = s.prune(inferred)
    val left = if (value is FunctionType && written is FunctionType && written.abilityConstraints.isNotEmpty()) value.copy(abilityConstraints = written.abilityConstraints) else null
    // A destructuring `let` is named by what it binds.
    val name = if (d.isSimpleBinding) d.variableName else d.pattern.extractBindings().joinToString(", ", "{ ", " }")
    return Site(d.value.loc, "Type annotation on $name", ErrorContext.TypeAnnotation(bindingName = name), left = left)
}

/** [a] and [b] made equal, as [Store.unify] does; a diagnosis notes where and why, should they not be. */
internal inline fun Checker.meet(a: MezzeType, b: MezzeType, site: () -> Site) {
    val d = diag
    if (d == null) s.unify(a, b) else d.unify(a, b, site())
}

/** [value] passed where [demand] is asked, as [Store.into] does; a diagnosis notes where and why, should it not fit. */
internal inline fun Checker.meetInto(demand: MezzeType, value: MezzeType, site: () -> Site) {
    val d = diag
    if (d == null) s.into(demand, value) else d.into(demand, value, site())
}

/** [body] run; a diagnosis takes back what it bound should it fail, and notes [a] against [b] at [site]. */
internal inline fun Checker.trying(a: MezzeType, b: MezzeType, site: () -> Site, body: () -> Unit) {
    val d = diag
    if (d == null) { body(); return }
    val mark = s.mark()
    val woken = s.wokenCount
    try { body() } catch (x: TypeError) { val at = site(); val then = d.then(a, b, at); s.rollback(mark, woken); d.mismatch(a, b, at, x, then) }
}

/** The code a fault of each kind is reported with, where its raise site names none. */
private val CODES: Map<String, ErrorCode> = mapOf(
    "no-impl" to ErrorCode.V0402_ABILITY_NOT_SATISFIED, "no-method" to ErrorCode.T0206_METHOD_NOT_FOUND,
    "record-fields" to ErrorCode.T0205_FIELD_NOT_FOUND, "unknown-name" to ErrorCode.V0702_UNDEFINED_VARIABLE,
    "infinite" to ErrorCode.T0207_INFINITE_TYPE, "effects" to ErrorCode.T0210_ANNOTATION_VS_BODY_MISMATCH,
    "pinned-variable" to ErrorCode.T0210_ANNOTATION_VS_BODY_MISMATCH,
)
