package com.mezze.language.truffleir

import com.mezze.language.typedast.Hash

/**
 * A parameter that is only ever FIELD-READ becomes one parameter per field, and
 * the record its callers built stops existing.
 *
 * THE SHAPE, which is the ordinary functional loop:
 *
 *     let go = { st } ->
 *       if st.i <= 0 then st.acc
 *       else go { st = { i = st.i - 1, acc = st.acc + st.i } }
 *
 * The record is built, handed to the next iteration, and destructured there BY
 * THE SAME FUNCTION. Nothing else ever sees it, and yet one is allocated per
 * iteration: MEASURED on `bench/cases/recordcost` kernel 2 at 2 769 ps/iter
 * with 25 young collections, against 233 ps and 2 collections for the same loop
 * carrying `i` and `acc` positionally. Twelve times, for writing the state as a
 * record — which is how anybody writing in this style writes it.
 *
 * [RecordScalarizer] cannot reach it: that pass replaces a `let` whose VALUE is
 * a record, and here the record arrives as a PARAMETER. This is the same idea
 * one level out — expand the parameter, rewrite every caller to pass the fields
 * positionally.
 *
 * AND THEN THE LOOP QUALIFIES. With two parameters instead of one record, the
 * branch is a self tail call over positional arithmetic, which is what
 * `FusedLongTailLoop` — the tier that runs the whole loop in Java with no
 * per-iteration bytecode dispatch — matches on. The allocation going away is
 * most of the win; reaching that tier is the rest.
 *
 * WHY THIS ONE HAS TO SEE THE WHOLE PROGRAM. Changing a function's arity is
 * sound only if EVERY caller is rewritten with it, so a reference this pass
 * cannot classify must disqualify the candidate rather than be assumed
 * harmless. Four refusals carry that:
 *
 *  - **Lambdas only.** A lambda is reachable solely through its hash from
 *    inside this map; a top-level declaration may be invoked from OUTSIDE it —
 *    an entry point, or a `pub` function the runtime calls by name — where no
 *    rewrite can follow. `name == "lambda"` is the IR's own marker for an
 *    extracted lambda, set at the single place that extracts one.
 *  - **Every mention classified.** A hash can appear as a direct call's
 *    target, a closure's function, a global read, or a partial application.
 *    Only the first two are rewritable; anything else refuses.
 *  - **A closure of it only ever `let`-bound**, to a slot whose every read is
 *    the callee of a call this pass then rewrites. One bare use — passed on,
 *    returned, compared — and the arity is visible somewhere unrewritable.
 *  - **An exact field set at every call site.** A missing field has nowhere to
 *    come from; an extra one would have its value silently dropped.
 *
 * GENERALISED 2026-12-18, because the shape above is only half of how loops are
 * written. Two things used to be refused and are not any more:
 *
 *  - **A record carried ALONGSIDE other parameters** — `go { i, acc, r }`. The pass
 *    took only a function whose single parameter was the record. The record parameter
 *    is now expanded IN PLACE, the parameters after it move up, and every caller's
 *    argument list is spliced the same way.
 *  - **A LIVE spread** — `go { …, r = { ...r, a = i } }`, which leaves `b` to the
 *    spread. It was refused because "expanding would lose it"; but the field is not
 *    lost, it is exactly the value of the parameter that now holds it, so the self
 *    call passes that parameter through. This needs the field set to come from the
 *    CALL SITES rather than from the fields read, since a field that is only ever
 *    carried through a spread is never read.
 *
 * MEASURED on `bench/cases/recsplit`: `{ ...r, a = i }` carried through a loop cost
 * 3 214 ps an iteration against 427 for `{ a = i, b = r.b }`, the same update written
 * out — 7.5x for the spelling.
 *
 * ORDER IS PRESERVED: the fields are passed in the order they were WRITTEN at
 * the call site, which is the order the record evaluated them, so an effectful
 * field value still runs when it did.
 */
object ParamScalarizer {

    /** The name the compiler gives every extracted lambda. */
    private const val LAMBDA = "lambda"

    /** Separates a parameter's name from the field it stands for. Two
     *  underscores, because one is ordinary inside a Mezze identifier. */
    private const val FIELD_SEP = "__"

    private val SPREAD = com.mezze.language.ast.MagicParams.SPREAD_FIELD

