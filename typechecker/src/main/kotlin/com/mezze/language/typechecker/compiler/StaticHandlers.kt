package com.mezze.language.typechecker.compiler

import com.mezze.language.ast.MezzeType
import com.mezze.language.typedast.*

/**
 * A PERFORM THAT NEEDS NO HANDLER INSTALLED.
 *
 *
 * `perform H in E.op { … }` installs H, performs one operation, and removes H.
 * Library code is full of it BY DESIGN — every method of a polyglot provider is
 * `perform Runtime in Polyglot.<op> …` so its user needs no enclosing perform —
 * and the install is the expensive half. MEASURED 2026-12-18:
 * `bench/cases/polyglot_python`, a `check` verb with the handler installed per
 * call 34 ns, the same operation under ONE outer handler 3 ns; `effectsurface` k5,
 * install per iteration, ~23 ns. A python attribute read is two such verbs.
 *
 * When everything the body can do is statically an operation of H's own effect,
 * the handler chain is never consulted for anything but H — so the operations
 * are compiled as DIRECT calls to H's operation functions and the install is not
 * emitted at all. The conditions are each there because breaking it would change
 * what a program does, not just how fast:
 *
 * - ONE handler, a declared impl with NO parameters, not scoped (no
 * initialize/finalize to run), and whose operations never mention `cont`
 * (so every operation simply returns to its perform);
 * - the perform FULLY discharges its body, eagerly, with nothing captured into
 * the result and no thunk — nothing outlives the handler's extent;
 * - the BODY is built only of operations of that effect, values, records,
 * sequences, variants, field reads, and calls to NAMED functions whose type
 * performs nothing (see [pureCallee]). Any other call, a lambda, a match, a
 * block — anything that could run code this function cannot see — refuses,
 * because that code might perform the effect dynamically and find no handler;
 * - each OPERATION's body is nothing but a native call over its own
 * parameters: it performs nothing, so "is the handler still installed while
 * its operation runs" has no observable answer;
 * - each perform's ARGUMENT TYPE holds no function and no type variable: a
 * function value passed to a native could be called back while the handler
 * was installed, and its effects would have reached it.
 *
 * `MEZZE_NO_STATIC_HANDLER=1` turns it off, for an A/B from one build.
 *
 * Kept out of `TypedASTCompiler` (which only asks the three questions below) so the
 * conditions can be read in one place.
 *
 * @param needsDictionary whether the function with this hash takes ability dictionaries
 */
internal class StaticHandlers(private val needsDictionary: (Hash) -> Boolean) {

    /** hash → declaration, for every performer this compile can see. */
    private var performers: Map<Hash, TypedPerformerDecl> = emptyMap()

    /**
     * Declare what this compile can see: its [own] performers and the precompiled
     * stdlib's. The stdlib's are NOT among the performers a compile is handed —
     * those are the ones it must lower, and the stdlib is already lowered — but they
     * are exactly the handlers library code buries (`perform Runtime in …`). Without
     * them every such site answered "declaration not visible" and nothing was elided
     * where it mattered: measured, `bench/cases/polyglot_python` was unchanged.
     */
    fun declare(own: List<TypedPerformerDecl>, modules: List<TypedModule> = emptyList()) {
        val stdlib = com.mezze.language.typechecker.PrecompiledStdlib.stdlibTypedModules
        if (stdlib !== stdlibSeen) {
            stdlibSeen = stdlib
            stdlibPerformers = stdlib.values.flatMap { it.performerDecls }.associateBy { it.hash }
            stdlibLets = stdlib.values.flatMap { it.decls }.filterIsInstance<TypedLetDecl>().associateBy { it.hash }
        }
        performers = stdlibPerformers + own.associateBy { it.hash }
        lets = stdlibLets + modules.flatMap { it.decls }.filterIsInstance<TypedLetDecl>().associateBy { it.hash }
    }