    /**
     * [hash]'s parameter [paramName] — parameter number [paramIndex] of [paramCount] —
     * becomes one parameter per field of [fields], in place.
     */
    class Plan(
        val hash: Hash,
        val paramName: String,
        val fields: List<String>,
        val paramIndex: Int = 0,
        val paramCount: Int = 1,
    ) {
        /** The names the expanded parameter is replaced by. */
        fun paramNames(): List<String> = fields.map { paramName + FIELD_SEP + it }
        override fun equals(other: Any?): Boolean = other is Plan && other.hash == hash && other.paramName == paramName &&
            other.fields == fields && other.paramIndex == paramIndex && other.paramCount == paramCount
        override fun hashCode(): Int = (hash.hashCode() * 31 + fields.hashCode()) * 31 + paramIndex
    }

    /**
     * What a candidate's OWN body establishes: which parameter is a record that is only
     * field-read (or spread into its own self call), and the fields read off it. The
     * field SET is not here — it is decided from the call sites, by [plan].
     */
    class Shape(val paramName: String, val paramIndex: Int, val paramCount: Int, val fieldsRead: List<String>)

    /**
     * What the pass decided, for a build that will rerun it over only part of the
     * program: every candidate whose own body qualified ([shaped]) with the functions
     * that mention it, and the plans made.
     */
    class Report(val shaped: Map<Hash, List<Hash>>, val plans: Map<Hash, Plan>)

    /** The candidate's shape, when its own body qualifies. */
    fun shape(fn: FunctionIR): Shape? = shapeFor(fn)

    /** Every hash [fn]'s body names: what [Report.shaped]'s mentions are made of. */
    fun mentions(fn: FunctionIR): Set<Hash> = mentionsOf(null, mapOf(fn.hash to fn)).keys

    /** [h]'s plan, its own body qualifying with [shape], given every function that mentions it ([mentioning]), read from [functions]. */
    fun plan(h: Hash, shape: Shape, functions: Map<Hash, FunctionIR>, mentioning: List<Hash>): Plan? {
        val callee = functions[h] ?: return null
        val fields = fieldSet(h, shape, callee, functions, mentioning) ?: return null
        val plan = Plan(h, shape.paramName, fields, shape.paramIndex, shape.paramCount)
        return if (everyMentionIsRewritable(plan, callee, functions, mentioning)) plan else null
    }

    /** [fn] after the pass, given its own plan ([own], when it has one) and every function's ([plans], read by lookup). */
    fun applyTo(fn: FunctionIR, own: Plan?, plans: Map<Hash, Plan>): FunctionIR {
        val callee = if (own == null) fn else rewriteCallee(fn, own)
        val slotPlans = closureSlotPlans(callee.body, plans)
        val rewritten = rewriteCalls(callee.body, plans, slotPlans)
        return if (rewritten !== callee.body) callee.copy(body = rewritten) else callee
    }

    private fun rewriteCallee(fn: FunctionIR, plan: Plan): FunctionIR {
        val base = fn.captureSlots.size
        val paramSlot = base + plan.paramIndex
        val grow = plan.fields.size - 1
        val slotOf = HashMap<String, Int>(plan.fields.size)
        for ((i, f) in plan.fields.withIndex()) slotOf[f] = paramSlot + i
        // Its own self calls first, while the parameter slot is still known: that is
        // the only place a spread of the parameter can appear. A field the spread was
        // supplying is written as a field read of the parameter, which the next step
        // turns into a read of the parameter that now holds it.
        val selfCallsDone = rewriteSelfCalls(fn.body, plan, paramSlot)
        val lastParamSlot = base + plan.paramCount - 1
        val before = plan.paramIndex
        return fn.copy(
            paramSlots = fn.paramSlots.take(before) + plan.fields.map { SlotKind.OBJECT } + fn.paramSlots.drop(before + 1),
            paramNames = fn.paramNames.take(before) + plan.paramNames() + fn.paramNames.drop(before + 1),
            body = expandParamReads(selfCallsDone, paramSlot, slotOf, lastParamSlot, grow),
        )
    }