    private var stdlibSeen: Any? = null
    private var stdlibPerformers: Map<Hash, TypedPerformerDecl> = emptyMap()
    private var stdlibLets: Map<Hash, TypedLetDecl> = emptyMap()

    /** hash → declaration, for every top-level `let` this compile can see: where a
     *  called function's body is read to tell whether it is a WRAPPER (see [wrapped]). */
    private var lets: Map<Hash, TypedLetDecl> = emptyMap()

    /**
     * A WRAPPER: a named function whose whole body is ONE operation of the handler's
     * effect over its own parameters — `pub let monotonic = {} -> Time.monotonic {}`.
     * The stdlib gives every operation one, and it is the form users write:
     * `perform SystemTime in monotonic {}`. A call to it IS that operation, so it is
     * compiled as the operation and does not keep the install.
     *
     * Kept deliberately narrow, because the call is REPLACED and not just allowed: the
     * caller passes a record literal naming exactly the wrapper's parameters, each
     * with a plain value (so nothing is reordered or duplicated); the wrapper passes
     * each parameter at most once, as a field of the operation's argument, beside
     * plain literals; no dictionaries, no ability instantiation. Returns the operation
     * name and the argument the operation receives.
     */
    private fun wrapped(e: TypedCall, pd: TypedPerformerDecl): Pair<String, TypedRecord>? {
        val callee = e.function as? TypedVar ?: return null
        val hash = (callee.binding as? BindingRef.ByHash)?.hash ?: return null
        if (needsDictionary(hash) || e.instantiation?.abilityImpls?.isNotEmpty() == true) return null
        val lam = lets[hash]?.value as? TypedLambda ?: return null
        val op = lam.body as? TypedPerformOp ?: return null
        if (op.effectHash != pd.effectHash || !staticOperation(pd, op.operationName)) return null
        val opArg = op.arg as? TypedRecord ?: return null
        val given = (e.arg as? TypedRecord)?.entries?.map { it as? TypedRecordEntry.Field ?: return null } ?: return null
        if (given.any { !plainValue(it.value) }) return null
        val byName = given.associateBy { it.name }
        if (byName.size != given.size || byName.keys != lam.params.map { it.name }.toSet()) return null
        val used = HashSet<String>()
        val fields = opArg.entries.map { entry ->
            val f = entry as? TypedRecordEntry.Field ?: return null
            val v = f.value
            // A reference to one of the wrapper's own parameters. By NAME among the
            // parameters and not through a declaration, native or capture binding: a
            // parameter read is a Param or a Local depending on how the lambda was
            // lowered, and a body that is one record literal has nowhere to shadow one.
            val param = (v as? TypedVar)
                ?.takeIf { it.binding !is BindingRef.ByHash && it.binding !is BindingRef.Native && it.binding !is BindingRef.Capture }
                ?.name?.takeIf { n -> lam.params.any { it.name == n } }
            when {
                param != null -> if (!used.add(param)) return null else TypedRecordEntry.Field(f.name, byName.getValue(param).value, f.loc)
                v !is TypedVar && plainValue(v) -> f
                else -> return null
            }
        }
        val type = MezzeType.RecordType(fields.associate { it.name to it.value.type })
        if (!firstOrder(type)) return null
        return op.operationName to TypedRecord(fields, type, e.loc)
    }

    /** The operation function and argument for a call to a wrapper of an elided handler. */
    fun wrappedCall(e: TypedCall): Pair<Hash, TypedExpr>? {
        if (active.isEmpty()) return null
        val hash = ((e.function as? TypedVar)?.binding as? BindingRef.ByHash)?.hash ?: return null
        val effect = ((lets[hash]?.value as? TypedLambda)?.body as? TypedPerformOp)?.effectHash ?: return null
        val pd = active[effect] ?: return null
        val (op, arg) = wrapped(e, pd) ?: return null
        return (pd.operationHashes[op] ?: return null) to arg
    }

    /** effect hash → the performer whose install was elided, while its body compiles. */
    private var active: Map<Hash, TypedPerformerDecl> = emptyMap()