    fun scalarize(functions: Map<Hash, FunctionIR>, report: ((Report) -> Unit)? = null): Map<Hash, FunctionIR> {

        // The per-function shape test first; the whole-program reference check
        // only for what passes it, and only over the functions that mention the
        // candidate at all — one that never names it can carry no stray mention,
        // no mismatched call and no closure of it. Checking every function per
        // candidate made this pass quadratic: 421 ms of a 101-module program's
        // 1.2 s of lowering.
        val shaped = LinkedHashMap<Hash, Shape>()
        for ((h, fn) in functions) {
            shapeFor(fn)?.let { shaped[h] = it }
        }
        if (shaped.isEmpty()) { report?.invoke(Report(emptyMap(), emptyMap())); return functions }
        val mentionedBy = mentionsOf(shaped.keys, functions)
        val plans = HashMap<Hash, Plan>()
        for ((h, shape) in shaped) {
            plan(h, shape, functions, mentionedBy[h].orEmpty())?.let { plans[h] = it }
        }
        report?.invoke(Report(shaped.keys.associateWith { mentionedBy[it].orEmpty() }, plans))
        if (plans.isEmpty()) return functions

        val out = HashMap<Hash, FunctionIR>(functions.size)
        out.putAll(functions)

        // The callees: one parameter per field, field reads become reads of them.
        for (plan in plans.values) {
            out[plan.hash] = rewriteCallee(out.getValue(plan.hash), plan)
        }

        // The callers, after every callee is settled, so a function that is both
        // gets rewritten on both sides.
        for ((h, fn) in out.toList()) {
            val slotPlans = closureSlotPlans(fn.body, plans)
            val rewritten = rewriteCalls(fn.body, plans, slotPlans)
            if (rewritten !== fn.body) out[h] = fn.copy(body = rewritten)
        }
        return out
    }

    /**
     * A TOP-LEVEL function is a candidate too, when the program's roots are known.
     *
     * A lambda qualifies because nothing outside the program map can reach it. A
     * top-level `let` can be reached from outside BY NAME — but only through the
     * program's roots, and the user's rule is that the entry point is always declared
     * in Mezze.toml (`{} -> {} <*>`). So when a producer says what the roots are
     * ([ROOTS_PROPERTY], set by `mez build`; unknown for `mez dev`, the LSP and test
     * harnesses), every other top-level `let` function is treated exactly like a
     * lambda. That is sound for the same reason: [plan] still refuses a candidate with
     * any mention it cannot rewrite — taken as a value, read as a global, partially
     * applied.
     *
     * Only [FunctionIR.topLevelLet]: an impl member has a name too, and the runtime
     * dispatches to it by hash with a record, a caller no rewrite can follow.
     *
     * MEASURED 2026-12-19, `bench/cases/recsplit` row 5, a carried record updated with
     * a spread in a top-level loop: 3 303 ps an iteration, 421 with this — the same as
     * the identical loop written as a local lambda (row 13, 439).
     */
    private fun splittableTopLevel(fn: FunctionIR): Boolean {
        if (!fn.topLevelLet) return false
        val roots = closedWorldRoots() ?: return false
        if (fn.name in roots) return false
        // Asked only once the roots are known (build / dev), where the stdlib is loaded.
        return !frozenSource(fn.hash)
    }

    /** The process-wide name the typechecker's `LoweringFlags` reads the roots under;
     *  this module cannot see that class, so the name is repeated here and pinned
     *  equal by `ParamScalarizationTest`. */
    const val ROOTS_PROPERTY = "MEZZE_CLOSED_WORLD_ROOTS"

    /** Where the roots come from: set by `LoweringFlags` (typechecker) through this
     *  hook, or the environment. Null = unknown = nothing top-level is split. */
    @Volatile var rootsSource: () -> String? = { System.getenv(ROOTS_PROPERTY) }

    /**
     * A function whose body the runtime may take from ELSEWHERE by its hash — the precompiled
     * stdlib's. Splitting one rewrites this program's call sites to pass scalars while the
     * runtime still runs the precompiled body, which reads a record: B-26,
     * `http::is_success { resp = { status = 200, … } }` died with "Expected record for field
     * 'status', got: Long" in every built and `mez dev` app. Set by `LoweringFlags`.
     */
    @Volatile var frozenSource: (Hash) -> Boolean = { false }

    private fun closedWorldRoots(): Set<String>? =
        rootsSource()?.takeIf { it.isNotEmpty() }?.split(",")?.map { it.trim() }?.toSet()

    // ── candidate selection ──────────────────────────────────────────────────