    /** The handler of [expr], when its install can be elided. */
    fun elidable(expr: TypedPerform): TypedPerformerDecl? {
        if (System.getenv("MEZZE_NO_STATIC_HANDLER") == "1") return null
        val why = refusal(expr)
        if (System.getenv("MEZZE_TRACE_STATIC_HANDLER") == "1") {
            val names = expr.handlers.joinToString { it.performerName }
            System.err.println("[static-handler] ${expr.loc.file}:${expr.loc.startLine} perform $names: ${why ?: "ELIDED"}")
        }
        return if (why == null) performers[expr.handlers.single().performerHash] else null
    }

    /** Why [expr]'s install must stay, or null when it can go. */
    private fun refusal(expr: TypedPerform): String? {
        val h = expr.handlers.singleOrNull() ?: return "more than one handler"
        if (h.params != null) return "the handler is given parameters"
        if (h.isScoped) return "the handler is scoped"
        if (h.contCapable) return "the handler's operations use cont"
        if (!expr.fullyDischarges) return "the perform does not fully discharge its body"
        if (expr.capturesIntoResult) return "the handler is captured into the result"
        if (expr.bodyIsThunk) return "the body is a thunk"
        val pd = performers[h.performerHash] ?: return "the handler's declaration is not visible to this compile"
        if (pd.params.isNotEmpty()) return "the handler declares parameters"
        if (pd.effectHash != h.effectHash) return "the handler's effect is not the one bound"
        return firstObstacle(expr.body, pd)
    }

    /** The first thing in a body that keeps the install, or null. */
    private fun firstObstacle(e: TypedExpr, pd: TypedPerformerDecl): String? {
        if (performsOnly(e, pd)) return null
        return when (e) {
            is TypedPerformOp -> when {
                e.effectHash != pd.effectHash -> "operation ${e.operationName} belongs to another effect"
                !staticOperation(pd, e.operationName) -> "operation ${e.operationName} is not a bare native call in ${pd.name}"
                !firstOrder(e.arg.type) -> "the argument of ${e.operationName} has type ${e.arg.type}, which holds a function or a type variable"
                else -> firstObstacle(e.arg, pd)
            }
            is TypedRecord -> e.entries.firstNotNullOfOrNull {
                when (it) {
                    is TypedRecordEntry.Field -> firstObstacle(it.value, pd)
                    is TypedRecordEntry.Spread -> firstObstacle(it.expr, pd)
                }
            }
            is TypedSeq -> e.elements.firstNotNullOfOrNull {
                when (it) {
                    is TypedSeqElement.Regular -> firstObstacle(it.expr, pd)
                    is TypedSeqElement.Spread -> firstObstacle(it.expr, pd)
                }
            }
            is TypedFieldAccess -> firstObstacle(e.record, pd)
            is TypedCall -> when {
                wrapped(e, pd) != null -> null
                !pureCallee(e.function) -> "the body calls ${(e.function as? TypedVar)?.name ?: "a function value"}, whose type is not known to perform nothing (${e.function.type})"
                !firstOrder(e.arg.type) -> "a call's argument has type ${e.arg.type}, which holds a function or a type variable"
                else -> firstObstacle(e.arg, pd)
            }
            is TypedVariantConstruct -> e.payload?.let { firstObstacle(it, pd) }
            else -> "the body contains a ${e::class.simpleName}"
        } ?: "the body contains a ${e::class.simpleName}"
    }

    /** Compile a body with [pd]'s operations resolved statically. */
    fun <T> within(pd: TypedPerformerDecl, compileBody: () -> T): T {
        val saved = active
        active = saved + (pd.effectHash to pd)
        try {
            return compileBody()
        } finally {
            active = saved
        }
    }

    /** The function to call for [expr], when its handler's install was elided. */
    fun operationHash(expr: TypedPerformOp): Hash? {
        val pd = active[expr.effectHash] ?: return null
        return pd.operationHashes[expr.operationName]
            ?: error("internal: static handler '${pd.name}' lost operation '${expr.operationName}'")
    }