    /** The candidate's record parameter and the fields read off it, when its own
     *  body qualifies; the whole-program check is [plan]. */
    private fun shapeFor(fn: FunctionIR): Shape? {
        if (fn.name != LAMBDA && !splittableTopLevel(fn)) return null
        if (fn.paramSlots.isEmpty()) return null
        // A local would have to be renumbered past the parameters gained; no
        // measured case needs it, so it refuses instead.
        if (fn.localSlots.isNotEmpty()) return null
        if (fn.paramNames.size != fn.paramSlots.size) return null
        val base = fn.captureSlots.size
        val count = fn.paramSlots.size
        // The FIRST parameter that qualifies. One record parameter per function: two
        // would need each other's slot shifts, and no measured case carries two.
        for (idx in 0 until count) {
            // Beside other parameters, only a parameter the lowering typed as an object
            // can be a record. A lone parameter keeps the original, kind-agnostic test.
            if (count > 1 && fn.paramSlots[idx] != SlotKind.OBJECT) continue
            val use = paramUse(fn.body, base + idx) ?: continue
            // A spread of the parameter is sound only as the argument, at this same
            // position, of the function's own self call: that is the one place the
            // rewrite knows how to supply what the spread was carrying.
            if (!spreadsOnlyInSelfCalls(fn, idx, count, use.spreads)) continue
            return Shape(fn.paramNames[idx], idx, count, use.fields)
        }
        return null
    }

    private fun spreadsOnlyInSelfCalls(fn: FunctionIR, idx: Int, count: Int, spreads: List<MakeRecordIR>): Boolean {
        if (spreads.isEmpty()) return true
        val allowed = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<NodeIR, Boolean>())
        forEachNode(fn.body) { node ->
            if (node is CallDirectIR && node.targetHash == fn.hash && node.args.size == count) {
                allowed.add(node.args[idx])
            }
        }
        return spreads.all { it in allowed }
    }

    /** For each of [targets], the functions whose body names it in any node —
     *  a call, a closure, a global read, a partial application. One walk. */
    private fun mentionsOf(targets: Set<Hash>?, functions: Map<Hash, FunctionIR>): Map<Hash, List<Hash>> {
        val out = HashMap<Hash, MutableList<Hash>>()
        val seen = HashSet<Hash>()
        for ((fh, fn) in functions) {
            seen.clear()
            forEachNode(fn.body) { node ->
                val named = when (node) {
                    is CallDirectIR -> node.targetHash
                    is MakeLambdaIR -> node.functionHash
                    is ReadGlobalByHashIR -> node.hash
                    is ReadGlobalFnByHashIR -> node.hash
                    is PartialApplyDirectIR -> node.targetHash
                    else -> null
                }
                if (named != null && (targets == null || named in targets) && seen.add(named)) {
                    out.getOrPut(named) { ArrayList() }.add(fh)
                }
            }
        }
        return out
    }

    /**
     * How the parameter at [slot] is used: the field names read off it, in
     * order of first appearance, and the records that SPREAD it.
     *
     * A spread is a bare use — the whole record, not a field — so it would
     * normally disqualify the parameter. It is collected instead; [shapeFor]
     * then requires every one to be the argument of the function's own self
     * call, and [fieldSet] that what it writes explicitly is among the fields
     * the parameter is proved to have:
     *
     *     go { st = { ...st, i = st.i - 1, acc = st.acc + st.i } }      a DEAD spread
     *     go { i = i - 1, acc = acc + r.a, r = { ...r, a = i } }         a LIVE one
     *
     * WHY THAT IS SOUND EVEN THOUGH THE ROW IS OPEN. The parameter's type here
     * is `{ i, acc, … }` — `closed=false`, so the TYPE permits more fields and
     * dropping the spread on the type's authority would be wrong. But this pass
     * requires every OTHER call site to pass a literal record with exactly one
     * field set F, and it checks every call site there is. So by induction over
     * them the parameter only ever holds a record with exactly F — the outer
     * calls supply F, and the self call supplies some of F explicitly plus this
     * spread of a value that already satisfied the same property. A field of F
     * the self call does not write is therefore exactly the field the parameter
     * already holds, and after expansion that is a parameter of its own. The
     * whole-program check closes the row by PROOF, which is stronger than what
     * the type says.
     *
     * Null means refuse.
     */
    private class ParamUse(val fields: List<String>, val spreads: List<MakeRecordIR>)

    private fun paramUse(body: NodeIR, slot: Int): ParamUse? {
        val found = LinkedHashSet<String>()
        val spreads = mutableListOf<MakeRecordIR>()
        var ok = true
        fun walk(node: NodeIR) {
            if (!ok) return
            if (node is ReadFieldIR) {
                val r = node.record
                if (r is ReadLocalIR && r.slot == slot) {
                    found.add(node.fieldName)
                    return
                }
            }
            if (node is MakeRecordIR) {
                var spreadsParam = false
                for (f in node.fields) {
                    val v = f.value
                    if (f.name == SPREAD && v is ReadLocalIR && v.slot == slot) {
                        spreadsParam = true
                    } else {
                        walk(v)
                    }
                }
                if (spreadsParam) spreads.add(node)
                return
            }
            if (node is ReadLocalIR && node.slot == slot) { ok = false; return }
            if (node is ReadArgIR && node.index == slot) { ok = false; return }
            if (node is MakeLambdaIR && node.captures.any { it.slot == slot }) { ok = false; return }
            node.transformChildren { child -> walk(child); child }
        }
        walk(body)
        if (!ok || found.isEmpty()) return null
        return ParamUse(found.toList(), spreads)
    }

    // ── the field set, from the call sites ───────────────────────────────────

    /**
     * The fields the parameter is proved to hold: the field names of the literal
     * record every call site OTHER than a spreading self call passes — the INTERSECTION
     * when sites differ (a site's inert extras are dropped; see [recordMatches]). The set
     * must contain every field read, and it must have at least
     * two fields (one is a record that exists to hold one value: still a win, but two
     * is where the measured cases are and where the shape is unambiguous).
     *
     * Ordered by first read, then by the order the first literal site wrote the rest —
     * which keeps the names an all-fields-read candidate always had.
     */
    private fun fieldSet(h: Hash, shape: Shape, callee: FunctionIR, functions: Map<Hash, FunctionIR>, mentioning: List<Hash>): List<String>? {
        var literal: List<String>? = null
        var ok = true
        fun site(rec: NodeIR?) {
            if (!ok) return
            val r = rec as? MakeRecordIR ?: run { ok = false; return }
            val names = r.fields.map { it.name }
            if (SPREAD in names) return                       // judged against F later
            if (names.size != names.toSet().size) { ok = false; return }
            val prior = literal
            // Sites that pass DIFFERENT field sets agree on their intersection (2026-12-22): the parameter
            // is only field-read and spread into its own self call ([shapeFor]), so a field no read names
            // is unobservable, and a site's extra fields are dropped — only when their values are inert,
            // which [recordMatches] checks for every site. `recsplit` k15, the k5 loop called with `{ a, b }`
            // and with `{ a, b, c }`: refused, 3 512 ps an iteration against 414 for one shape.
            if (prior == null) literal = names
            else literal = prior.filter { it in names }
        }
        for (fh in mentioning) {
            val fn = functions[fh] ?: return null
            forEachNode(fn.body) { node ->
                if (node is CallDirectIR && node.targetHash == h) site(paramArg(node.args, shape.paramIndex, shape.paramCount))
            }
            val slots = letBoundClosureSlots(fn.body, h) ?: return null
            if (slots.isNotEmpty()) {
                forEachNode(fn.body) { node ->
                    val c = calleeOf(node)
                    if (c is ReadLocalIR && c.slot in slots) site(indirectParamArg(node, shape.paramIndex, shape.paramCount))
                }
            }
        }
        val lit = literal
        if (!ok || lit == null) return null
        if (!lit.containsAll(shape.fieldsRead)) return null
        val fields = shape.fieldsRead + lit.filter { it !in shape.fieldsRead }
        if (fields.size < 2) return null
        return fields
    }

    // ── whole-program reference check ────────────────────────────────────────

    private fun everyMentionIsRewritable(
        plan: Plan,
        callee: FunctionIR,
        functions: Map<Hash, FunctionIR>,
        mentioning: List<Hash>,
    ): Boolean {
        val h = plan.hash
        val ownParamSlot = callee.captureSlots.size + plan.paramIndex
        for (fh in mentioning) {
            val fn = functions.getValue(fh)
            // Only the candidate's OWN body may carry a spread of its parameter.
            val spreadOk = if (fh == h) ownParamSlot else null
            if (!noStrayMention(fn.body, h)) return false
            if (!directCallsMatch(fn.body, plan, spreadOk)) return false
            val slots = letBoundClosureSlots(fn.body, h) ?: return false
            for (slot in slots) if (!slotOnlyCalled(fn.body, slot, plan, callee)) return false
        }
        return true
    }

    /** Slots a `let` binds to a closure of [h]; null when a closure of it
     *  appears anywhere other than as a `let`'s value. */
    private fun letBoundClosureSlots(body: NodeIR, h: Hash): List<Int>? {
        // Asked of every function for every candidate: made only for a body
        // that does bind a closure of [h], which almost none does.
        var letBound: MutableSet<NodeIR>? = null
        var slots: MutableList<Int>? = null
        forEachNode(body) { node ->
            if (node is BlockIR) {
                for (st in node.stmts) {
                    if (st is StmtIR.Let) {
                        val v = st.value
                        if (v is MakeLambdaIR && v.functionHash == h) {
                            (letBound ?: java.util.Collections.newSetFromMap(java.util.IdentityHashMap<NodeIR, Boolean>())
                                .also { letBound = it }).add(v)
                            (slots ?: mutableListOf<Int>().also { slots = it }).add(st.slot)
                        }
                    }
                }
            }
        }
        var ok = true
        forEachNode(body) { node ->
            if (node is MakeLambdaIR && node.functionHash == h && letBound?.contains(node) != true) ok = false
        }
        return if (ok) slots ?: emptyList() else null
    }

    /** Every read of [slot] is the callee of a call whose record argument
     *  matches the plan's fields exactly. */
    private fun slotOnlyCalled(
        body: NodeIR,
        slot: Int,
        plan: Plan,
        callee: FunctionIR,
    ): Boolean {
        val h = plan.hash
        var ok = true
        fun walk(node: NodeIR) {
            if (!ok) return
            val calleeExpr = calleeOf(node)
            if (calleeExpr is ReadLocalIR && calleeExpr.slot == slot) {
                if (!recordMatches(indirectParamArg(node, plan.paramIndex, plan.paramCount), plan.fields)) { ok = false; return }
                // Every argument is walked, not only the record: another argument may
                // itself read the slot, which is a bare use like any other.
                when (node) {
                    is CallIndirectScalarIR -> node.args.forEach { walk(it) }
                    is CallIndirectIR -> walk(node.arg)
                    else -> Unit
                }
                return
            }
            if (node is ReadLocalIR && node.slot == slot) { ok = false; return }
            if (node is MakeLambdaIR && node.captures.any { it.slot == slot }) {
                // THE SELF-REFERENTIAL CLOSURE, which every recursive local
                // lambda has: `let go = { … } ` stores a closure into a slot and
                // that closure captures THE SAME SLOT, so the function can call
                // itself through its own value. A capture reads the slot, so in
                // general one disqualifies the slot — but this capture is DEAD
                // whenever the self-calls are direct, and it is dead by
                // construction here: the slot has not been written yet when the
                // `MakeLambdaIR` is evaluated, which is why a recursive let's
                // self-call is emitted as a direct call in the first place.
                //
                // So it is allowed exactly when it is this candidate's own
                // closure AND the body never reads the capture index it occupies.
                // Anything else — a DIFFERENT lambda capturing the slot, or this
                // one actually reading the capture — still refuses.
                if (node.functionHash != h) { ok = false; return }
                val indices = node.captures.withIndex()
                    .filter { (_, c) -> c.slot == slot }
                    .map { (i, _) -> i }
                if (indices.any { readsCapture(callee.body, it) }) { ok = false; return }
                return
            }
            node.transformChildren { child -> walk(child); child }
        }
        walk(body)
        return ok
    }

    /** Whether a function's body reads capture [index]. Captures occupy frame
     *  slots `0 until captureCount`, so a local read of that slot is a capture
     *  read too. */
    private fun readsCapture(body: NodeIR, index: Int): Boolean {
        var found = false
        forEachNode(body) { node ->
            if (node is ReadCaptureIR && node.index == index) found = true
            if (node is ReadLocalIR && node.slot == index) found = true
            if (node is ReadArgIR && node.index == index) found = true
        }
        return found
    }

    private fun directCallsMatch(body: NodeIR, plan: Plan, spreadOfSlot: Int?): Boolean {
        var ok = true
        forEachNode(body) { node ->
            if (node is CallDirectIR && node.targetHash == plan.hash &&
                !recordMatches(paramArg(node.args, plan.paramIndex, plan.paramCount), plan.fields, spreadOfSlot)
            ) ok = false
        }
        return ok
    }

    private fun noStrayMention(body: NodeIR, h: Hash): Boolean {
        var ok = true
        forEachNode(body) { node ->
            when (node) {
                is ReadGlobalByHashIR -> if (node.hash == h) ok = false
                is ReadGlobalFnByHashIR -> if (node.hash == h) ok = false
                is PartialApplyDirectIR -> if (node.targetHash == h) ok = false
                else -> Unit
            }
        }
        return ok
    }

    // ── rewriting ────────────────────────────────────────────────────────────

    /**
     * In the callee: a field read of the parameter becomes a read of the parameter
     * that now holds that field, and every parameter AFTER it moves up by [grow]
     * slots — reads of it, and an inner lambda's capture of it. The function has no
     * locals ([shapeFor] refuses one that does), so parameters are the last slots
     * there are and nothing else needs renumbering.
     */
    private fun expandParamReads(node: NodeIR, paramSlot: Int, slotOf: Map<String, Int>, lastParamSlot: Int, grow: Int): NodeIR {
        if (node is ReadFieldIR) {
            val r = node.record
            if (r is ReadLocalIR && r.slot == paramSlot) {
                slotOf[node.fieldName]?.let { return ReadLocalIR(it, SlotKind.OBJECT, node.src) }
            }
        }
        if (grow > 0) {
            if (node is ReadLocalIR && node.slot > paramSlot && node.slot <= lastParamSlot) {
                return node.copy(slot = node.slot + grow)
            }
            if (node is ReadArgIR && node.index > paramSlot && node.index <= lastParamSlot) {
                return node.copy(index = node.index + grow)
            }
            if (node is MakeLambdaIR && node.captures.any { it.slot > paramSlot && it.slot <= lastParamSlot }) {
                return node.copy(captures = node.captures.map {
                    if (it.slot > paramSlot && it.slot <= lastParamSlot) it.copy(slot = it.slot + grow) else it
                })
            }
        }
        return node.transformChildren { expandParamReads(it, paramSlot, slotOf, lastParamSlot, grow) }
    }

    /** The candidate's own self calls: the record becomes positional arguments in
     *  place. A field written beside a spread is passed as written; a field the
     *  spread was supplying is passed as a field read of the parameter, which
     *  [expandParamReads] then turns into the parameter that holds it. */
    private fun rewriteSelfCalls(node: NodeIR, plan: Plan, paramSlot: Int): NodeIR {
        val n = node.transformChildren { rewriteSelfCalls(it, plan, paramSlot) }
        if (n is CallDirectIR && n.targetHash == plan.hash) {
            val rec = paramArg(n.args, plan.paramIndex, plan.paramCount) as? MakeRecordIR ?: return n
            if (!recordMatches(rec, plan.fields, paramSlot)) return n
            val byName = rec.fields.filter { it.name != SPREAD }.associate { it.name to it.value }
            val ordered = plan.fields.map { f ->
                byName[f] ?: ReadFieldIR(ReadLocalIR(paramSlot, SlotKind.OBJECT, rec.src), f, -1, rec.src)
            }
            return n.copy(args = splice(n.args, plan.paramIndex, ordered), isScalarABI = true)
        }
        return n
    }

    /** Slot → plan, for the closures this function binds.
     *
     *  A slot that binds closures of TWO planned functions is dropped rather
     *  than resolved to either: a call through it would then be rewritten for
     *  one arity while possibly reaching the other. `forceAllocLocal` mints a
     *  fresh slot per `let`, so this should not arise — which is exactly why it
     *  is worth refusing rather than assuming. */
    private fun closureSlotPlans(body: NodeIR, plans: Map<Hash, Plan>): Map<Int, Plan> {
        val found = HashMap<Int, Plan>()
        val ambiguous = HashSet<Int>()
        forEachNode(body) { node ->
            if (node is BlockIR) {
                for (st in node.stmts) {
                    if (st is StmtIR.Let) {
                        val v = st.value
                        if (v is MakeLambdaIR) {
                            val plan = plans[v.functionHash] ?: continue
                            val prior = found.put(st.slot, plan)
                            if (prior != null && prior.hash != plan.hash) ambiguous.add(st.slot)
                        }
                    }
                }
            }
        }
        for (slot in ambiguous) found.remove(slot)
        return found
    }

    /** In every caller: the record becomes positional arguments, in place. */
    private fun rewriteCalls(node: NodeIR, plans: Map<Hash, Plan>, slotPlans: Map<Int, Plan>): NodeIR {
        val n = node.transformChildren { rewriteCalls(it, plans, slotPlans) }
        if (n is CallDirectIR) {
            val plan = plans[n.targetHash] ?: return n
            val ordered = orderedArgs(paramArg(n.args, plan.paramIndex, plan.paramCount), plan) ?: return n
            return n.copy(args = splice(n.args, plan.paramIndex, ordered), isScalarABI = true)
        }
        if (n is CallIndirectScalarIR) {
            val callee = n.function
            if (callee !is ReadLocalIR) return n
            val plan = slotPlans[callee.slot] ?: return n
            val ordered = orderedArgs(paramArg(n.args, plan.paramIndex, plan.paramCount), plan) ?: return n
            val names = if (n.argFieldNames.size == plan.paramCount) splice(n.argFieldNames, plan.paramIndex, plan.paramNames())
                        else if (plan.paramCount == 1) plan.paramNames() else return n
            return n.copy(args = splice(n.args, plan.paramIndex, ordered), argFieldNames = names)
        }
        if (n is CallIndirectIR) {
            val callee = n.function
            if (callee !is ReadLocalIR) return n
            val plan = slotPlans[callee.slot] ?: return n
            // The record-ABI form is rewritten only for a lone parameter, as it always
            // was; a candidate with several parameters refuses it in [slotOnlyCalled].
            if (plan.paramCount != 1) return n
            val ordered = orderedArgs(n.arg, plan) ?: return n
            // C1: the rewrite keeps the callee's suspension verdict — dropping it here
            // silently lost every park inside `if cmp { … }` through a scalar call.
            return CallIndirectScalarIR(n.function, ordered, plan.paramNames(), n.isTailCall, n.src, maySuspend = n.maySuspend)
        }
        return n
    }

    private fun orderedArgs(arg: NodeIR?, plan: Plan): List<NodeIR>? {
        val rec = arg as? MakeRecordIR ?: return null
        if (!recordMatches(rec, plan.fields)) return null
        val byName = rec.fields.associate { it.name to it.value }
        return plan.fields.map { byName[it] ?: return null }
    }

    // ── shared helpers ───────────────────────────────────────────────────────

    private fun <T> splice(list: List<T>, at: Int, with: List<T>): List<T> = list.take(at) + with + list.drop(at + 1)

    /** The argument at the record parameter's position, when the call passes one
     *  argument per parameter; null (which refuses) when it does not. */
    private fun paramArg(args: List<NodeIR>, index: Int, count: Int): NodeIR? =
        if (args.size == count) args[index] else null

    private fun calleeOf(node: NodeIR): NodeIR? = when (node) {
        is CallIndirectScalarIR -> node.function
        is CallIndirectIR -> node.function
        else -> null
    }

    /** The record argument of a call through a closure slot. The record-ABI form
     *  carries it only for a lone parameter; beside others it refuses. */
    private fun indirectParamArg(node: NodeIR, index: Int, count: Int): NodeIR? = when (node) {
        is CallIndirectScalarIR -> paramArg(node.args, index, count)
        is CallIndirectIR -> if (count == 1) node.arg else null
        else -> null
    }

    /**
     * The argument record supplies exactly [fields] — or, with a permitted spread,
     * some of them.
     *
     * [spreadOfSlot], when given, permits ONE `__spread__` of that slot — the self
     * call in the candidate's own body, spreading the parameter it is about to
     * expand; the fields written beside it must then be AMONG [fields], and the rest
     * come from the parameter (see [paramUse]). Any other spread refuses, because its
     * source is a record this pass knows nothing about.
     */
    private fun recordMatches(node: NodeIR?, fields: List<String>, spreadOfSlot: Int? = null): Boolean {
        val rec = node as? MakeRecordIR ?: return false
        val names = rec.fields.map { it.name }
        if (names.size != names.toSet().size) return false
        var spreads = false
        for (f in rec.fields) {
            if (f.name != SPREAD) continue
            val v = f.value
            if (spreadOfSlot == null || v !is ReadLocalIR || v.slot != spreadOfSlot) return false
            spreads = true
        }
        val explicit = names.filter { it != SPREAD }.toSet()
        if (spreads) return fields.containsAll(explicit)
        if (!explicit.containsAll(fields)) return false
        // Fields beyond the plan's are dropped at the call — sound only if evaluating them did nothing.
        return rec.fields.all { it.name in fields || isInert(it.value) }
    }

    /** A value whose evaluation has no effect and cannot fail, so not evaluating it changes nothing. */
    private fun isInert(v: NodeIR): Boolean = when (v) {
        is LongLitIR, is DoubleLitIR, is BoolLitIR, is StringLitIR, is UnitLitIR, is CharLitIR, is FracLitIR,
        is ReadLocalIR, is ReadArgIR, is ReadCaptureIR -> true
        else -> false
    }

    // One walker per walk, handed to every node, not a closure made per node:
    // planning walks every function once per candidate, so a per-node closure
    // was a large share of what lowering a project allocated.
    private fun forEachNode(node: NodeIR, f: (NodeIR) -> Unit) {
        NodeWalk(f).invoke(node)
    }

    private class NodeWalk(private val f: (NodeIR) -> Unit) : (NodeIR) -> NodeIR {
        override fun invoke(node: NodeIR): NodeIR {
            f(node)
            node.transformChildren(this)
            return node
        }
    }
}