    private fun performsOnly(e: TypedExpr, pd: TypedPerformerDecl): Boolean = when (e) {
        is TypedIntLit, is TypedNatLit, is TypedFloatLit, is TypedFracLit, is TypedBoolLit, is TypedCharLit -> true
        is TypedVar -> true
        is TypedStringLit -> e.parts.all { it !is TypedStringPart.Interpolation || performsOnly(it.expr, pd) }
        is TypedFieldAccess -> performsOnly(e.record, pd)
        is TypedRecord -> e.entries.all {
            when (it) {
                is TypedRecordEntry.Field -> performsOnly(it.value, pd)
                is TypedRecordEntry.Spread -> performsOnly(it.expr, pd)
            }
        }
        is TypedSeq -> e.elements.all {
            when (it) {
                is TypedSeqElement.Regular -> performsOnly(it.expr, pd)
                is TypedSeqElement.Spread -> performsOnly(it.expr, pd)
            }
        }
        is TypedVariantConstruct -> e.payload?.let { performsOnly(it, pd) } ?: true
        is TypedPerformOp ->
            e.effectHash == pd.effectHash && staticOperation(pd, e.operationName) &&
                firstOrder(e.arg.type) && performsOnly(e.arg, pd)
        is TypedCall -> wrapped(e, pd) != null ||
            (pureCallee(e.function) && firstOrder(e.arg.type) && performsOnly(e.arg, pd))
        else -> false
    }

    /**
     * A NAMED function whose type says it performs nothing: no effect row, or a closed
     * and empty one. Such a call cannot reach the handler — whatever it performs, it
     * handles itself — so it does not keep the install. An OPEN row (`<...>`, a
     * callback's effects) or any named effect refuses, and so does a callee that is
     * not a direct reference to a declaration or a native: a function VALUE is judged
     * where it was made, not here. This leans on the effect checker being right about
     * the row; the provider case that needs it is `seq::concat` building an argument
     * list (`mezze-python`'s `method`).
     */
    private fun pureCallee(f: TypedExpr): Boolean {
        if (f !is TypedVar || (f.binding !is BindingRef.ByHash && f.binding !is BindingRef.Native)) return false
        val row = (f.type as? MezzeType.FunctionType ?: return false).effects ?: return true
        return row.rowVar == null && row.effects.isEmpty() && row.effectInstances.isEmpty()
    }

    /** The operation exists, has a hash, needs no dictionary, and its body is one
     *  native call over its own parameters. */
    private fun staticOperation(pd: TypedPerformerDecl, op: String): Boolean {
        val opHash = pd.operationHashes[op] ?: return false
        if (needsDictionary(opHash)) return false
        val body = (pd.operations[op] as? TypedLambda)?.body as? TypedCall ?: return false
        val fn = body.function as? TypedVar ?: return false
        return fn.binding is BindingRef.Native && plainValue(body.arg)
    }

    private fun plainValue(e: TypedExpr): Boolean = when (e) {
        is TypedIntLit, is TypedNatLit, is TypedFloatLit, is TypedFracLit, is TypedBoolLit, is TypedCharLit -> true
        is TypedVar -> true
        is TypedStringLit -> e.parts.none { it is TypedStringPart.Interpolation }
        is TypedFieldAccess -> plainValue(e.record)
        is TypedRecord -> e.entries.all { it is TypedRecordEntry.Field && plainValue(it.value) }
        else -> false
    }

    /** No function and no unsolved variable anywhere the type shows its structure.
     *  A nominal type is taken as a value: what it wraps was typed where it was made. */
    private fun firstOrder(t: MezzeType): Boolean = when (t) {
        is MezzeType.FunctionType, is MezzeType.VarType -> false
        is MezzeType.RecordType -> t.rowVar == null && t.fields.values.all { firstOrder(it) }
        is MezzeType.TypeApplication -> t.args.all { firstOrder(it) }
        else -> true
    }
}
