package com.mezze.language.truffleir

import com.mezze.language.typedast.Hash

/**
 * #446 — canonicalize iter chains into [FusedChainIR].
 *
 * Runs post-`TrivialWrapperInliner`, pre-`DeadLetEliminator`. Rewrites
 * every fusable iter chain into a single canonical node so the BDSL
 * fusion peel matches ONE shape instead of ~16 permutations of
 * (call-form × wrapper-form × descriptor-inline-form × sink-kind).
 *
 * Refusal is silent: if a call doesn't match a recognized HOF shape,
 * the original node is returned reference-equal. The BDSL fallback
 * (ability-dispatch, generic seq-fold) then runs unchanged.
 *
 * Env gate: `MEZZE_CHAIN_CANONICALIZE=0` disables the pass entirely.
 * Default is off during phased landing; flipped on in Phase 5 once the
 * BDSL emit for FusedChainIR is in place.
 *
 * See docs/iter-canonicalizer-design.md for the full design.
 */
object ChainCanonicalizer {

    /**
     * Kill switch. Default ON since Phase 5. Escape hatch:
     * MEZZE_CHAIN_CANONICALIZE=0 disables the pass and forces callers to
     * rely on the throwing intercept in BytecodeCompiler.emitNode — no
     * FusedChainIR is produced, so the intercept is unreachable.
     *
     * THE ONLY ONE IN THIS FILE, deliberately. A kill switch exists to prove a
     * pass's effect by building the same program twice from one compiler, and
     * once that pass has a test which FAILS without it, the test does that job
     * permanently and in CI while the switch is exercised only when someone
     * remembers. What is left is a second code path nothing covers in its `off`
     * state — and `MEZZE_NATIVE_SIGS=0` shows how that rots: the stdlib snapshot
     * is precompiled with signatures on, so clearing it at user-build time does
     * not disable what it claims to.
     *
     * So the rule here is one switch per SUBSYSTEM, not per pass: this one turns
     * off everything in this file, which is what triage of a suspected
     * mis-fusion actually needs. `tryDistributeOverIf` and
     * `resolveSlotStageCall` had their own and no longer do; each is pinned by
     * tests verified to fail without it (ChainIfDistributionLoweringTest,
     * ChainSlotStageLoweringTest). Re-measuring a landed pass is a build of its
     * parent commit, not a flag.
     */
    private val ENABLED: Boolean = System.getenv("MEZZE_CHAIN_CANONICALIZE") != "0"

    /**
     * Coerce [node] to a [MakeLambdaIR] for chain-analysis purposes.
     * - Already a MakeLambdaIR → return directly.
     * - ReadGlobalFnByHashIR (named function reference, e.g. `double`) →
     *   synthesize a zero-capture MakeLambdaIR pointing at the same hash.
     *   The emitter's classifyUnaryLiteralLambda / classifyFolderBody will
     *   look through it to the function's body for shape classification,
     *   so no actual closure is created at runtime.
     */

    /**
     * This node IS [op], on a collection whose elements a chain can walk.
     *
     * Exactly what `NativeHofNames.isAnyElementCollection(name, op)` computed —
     * seq, iter, list, set, sorted_set or deque — read off the two decisions
     * the compiler carried instead of building and comparing six native names
     * per call. See [NativeOp].
     */
    /**
     * This node is a FOLD over something a fused chain can walk.
     *
     * Wider than [isElementOp] in two deliberate ways. `list` names its fold
     * `fold_left` where the others say `fold`, so the OP is either; and BYTES
     * folds here too although its elements are not boxed, so it is admitted
     * explicitly rather than through [CollectionKind.isElementCollection].
     *
     * MAP and SORTED_MAP are excluded by both: `map::fold`'s callback takes an
     * ENTRY, so it is not this shape.
     */
    /** The accumulator's field name in every stdlib fold callback: `{ acc, x }`,
     *  `{ acc, k, v }`. It is the callback record's ABI, not a lookup key. */
    private const val FOLD_ACC = "acc"

    private fun CallNativeIR.isFoldOp(): Boolean =
        (opKind == NativeOp.FOLD || opKind == NativeOp.FOLD_LEFT) &&
            (ownerKind?.isElementCollection == true || ownerKind == CollectionKind.BYTES)

    private fun CallNativeIR.isElementOp(op: NativeOp): Boolean =
        opKind == op && ownerKind?.isElementCollection == true

    private fun asMakeLambda(node: NodeIR?): MakeLambdaIR? = when (node) {
        is MakeLambdaIR -> node
        is ReadGlobalFnByHashIR -> MakeLambdaIR(node.hash, emptyList(), node.src)
        else -> null
    }

    /**
     * Gives a relocated lambda's captures somewhere to point in the caller.
     *
     * A `CaptureIR` names a frame SLOT, not a value, so moving a lambda into a
     * caller only works if every captured value lives in a slot THERE. When the
     * caller passed a literal — `go { k = 10, lim = 40 }` — it lives in no slot
     * at all, and refusing the move used to mean refusing the fusion with it:
     * a chain that SPANS the call (stages in the callee, sink in the caller)
     * then had an opaque source and ran element-at-a-time.
     *
     * So the value is bound to a fresh local and the capture points at that —
     * the let-binding form of inlining. Slots are appended after the
     * function's existing frame, which is laid out `[captures…, params…,
     * locals…]`, and the bindings are emitted immediately around the relocated
     * expression rather than hoisted to the function's entry, so an argument is
     * still evaluated exactly where and when it was.
     *
     * [mark] and [rollback] undo the allocations of a canonicalization attempt
     * that then fails, so a declined attempt leaves no unused slot behind.
     */
    private class FrameExtender(fn: FunctionIR) {
        private val baseSlot = fn.captureSlots.size + fn.paramSlots.size + fn.localSlots.size
        private val names = mutableListOf<String>()
        private val kinds = mutableListOf<SlotKind>()
        private val lets = mutableListOf<StmtIR.Let?>()

        val addedNames: List<String> get() = names
        val addedKinds: List<SlotKind> get() = kinds
        fun isEmpty(): Boolean = names.isEmpty()

        fun mark(): Int = names.size

        fun rollback(mark: Int) {
            while (names.size > mark) {
                names.removeAt(names.size - 1)
                kinds.removeAt(kinds.size - 1)
                lets.removeAt(lets.size - 1)
            }
        }

        /** The bindings created since [mark], to wrap that attempt's result. */
        fun letsSince(mark: Int): List<StmtIR> = lets.subList(mark, lets.size).filterNotNull()

        /** A fresh local with NO binding here — for a rewrite that writes its own `let` (trySpanAsTakeWhile). */
        fun reserve(kind: SlotKind, prefix: String): Int {
            val slot = baseSlot + names.size
            names.add("$prefix$slot")
            kinds.add(kind)
            lets.add(null)
            return slot
        }

        fun materialize(value: NodeIR, kind: SlotKind, src: SourceInfo): Int {
            val slot = baseSlot + names.size
            val name = "__fuse_cap$slot"
            names.add(name)
            kinds.add(kind)
            lets.add(StmtIR.Let(slot, kind, name, Hash.ZERO, value, src))
            return slot
        }
    }

    /**
     * True when [node] may be bound to a caller local by [FrameExtender].
     *
     * It must be safe to evaluate TWICE. A [FusedChainIR] keeps the original
     * call as its `fallback`, which the emitter uses when it cannot classify
     * the chain — and that call still contains this expression as an argument.
     * So a pure, cheap value is evaluated once in the binding and harmlessly
     * again on the fallback path, while a call or an allocation would run
     * twice. Refusing those is why this is a whitelist: a literal bound to a
     * local is the case that actually arises, since a value the caller already
     * holds in a slot needs no binding at all.
     */
    private fun isPureToMaterialize(node: NodeIR): Boolean = when (node) {
        is LongLitIR, is DoubleLitIR, is BoolLitIR, is StringLitIR,
        is UnitLitIR, is CharLitIR, is FracLitIR,
        is ReadGlobalByHashIR, is ReadGlobalFnByHashIR -> true
        is InlineBinaryOpIR -> isPureToMaterialize(node.left) && isPureToMaterialize(node.right)
        is MakeLambdaIR -> node.captures.isEmpty()
        else -> false
    }

    /**
     * Rewrite each function's body. Bodies that don't contain any
     * canonicalizable iter chain are returned unchanged (reference-equal),
     * preserving hash stability for the FunctionIR content-addressing.
     *
     * @param functions the current function-hash → FunctionIR map (post
     *                  inline, pre dead-let). Callers merge this into the
     *                  same slot in their pipeline.
     * @param stdlibSnapshot when compiling user code, this exposes stdlib
     *                      FunctionIRs so we can resolve callee hashes
     *                      (iter::fold etc.) that aren't in [functions].
     */
    /** Whether the classifier [canonicalize] builds counts [fn] as a known HOF. */
    fun isHof(fn: FunctionIR): Boolean = ChainHofClassifier.classifies(fn)

    fun canonicalize(
        functions: Map<Hash, FunctionIR>,
        stdlibSnapshot: Map<Hash, FunctionIR> = emptyMap(),
        /**
         * Whether any function of the program is a known HOF, when the maps are
         * [StageView]s — only some of the program, the rest read by lookup: the
         * classifier is then asked one callee at a time, and the maps are merged
         * as a view. Null: build both by walking the maps.
         */
        anyHof: Boolean? = null,
        /** Told the functions the classifier found by walking the maps. */
        onHofs: ((Collection<Hash>) -> Unit)? = null,
    ): Map<Hash, FunctionIR> {
        if (!ENABLED) return functions

        // Build the HOF classifier once, from both maps.
        val classifier = if (anyHof == null) ChainHofClassifier.build(functions, stdlibSnapshot)
                         else ChainHofClassifier.lazy(functions, stdlibSnapshot)
        if (anyHof == null) onHofs?.invoke(classifier.known())
        if (anyHof == false || (anyHof == null && classifier.isEmpty())) return functions

        // Merge both maps for function-body lookups (effect gate, etc.).
        val allFunctions = if (stdlibSnapshot.isEmpty()) functions
                           else if (anyHof != null) StageView(functions) { stdlibSnapshot[it] }
                           else HashMap<Hash, FunctionIR>(functions.size + stdlibSnapshot.size).also {
                               it.putAll(stdlibSnapshot); it.putAll(functions)
                           }

        val out = HashMap<Hash, FunctionIR>(functions.size)
        var anyChanged = false
        for ((hash, fn) in functions) {
            // One extender per function: a relocated capture may need a slot
            // in THIS function's frame, and the frame grows only here.
            val ext = FrameExtender(fn)
            val walked = rewrite(fn.body, classifier, allFunctions, ext)
            val newBody = if (BARE_STAGES) materializeBareStages(walked, classifier, allFunctions, ext) else walked
            if (newBody === fn.body && ext.isEmpty()) {
                out[hash] = fn
            } else {
                out[hash] = fn.copy(
                    body = newBody,
                    localSlots = if (ext.isEmpty()) fn.localSlots else fn.localSlots + ext.addedKinds,
                    localNames = if (ext.isEmpty()) fn.localNames else fn.localNames + ext.addedNames,
                )
                anyChanged = true
            }
        }
        return if (anyChanged) out else functions
    }

    /** `MEZZE_NO_BARE_STAGE_FUSE=1` turns [materializeBareStages] off (A/B, triage). */
    private val BARE_STAGES: Boolean = System.getenv("MEZZE_NO_BARE_STAGE_FUSE") == null

    /**
     * A SEQ `filter` / `map` WHOSE RESULT IS KEPT is a chain with a to-seq sink.
     *
     * Every chain needs a sink, and the walk above finds a chain only by starting from one — so a bare
     * `let lo = seq::filter { xs, p = { x } -> x < pivot }`, whose result is bound and recursed on, was never
     * a chain: it ran the record-ABI native filter, a non-inlined indirect call of the predicate per element
     * behind a boundary. `bench/cases/filtercap` (2026-12-22): kept 6 349-7 565 ps/elem against 739 for the
     * same filter ending in `seq::size` (fused into a count); `qsort_pure` calls it ~1M times.
     *
     * This runs AFTER the walk, top-down, so a stage some sink already absorbed is gone and what is left is
     * exactly the stages nothing consumes; chains the walk built are not entered. SEQ only: the sink's result
     * is a seq, which is what a seq stage returns (an iter stage returns an Iter, a list stage a List). The
     * original call stays as the fallback, so an emitter that cannot classify the chain runs it as before.
     */
    private fun materializeBareStages(
        node: NodeIR,
        classifier: ChainHofClassifier,
        allFunctions: Map<Hash, FunctionIR>,
        ext: FrameExtender,
    ): NodeIR {
        if (node is FusedChainIR) return node
        if (isBareSeqStage(node, classifier, allFunctions)) {
            val mark = ext.mark()
            val (stages, source) = peelSource(node, classifier, allFunctions, ext)
            val eff = if (stages.isEmpty()) null else promoteOpaqueSource(source, CollectionKind.SEQ, true)
            val candidate = eff?.let { FusedChainIR(it, stages, SinkIR.ToSeq, node.src) }
            if (candidate != null && isEffectSafe(candidate, allFunctions)) {
                val fused = candidate.copy(fallback = node)
                val lets = ext.letsSince(mark)
                return if (lets.isEmpty()) fused else BlockIR(lets, fused, fused.src)
            }
            ext.rollback(mark)
        }
        return recurseChildren(node) { materializeBareStages(it, classifier, allFunctions, ext) }
    }

    private fun isBareSeqStage(
        node: NodeIR,
        classifier: ChainHofClassifier,
        allFunctions: Map<Hash, FunctionIR>,
    ): Boolean {
        val native = when (node) {
            is CallNativeIR -> node
            is CallDirectIR -> {
                val kind = classifier.lookup(node.targetHash)?.kind
                if (kind != ChainHofClassifier.HofKind.FILTER && kind != ChainHofClassifier.HofKind.MAP) return false
                allFunctions[node.targetHash]?.body as? CallNativeIR ?: return false
            }
            else -> return false
        }
        return !native.isScalarABI && native.ownerKind == CollectionKind.SEQ &&
            (native.isElementOp(NativeOp.FILTER) || native.isElementOp(NativeOp.MAP))
    }

    /**
     * Bottom-up rewrite: recurse into children first, then try to
     * canonicalize this node. Ensures nested iter chains (e.g. a chain
     * whose source is itself a chain) get inner-first canonicalization —
     * but the peel operates on the OUTER call's args, so the inner form
     * matters only if it produces a canonical shape we can then peel
     * through. Today we only recognize the flat 4-layer chain; nested
     * iter-of-iter is out of scope for MVP.
     */
    private fun rewrite(
        node: NodeIR,
        classifier: ChainHofClassifier,
        allFunctions: Map<Hash, FunctionIR>,
        ext: FrameExtender,
        lambdas: Map<Int, MakeLambdaIR> = emptyMap(),
    ): NodeIR {
        // A STAGE WRITTEN AS A LOCAL HELPER. `peelSource` walks expressions and
        // cannot follow a call through a frame slot, so a stage parameterised by
        // a value from the enclosing scope —
        //
        //     let scaled = { xs } -> iter::map { it = xs, f = { x } -> x * factor }
        //     iter::fold { it = iter::filter { it = scaled { xs = … }, … }, … }
        //
        // left the source un-typable and the pipeline ran element-at-a-time.
        // `MEZZE_TRACE_FUSION` names it exactly: `native=__native_iter_fold
        // source=CallIndirectScalarIR:through-a-slot`. `bench/cases/dotprobe` k3
        // measured 49 280 ps/elem against the fused 152.
        //
        // Everything needed is at the call site: the binding names the target
        // AND the capture mapping in one node, and the callee frame is
        // `[captures…, params…, locals…]`, so the body can be substituted in
        // with its slots rewritten to mean the same thing here. Resolving it
        // BEFORE the walk below means the chain machinery sees an ordinary
        // expression and needs no new cases.
        val scope = if (node is BlockIR) lambdas + lambdaLets(node) else lambdas
        val opened = if (scope.isEmpty()) node
                     else resolveSlotStageCall(node, scope, allFunctions) ?: node
        // Recurse first — child nodes may contain iter chains too.
        val descended = recurseChildren(opened) { child ->
            rewrite(child, classifier, allFunctions, ext, scope)
        }
        // Try to canonicalize this node itself (only CallDirectIRs can
        // become FusedChainIRs).
        mapValuesAsMappedCopy(descended, allFunctions)?.let { return it }
        seqPairScan(descended, allFunctions)?.let { return it }
        val mark = ext.mark()
        val result = tryCanonicalize(descended, classifier, allFunctions, ext)
        if (result == null) {
            // The attempt may have allocated slots for captures it then could
            // not use. Give them back rather than growing the frame for a
            // fusion that did not happen.
            ext.rollback(mark)
            // A CHAIN WHOSE SOURCE IS A CONDITIONAL distributes over the
            // branches. `peelSource` has no case for an `IfIR`, so a helper
            // that chooses between two pipelines left the source Opaque and
            // the caller's whole chain ran element-at-a-time —
            // `bench/cases/dotprobe` k4, 43 416 ps/elem against the fused
            // 152, i.e. 286x. Distributing is sound because the branches are
            // MUTUALLY EXCLUSIVE: putting the operation in both duplicates
            // the IR and not the work, since exactly one branch runs. Each
            // branch is then an ordinary chain, so the result goes back
            // through this walk to be fused.
            val distributed = tryDistributeOverIf(descended, allFunctions)
            if (distributed != null) return rewrite(distributed, classifier, allFunctions, ext, scope)
            // A FOLD OVER A CHAIN IS TWO FOLDS. `iter::chain` has no `StageIR`
            // and cannot get one cheaply — a stage sees one element at a time
            // and a chain is two sources — so a chain anywhere in a pipeline
            // left it unfused: 13 777 ps/elem against 72 for `sum`, 190x. But a
            // LEFT fold needs no stage at all, because folding `a ++ b` is
            // folding `b` from where folding `a` finished. Rewritten, both
            // halves are ordinary chains and this walk fuses each.
            val sequenced = trySequenceChainFold(descended)
            if (sequenced != null) return rewrite(sequenced, classifier, allFunctions, ext, scope)
            val spanned = trySpanAsTakeWhile(descended, ext)
            if (spanned != null) return rewrite(spanned, classifier, allFunctions, ext, scope)
            return descended
        }
        // Preserve the original node as fallback. FusedChainIR replaces
        // the original IR — if the BDSL emitter can't classify the fused
        // chain (complex fold body, un-classifiable predicate, etc.), it
        // falls back to emitting this node instead of crashing.
        val fused = result.copy(fallback = descended)
        // Bind anything this attempt had to materialise, right here: the
        // captures point at these slots, so the bindings must run before the
        // chain and must not be lifted out of a branch that may not be taken.
        val lets = ext.letsSince(mark)
        return if (lets.isEmpty()) fused else BlockIR(lets, fused, fused.src)
    }

    /** Slots this block binds, exactly once, to a lambda. A slot bound twice is
     *  not a known target and is left alone. */
    private fun lambdaLets(block: BlockIR): Map<Int, MakeLambdaIR> {
        val out = HashMap<Int, MakeLambdaIR>()
        val twice = HashSet<Int>()
        for (st in block.stmts) {
            if (st !is StmtIR.Let) continue
            if (!twice.add(st.slot)) { out.remove(st.slot); continue }
            (st.value as? MakeLambdaIR)?.let { out[st.slot] = it }
        }
        return out
    }

    /**
     * A call through a slot holding a known lambda, with the callee's body
     * substituted in. Null when the shape does not match or the body cannot be
     * expressed here.
     *
     * Only a callee whose body is a chain STAGE is inlined, so this cannot
     * inline arbitrary helpers — the set of things it relocates is the set the
     * fuser can consume, and moving one can only turn a refusal into a fusion.
     */
    private fun resolveSlotStageCall(
        node: NodeIR,
        lambdas: Map<Int, MakeLambdaIR>,
        fns: Map<Hash, FunctionIR>,
    ): NodeIR? {
        val slot: Int
        val args: List<NodeIR>
        val names: List<String>
        when (node) {
            is CallIndirectScalarIR -> {
                if (node.isTailCall) return null
                slot = (node.function as? ReadLocalIR)?.slot ?: return null
                args = node.args; names = node.argFieldNames
            }
            is CallIndirectIR -> {
                if (node.isTailCall) return null
                slot = (node.function as? ReadLocalIR)?.slot ?: return null
                val rec = node.arg as? MakeRecordIR ?: return null
                args = rec.fields.map { it.value }; names = rec.fields.map { it.name }
            }
            else -> return null
        }
        val lambda = lambdas[slot] ?: return null
        val target = fns[lambda.functionHash] ?: return null
        if (target.localSlots.isNotEmpty()) return null
        if (target.captureSlots.size != lambda.captures.size) return null
        val captureCount = target.captureSlots.size
        val paramCount = target.paramSlots.size
        if (args.size != paramCount || names.size != paramCount) return null
        if (!isChainExpr(target.body) && !isStageCallFunction(target.body, fns)) return null

        val byName = names.zip(args).toMap()
        val argForParam = HashMap<Int, NodeIR>(paramCount)
        for (i in 0 until paramCount) {
            val pname = target.paramNames.getOrNull(i) ?: return null
            argForParam[captureCount + i] = byName[pname] ?: return null
        }
        return remapCalleeBody(target.body, captureCount, paramCount, argForParam, lambda.captures)
    }

    /** A direct call to a stdlib chain op — the shape a stage takes when the
     *  enclosing function was not monomorphised. */
    private fun isStageCallFunction(body: NodeIR, fns: Map<Hash, FunctionIR>): Boolean {
        if (body !is CallDirectIR) return false
        var hash = body.targetHash
        for (hop in 0..2) {
            val b = fns[hash]?.body ?: return false
            if (isChainExpr(b)) return true
            hash = (b as? CallDirectIR)?.targetHash ?: return false
        }
        return false
    }

    /**
     * Rewrite one expression from a callee's body so it means the same thing
     * here. Null when it cannot be expressed.
     *
     *  - `ReadCaptureIR(i)` becomes a read of the caller slot capture `i` was
     *    taken from.
     *  - a PARAM slot read becomes the argument passed for it.
     *  - a nested `MakeLambdaIR`'s `CaptureIR(slot=j)` is repointed: a callee
     *    capture to the caller slot behind it, a callee param to the slot the
     *    argument reads. An argument that is not a slot read has nowhere for a
     *    capture to point, and refuses.
     *  - a callee LOCAL refuses: there is no value for it here.
     */
    private fun remapCalleeBody(
        node: NodeIR,
        captureCount: Int,
        paramCount: Int,
        argForParam: Map<Int, NodeIR>,
        captures: List<CaptureIR>,
    ): NodeIR? = when (node) {
        is ReadCaptureIR -> captures.getOrNull(node.index)
            ?.let { ReadLocalIR(it.slot, it.kind, node.src, null) }
        is ReadLocalIR -> argForParam[node.slot]
            ?: if (node.slot < captureCount) {
                captures.getOrNull(node.slot)?.let { ReadLocalIR(it.slot, it.kind, node.src, null) }
            } else null
        is MakeLambdaIR -> {
            val moved = ArrayList<CaptureIR>(node.captures.size)
            var ok = true
            for (cap in node.captures) {
                val j = cap.slot
                if (j < captureCount) {
                    val outer = captures.getOrNull(j)
                    if (outer == null) { ok = false; break }
                    moved.add(CaptureIR(outer.slot, cap.kind))
                } else if (j < captureCount + paramCount) {
                    val arg = argForParam[j] as? ReadLocalIR
                    if (arg == null) { ok = false; break }
                    moved.add(CaptureIR(arg.slot, cap.kind))
                } else { ok = false; break }
            }
            if (ok) node.copy(captures = moved) else null
        }
        else -> {
            var failed = false
            val out = node.transformChildren { child ->
                if (failed) child else {
                    val r = remapCalleeBody(child, captureCount, paramCount, argForParam, captures)
                    if (r == null) { failed = true; child } else r
                }
            }
            if (failed) null else out
        }
    }

    /**
     * `op { src = if c then A else B, …rest }`
     *   ->  `if c then op { src = A, …rest } else op { src = B, …rest }`
     *
     * Also accepts a source that is a CALL to a capture-free, local-free
     * function whose body is that `if`, substituting the call's arguments into
     * the condition and both branches — which is the shape a helper like
     *
     *     let stages = { xs, on } ->
     *       if on then xs.map{…}.filter{…} else xs
     *
     * produces. That helper is not inlined, because `xs` is read in both
     * branches and the inliner will not duplicate a non-cheap argument; and
     * the cross-function peek refuses it because its body is not a single call.
     * So it reached `peelSource` as an opaque call and nothing fused.
     *
     * WHAT MAY BE DUPLICATED. Every argument is substituted into the condition
     * and into BOTH branches, so each must be something that costs nothing to
     * evaluate more than once: a literal, a slot read, or a lazy chain stage
     * such as `iter::range` / `iter::map`, which builds a descriptor and runs
     * nothing. Anything else refuses — a source that performs, allocates
     * eagerly or calls into unknown code must not be duplicated even across
     * exclusive branches, because the condition may read it too.
     *
     * Returns null unless at least one branch is a chain expression: without
     * that there is no fusion to win and this would only grow the IR.
     */
    private fun tryDistributeOverIf(
        node: NodeIR,
        allFunctions: Map<Hash, FunctionIR>,
    ): NodeIR? {
        if (node !is CallNativeIR || node.isScalarABI) return null
        val record = node.arg as? MakeRecordIR ?: return null
        val srcField = NativeHofNames.srcFieldFor(node.ownerKind)
        val srcIdx = record.fields.indexOfFirst { it.name == srcField }
        if (srcIdx < 0) return null

        val branching = asBranchingSource(record.fields[srcIdx].value, allFunctions) ?: return null
        if (!isChainExpr(branching.thenBr) && !isChainExpr(branching.elseBr)) return null

        fun withSource(branch: NodeIR): NodeIR {
            val fields = record.fields.toMutableList()
            fields[srcIdx] = fields[srcIdx].copy(value = branch)
            return node.copy(arg = MakeRecordIR(fields, record.src))
        }
        return IfIR(branching.cond, withSource(branching.thenBr), withSource(branching.elseBr), node.src)
    }

    /** An `if` over two sources, written directly or reached through a call. */
    private class BranchingSource(val cond: NodeIR, val thenBr: NodeIR, val elseBr: NodeIR)

    private fun asBranchingSource(
        src: NodeIR,
        allFunctions: Map<Hash, FunctionIR>,
    ): BranchingSource? {
        if (src is IfIR) return BranchingSource(src.cond, src.thenBr, src.elseBr)
        if (src !is CallDirectIR) return null
        val target = allFunctions[src.targetHash] ?: return null
        if (target.captureSlots.isNotEmpty()) return null
        val body = target.body as? IfIR ?: return null
        val paramCount = target.paramSlots.size
        if (readsNonParamSlot(body, paramCount)) return null
        val args = argSlotValues(src, target, paramCount) ?: return null
        // Each argument lands in the condition and in both branches.
        if (args.values.any { !isSafeToDuplicateAcrossBranches(it) }) return null
        return BranchingSource(
            substituteSlots(body.cond, args),
            substituteSlots(body.thenBr, args),
            substituteSlots(body.elseBr, args),
        )
    }

    /** Costs nothing to evaluate more than once. A lazy chain stage qualifies:
     *  it builds a descriptor, and the elements are walked at the sink. */
    private fun isSafeToDuplicateAcrossBranches(node: NodeIR): Boolean = when (node) {
        is LongLitIR, is DoubleLitIR, is BoolLitIR, is StringLitIR,
        is UnitLitIR, is CharLitIR, is FracLitIR -> true
        is ReadLocalIR, is ReadCaptureIR, is ReadArgIR -> true
        is ReadFieldIR -> isSafeToDuplicateAcrossBranches(node.record)
        is InlineBinaryOpIR ->
            isSafeToDuplicateAcrossBranches(node.left) && isSafeToDuplicateAcrossBranches(node.right)
        else -> isChainExpr(node)
    }

    /** A lazy source or stage the fuser itself consumes. */
    private fun isChainExpr(node: NodeIR): Boolean {
        if (node !is CallNativeIR) return false
        return node.isElementOpIn(CHAIN_SHAPES)
    }


    /** This node is [op] on a seq or an iter — what `isSeqOrIter(name, op)`
     *  spelled out. */
    private fun CallNativeIR.isSeqOrIterOp(op: NativeOp): Boolean =
        opKind == op && (ownerKind == CollectionKind.SEQ || ownerKind == CollectionKind.ITER)

    /** This node is one of [ops], on a collection whose elements a chain can
     *  walk — the set form of [isElementOp]. */
    private fun CallNativeIR.isElementOpIn(ops: Set<NativeOp>): Boolean =
        opKind in ops && ownerKind?.isElementCollection == true

    private val CHAIN_SHAPES: Set<NativeOp> = setOf(
        NativeOp.MAP,
        NativeOp.FILTER,
        NativeOp.TAKE,
        NativeOp.DROP,
        NativeOp.TAKE_WHILE,
        NativeOp.DROP_WHILE,
        NativeOp.ENUMERATE,
        NativeOp.RANGE,
        NativeOp.FROM_SEQ,
        NativeOp.FROM_LIST,
    )

    /** Replace `ReadLocalIR(slot)` for every slot the map names. */
    private fun substituteSlots(node: NodeIR, args: Map<Int, NodeIR>): NodeIR {
        if (node is ReadLocalIR) args[node.slot]?.let { return it }
        return node.transformChildren { substituteSlots(it, args) }
    }

    /**
     * Attempt to rewrite [node] into an [FusedChainIR]. Returns null if
     * the shape isn't recognized — caller keeps the original node.
     */
    private fun tryCanonicalize(
        node: NodeIR,
        classifier: ChainHofClassifier,
        allFunctions: Map<Hash, FunctionIR>,
        ext: FrameExtender,
    ): FusedChainIR? {
        // A bare SUM over any element collection — the desugared body of
        // `seq::sum`, `iter::sum` and the four others. Rewrite to FusedChainIR
        // with a Sum sink so the BDSL emit can drive BuiltinSumLongSeq /
        // BuiltinSumRangeLong through the canonical path.
        if (node is CallNativeIR
            && node.isElementOp(NativeOp.SUM)
            && !node.isScalarABI) {
            val mr = node.arg as? MakeRecordIR ?: return null
            if (mr.fields.size != 1) return null
            val fld = mr.fields[0]
            if (fld.name !in NativeHofNames.SRC_FIELDS) return null
            val (stages, source) = peelSource(fld.value, classifier, allFunctions, ext)
            // seq_sum: we know the source is a Seq — promote Opaque → RawSeq.
            // list_sum: source is a List — promote Opaque → RawList.
            //   BUT only when there are stages to fuse — bare list::sum is
            //   faster as a native call (direct cons-cell walk) than via
            //   ListToLongSeq + FLP (O(n) array copy overhead).
            // set/sorted_set/deque: promote Opaque → to_seq → RawSeq.
            //   Same as list: only fuse when there are stages to benefit from.
            // iter_sum: source could be any collection — must reject Opaque.
            val effectiveSource = when {
                source is SourceIR.Opaque && node.ownerKind == CollectionKind.SEQ ->
                    SourceIR.RawSeq(source.expr)
                source is SourceIR.Opaque && node.ownerKind == CollectionKind.LIST ->
                    if (stages.isNotEmpty()) SourceIR.RawList(source.expr) else return null
                source is SourceIR.Opaque && (node.ownerKind == CollectionKind.SET
                        || node.ownerKind == CollectionKind.SORTED_SET
                        || node.ownerKind == CollectionKind.DEQUE) ->
                    if (stages.isNotEmpty()) promoteOpaqueSource(source, node.ownerKind, true) ?: return null else return null
                source is SourceIR.Opaque -> return null
                else -> source
            }
            val candidate = FusedChainIR(effectiveSource, stages, SinkIR.Sum, node.src)
            return if (isEffectSafe(candidate, allFunctions)) candidate else null
        }
        // __native_{seq,iter,list,set,sorted_set,deque}_for_each
        if (node is CallNativeIR
            && node.isElementOp(NativeOp.FOR_EACH)
            && !node.isScalarABI) {
            val mr = node.arg as? MakeRecordIR ?: return null
            val srcField = NativeHofNames.srcFieldFor(node.ownerKind)
            var src: NodeIR? = null; var f: NodeIR? = null
            for (fld in mr.fields) when (fld.name) {
                srcField -> src = fld.value
                "f"  -> f  = fld.value
            }
            val srcInner = src ?: return null
            val fLambda = asMakeLambda(f) ?: return null
            // Captures OK — emit-side handles them via capture slot remap.
            val (stages, source) = peelSource(srcInner, classifier, allFunctions, ext)
            val effectiveSource = promoteOpaqueSource(source, node.ownerKind, stages.isNotEmpty()) ?: return null
            val candidate = FusedChainIR(effectiveSource, stages, SinkIR.ForEach(fLambda), node.src)
            return if (isEffectSafe(candidate, allFunctions)) candidate else null
        }
        // A FOLD over anything a chain can walk. `list` spells it `fold_left`,
        // which is why the op set has both and the SPELLING is not asked: the
        // decision is "a fold over elements", and it reads the same whichever
        // name the stdlib gave it.
        if (node is CallNativeIR) tryMapFold(node, allFunctions)?.let { return it }
        if (node is CallNativeIR) tryMapCount(node, allFunctions)?.let { return it }
        if (node is CallNativeIR
            && node.isFoldOp()
            && !node.isScalarABI) {
            val mr = node.arg as? MakeRecordIR ?: return null
            val srcField = NativeHofNames.srcFieldFor(node.ownerKind)
            var src: NodeIR? = null; var init: NodeIR? = null; var f: NodeIR? = null
            for (fld in mr.fields) when (fld.name) {
                srcField -> src = fld.value
                "init" -> init = fld.value
                "f" -> f = fld.value
            }
            val srcInner = src ?: return null
            val initExpr = init ?: return null
            val fLambda = asMakeLambda(f) ?: return null
            if (!isFoldLambdaEmittable(fLambda, allFunctions)) return null
            val (stages, source) = peelSource(srcInner, classifier, allFunctions, ext)
            if (stages.isNotEmpty() && !isFoldLambdaInline(fLambda, allFunctions)) return null
            val effectiveSource = promoteOpaqueSource(source, node.ownerKind,
                stages.isNotEmpty() || promotesBareFold(node.ownerKind)) ?: return null
            val candidate = FusedChainIR(effectiveSource, stages, SinkIR.Fold(initExpr, fLambda), node.src)
            return if (isEffectSafe(candidate, allFunctions)) candidate else null
        }
        // __native_{iter,seq}_{count,any,all,find,reduce,to_seq,to_list}
        if (node is CallNativeIR && !node.isScalarABI) {
            val result = tryCanonicalizeNativeSink(node, classifier, allFunctions, ext)
            if (result != null) return result
        }
        // Peek through CallDirect to mono wrappers whose body is a native
        // call (e.g., mono iter::count / seq::fold with a baked-in lambda).
        // The TrivialWrapperInliner can't inline these because `countParamReads`
        // rejects MakeLambdaIR in the wrapper body. But we can still fuse them
        // by manually substituting the call args into the native body and routing
        // through the native-sink path AND the fold/sum/for_each handlers.
        if (node is CallDirectIR) {
            val peeked = peekThroughMonoWrapper(node, allFunctions, ext)
            if (peeked != null) {
                // Try native-sink handlers first (count, any, all, find, etc.)
                val sinkResult = tryCanonicalizeNativeSink(peeked, classifier, allFunctions, ext)
                if (sinkResult != null) return sinkResult
                // Try fold/sum/for_each handlers (needed for mono seq::fold etc.)
                val foldResult = tryCanonicalizeNativeFoldSumForEach(peeked, classifier, allFunctions, ext)
                if (foldResult != null) return foldResult
            }
            // Compose through callee whose body is already a FusedChainIR.
            // This happens when the stdlib canonicalizer ran on a trivial
            // wrapper (e.g. seq::sum → FusedChainIR(RawSeq(ReadLocalIR(0)),
            // [], Sum)). TrivialWrapperInliner can't inline these because
            // countParamReads doesn't handle FusedChainIR. We substitute
            // the call args into the FusedChainIR source and re-peel, which
            // lets filter+sum / map+sum chains fuse end-to-end.
            val composed = composeThroughFusedCallee(node, classifier, allFunctions, ext)
            if (composed != null) return composed
        }
        if (node !is CallDirectIR) return null
        val callee = classifier.lookup(node.targetHash) ?: return null
        // Extract sink + source expr from the CallDirect args.
        val sinkAndSrc = extractSinkAndSource(node, callee) ?: return null
        val (sink, sourceExpr) = sinkAndSrc
        // Peel the source expression: strip iter::map/filter/from_seq
        // layers, then classify the terminal source (RangeSeq/RawSeq/Opaque).
        val (stages, source) = peelSource(sourceExpr, classifier, allFunctions, ext)
        // The classifier path handles ALL collection types (iter, seq, list,
        // etc.), so an Opaque source here could be any type — we can't assume
        // Seq for BuiltinSumLongSeq. Reject all Opaque sources; the explicit
        // native-call handlers (__native_iter_sum, __native_seq_sum) handle
        // Opaque+Sum safely because they know the collection type.
        if (source is SourceIR.Opaque) return null
        // Gate: only produce FusedChainIR for sinks the BDSL emitter supports.
        // New sink types (Count, Any, All, Find, Reduce, ToSeq, ToList) are
        // classified but not yet emittable — producing them would crash at
        // BytecodeCompiler line 1611. Remove this gate as emit support lands.
        if (!isEmittableSink(sink)) return null
        val candidate = FusedChainIR(source, stages, sink, node.src)
        return if (isEffectSafe(candidate, allFunctions)) candidate else null
    }

    /** True for sinks the BDSL emitter can handle today. */
    private fun isEmittableSink(sink: SinkIR): Boolean = when (sink) {
        is SinkIR.Fold, SinkIR.Sum, SinkIR.SumFloat -> true
        SinkIR.Product, SinkIR.ProductFloat -> true
        is SinkIR.ForEach -> true
        SinkIR.Count, is SinkIR.Any, is SinkIR.All -> true
        is SinkIR.Find, is SinkIR.FindIndex, is SinkIR.Reduce -> true
        SinkIR.ToSeq, SinkIR.ToList -> true
        is SinkIR.None -> true
        SinkIR.First, SinkIR.Last -> true
        SinkIR.Min, SinkIR.Max -> true
        is SinkIR.Scan -> true
        is SinkIR.MinBy, is SinkIR.MaxBy, is SinkIR.Partition -> true
    }

    /**
     * Check whether a fold/reduce lambda can be emitted by the BDSL
     * `classifyBinaryFolder` → `classifyFolderBody` path.
     *
     * FusedChainIR REPLACES the original CallDirect with no fallback, so
     * creating one whose sink the emitter can't classify crashes
     * compilation. This mirrors the emitter's classification so we only
     * create fusable Fold/Reduce chains.
     *
     * Accepted fold-body shapes (must have 2 params, 0 locals):
     * 1. InlineBinaryOpIR(ReadLocalIR, ReadLocalIR)
     * 2. CallDirectIR scalar-ABI, 2 ReadLocalIR args (known arith)
     * 3. CallIndirectIR(ReadFieldIR(ReadLocalIR, _), MakeRecordIR{2 fields})
     *
     * Captures are allowed. The emitter fuses a captured folder only when the
     * capture is the element transform's right-hand side (`acc + x * mul`),
     * which it lifts to the enclosing frame; it refuses any other captured
     * shape, and FusedChainIR's fallback then runs the unfused folder. Refusing
     * captures outright HERE instead cost a real fold 19% of its throughput,
     * because a chain that never canonicalizes can never be fused.
     */
    private fun isFoldLambdaEmittable(
        fLambda: MakeLambdaIR,
        allFunctions: Map<Hash, FunctionIR>,
    ): Boolean {
        val fn = allFunctions[fLambda.functionHash] ?: return false
        if (fn.captureSlots.size != fLambda.captures.size) return false
        if (fn.paramSlots.size != 2) return false
        // The emitter finds the accumulator by its NAME, since a callback may be
        // written `{ x, acc }` (it used to assume the first parameter, and
        // `{ x, acc } -> acc * 10 + x` returned 100 for 1 234 — 2026-12-18). A folder
        // with no parameter of that name is not one it can call.
        if (FOLD_ACC !in fn.paramNames) return false
        // A FOLDER WITH LOCALS — `{ acc, x } -> do let y = x * 2; acc + y - x` — is not
        // a formula, so none of the shapes below matches it, and it used to be refused
        // here. Refusing declines the whole chain, and the fold then runs natively with
        // a non-inlined call and two boxings per element. But the emitter does not need
        // a formula: its last resort keeps the fused loop and CALLS the folder
        // (`classifyFolderCall`), which the compiler then inlines. MEASURED 2026-12-18,
        // `bench/cases/collfold` k14, 200 000 elements, sums equal: 8 727 ps/elem
        // refused, 971 let through. So a two-parameter folder with locals is accepted
        // and the emitter chooses; `isEffectSafe` still gates the candidate.
        if (fn.localSlots.isNotEmpty()) return true
        // AND SO IS ANY OTHER TWO-PARAMETER FOLDER. The shapes `isFoldBodyEmittable`
        // lists are the ones the emitter can write INLINE; they were also, until
        // 2026-12-18, the only ones allowed to fuse at all, so every body outside the
        // list fell off the same cliff the folder with locals did. `collfold` k29,
        // `if x >= 3 && x <= 150000 then acc + 1 else acc` over 200 000 Ints: 7 682
        // ps/elem, because `&&` is not lowered to an inline AND and so the condition
        // matched nothing — against ~800 for the same count written with a nested
        // `if`. The emitter's last resort (`classifyFolderCall`) needs only two named
        // parameters; it takes captures too. Whether a body is a formula now decides
        // HOW it is emitted, never WHETHER the chain fuses.
        return true
    }

    /**
     * `seq::equals` and `seq::starts_with` as a compiled scan of the two sequences
     * zipped — or null.
     *
     * Both reach here as `__native_seq_equals { l, r, eq }` / `__native_seq_starts_with
     * { xs, prefix, eq }` with `eq` a LITERAL lambda: the stdlib writes `{ a, b } -> a
     * == b` and monomorphisation has already turned that `==` into the element type's
     * own equality (an inline compare for Int; a call to the impl for a newtype that
     * declares one). The native then calls it per element through an indirect call
     * with two boxed reads: MEASURED 2026-12-19, `bench/cases/seqops`, 16 700 ps/elem
     * for either, against a walk floor of 120.
     *
     * "Every pair satisfies eq" is an `all` over the zip, so:
     *
     *   equals       size l == size r   &&  all(zip(l, r), eq)
     *   starts_with  size prefix <= size xs  &&  all(zip(xs, prefix), eq)
     *
     * The size test comes first and decides alone when it fails, exactly as the
     * natives do; a zip stops at the shorter side, which for `starts_with` is the
     * prefix. Whatever `eq` is gets CALLED, so nothing here depends on the element
     * type and a newtype's own `Eq` is honoured by construction.
     *
     * The operands are named twice (size, then scan), so each must be readable twice
     * for free. If the emitter declines the chain, its fallback is the original call.
     */
    private fun seqPairScan(node: NodeIR, allFunctions: Map<Hash, FunctionIR>): NodeIR? {
        if (node !is CallNativeIR || node.isScalarABI) return null
        val isEquals = node.name == NativeHofNames.native(NativeHofNames.SEQ, "equals")
        val isStartsWith = node.name == NativeHofNames.native(NativeHofNames.SEQ, "starts_with")
        val isEndsWith = node.name == NativeHofNames.native(NativeHofNames.SEQ, "ends_with")
        if (!isEquals && !isStartsWith && !isEndsWith) return null
        val mr = node.arg as? MakeRecordIR ?: return null
        fun field(name: String) = mr.fields.firstOrNull { it.name == name }?.value
        val whole = field(if (isEquals) "l" else NativeHofNames.XS) ?: return null
        val other = field(if (isEquals) "r" else if (isStartsWith) "prefix" else "suffix") ?: return null
        val eq = field("eq") as? MakeLambdaIR ?: return null
        val fn = allFunctions[eq.functionHash] ?: return null
        if (fn.paramSlots.size != 2 || fn.paramNames.toSet() != setOf("a", "b")) return null
        if (eq.captures.isNotEmpty() || fn.captureSlots.isNotEmpty()) return null
        fun cheap(n: NodeIR) = n is ReadLocalIR || n is ReadArgIR || n is ReadCaptureIR
        if (!cheap(whole) || !cheap(other)) return null

        val sizeName = NativeHofNames.native(NativeHofNames.SEQ, "size")
        fun size(xs: NodeIR) = CallNativeIR(
            name = sizeName, arg = MakeRecordIR(listOf(FieldIR(NativeHofNames.XS, xs)), node.src), src = node.src,
            producesKind = null, ownerKind = NativeHofNames.ownerOf(sizeName), opKind = NativeHofNames.opOf(sizeName),
        )
        val sizesFit = if (isEquals) InlineBinaryOpIR(InlineOp.EQ, size(whole), size(other), node.src)
                       // starts_with and ends_with: the other side may not be longer.
                       else InlineBinaryOpIR(InlineOp.LE, size(other), size(whole), node.src)
        // ends_with: the same scan over the tail of `whole` that is as long as the suffix —
        // `drop` is an O(1) view, which the fused loop reads in place. (2026-12-20: the
        // native was ~16 700 ps an element, like equals / starts_with before this rewrite.)
        val scanned = if (!isEndsWith) whole else {
            val dropName = NativeHofNames.native(NativeHofNames.SEQ, "drop")
            CallNativeIR(
                name = dropName,
                arg = MakeRecordIR(listOf(
                    FieldIR(NativeHofNames.XS, whole),
                    FieldIR("n", InlineBinaryOpIR(InlineOp.SUB, size(whole), size(other), node.src)),
                ), node.src),
                src = node.src, producesKind = CollectionKind.SEQ,
                ownerKind = NativeHofNames.ownerOf(dropName), opKind = NativeHofNames.opOf(dropName),
            )
        }
        val scan = FusedChainIR(
            source = SourceIR.RawSeq(scanned),
            stages = listOf(StageIR.Zip(SourceIR.RawSeq(other))),
            sink = SinkIR.All(eq),
            src = node.src,
            fallback = node,
        )
        return IfIR(sizesFit, scan, BoolLitIR(false, node.src), node.src)
    }

    /**
     * `map::map_values { m, f }` as a mapped COPY of the values followed by one rebuild
     * that shares the keys and the map's shape — or null.
     *
     *   __native_map_with_values { m, vs = <values_seq { m } mapped by f, fused> }
     *
     * The native calls `f` once per trie entry through an indirect call, boxing each
     * Int value since those went primitive: MEASURED 2026-12-19, `bench/cases/collfold`
     * k41, 20 000 entries, 11 442 ps/elem, against 2 590 for the mapping half written
     * by hand over `values_seq`. (A stdlib-level version of this was tried the same
     * day and was SLOWER: inside the stdlib function the mapper is a parameter, so
     * nothing fused. It has to happen here, where the mapper is a literal.)
     *
     * THE FALLBACK IS NOT THE SEQUENCE MAP. If the emitter declines the chain it runs
     * the chain's `fallback`, and a native sequence map would hand `f` a record with a
     * field named `x` where `f` declares `val`. So the fallback is the original
     * `map_values` call with its values read back out — double work, never wrong.
     *
     * Only for a capture-free one-parameter mapper (the emitter can always call one
     * from the loop) and an `m` that can be read three times for free.
     */
    private fun mapValuesAsMappedCopy(node: NodeIR, allFunctions: Map<Hash, FunctionIR>): NodeIR? {
        if (node !is CallNativeIR || node.isScalarABI) return null
        if (node.name != NativeHofNames.native(NativeHofNames.MAP, "map_values")) return null
        val trace = System.getenv("MEZZE_TRACE_FUSION") != null
        fun no(why: String): NodeIR? { if (trace) System.err.println("[map-values] declined: $why"); return null }
        val mr = node.arg as? MakeRecordIR ?: return null
        var m: NodeIR? = null; var f: NodeIR? = null
        for (fld in mr.fields) when (fld.name) {
            NativeHofNames.M -> m = fld.value
            "f" -> f = fld.value
        }
        val mExpr = m ?: return no("no m field")
        val fLambda = f as? MakeLambdaIR ?: return no("f is ${f?.let { it::class.simpleName }}, not a lambda literal")
        val fn = allFunctions[fLambda.functionHash] ?: return no("mapper function not found")
        if (fn.paramSlots.size != 1 || fLambda.captures.isNotEmpty() || fn.captureSlots.isNotEmpty()) return no("mapper has captures or is not unary")
        if (mExpr !is ReadLocalIR && mExpr !is ReadArgIR && mExpr !is ReadCaptureIR) return no("m is ${mExpr::class.simpleName}")

        fun native(name: String, fields: List<FieldIR>, produces: CollectionKind?) = CallNativeIR(
            name = name, arg = MakeRecordIR(fields, node.src), src = node.src,
            producesKind = produces,
            ownerKind = NativeHofNames.ownerOf(name), opKind = NativeHofNames.opOf(name),
        )
        val valuesSeq = NativeHofNames.native(NativeHofNames.MAP, "values_seq")
        // The chain is built DIRECTLY — a sequence source, one map stage, a to-seq
        // sink — instead of by handing a synthetic call to `tryCanonicalize`. Both
        // spellings tried that way were declined: a bare sequence map has no sink and
        // is not a chain; the iter pipeline `to_seq(map(from_seq(values_seq m), f))`
        // peels down to an opaque source owned by ITER, which promotion refuses.
        val safe = FusedChainIR(
            source = SourceIR.RawSeq(native(valuesSeq, listOf(FieldIR(NativeHofNames.M, mExpr)), CollectionKind.SEQ)),
            stages = listOf(StageIR.Map(fLambda)),
            sink = SinkIR.ToSeq,
            src = node.src,
            fallback = native(valuesSeq, listOf(FieldIR(NativeHofNames.M, node)), CollectionKind.SEQ),
        )
        if (trace) System.err.println("[map-values] rewritten")
        return native(NativeHofNames.native(NativeHofNames.MAP, "with_values"),
            listOf(FieldIR(NativeHofNames.M, mExpr), FieldIR("vs", safe)), null)
    }

    /**
     * `map::count { m, p = { k, v } -> Bool }` as a compiled loop: the map's keys zipped
     * with its values, filtered by `p`, counted — or null.
     *
     * A count scans everything, so copying first costs nothing an early exit would have
     * saved; `any` / `all` / `none` / `find` are left alone for exactly that reason.
     * The native count boxes each value for its callback since Int values went
     * primitive (2026-12-18: +11% on `mapsurface` count); in this loop the value never
     * becomes an object. Same conditions as [mapFoldOverCopies].
     */
    private fun tryMapCount(node: CallNativeIR, allFunctions: Map<Hash, FunctionIR>): FusedChainIR? {
        if (node.isScalarABI || node.ownerKind != CollectionKind.MAP || node.opKind != NativeOp.COUNT) return null
        val mr = node.arg as? MakeRecordIR ?: return null
        var m: NodeIR? = null; var p: NodeIR? = null
        for (fld in mr.fields) when (fld.name) {
            NativeHofNames.M -> m = fld.value
            NativeHofNames.P -> p = fld.value
        }
        val mExpr = m ?: return null
        val pLambda = asMakeLambda(p) ?: return null
        val fn = allFunctions[pLambda.functionHash] ?: return null
        if (fn.paramNames.toSet() != setOf("k", "v") || fn.paramSlots.size != 2) return null
        if (fn.captureSlots.size != pLambda.captures.size) return null
        if (mExpr !is ReadLocalIR && mExpr !is ReadArgIR && mExpr !is ReadCaptureIR) return null
        // Outer-to-inner: the predicate runs on what the zip produced.
        // The PAIRED copies: one trie walk fills both columns (MapNatives.keysSeqPaired).
        return FusedChainIR(mapCopy(mExpr, "keys_seq_paired"),
            listOf(StageIR.Filter(pLambda), StageIR.Zip(mapCopy(mExpr, "values_seq_paired"))),
            SinkIR.Count, node.src)
    }

    /** `map::keys_seq { m }` / `map::values_seq { m }` as a chain source. */
    private fun mapCopy(m: NodeIR, op: String): SourceIR.RawSeq {
        val name = NativeHofNames.native(NativeHofNames.MAP, op)
        return SourceIR.RawSeq(CallNativeIR(
            name = name,
            arg = MakeRecordIR(listOf(FieldIR(NativeHofNames.M, m)), m.src),
            src = m.src,
            producesKind = CollectionKind.SEQ,
            ownerKind = NativeHofNames.ownerOf(name),
            opKind = NativeHofNames.opOf(name),
        ))
    }

    /**
     * `map::fold { m, init, f = { acc, k, v } -> … }` as a compiled loop over the map's
     * keys and values copied out, zipped — or null.
     *
     * The native fold walks the trie and calls the folder through an indirect call with
     * three boxed arguments: MEASURED 2026-12-18, `bench/cases/collfold` k36, 200 000
     * Int->Int entries, ~21 000 ps/elem, 9.5x a Java HashMap folded by entry. The trie
     * keeps Int keys and Int values as primitives, so `keys_seq` and `values_seq` are
     * two plain copies in the same order, and the loop over them never builds an entry.
     *
     * The emitter calls the three-parameter folder with the accumulator, the element
     * and the zip's second — the `{fst, snd}` record is never built. If it declines,
     * the chain's `original` (the native fold) runs.
     *
     * `m` is named twice, so it must be something that can be read twice for free.
     * And the zip here is not a stage with a callback: the called-folder-needs-no-stages
     * rule exists because merging a stage's EFFECTS into the folder's loop reorders
     * them, and two copies of a persistent map have none.
     */
    /** `__native_map_fold { m, init, f }` -> [mapFoldOverCopies], or null. A map folds
     *  ENTRIES, so `isFoldOp` (element collections only) never sees it. */
    private fun tryMapFold(node: CallNativeIR, allFunctions: Map<Hash, FunctionIR>): FusedChainIR? {
        if (node.isScalarABI || node.ownerKind != CollectionKind.MAP || node.opKind != NativeOp.FOLD) return null
        val mr = node.arg as? MakeRecordIR ?: return null
        var m: NodeIR? = null; var init: NodeIR? = null; var f: NodeIR? = null
        for (fld in mr.fields) when (fld.name) {
            NativeHofNames.M -> m = fld.value
            "init" -> init = fld.value
            "f" -> f = fld.value
        }
        return mapFoldOverCopies(m ?: return null, init ?: return null,
            asMakeLambda(f) ?: return null, node, allFunctions)
    }

    private fun mapFoldOverCopies(
        m: NodeIR, init: NodeIR, f: MakeLambdaIR, node: CallNativeIR,
        allFunctions: Map<Hash, FunctionIR>,
    ): FusedChainIR? {
        val fn = allFunctions[f.functionHash] ?: return null
        if (fn.paramSlots.size != 3 || fn.captureSlots.size != f.captures.size) return null
        // Any order of the three; the emitter hands each over by name.
        if (fn.paramNames.toSet() != setOf(FOLD_ACC, "k", "v")) return null
        if (m !is ReadLocalIR && m !is ReadArgIR && m !is ReadCaptureIR) return null
        fun copy(op: String): SourceIR.RawSeq {
            val name = NativeHofNames.native(NativeHofNames.MAP, op)
            return SourceIR.RawSeq(CallNativeIR(
                name = name,
                arg = MakeRecordIR(listOf(FieldIR(NativeHofNames.M, m)), m.src),
                src = m.src,
                producesKind = CollectionKind.SEQ,
                ownerKind = NativeHofNames.ownerOf(name),
                opKind = NativeHofNames.opOf(name),
            ))
        }
        // The PAIRED copies: one trie walk fills both columns (MapNatives.keysSeqPaired).
        return FusedChainIR(copy("keys_seq_paired"), listOf(StageIR.Zip(copy("values_seq_paired"))), SinkIR.Fold(init, f), node.src)
    }

    /**
     * Whether the folder is a FORMULA the emitter writes inline — and therefore pure.
     *
     * A folder that is merely CALLED from the fused loop may do anything, including
     * perform effects, and that is fine on its own. It is not fine once STAGES are
     * merged into the same loop: `seq::fold { xs = xs.map { f = spawn }, f = await }`
     * means "spawn all, then await each", and one merged loop does "spawn one, await
     * it, spawn the next". CAUGHT 2026-12-18 by `ForeignThreadParkTest`: three 60 ms
     * sleeps took 187 ms instead of ~60 the moment such a folder was allowed to fuse.
     * There is no effect analysis here to tell a pure called folder from an effectful
     * one, so a called folder fuses only over a source with NO stages.
     */
    private fun isFoldLambdaInline(fLambda: MakeLambdaIR, allFunctions: Map<Hash, FunctionIR>): Boolean {
        val fn = allFunctions[fLambda.functionHash] ?: return false
        return fn.localSlots.isEmpty() && isFoldBodyEmittable(fn.body)
    }

    private fun isFoldBodyEmittable(body: NodeIR): Boolean = when (body) {
        // A conditional at the ROOT — a max, a min, a guarded update. Same grammar as
        // an arithmetic root, one level up: see `isPureArithTree`'s IfIR case.
        is IfIR -> isPureArithTree(body, 0)
        // Pattern 1: inline binary op with ReadLocal operands — the common
        // case for sum/product fold bodies after the compiler inlines arith.
        is InlineBinaryOpIR -> {
            val simple = body.left is ReadLocalIR && body.right is ReadLocalIR
            if (simple) true
            else {
                // Pattern 1b: compound fold — acc <OP> f(x) where f(x) is
                // an inline binary expression over the element param.
                // E.g. { acc, x } -> acc + x * x
                // The emitter decomposes this into map(f) + fold(OP).
                (body.left is ReadLocalIR && isUnaryExpr(body.right))
                        || (body.right is ReadLocalIR && isUnaryExpr(body.left))
                        // Pattern 1c: ANY pure arithmetic tree over the two
                        // params and literals. The two patterns above cover
                        // `acc OP x` and one element transform, which is two of
                        // the three nodes in `acc + x * 2 - 1` — so that fold
                        // was refused, and a refused folder declines the WHOLE
                        // chain. Measured at 14025 ps/elem against 93 for the
                        // shapes that fuse: a 159x cliff on any fold that is not
                        // a bare `acc + x`. The emitter emits such a body as
                        // written (`BytecodeCompiler.emitFoldTree`); the two
                        // predicates agree on the grammar, and if the emitter
                        // ever disagrees, `FusedChainIR.fallback` runs the real
                        // folder.
                        || isPureArithTree(body, 0)
            }
        }
        // Pattern 2: CallDirectIR to a known arith op (scalar-ABI, 2 ReadLocal
        // args). The BDSL emitter additionally checks KnownArithOps.lookup —
        // but that's in the interpreter module (Java). To avoid false positives
        // (e.g. list::cons is scalar-ABI 2-arg but NOT a known arith op), we
        // conservatively reject CallDirectIR here. InlineBinaryOpIR covers the
        // normal arith path; the only miss is a mono spec the compiler didn't
        // reduce to InlineBinaryOpIR, which is rare and benign (unfused path
        // handles it).
        //
        // Pattern 3: dict-method dispatch — CallIndirect(ReadField(ReadLocal, _),
        // MakeRecord{2 fields}). This is the desugaring of `acc + x` when the
        // monomorphizer didn't specialize the arith op inline. The emitter's
        // classifyFolderBody checks ABILITY_OP_NAMES to filter non-arith ops;
        // if it rejects the body, FusedChainIR.fallback handles it safely.
        // Accepting this shape here enables fold fusion for the common case
        // where `+` desugars through ability dispatch (e.g. seq::fold).
        is CallIndirectIR -> body.function is ReadFieldIR
                && (body.function as ReadFieldIR).record is ReadLocalIR
                && body.arg is MakeRecordIR
                && (body.arg as MakeRecordIR).fields.size == 2
        // Pattern 4: a native over the two params — what a mono-specialised
        // folder reduces to once its call to the Int `add` impl is inlined
        // (`{acc, x} -> __native_int_add { l = acc, r = x }`). Whether the native
        // IS an arithmetic op is known only to the interpreter's registry, so the
        // emitter decides, exactly as for Pattern 3; rejected, the fallback runs.
        is CallNativeIR -> nativeOperands(body)?.all { it is ReadLocalIR } == true
        else -> false
    }

    /** The two operands of a binary native call, in either ABI; null otherwise. */
    private fun nativeOperands(call: CallNativeIR): List<NodeIR>? {
        val operands = if (call.isScalarABI) call.args
            else (call.arg as? MakeRecordIR)?.fields?.map { it.value } ?: return null
        return operands.takeIf { it.size == 2 }
    }

    /** Check if [node] is a unary expression over a single ReadLocal param —
     *  i.e. `x <OP> x`, `x <OP> lit`, or `lit <OP> x`. Used to detect
     *  compound fold bodies like `acc + x * x`. */
    /** How deep a fold body may be before it stops being worth emitting inline.
     *  Mirrors `BytecodeCompiler.FOLD_TREE_MAX_DEPTH`. */
    private const val FOLD_TREE_MAX_DEPTH = 8

    /**
     * True when [node] is a pure arithmetic expression over parameter reads and
     * integer literals — nothing that calls, allocates or performs.
     *
     * Such a body can be emitted inline exactly as written, because every
     * operator becomes the same overflow-checked operation the unfused folder
     * would run. Comparisons are excluded: an accumulator update has to produce
     * a number, not a Bool. A CAPTURED operand is excluded too, since a capture
     * addresses the lambda's own capture array and needs lifting to the
     * enclosing frame — the one-level patterns above already handle that case
     * and keep it.
     */
    /**
     * A FIELD READ ON A PARAM IS A LEAF, and leaving it out of this grammar
     * cost 39x on the most ordinary pipeline there is.
     *
     * `{ acc, x } -> acc + x.v` was refused, and the comment on Pattern 1c
     * above says what a refused folder does: it declines the WHOLE chain. So
     * any pipeline whose elements are RECORDS — rows of data, the output of
     * `zip`, the output of `enumerate` — ran element-at-a-time the moment the
     * folder read a field instead of the whole element. Measured over 1e7 with
     * neither `zip` nor `enumerate` involved, a range mapped to `{ v = x }`:
     *
     *   field read in the FOLDER   15 744 ps/elem
     *   field read in a MAP stage      403     the same work, 39x apart
     *
     * A field read is one load, exactly like `ReadLocalIR` beside it — the only
     * reason it was not here is that nothing had written it down.
     * `emitFoldTree` learns the same leaf in the same commit; the two
     * predicates have to agree on the grammar, and when they disagree
     * `FusedChainIR.fallback` runs the real folder, so a mismatch is slow and
     * never wrong.
     */
    /**
     * A FIELD READ ON A PARAM IS A LEAF, and leaving it out of this grammar
     * cost 39x on the most ordinary pipeline there is.
     *
     * `{ acc, x } -> acc + x.v` was refused, and the comment on Pattern 1c
     * above says what a refused folder does: it declines the WHOLE chain. So
     * any pipeline whose elements are RECORDS — rows of data, the output of
     * `zip`, the output of `enumerate` — ran element-at-a-time the moment the
     * folder read a field instead of the whole element. Measured over 1e7 with
     * neither `zip` nor `enumerate` involved, a range mapped to `{ v = x }`:
     *
     *   field read in the FOLDER   15 744 ps/elem
     *   field read in a MAP stage      403     the same work, 39x apart
     *
     * A field read is one load, exactly like `ReadLocalIR` beside it — the only
     * reason it was not here is that nothing had written it down.
     * `emitFoldTree` learns the same leaf in the same commit; the two
     * predicates have to agree on the grammar, and when they disagree
     * `FusedChainIR.fallback` runs the real folder, so a mismatch is slow and
     * never wrong.
     */
    private fun isPureArithTree(node: NodeIR, depth: Int): Boolean {
        if (depth > FOLD_TREE_MAX_DEPTH) return false
        return when (node) {
            is ReadLocalIR -> true
            is LongLitIR -> true
            // A field of one of the two params: `x.v`, `acc.total`.
            is ReadFieldIR -> node.record is ReadLocalIR
            is InlineBinaryOpIR -> when (node.op) {
                InlineOp.ADD, InlineOp.SUB, InlineOp.MUL, InlineOp.DIV, InlineOp.MOD ->
                    isPureArithTree(node.left, depth + 1) && isPureArithTree(node.right, depth + 1)
                else -> false
            }
            // A CHOICE between two such trees — `if x > acc then x else acc`. Still pure
            // and still total: the condition compares trees, the branches are trees.
            // Without it a max, a min, a clamp or a "count if" was refused and the
            // WHOLE fold ran natively, calling the folder per element: measured
            // 2026-12-18 on `bench/cases/collfold`, 9 400 ps/elem for a max against
            // 106 for `acc + x` over the same sequence — 90x for one `if`.
            is IfIR -> isFoldCondition(node.cond, depth + 1) &&
                isPureArithTree(node.thenBr, depth + 1) && isPureArithTree(node.elseBr, depth + 1)
            else -> false
        }
    }

    /** A comparison of two fold trees, or `and`/`or` of such. Mirrors the emitter's
     *  `BytecodeCompiler.isFoldCondition`; the two must agree. */
    private fun isFoldCondition(node: NodeIR, depth: Int): Boolean {
        if (depth > FOLD_TREE_MAX_DEPTH || node !is InlineBinaryOpIR) return false
        return when (node.op) {
            InlineOp.EQ, InlineOp.NEQ, InlineOp.LT, InlineOp.LE, InlineOp.GT, InlineOp.GE ->
                isPureArithTree(node.left, depth + 1) && isPureArithTree(node.right, depth + 1)
            InlineOp.AND, InlineOp.OR ->
                isFoldCondition(node.left, depth + 1) && isFoldCondition(node.right, depth + 1)
            else -> false
        }
    }

    private fun isUnaryExpr(node: NodeIR): Boolean = when (node) {
        is InlineBinaryOpIR -> {
            val l = node.left; val r = node.right
            // ReadCaptureIR on the right is `x * mul` with `mul` captured; the
            // emitter lifts it to the enclosing frame.
            (l is ReadLocalIR && (r is ReadLocalIR || r is LongLitIR || r is ReadCaptureIR))
                    || (l is LongLitIR && r is ReadLocalIR)
        }
        else -> false
    }

    /**
     * Peek through a CallDirect to a monomorphized wrapper whose body is a
     * single record-ABI native call. Returns a substituted [CallNativeIR]
     * with the CallDirect's positional args replacing [ReadLocalIR] param
     * references in the native body, or null if the shape doesn't match.
     *
     * This handles the case where [TrivialWrapperInliner] couldn't inline
     * the mono wrapper because the body contains [MakeLambdaIR] baked in
     * by the monomorphizer, which `countParamReads` rejects. Without this,
     * the [ChainHofClassifier] misclassifies the CallDirect as FILTER/MAP
     * due to the empty name and matching param structure (e.g. mono
     * `iter::count` with params `[it, p]` collides with FILTER), and the
     * chain can't fuse.
     *
     * The substituted CallNativeIR is then routed through
     * [tryCanonicalizeNativeSink] which recognizes the native name and
     * builds the correct [FusedChainIR].
     */
    private fun peekThroughMonoWrapper(
        call: CallDirectIR,
        allFunctions: Map<Hash, FunctionIR>,
        ext: FrameExtender?,
    ): CallNativeIR? {
        var current = call
        var hops = 0
        while (hops < MAX_PEEK_HOPS) {
            hops++
            val target = allFunctions[current.targetHash] ?: return null
            // Only handle simple wrappers: no captures, no locals, so a slot
            // index in the body is a parameter index.
            //
            // THE TEST IS ON WHAT THE BODY READS, not on what the frame
            // DECLARES. It used to refuse on `localSlots.isNotEmpty()`, and that
            // rejected a helper whose locals had already been substituted away:
            // [ChainLetInliner] empties the `let` but leaves the slot declared
            // on purpose — renumbering every later slot to reclaim one costs a
            // rewrite of every read for nothing — so a helper written with one
            // named intermediate still carried a declaration, still hit this
            // refusal, and still took its caller's whole pipeline down with it.
            // What substitution actually needs is that every slot the body reads
            // IS a parameter, which an unused declaration does not affect.
            if (target.captureSlots.isNotEmpty()) return null
            val paramCount = target.paramSlots.size
            if (readsNonParamSlot(target.body, paramCount)) return null
            val slotValues = argSlotValues(current, target, paramCount) ?: return null
            when (val body = target.body) {
                is CallNativeIR -> {
                    if (body.isScalarABI) return null
                    val mr = body.arg as? MakeRecordIR ?: return null
                    val newFields = substituteCalleeArgs(mr.fields, slotValues, paramCount, ext)
                        ?: return null
                    return body.copy(arg = MakeRecordIR(newFields, mr.src))
                }
                // ANOTHER FORWARDING HOP. A user function that returns a lazy
                // stage — `let stage = { k } -> iter::map { it = xs, f = { x } ->
                // x * k }` — forwards to the stdlib function, whose body is the
                // native. That is two hops, and stopping at one left the source
                // Opaque: a pipeline whose stages are in the callee and whose
                // sink is in the caller fused NOTHING and ran element-at-a-time,
                // while the same program with a non-capturing stage fused.
                is CallDirectIR -> {
                    val forwarded = substituteForwardedCall(body, slotValues, paramCount, ext)
                        ?: return null
                    current = forwarded
                }
                else -> return null
            }
        }
        return null
    }

    /**
     * True if [node] reads a frame slot that is not a parameter.
     *
     * With no captures the layout is `[params…, locals…]`, so a read at or past
     * [paramCount] is a local — and a local has no value in the caller to
     * substitute. A slot merely DECLARED and never read is harmless, which is
     * the whole point of asking the body rather than the frame.
     */
    private fun readsNonParamSlot(node: NodeIR, paramCount: Int): Boolean {
        if (node is ReadLocalIR && node.slot >= paramCount) return true
        var found = false
        node.transformChildren { child ->
            if (!found && readsNonParamSlot(child, paramCount)) found = true
            child
        }
        return found
    }

    /** One hop covers a stdlib wrapper, two a user function forwarding to one.
     *  Past that a "wrapper" is doing something a substitution cannot model. */
    private const val MAX_PEEK_HOPS = 4

    /**
     * Map [target]'s parameter slots to the values [call] passes, for both
     * calling conventions: scalar-ABI positionally, record-ABI by field name.
     * Frame layout with no captures puts parameter `i` at slot `i`.
     */
    private fun argSlotValues(
        call: CallDirectIR,
        target: FunctionIR,
        paramCount: Int,
    ): Map<Int, NodeIR>? {
        if (call.isScalarABI) {
            if (call.args.size < paramCount) return null
            return (0 until paramCount).associateWith { call.args[it] }
        }
        val callRecord = call.args.singleOrNull() as? MakeRecordIR ?: return null
        val fieldMap = callRecord.fields.associate { it.name to it.value }
        val resolved = HashMap<Int, NodeIR>(paramCount)
        for (slot in 0 until paramCount) {
            val paramName = target.paramNames.getOrNull(slot) ?: return null
            resolved[slot] = fieldMap[paramName] ?: return null
        }
        return resolved
    }

    /**
     * Rewrite one expression taken from a callee's body so it means the same
     * thing in the caller. Returns null when it cannot be expressed there.
     *
     * Only applied to CALLEE-side expressions. A value that came from the
     * caller is carried through [argSlotValues] as-is and never passed here, so
     * a lambda whose captures were already re-expressed is not remapped twice.
     */
    private fun substituteCalleeArg(
        v: NodeIR,
        slotValues: Map<Int, NodeIR>,
        paramCount: Int,
        ext: FrameExtender?,
    ): NodeIR? {
        var failed = false
        fun walk(n: NodeIR): NodeIR {
            if (failed) return n
            return when {
                // A parameter read becomes the value the caller passed.
                n is ReadLocalIR && n.slot < paramCount -> {
                    val mapped = slotValues[n.slot]
                    if (mapped == null) { failed = true; n } else mapped
                }
                // A LAMBDA CARRIES SLOT INDICES, NOT VALUES. `CaptureIR` names a
                // slot in the frame the lambda was BUILT in, so copying one into
                // the caller leaves it addressing the callee's frame: with a
                // smaller caller frame that is an out-of-bounds read at emit,
                // and with a merely different one it is a silent wrong value.
                // [remapLambdaCaptures] re-expresses each capture against the
                // caller, binding a value the caller holds in no slot to a fresh
                // local, and refuses what it cannot express.
                n is MakeLambdaIR -> {
                    val remapped = remapLambdaCaptures(n, slotValues, paramCount, ext)
                    if (remapped == null) { failed = true; n } else remapped
                }
                // The callee has no captures (checked before any hop), so this
                // should not arise; refuse rather than relocate a slot read
                // whose meaning is unknown.
                n is ReadCaptureIR -> { failed = true; n }
                // DESCEND, rather than refuse. A stage call nested inside the
                // forwarded one — `filter { it = map { … }, p = … }` — carries
                // parameter reads and lambdas at depth, and bailing on those
                // refused exactly the pipelines worth fusing. [recurseChildren]
                // is an exhaustive `when` over the sealed node hierarchy, so a
                // new node kind cannot silently escape this walk.
                else -> recurseChildren(n) { walk(it) }
            }
        }
        val out = walk(v)
        return if (failed) null else out
    }

    /** [substituteCalleeArg] across a record-ABI argument's fields. */
    private fun substituteCalleeArgs(
        fields: List<FieldIR>,
        slotValues: Map<Int, NodeIR>,
        paramCount: Int,
        ext: FrameExtender?,
    ): List<FieldIR>? = fields.map { fld ->
        FieldIR(fld.name, substituteCalleeArg(fld.value, slotValues, paramCount, ext) ?: return null)
    }

    /** Substitute the caller's values into a forwarded call, so the next hop
     *  sees a call whose arguments are already caller-side expressions. */
    private fun substituteForwardedCall(
        call: CallDirectIR,
        slotValues: Map<Int, NodeIR>,
        paramCount: Int,
        ext: FrameExtender?,
    ): CallDirectIR? {
        if (call.isScalarABI) {
            val newArgs = call.args.map { a ->
                substituteCalleeArg(a, slotValues, paramCount, ext) ?: return null
            }
            return call.copy(args = newArgs)
        }
        val mr = call.args.singleOrNull() as? MakeRecordIR ?: return null
        val newFields = substituteCalleeArgs(mr.fields, slotValues, paramCount, ext) ?: return null
        return call.copy(args = listOf(MakeRecordIR(newFields, mr.src)))
    }

    /**
     * Compose through a CallDirectIR whose callee body is already a
     * [FusedChainIR]. This handles the phase-ordering gap where the
     * stdlib canonicalizer rewrote a trivial wrapper (e.g. seq::sum)
     * into FusedChainIR during precompile — making it invisible to
     * both TrivialWrapperInliner (countParamReads doesn't handle
     * FusedChainIR) and peekThroughMonoWrapper (expects CallNativeIR).
     *
     * We substitute the call args into the FusedChainIR's source
     * expression, prepend any existing stages, then re-peel the source
     * to discover filter/map stages from the caller's arg expression.
     *
     * Example: seq::sum body = FusedChainIR(RawSeq(ReadLocal(0)), [], Sum)
     *   Call: seq::sum(filter_result)
     *   → substitute ReadLocal(0) → filter_result
     *   → FusedChainIR(RawSeq(filter_result), [], Sum)
     *   → re-peel filter_result discovers Filter stage
     *   → FusedChainIR(RawSeq(range_expr), [Filter(p)], Sum) ← FUSED!
     */
    private fun composeThroughFusedCallee(
        call: CallDirectIR,
        classifier: ChainHofClassifier,
        allFunctions: Map<Hash, FunctionIR>,
        ext: FrameExtender,
    ): FusedChainIR? {
        val target = allFunctions[call.targetHash] ?: return null
        if (target.captureSlots.isNotEmpty() || target.localSlots.isNotEmpty()) return null
        val fused = target.body as? FusedChainIR ?: return null
        val paramCount = target.paramSlots.size

        // Build slot → value map from the call's args.
        val slotValues: Map<Int, NodeIR>
        if (call.isScalarABI) {
            if (call.args.size < paramCount) return null
            slotValues = (0 until paramCount).associateWith { call.args[it] }
        } else {
            val callRecord = call.args.singleOrNull() as? MakeRecordIR ?: return null
            val fieldMap = callRecord.fields.associate { it.name to it.value }
            val resolved = HashMap<Int, NodeIR>(paramCount)
            for (slot in 0 until paramCount) {
                val paramName = target.paramNames.getOrNull(slot) ?: return null
                resolved[slot] = fieldMap[paramName] ?: return null
            }
            slotValues = resolved
        }

        // Substitute ReadLocalIR slots in the source expression.
        val newSource = substituteSourceSlots(fused.source, slotValues, paramCount)

        // Substitute any MakeLambdaIR captures in stages that reference
        // param slots — but for trivial wrappers the stages typically
        // reference the same slots. For safety, also substitute in sink.
        // Returns null when a lambda capture can't be remapped to a caller slot.
        val newSink = substituteSinkSlots(fused.sink, slotValues, paramCount, ext) ?: return null

        // Remap captures in the callee's stages (filter/map/takeWhile/dropWhile
        // lambdas may capture dict params from the callee's frame).
        val remappedStages = remapStageCaptures(fused.stages, slotValues, paramCount, ext) ?: return null

        // Re-peel the substituted source to discover upstream stages
        // (e.g. filter, map) that now appear in the caller's arg expression.
        val sourceExpr = when (newSource) {
            is SourceIR.RawSeq -> newSource.xs
            is SourceIR.RawList -> newSource.xs
            is SourceIR.RawBytes -> newSource.xs
            is SourceIR.RawCursor -> newSource.xs
            is SourceIR.RangeSeq -> null  // already terminal
            is SourceIR.RangeStepSeq -> null  // already terminal
            is SourceIR.Opaque -> newSource.expr
        }

        if (sourceExpr != null) {
            val (peeledStages, peeledSource) = peelSource(sourceExpr, classifier, allFunctions, ext)
            // The callee's stages sit ABOVE the caller's argument expression —
            // the callee consumes what the argument produces — so they are
            // applied later and, outer-to-inner, come first.
            val combinedStages = remappedStages + peeledStages
            // If we peeled to a known source, use it. Otherwise preserve
            // the substituted source type (RawSeq stays RawSeq, etc.).
            val finalSource = if (peeledSource is SourceIR.Opaque && newSource is SourceIR.RawSeq) {
                SourceIR.RawSeq(peeledSource.expr)
            } else if (peeledSource is SourceIR.Opaque && newSource is SourceIR.RawList) {
                SourceIR.RawList(peeledSource.expr)
            } else {
                peeledSource
            }
            val candidate = FusedChainIR(finalSource, combinedStages, newSink, call.src)
            return if (isEffectSafe(candidate, allFunctions)) candidate else null
        }

        // RangeSeq or no re-peel needed: just substitute and return.
        val candidate = FusedChainIR(newSource, remappedStages, newSink, call.src)
        return if (isEffectSafe(candidate, allFunctions)) candidate else null
    }

    /** Substitute ReadLocalIR(slot) references in a SourceIR. */
    private fun substituteSourceSlots(
        source: SourceIR,
        slotValues: Map<Int, NodeIR>,
        paramCount: Int,
    ): SourceIR = when (source) {
        is SourceIR.RawSeq -> SourceIR.RawSeq(substituteSlots(source.xs, slotValues, paramCount))
        is SourceIR.RawList -> SourceIR.RawList(substituteSlots(source.xs, slotValues, paramCount))
        is SourceIR.RawBytes -> SourceIR.RawBytes(substituteSlots(source.xs, slotValues, paramCount))
        is SourceIR.RawCursor -> source.copy(xs = substituteSlots(source.xs, slotValues, paramCount))
        is SourceIR.RangeSeq -> SourceIR.RangeSeq(
            substituteSlots(source.start, slotValues, paramCount),
            substituteSlots(source.end, slotValues, paramCount),
        )
        is SourceIR.RangeStepSeq -> SourceIR.RangeStepSeq(
            substituteSlots(source.start, slotValues, paramCount),
            substituteSlots(source.end, slotValues, paramCount),
            substituteSlots(source.step, slotValues, paramCount),
        )
        is SourceIR.Opaque -> SourceIR.Opaque(substituteSlots(source.expr, slotValues, paramCount))
    }

    /** Substitute ReadLocalIR(slot) references in a SinkIR.
     *  Returns null if a lambda capture can't be remapped (the caller
     *  must bail out of the composition). */
    private fun substituteSinkSlots(
        sink: SinkIR,
        slotValues: Map<Int, NodeIR>,
        paramCount: Int,
        ext: FrameExtender,
    ): SinkIR? = when (sink) {
        is SinkIR.Fold -> {
            val rf = remapLambdaCaptures(sink.f, slotValues, paramCount, ext) ?: return null
            SinkIR.Fold(substituteSlots(sink.init, slotValues, paramCount), rf)
        }
        is SinkIR.Scan -> {
            val rf = remapLambdaCaptures(sink.f, slotValues, paramCount, ext) ?: return null
            SinkIR.Scan(substituteSlots(sink.init, slotValues, paramCount), rf)
        }
        is SinkIR.Reduce -> {
            val rf = remapLambdaCaptures(sink.f, slotValues, paramCount, ext) ?: return null
            SinkIR.Reduce(rf)
        }
        is SinkIR.ForEach -> {
            val rf = remapLambdaCaptures(sink.f, slotValues, paramCount, ext) ?: return null
            SinkIR.ForEach(rf)
        }
        is SinkIR.Any -> {
            val rp = remapLambdaCaptures(sink.p, slotValues, paramCount, ext) ?: return null
            SinkIR.Any(rp)
        }
        is SinkIR.All -> {
            val rp = remapLambdaCaptures(sink.p, slotValues, paramCount, ext) ?: return null
            SinkIR.All(rp)
        }
        is SinkIR.Find -> {
            val rp = remapLambdaCaptures(sink.p, slotValues, paramCount, ext) ?: return null
            SinkIR.Find(rp)
        }
        is SinkIR.FindIndex -> {
            val rp = remapLambdaCaptures(sink.p, slotValues, paramCount, ext) ?: return null
            SinkIR.FindIndex(rp)
        }
        is SinkIR.None -> {
            val rp = remapLambdaCaptures(sink.p, slotValues, paramCount, ext) ?: return null
            SinkIR.None(rp)
        }
        is SinkIR.MinBy -> {
            val rf = remapLambdaCaptures(sink.f, slotValues, paramCount, ext) ?: return null
            SinkIR.MinBy(rf)
        }
        is SinkIR.MaxBy -> {
            val rf = remapLambdaCaptures(sink.f, slotValues, paramCount, ext) ?: return null
            SinkIR.MaxBy(rf)
        }
        is SinkIR.Partition -> {
            val rp = remapLambdaCaptures(sink.p, slotValues, paramCount, ext) ?: return null
            SinkIR.Partition(rp)
        }
        // Sinks with no expressions that reference param slots.
        SinkIR.Sum, SinkIR.SumFloat, SinkIR.Product, SinkIR.ProductFloat -> sink
        SinkIR.Count, SinkIR.ToSeq, SinkIR.ToList -> sink
        SinkIR.First, SinkIR.Last, SinkIR.Min, SinkIR.Max -> sink
    }

    /** Remap a MakeLambdaIR's captures from the callee's frame to the caller's.
     *  Each CaptureIR(slot=S) where S < paramCount is mapped via slotValues[S].
     *  If slotValues[S] is ReadLocalIR, the capture slot is updated.
     *  If slotValues[S] is not a ReadLocalIR (e.g. a literal or MakeSeqIR),
     *  the capture can't be expressed as a slot reference → returns null.
     *  Lambdas with no captures that need remapping are returned as-is. */
    private fun remapLambdaCaptures(
        lambda: MakeLambdaIR,
        slotValues: Map<Int, NodeIR>,
        paramCount: Int,
        ext: FrameExtender?,
    ): MakeLambdaIR? {
        if (lambda.captures.isEmpty()) return lambda
        val newCaptures = lambda.captures.map { cap ->
            if (cap.slot < paramCount) {
                val mapped = slotValues[cap.slot] ?: return null
                if (mapped is ReadLocalIR) {
                    CaptureIR(slot = mapped.slot, kind = cap.kind)
                } else if (ext != null && isPureToMaterialize(mapped)) {
                    // The caller holds this value in no slot of its own — it
                    // passed a literal — so give it one. Without this the move
                    // is refused, and with it the whole chain is refused: a
                    // pipeline whose stages are in the callee and whose sink is
                    // in the caller loses fusion entirely, not just one call.
                    CaptureIR(slot = ext.materialize(mapped, cap.kind, lambda.src), kind = cap.kind)
                } else {
                    // Not safe to bind: see [isPureToMaterialize]. Refusing
                    // costs a fusion, never an answer.
                    return null
                }
            } else {
                // Slot beyond param range — callee local/capture. But
                // composeThroughFusedCallee already rejected callees with
                // locals/captures, so this shouldn't happen.
                cap
            }
        }
        return if (newCaptures == lambda.captures) lambda
               else lambda.copy(captures = newCaptures)
    }

    /** Remap captures in a list of stages. Returns null if any lambda
     *  capture can't be remapped. Returns the original list when nothing changed. */
    private fun remapStageCaptures(
        stages: List<StageIR>,
        slotValues: Map<Int, NodeIR>,
        paramCount: Int,
        ext: FrameExtender,
    ): List<StageIR>? {
        var changed = false
        val result = stages.map { stage ->
            when (stage) {
                is StageIR.Map -> {
                    val rf = remapLambdaCaptures(stage.f, slotValues, paramCount, ext) ?: return null
                    if (rf !== stage.f) changed = true
                    StageIR.Map(rf)
                }
                is StageIR.Filter -> {
                    val rp = remapLambdaCaptures(stage.p, slotValues, paramCount, ext) ?: return null
                    if (rp !== stage.p) changed = true
                    StageIR.Filter(rp)
                }
                is StageIR.TakeWhile -> {
                    val rp = remapLambdaCaptures(stage.p, slotValues, paramCount, ext) ?: return null
                    if (rp !== stage.p) changed = true
                    StageIR.TakeWhile(rp)
                }
                is StageIR.DropWhile -> {
                    val rp = remapLambdaCaptures(stage.p, slotValues, paramCount, ext) ?: return null
                    if (rp !== stage.p) changed = true
                    StageIR.DropWhile(rp)
                }
                is StageIR.Take -> {
                    val nn = substituteSlots(stage.n, slotValues, paramCount)
                    if (nn !== stage.n) changed = true
                    StageIR.Take(nn)
                }
                is StageIR.Drop -> {
                    val nn = substituteSlots(stage.n, slotValues, paramCount)
                    if (nn !== stage.n) changed = true
                    StageIR.Drop(nn)
                }
                // No lambda, no expression — nothing addresses a frame.
                StageIR.Enumerate -> stage
                // THE SECOND SOURCE DOES ADDRESS THE FRAME: `RawSeq(
                // ReadLocalIR(slot))`, or a range whose bounds are locals. Left
                // unsubstituted, those slots point into the wrong frame once
                // the chain is inlined.
                is StageIR.Zip -> {
                    val ns = mapSourceIR(stage.second) { substituteSlots(it, slotValues, paramCount) }
                    if (ns != stage.second) changed = true
                    StageIR.Zip(ns)
                }
                // THE INNER SOURCE ADDRESSES THE LAMBDA'S FRAME, NOT THIS
                // ONE, so it is left alone: its `ReadLocalIR(0)` is the
                // flat_map lambda's own parameter and substituting it against
                // the enclosing frame's slots would repoint it at an unrelated
                // local. Sound only because the peel REFUSES a lambda with
                // captures — with none, the body can read nothing but that
                // parameter, so there is nothing here that belongs to this
                // frame. If captures are ever admitted, this becomes wrong.
                is StageIR.FlatMap -> stage
            }
        }
        return if (changed) result else stages
    }

    /** Recursively substitute ReadLocalIR(slot) → slotValues[slot]. */
    private fun substituteSlots(node: NodeIR, slotValues: Map<Int, NodeIR>, paramCount: Int): NodeIR {
        if (node is ReadLocalIR && node.slot < paramCount) {
            return slotValues[node.slot] ?: node
        }
        return recurseChildren(node) { child ->
            substituteSlots(child, slotValues, paramCount)
        }
    }

    /**
     * Handle __native_{iter,seq}_{sum,fold,for_each} for peeked-through mono
     * wrappers. These are the handlers that live above the generic native-sink
     * check in [tryCanonicalize] — sum, for_each, and fold — extracted so
     * the peek-through block can call them directly.
     */
    private fun tryCanonicalizeNativeFoldSumForEach(
        node: CallNativeIR,
        classifier: ChainHofClassifier,
        allFunctions: Map<Hash, FunctionIR>,
        ext: FrameExtender?,
    ): FusedChainIR? {
        if (node.isScalarABI) return null
        // Sum (any element-based collection)
        if (node.isElementOp(NativeOp.SUM)) {
            val mr = node.arg as? MakeRecordIR ?: return null
            if (mr.fields.size != 1) return null
            val fld = mr.fields[0]
            if (fld.name !in NativeHofNames.SRC_FIELDS) return null
            val (stages, source) = peelSource(fld.value, classifier, allFunctions, ext)
            val effectiveSource = when {
                source is SourceIR.Opaque && node.ownerKind == CollectionKind.SEQ ->
                    SourceIR.RawSeq(source.expr)
                source is SourceIR.Opaque && node.ownerKind == CollectionKind.LIST ->
                    if (stages.isNotEmpty()) SourceIR.RawList(source.expr) else return null
                source is SourceIR.Opaque ->
                    if (stages.isNotEmpty()) promoteOpaqueSource(source, node.ownerKind, true) ?: return null else return null
                else -> source
            }
            val candidate = FusedChainIR(effectiveSource, stages, SinkIR.Sum, node.src)
            return if (isEffectSafe(candidate, allFunctions)) candidate else null
        }
        // For-each (any element-based collection)
        if (node.isElementOp(NativeOp.FOR_EACH)) {
            val mr = node.arg as? MakeRecordIR ?: return null
            val srcField = NativeHofNames.srcFieldFor(node.ownerKind)
            var src: NodeIR? = null; var f: NodeIR? = null
            for (fld in mr.fields) when (fld.name) {
                srcField -> src = fld.value
                "f" -> f = fld.value
            }
            val srcInner = src ?: return null
            val fLambda = asMakeLambda(f) ?: return null
            val (stages, source) = peelSource(srcInner, classifier, allFunctions, ext)
            val effectiveSource = promoteOpaqueSource(source, node.ownerKind, stages.isNotEmpty()) ?: return null
            val candidate = FusedChainIR(effectiveSource, stages, SinkIR.ForEach(fLambda), node.src)
            return if (isEffectSafe(candidate, allFunctions)) candidate else null
        }
        // Fold — THE SAME PREDICATE as the copy in `tryCanonicalize`, which is
        // the point. These two lists were spelled out separately and the first
        // one carried a comment warning that "a name added to one and not the
        // other fuses in some spellings and not others". One predicate cannot
        // diverge from itself.
        tryMapFold(node, allFunctions)?.let { return it }
        tryMapCount(node, allFunctions)?.let { return it }
        if (node.isFoldOp()) {
            val mr = node.arg as? MakeRecordIR ?: return null
            val srcField = NativeHofNames.srcFieldFor(node.ownerKind)
            var src: NodeIR? = null; var init: NodeIR? = null; var f: NodeIR? = null
            for (fld in mr.fields) when (fld.name) {
                srcField -> src = fld.value
                "init" -> init = fld.value
                "f" -> f = fld.value
            }
            val srcInner = src ?: return null
            val initExpr = init ?: return null
            val fLambda = asMakeLambda(f) ?: return null
            if (!isFoldLambdaEmittable(fLambda, allFunctions)) return null
            val (stages, source) = peelSource(srcInner, classifier, allFunctions, ext)
            if (stages.isNotEmpty() && !isFoldLambdaInline(fLambda, allFunctions)) return null
            val effectiveSource = promoteOpaqueSource(source, node.ownerKind,
                stages.isNotEmpty() || promotesBareFold(node.ownerKind)) ?: return null
            val candidate = FusedChainIR(effectiveSource, stages, SinkIR.Fold(initExpr, fLambda), node.src)
            return if (isEffectSafe(candidate, allFunctions)) candidate else null
        }
        return null
    }

    /** Handle __native_iter_{count,any,all,find,reduce,to_seq,to_list}.
     *  These sinks are classified but not yet emittable — the method builds
     *  the FusedChainIR, then gates on [isEmittableSink] before returning. */
    private fun tryCanonicalizeNativeSink(
        node: CallNativeIR,
        classifier: ChainHofClassifier,
        allFunctions: Map<Hash, FunctionIR>,
        ext: FrameExtender?,
    ): FusedChainIR? {
        val mr = node.arg as? MakeRecordIR ?: return null
        val candidate: FusedChainIR? = when {
            // ── Size over a CHAIN: count what reaches the sink ──
            //
            // `xs.map(f).size()` measured ~9 500 ps/elem against ~490 for
            // `xs.map(f).fold(+)` at N=1e6 — twenty times, for asking how many
            // instead of what the sum is. `size` was not a sink, so the chain
            // could not fuse and the map MATERIALISED a whole new collection:
            // a box per element read, a box per element written into an
            // `Object[]`, then `SeqStorageFactory.fromArray` scanning all of it
            // with three `instanceof` checks each before unboxing into a typed
            // array. Two allocations and two extra traversals per element.
            //
            // For a chain, `size` is exactly what the Count sink already does —
            // increment per element that survives the stages — so there is no
            // new sink to emit, only a name to recognise.
            //
            // AND IT REFUSES WITHOUT A STAGE, which is the whole correctness of
            // it: `size` of a materialised collection is O(1), and routing that
            // through a counting sink would make it O(n). A chain with no stages
            // is exactly that case, so it is left as the native it was.
            node.isElementOp(NativeOp.SIZE) &&
                true -> {
                val srcField = NativeHofNames.srcFieldFor(node.ownerKind)
                var src: NodeIR? = null
                for (fld in mr.fields) if (fld.name == srcField) src = fld.value
                val srcInner = src ?: return null
                val (stages, source) = peelSource(srcInner, classifier, allFunctions, ext)
                if (stages.isEmpty()) return null
                val effectiveSource = promoteOpaqueSource(source, node.ownerKind, stages.isNotEmpty()) ?: return null
                val candidate0 = FusedChainIR(effectiveSource, stages, SinkIR.Count, node.src)
                if (isEffectSafe(candidate0, allFunctions)) candidate0 else null
            }
            // ── count_all: `iter::count`, with NO predicate ──
            //
            // `NativeHofNames.OP_COUNT_ALL` was declared and had no users: the
            // constant existed, nothing referenced it, and so the one iter sink
            // that asks only "how many" never fused. It is the slowest row on
            // the whole iter surface by a wide margin — N=1e7 over a range:
            //
            //   iter::count     7 430 ps/elem
            //   iter::sum          84          the same walk, with MORE work
            //   iter::reduce       70
            //
            // 88x for doing LESS per element, because the fused path drives a
            // counting loop while the native walks the descriptor calling a
            // guest-visible lambda per element across a boundary.
            //
            // THE `size` CASE ABOVE REFUSES A STAGELESS CHAIN AND THIS ONE MUST
            // NOT, which is the only interesting difference between them. That
            // refusal is there because a materialised collection knows its size
            // in O(1), so routing it through a counting sink would make an O(1)
            // question O(n). An ITER has no such answer — `count` walks whatever
            // is behind it either way — so the stageless case is exactly the one
            // worth fusing here.
            //
            // Opaque is refused for the reason `iter_sum` refuses it: an opaque
            // value typed `Iter` could be an iterator over anything, and this
            // pass cannot see what.
            (node.ownerKind == CollectionKind.ITER && node.opKind == NativeOp.COUNT_ALL) -> {
                val srcField = NativeHofNames.srcFieldFor(node.ownerKind)
                var src: NodeIR? = null
                for (fld in mr.fields) if (fld.name == srcField) src = fld.value
                val srcInner = src ?: return null
                val (stages, source) = peelSource(srcInner, classifier, allFunctions, ext)
                if (source is SourceIR.Opaque) return null
                val candidate0 = FusedChainIR(source, stages, SinkIR.Count, node.src)
                if (isEffectSafe(candidate0, allFunctions)) candidate0 else null
            }
            // ── Count (predicate → filter + count) ──
            node.isElementOp(NativeOp.COUNT) -> {
                val srcField = NativeHofNames.srcFieldFor(node.ownerKind)
                var src: NodeIR? = null; var p: NodeIR? = null
                for (fld in mr.fields) when (fld.name) {
                    srcField -> src = fld.value; NativeHofNames.P -> p = fld.value
                }
                val srcInner = src ?: return null
                val pLambda = asMakeLambda(p) ?: return null
                val (stages, source) = peelSource(srcInner, classifier, allFunctions, ext)
                // A COUNT ALWAYS SCANS EVERYTHING, like a fold, so a bare set, sorted set
                // or deque is promoted for it too (see `promotesBareFold`). `any`, `all`,
                // `none` and `find` are deliberately NOT: they can stop at the first
                // element, and a copy made up front would turn that into O(n) — `set::all`
                // exiting at once measured 13.7 µs over 200 000 elements, a copy alone
                // ~700.
                val effectiveSource = promoteOpaqueSource(source, node.ownerKind,
                    stages.isNotEmpty() || promotesBareFold(node.ownerKind)) ?: return null
                // The sink's own predicate is applied LAST, after every peeled
                // stage, so under the outer-to-inner convention it goes FIRST.
                // Appending it made it the innermost stage and it filtered the
                // SOURCE: `range{0,5}.map{*10}.count{<40}` answered 5, not 4.
                val allStages = listOf<StageIR>(StageIR.Filter(pLambda)) + stages
                val candidate = FusedChainIR(effectiveSource, allStages, SinkIR.Count, node.src)
                if (isEffectSafe(candidate, allFunctions)) candidate else null
            }
            // ── A MAP's any / all / none: a `{ k, v }` predicate over a PAIR cursor (2026-12-24) ──
            node.ownerKind == CollectionKind.MAP && System.getenv("MEZZE_NO_FUSED_CURSOR") == null &&
                (node.opKind == NativeOp.ANY || node.opKind == NativeOp.ALL || node.opKind == NativeOp.NONE_MATCH ||
                    node.opKind == NativeOp.FIND) ->
                buildMapPairPredicate(mr, node)
            // ── Any / All / Find / None / Partition (predicate sinks) ──
            node.isElementOp(NativeOp.ANY) ->
                buildPredicateFusedGeneric(mr, node.ownerKind, classifier, allFunctions, node.src, ext) { SinkIR.Any(it) }
            node.isElementOp(NativeOp.ALL) ->
                buildPredicateFusedGeneric(mr, node.ownerKind, classifier, allFunctions, node.src, ext) { SinkIR.All(it) }
            node.isElementOp(NativeOp.FIND) ->
                buildPredicateFusedGeneric(mr, node.ownerKind, classifier, allFunctions, node.src, ext) { SinkIR.Find(it) }
            node.isElementOp(NativeOp.NONE_MATCH) ->
                buildPredicateFusedGeneric(mr, node.ownerKind, classifier, allFunctions, node.src, ext) { SinkIR.None(it) }
            // Partition returns {pass: T, fail: T} where T matches the source collection.
            // Only fuse for seq/iter where T=Seq (fused loop emits Seq builders).
            // For list/set/deque etc. the result type would change — skip fusion.
            node.isSeqOrIterOp(NativeOp.PARTITION) ->
                buildPredicateFusedGeneric(mr, node.ownerKind, classifier, allFunctions, node.src, ext) { SinkIR.Partition(it) }
            // ── Reduce (function sink) ──
            node.isElementOp(NativeOp.REDUCE) -> {
                val srcField = NativeHofNames.srcFieldFor(node.ownerKind)
                var src: NodeIR? = null; var f: NodeIR? = null
                for (fld in mr.fields) when (fld.name) {
                    srcField -> src = fld.value; NativeHofNames.F -> f = fld.value
                }
                val srcInner = src ?: return null
                val fLambda = asMakeLambda(f) ?: return null
                val (stages, source) = peelSource(srcInner, classifier, allFunctions, ext)
                val effectiveSource = promoteOpaqueSource(source, node.ownerKind, stages.isNotEmpty()) ?: return null
                val candidate = FusedChainIR(effectiveSource, stages, SinkIR.Reduce(fLambda), node.src)
                if (isEffectSafe(candidate, allFunctions)) candidate else null
            }
            // ── ToSeq / ToList ──
            node.isElementOp(NativeOp.TO_SEQ)
                    || node.isElementOp(NativeOp.TO_LIST) -> {
                val srcField = NativeHofNames.srcFieldFor(node.ownerKind)
                var src: NodeIR? = null
                for (fld in mr.fields) { if (fld.name == srcField) src = fld.value }
                val srcInner = src ?: return null
                val sink = if (node.name.endsWith("_to_seq")) SinkIR.ToSeq else SinkIR.ToList
                val (stages, source) = peelSource(srcInner, classifier, allFunctions, ext)
                val effectiveSource = promoteOpaqueSource(source, node.ownerKind, stages.isNotEmpty()) ?: return null
                val candidate = FusedChainIR(effectiveSource, stages, sink, node.src)
                if (isEffectSafe(candidate, allFunctions)) candidate else null
            }
            // ── Unary sinks: First / Last / Min / Max ──
            node.isElementOp(NativeOp.FIRST) ->
                buildUnarySinkFused(mr, node.ownerKind, classifier, allFunctions, node.src, ext, SinkIR.First)
            node.isElementOp(NativeOp.LAST) ->
                buildUnarySinkFused(mr, node.ownerKind, classifier, allFunctions, node.src, ext, SinkIR.Last)
            // Min/Max are NOT fused for a container that owns its ordering.
            //
            // The fused sink compares elements with DirectLessThan, which only
            // specializes long/double/String/Frac and throws on anything else.
            // A sorted container, though, was built with the ELEMENT'S OWN `cmp`
            // closure and keeps it inside the data structure, so fusing rewrites
            // `__native_sorted_set_min { s }` into `to_seq { s } |> Min` and
            // silently swaps that comparator for a primitive `<` — a crash for a
            // record or variant element, and a WRONG ANSWER for a newtype whose
            // Ord disagrees with the wrapped type's. It is also slower: the
            // native reads `elements[0]` in O(1), the fused form rescans in O(n).
            //
            // `__native_sorted_set_{min,max}` are in fact the only bare min/max
            // element natives that exist — every other collection's `min` is a
            // Mezze `reduce` over the element's Ord (see seq.mz), which never
            // reaches here — so this guard costs no fusion that was ever
            // profitable. See known-bugs.md BUG 7; BUG 8 was the same family.
            node.isElementOp(NativeOp.MIN) &&
                !ownsItsOrdering(node.ownerKind) ->
                buildUnarySinkFused(mr, node.ownerKind, classifier, allFunctions, node.src, ext, SinkIR.Min)
            node.isElementOp(NativeOp.MAX) &&
                !ownsItsOrdering(node.ownerKind) ->
                buildUnarySinkFused(mr, node.ownerKind, classifier, allFunctions, node.src, ext, SinkIR.Max)
            // ── Function sinks: MinBy / MaxBy ──
            node.isElementOp(NativeOp.MIN_BY) ->
                buildFunctionSinkFused(mr, node.ownerKind, classifier, allFunctions, node.src, ext) { SinkIR.MinBy(it) }
            node.isElementOp(NativeOp.MAX_BY) ->
                buildFunctionSinkFused(mr, node.ownerKind, classifier, allFunctions, node.src, ext) { SinkIR.MaxBy(it) }
            // ── SumFloat / Product / ProductFloat (unary sinks) ──
            node.isElementOp(NativeOp.SUM_FLOAT) ->
                buildUnarySinkFused(mr, node.ownerKind, classifier, allFunctions, node.src, ext, SinkIR.SumFloat)
            node.isElementOp(NativeOp.PRODUCT) ->
                buildUnarySinkFused(mr, node.ownerKind, classifier, allFunctions, node.src, ext, SinkIR.Product)
            node.isElementOp(NativeOp.PRODUCT_FLOAT) ->
                buildUnarySinkFused(mr, node.ownerKind, classifier, allFunctions, node.src, ext, SinkIR.ProductFloat)
            // ── FindIndex (predicate sink) ──
            node.isElementOp(NativeOp.FIND_INDEX) ->
                buildPredicateFusedGeneric(mr, node.ownerKind, classifier, allFunctions, node.src, ext) { SinkIR.FindIndex(it) }
            // ── Scan ── (returns a collection of the source type — only fuse for seq/iter)
            node.isSeqOrIterOp(NativeOp.SCAN) -> {
                val srcField = NativeHofNames.srcFieldFor(node.ownerKind)
                var src: NodeIR? = null; var init: NodeIR? = null; var f: NodeIR? = null
                for (fld in mr.fields) when (fld.name) {
                    srcField -> src = fld.value
                    NativeHofNames.INIT -> init = fld.value
                    NativeHofNames.F -> f = fld.value
                }
                val srcInner = src ?: return null
                val initExpr = init ?: return null
                val fLambda = asMakeLambda(f) ?: return null
                val (stages, source) = peelSource(srcInner, classifier, allFunctions, ext)
                val effectiveSource = promoteOpaqueSource(source, node.ownerKind, stages.isNotEmpty()) ?: return null
                val candidate = FusedChainIR(effectiveSource, stages, SinkIR.Scan(initExpr, fLambda), node.src)
                if (isEffectSafe(candidate, allFunctions)) candidate else null
            }
            else -> null
        }
        // Gate: only return if the emitter can handle the sink.
        if (candidate != null && !isEmittableSink(candidate.sink)) return null
        return candidate
    }

    /** Build a FusedChainIR with a predicate sink for ANY element-based collection.
     *  Uses [promoteOpaqueSource] to handle the collection-specific source promotion. */
    private fun buildPredicateFusedGeneric(
        mr: MakeRecordIR,
        owner: CollectionKind?,
        classifier: ChainHofClassifier,
        allFunctions: Map<Hash, FunctionIR>,
        src: SourceInfo,
        ext: FrameExtender?,
        wrap: (MakeLambdaIR) -> SinkIR,
    ): FusedChainIR? {
        val srcField = NativeHofNames.srcFieldFor(owner)
        var srcNode: NodeIR? = null; var p: NodeIR? = null
        for (fld in mr.fields) when (fld.name) {
            srcField -> srcNode = fld.value; NativeHofNames.P -> p = fld.value
        }
        val srcInner = srcNode ?: return null
        val pLambda = asMakeLambda(p) ?: return null
        val (stages, source) = peelSource(srcInner, classifier, allFunctions, ext)
        val effectiveSource = cursorSource(source, owner, stages)
            ?: promoteOpaqueSource(source, owner, stages.isNotEmpty()) ?: return null
        val candidate = FusedChainIR(effectiveSource, stages, wrap(pLambda), src)
        return if (isEffectSafe(candidate, allFunctions)) candidate else null
    }

    /**
     * `seq::span { xs, p }` IS `take_while`, then the rest by count — and `take_while` fuses, where the span
     * native called `p` through an indirect call per element (15 081 ps/elem, seqops, against 668 for
     * take_while). Rewritten at the call site, where `p` is a lambda literal, into
     *     let l = __native_seq_take_while { xs, p }
     *     { l = l, r = __native_seq_drop { xs, n = __native_seq_size { xs = l } } }
     * with the take_while built as the fused chain (`RawSeq` -> TakeWhile -> ToSeq), the native as its fallback. `p` runs exactly as the native ran it: on each
     * prefix element and the first failure, once. Only for a source that is a plain read (it is read twice) and a
     * record-ABI call. 2026-12-24. MEZZE_NO_SPAN_REWRITE=1 turns it off.
     */
    private fun trySpanAsTakeWhile(node: NodeIR, ext: FrameExtender): NodeIR? {
        if (node !is CallNativeIR || node.args.isNotEmpty()) return null
        // Seq only. A LIST measured no gain (listops, 2026-12-24: one-pass native 17 337 ps/elem, rewritten
        // 17 077 — building the cons cells is the cost either way). Not deque: the fused sinks build a Seq or
        // a List, never a Deque.
        if (node.name != NativeHofNames.native(NativeHofNames.SEQ, "span")) return null
        val coll = NativeHofNames.SEQ
        if (System.getenv("MEZZE_NO_SPAN_REWRITE") != null) return null
        val mr = node.arg as? MakeRecordIR ?: return null
        var xs: NodeIR? = null; var p: NodeIR? = null
        for (fld in mr.fields) when (fld.name) { NativeHofNames.XS -> xs = fld.value; NativeHofNames.P -> p = fld.value }
        val src = xs ?: return null
        if (src !is ReadLocalIR && src !is ReadArgIR && src !is ReadCaptureIR) return null
        val pred = p ?: return null
        val pLambda = asMakeLambda(pred) ?: return null
        fun nat(op: String, vararg fields: Pair<String, NodeIR>): CallNativeIR {
            val name = NativeHofNames.native(coll, op)
            return CallNativeIR(
                name = name,
                arg = MakeRecordIR(fields.map { FieldIR(it.first, it.second) }, node.src),
                src = node.src,
                ownerKind = NativeHofNames.ownerOf(name),
                opKind = NativeHofNames.opOf(name),
            )
        }
        val slot = ext.reserve(SlotKind.OBJECT, "__span_l")
        val l = ReadLocalIR(slot, SlotKind.OBJECT, node.src)
        // The prefix is the fused chain itself: a BARE take_while (materialising, no sink after it) is not
        // something this walk fuses on its own — `size(take_while(...))` is, as a count — so it is built here.
        val takeWhileNative = nat(NativeHofNames.OP_TAKE_WHILE, NativeHofNames.XS to src, NativeHofNames.P to pred)
        val takeWhile = FusedChainIR(SourceIR.RawSeq(src), listOf(StageIR.TakeWhile(pLambda)), SinkIR.ToSeq, node.src)
            .copy(fallback = takeWhileNative)
        val rest = nat(NativeHofNames.OP_DROP, NativeHofNames.XS to src, "n" to nat("size", NativeHofNames.XS to l))
        return BlockIR(
            listOf(StmtIR.Let(slot, SlotKind.OBJECT, "__span_l$slot", Hash.ZERO, takeWhile, node.src)),
            MakeRecordIR(listOf(FieldIR("l", l), FieldIR("r", rest)), node.src),
            node.src,
        )
    }

    /**
     * `map::any` / `all` / `none` over a bare map: the entries walked through a PAIR cursor (keys and values in
     * parallel chunks), the `{ k, v }` predicate called with both from the loop's locals — the call a zip of a
     * map's keys and values already makes. The native called it through an indirect call per entry: 12.5-13.8
     * ns/elem (mapops, 2026-12-23). Bare maps only. `find` answers the matching entry as the `{ k, v }` record
     * the predicate was called with (emitFusedLoop, pair cursor).
     */
    private fun buildMapPairPredicate(mr: MakeRecordIR, node: CallNativeIR): FusedChainIR? {
        var m: NodeIR? = null; var p: NodeIR? = null
        for (fld in mr.fields) when (fld.name) { NativeHofNames.M -> m = fld.value; NativeHofNames.P -> p = fld.value }
        var src = m ?: return null
        val pLambda = asMakeLambda(p) ?: return null
        // A FILTER STAGE (or several) over the map: `map::any { m = map::filter { m, p = q } }` walks the entries
        // once with `q` as a `{ k, v }` filter — the emitter's zip-pair filter — instead of building the filtered
        // map first (2026-12-24). Outer-to-inner, as peelSource orders stages.
        val stages = mutableListOf<StageIR>()
        while (true) {
            val inner = src as? CallNativeIR ?: break
            if (inner.name != NativeHofNames.native(NativeHofNames.MAP, NativeHofNames.OP_FILTER) || inner.args.isNotEmpty()) break
            val imr = inner.arg as? MakeRecordIR ?: break
            var im: NodeIR? = null; var ip: NodeIR? = null
            for (fld in imr.fields) when (fld.name) { NativeHofNames.M -> im = fld.value; NativeHofNames.P -> ip = fld.value }
            val q = asMakeLambda(ip) ?: break
            stages.add(StageIR.Filter(q))
            src = im ?: break
        }
        val sink = when (node.opKind) {
            NativeOp.ANY -> SinkIR.Any(pLambda)
            NativeOp.ALL -> SinkIR.All(pLambda)
            NativeOp.NONE_MATCH -> SinkIR.None(pLambda)
            NativeOp.FIND -> SinkIR.Find(pLambda)   // the emitter answers the `{ k, v }` entry for a pair cursor
            else -> return null
        }
        return FusedChainIR(SourceIR.RawCursor(src, pairs = true), stages, sink, node.src)
    }

    /**
     * A BARE predicate sink (any / all / find / none / partition) over a deque, set or sorted set walks the
     * collection through a chunked cursor (SourceIR.RawCursor) instead of declining (2026-12-23). The native
     * called the predicate through an indirect call per element: 4-9 ns/elem against 0.18 for seq, measured
     * with a predicate that walks everything (perf/areas/fusion.md). The `to_seq` promotion stays refused
     * here — a copy up front turns a short-circuit exit into O(n) — and a cursor does not: it pulls a small
     * chunk at a time.
     *
     * WITH STAGES TOO (same day). A staged chain over these collections used to take the `to_seq` promotion;
     * bench/cases/cursorstages, n = 200 000, ps/elem, promotion -> cursor: deque filter+any full walk 3 242 ->
     * 1 701, sorted_set 5 531 -> 1 570, deque map+all 3 213 -> 1 746; every EARLY exit 3 600-5 400 -> 141-222
     * (the copy was the whole cost). A set of Ints' full walk was 4 723 -> 11 186 until its trie handed the
     * cursor raw longs (LongChunkFill) and CursorNext returned them as primitives: 7 036 now, against the
     * promotion's 3 908 — the copy reaches the vectorised long pipeline, the cursor the generic loop. KEPT
     * anyway, knowingly: that is a 1.8x constant on one full-walk shape, against the copy's O(n) on every
     * early exit (set filter+any stopping at once: 4 510 -> 163). OPEN: a long-typed cursor loop.
     */
    private fun cursorSource(source: SourceIR, owner: CollectionKind?, stages: List<StageIR>): SourceIR? =
        if (source is SourceIR.Opaque && System.getenv("MEZZE_NO_FUSED_CURSOR") == null &&
            (owner == CollectionKind.SET || owner == CollectionKind.SORTED_SET || owner == CollectionKind.DEQUE ||
                owner == CollectionKind.NONEMPTYLIST))
            SourceIR.RawCursor(source.expr)
        else null

    /** Build a FusedChainIR with a predicate sink (any/all/find/none/partition) from a native call record.
     *  Legacy: kept for the mono-wrapper peek-through path which passes the native name directly. */
    private fun buildPredicateFused(
        mr: MakeRecordIR,
        owner: CollectionKind?,
        classifier: ChainHofClassifier,
        allFunctions: Map<Hash, FunctionIR>,
        src: SourceInfo,
        ext: FrameExtender?,
        wrap: (MakeLambdaIR) -> SinkIR,
    ): FusedChainIR? {
        val srcField = NativeHofNames.srcFieldFor(owner)
        var srcNode: NodeIR? = null; var p: NodeIR? = null
        for (fld in mr.fields) when (fld.name) {
            srcField -> srcNode = fld.value; NativeHofNames.P -> p = fld.value
        }
        val srcInner = srcNode ?: return null
        val pLambda = asMakeLambda(p) ?: return null
        val (stages, source) = peelSource(srcInner, classifier, allFunctions, ext)
        val effectiveSource = promoteOpaqueSource(source, owner, stages.isNotEmpty()) ?: return null
        val candidate = FusedChainIR(effectiveSource, stages, wrap(pLambda), src)
        return if (isEffectSafe(candidate, allFunctions)) candidate else null
    }

    /** Build a FusedChainIR with a function sink (min_by/max_by) from a native call record. */
    private fun buildFunctionSinkFused(
        mr: MakeRecordIR,
        owner: CollectionKind?,
        classifier: ChainHofClassifier,
        allFunctions: Map<Hash, FunctionIR>,
        src: SourceInfo,
        ext: FrameExtender?,
        wrap: (MakeLambdaIR) -> SinkIR,
    ): FusedChainIR? {
        val srcField = NativeHofNames.srcFieldFor(owner)
        var srcNode: NodeIR? = null; var f: NodeIR? = null
        for (fld in mr.fields) when (fld.name) {
            srcField -> srcNode = fld.value; NativeHofNames.F -> f = fld.value
        }
        val srcInner = srcNode ?: return null
        val fLambda = asMakeLambda(f) ?: return null
        val (stages, source) = peelSource(srcInner, classifier, allFunctions, ext)
        val effectiveSource = promoteOpaqueSource(source, owner, stages.isNotEmpty()) ?: return null
        val candidate = FusedChainIR(effectiveSource, stages, wrap(fLambda), src)
        return if (isEffectSafe(candidate, allFunctions)) candidate else null
    }

    /** Build a FusedChainIR with a unary sink (first/last/min/max) from a native call record. */
    private fun buildUnarySinkFused(
        mr: MakeRecordIR,
        owner: CollectionKind?,
        classifier: ChainHofClassifier,
        allFunctions: Map<Hash, FunctionIR>,
        src: SourceInfo,
        ext: FrameExtender?,
        sink: SinkIR,
    ): FusedChainIR? {
        val srcField = NativeHofNames.srcFieldFor(owner)
        var srcNode: NodeIR? = null
        for (fld in mr.fields) { if (fld.name == srcField) srcNode = fld.value }
        val srcInner = srcNode ?: return null
        val (stages, source) = peelSource(srcInner, classifier, allFunctions, ext)
        val effectiveSource = promoteOpaqueSource(source, owner, stages.isNotEmpty()) ?: return null
        val candidate = FusedChainIR(effectiveSource, stages, sink, src)
        return if (isEffectSafe(candidate, allFunctions)) candidate else null
    }

    /**
     * True when the container's `map` REBUILDS under its own notion of element
     * identity, so it cannot be absorbed as a one-for-one map stage.
     *
     * A `SortedSet` re-sorts: its result's elements are `'b` and it is handed
     * `'b`'s comparator. A `Set` re-buckets: two sources that map to one value
     * become one element. A map STAGE does neither — it emits exactly one
     * element per input, in source order — so absorbing either silently
     * substitutes the source's identity for the target's.
     *
     * MEASURED, both as `MEZZE_CHAIN_CANONICALIZE=0` against the same program:
     * a descending set mapped to an ascending target came out descending
     * (known-bugs.md BUG 46), and `set::size(set::map(from_seq [2,3], _ -> 7))`
     * answered 2 where the set has one element.
     *
     * Distinct from [ownsItsOrdering], which is about ORDER alone and is what
     * the MIN and MAX sinks need.
     */
    private fun mapRebuildsUnderOwnIdentity(owner: CollectionKind?): Boolean =
        owner == CollectionKind.SORTED_SET || owner == CollectionKind.SET

    /** True when the container keeps an ordering INSIDE the data structure — it
     *  was handed the element's own comparator at construction and reuses it for
     *  every later query. Any rewrite that reaches such a container's elements
     *  through `to_seq` loses that comparator, so ordering-dependent sinks must
     *  not fuse over one. */
    private fun ownsItsOrdering(owner: CollectionKind?): Boolean =
        owner == CollectionKind.SORTED_SET

    /**
     * A FOLD over a bare set, sorted set or deque is promoted even with no stages —
     * the one exception to the "a copy with nothing to fuse is pure loss" rule below,
     * and only for the FOLD sink.
     *
     * The native fold of these three calls the folder through an indirect call with
     * the accumulator and the element boxed: ~11-13 ns an element. Copying the
     * elements out (`to_seq` hands back raw longs for an Int collection) and running
     * the compiled loop costs the copy, ~3.5 ns an element, and almost nothing else.
     * MEASURED 2026-12-18, `bench/cases/collfold`, `init = 1` so the fold is real, one
     * launcher, the two columns differing only in this rule, sums equal, ps/elem:
     *
     *                           native     promoted
     *   set, 200 000            12 680      4 087     3.1x
     *   sorted_set, 200 000     10 462      4 953     2.1x
     *   deque, 200 000          11 263      3 130     3.6x
     *   set max, 200 000        13 364      4 289     3.1x
     *   set, 2 000              12 288      2 990     4.1x
     *   sorted_set, 2 000        8 115      4 510     1.8x
     *   deque, 2 000             9 199      1 982     4.6x
     *
     * (Java, `HashSet<Long>` folded through a lambda: 3 423.)
     *
     * WHY ONLY THE FOLD SINK, and why two earlier measurements said the opposite. With
     * the rule lifted for EVERY sink, the `to_seq` call this promotion synthesises is
     * itself a chain — a ToSeq sink over a bare set — and was promoted in turn:
     * to_seq(to_seq(s)), emitted as a materialising loop that boxes each element into
     * an ArrayList (782 MB of Long in the profile). The promoted fold then cost what
     * the native one did, and an explicit `seq::fold { xs = set::to_seq { s } }` went
     * from 4 031 to 22 132. That, not the trie walk, is what the "mixed" table further
     * down measured.
     */
    private fun promotesBareFold(owner: CollectionKind?): Boolean =
        owner == CollectionKind.SET || owner == CollectionKind.SORTED_SET || owner == CollectionKind.DEQUE

    /**
     * Promote an Opaque source based on the native call's collection type.
     * Seq natives → RawSeq, list natives → RawList, set/sorted_set/deque →
     * synthesize a to_seq call → RawSeq, iter → reject (unknown concrete type).
     *
     * THE to_seq ROUTE IS A COPY, AND A COPY MUST BE PAID FOR. `RawSeq` and
     * `RawList` walk the structure where it lies; set, sorted_set and deque have
     * no such walk, so they were promoted by MATERIALISING the whole collection
     * into a Seq first — O(n) allocation on every chain. With stages to fuse,
     * that copy buys a tight loop. With NO stages it buys nothing, and it showed:
     *
     *   bench/cases/fuseall, fold over 1e6 elements, A/B on one CLI with
     *   MEZZE_CHAIN_CANONICALIZE=0 — "off" is the direct walk:
     *
     *     seq     14 763 ->     697 ps/elem   21x   FASTER fused
     *     list    18 252 ->   1 915           9.5x  FASTER fused
     *     deque   10 955 ->  71 508           6.5x  SLOWER fused
     *     set     26 776 -> 188 633           7.0x  SLOWER fused
     *
     * So fusion as shipped made a bare set or deque fold SEVEN TIMES slower than
     * not fusing it. Adding `nel` the same way measured 22x worse and was
     * reverted, which is what sent me to check the collections already on this
     * path.
     *
     * The guard is the one this file already applies to `size`, for the reason
     * stated there: "size on a materialised collection is O(1), and routing it
     * through a counting sink would make it O(n) — a regression dressed as an
     * optimisation". Two of this function's twelve call sites tested
     * `stages.isNotEmpty()` before calling; now the rule lives here, so none can
     * forget it.
     *
     * The STAGED case is left promoting, because that is what the measurement
     * covers — a bare fold. Whether copy-then-fuse beats a direct walk with two
     * callbacks is a separate question, and the answer for all four collections
     * is really a source that walks their own storage, as `RawList` does for
     * `list`. That needs a BDSL loop per storage, which is the follow-up.
     */
    private fun promoteOpaqueSource(
        source: SourceIR,
        owner: CollectionKind?,
        hasStages: Boolean,
    ): SourceIR? = when {
        source !is SourceIR.Opaque -> source
        owner == CollectionKind.SEQ -> SourceIR.RawSeq(source.expr)
        owner == CollectionKind.LIST -> SourceIR.RawList(source.expr)
        // Above the guard, and unlike the three below this synthesises no
        // `to_seq` copy — a byte array is already indexable. The guard asks
        // "is there anything to fuse"; for bytes the answer is yes even with
        // no stages, because the destination is `BuiltinSumBytes`, which
        // deletes the guest callback rather than fusing stages into it. The
        // emitter refuses any OTHER bytes shape, so a chain that cannot reach
        // that path falls back to the native fold instead of the generic loop.
        owner == CollectionKind.BYTES -> SourceIR.RawBytes(source.expr)
        // A copy with nothing to fuse is pure loss — RE-MEASURED 2026-12-18 for the one
        // case where it looked wrong. A set fold with a real callback is slow natively
        // (12 ns/elem: a non-inlined call and two boxings per element), so promoting
        // the set and running a compiled loop was tried behind a switch,
        // `bench/cases/setprobe` k11/k12, sums equal:
        //
        //                         native fold    promoted
        //   set, 200 000 elems     2 461 µs      3 416 µs     1.39x WORSE
        //   sorted_set, 200 000    2 086 µs      3 648 µs     1.75x WORSE
        //   set, 2 000 elems       22.7 µs       17.7 µs      1.28x better
        //   sorted_set, 2 000      21.2 µs       22.2 µs      no change
        //
        // THAT FIRST RUN WAS TAKEN WHILE FUSED LOOPS STILL READ INT ELEMENTS BOXED, so
        // it over-charged the promoted side. Re-run the same day after that was fixed
        // (the fused fold itself is then ~0.1 ns/elem):
        //
        //   set, 200 000 elems     2 469 µs      2 178 µs     1.13x better
        //   sorted_set, 200 000    2 083 µs      2 519 µs     1.21x WORSE
        //   set, 2 000 elems       23.4 µs       14.6 µs      1.60x better
        //   sorted_set, 2 000      20.9 µs       18.5 µs      1.13x better
        //
        // SUPERSEDED THE SAME EVENING for the FOLD sink — see `promotesBareFold`: both
        // tables above measured a promoted chain whose synthesised `to_seq` had itself
        // been fused into a boxing loop. The paragraph below is kept as it was written;
        // its conclusion ("bounded by the walk") is wrong for folds.
        //
        // Mixed, so this stays — but the reason is not the one first written here. The
        // copy does NOT box (`to_seq` hands out raw longs). With the loop nearly free,
        // ~11 ns/elem of promoted time is the COPY, and the copy is a walk of the trie:
        // set traversal is bounded by the walk, whichever side does it. Promoting
        // trades the per-element call for a second pass over memory.
        !hasStages -> null
        owner == CollectionKind.SET ->
            wrapAsSeqSource(source.expr, NativeHofNames.native(NativeHofNames.SET,
                NativeHofNames.OP_TO_SEQ), NativeHofNames.S)
        owner == CollectionKind.SORTED_SET ->
            wrapAsSeqSource(source.expr, NativeHofNames.native(NativeHofNames.SORTED_SET,
                NativeHofNames.OP_TO_SEQ), NativeHofNames.S)
        owner == CollectionKind.DEQUE ->
            wrapAsSeqSource(source.expr, NativeHofNames.native(NativeHofNames.DEQUE,
                NativeHofNames.OP_TO_SEQ), NativeHofNames.D)
        else -> {
            // THE REFUSAL THAT MATTERS, and this file's own header says it is
            // silent. An Opaque source is not itself a problem — every
            // collection whose concrete type is known gets promoted above. It
            // is reaching HERE, with a source the walk could not type, that
            // makes a pipeline run element-at-a-time with nothing anywhere
            // saying so. Every gap found in this effort arrived looking
            // identical: a chain that simply did not fuse.
            //
            // `MEZZE_TRACE_FUSION=1` names the native and the node, which is
            // what tells those cases apart. The same device as
            // MEZZE_TRACE_SELFTAIL and MEZZE_TRACE_WRAPPER, which between them
            // turned two of these from an afternoon into one run.
            if (System.getenv("MEZZE_TRACE_FUSION") != null) {
                val e = source.expr
                System.err.println(
                    "[fusion] refused: owner=" + owner +
                        " source=" + e::class.simpleName +
                        (if (e is CallNativeIR) ":" + e.name else "") +
                        (if (e is ReadLocalIR) ":slot=" + e.slot else "") +
                        (if (e is CallIndirectScalarIR || e is CallIndirectIR) ":through-a-slot" else "")
                )
            }
            null  // iter, or a collection whose concrete type is unknown
        }
    }

    /** Wrap a collection expression in a synthetic `to_seq` native call,
     *  producing a RawSeq source. Used for Set/SortedSet/Deque whose
     *  elements are the same as Seq but need a to_seq conversion step. */
    private fun wrapAsSeqSource(expr: NodeIR, toSeqNative: String, srcField: String): SourceIR.RawSeq {
        // Carries its kinds for the same reason the fold rewrite does: a
        // constructed native that omits them is a node every carried-decision
        // predicate silently declines. This one reaches `RawSeq` directly so
        // nothing re-interrogates it today, which is exactly why it would be
        // the one to rot.
        val call = CallNativeIR(
            name = toSeqNative,
            arg = MakeRecordIR(listOf(FieldIR(srcField, expr)), expr.src),
            src = expr.src,
            producesKind = CollectionKind.SEQ,
            ownerKind = NativeHofNames.ownerOf(toSeqNative),
            opKind = NativeHofNames.opOf(toSeqNative),
        )
        return SourceIR.RawSeq(call)
    }

    // ── Phase 3/5: effect-row safety gate ─────────────────────────────
    //
    // Phase 3 (original): reject any chain whose lambdas contain unhandled
    // PerformOpIR nodes. Conservative — prevents fusion of effectful chains.
    //
    // Phase 5 (current): allow effectful chains. The PerformD cached
    // specialization (handler-chain-stable Assumption + DirectCallNode)
    // makes effectful performs inside fused loops fast: handler resolved
    // once and cached for the loop's duration. Performs dispatch through
    // the existing handler chain unchanged during the loop.
    //
    // Still rejects: nothing — all FusedChainIR candidates pass. The
    // correctness argument: fused loops call lambda bodies as separate
    // functions (emitCallOneArg). PerformD inside those bodies dispatches
    // via the per-thread handler chain, which is stable during the loop
    // (no PushHandlerChain/PopHandlerChain in the fused loop driver).
    // HandleIR inside a lambda is balanced (push+pop within one iteration).
    // AbortPerformException propagates out identically to the unfused case.

    @Suppress("UNUSED_PARAMETER")
    private fun isEffectSafe(chain: FusedChainIR, allFunctions: Map<Hash, FunctionIR>): Boolean {
        return true
    }

    /**
     * `fold(chain(a, b), init, f)` -> `fold(b, fold(a, init, f), f)`, or null.
     *
     * WHY THIS IS THE SAME COMPUTATION. A left fold is defined by its order,
     * and `chain` concatenates: the elements of `a` in order, then those of
     * `b`. Folding `b` with the result of folding `a` as its seed visits
     * exactly the same elements in exactly the same order, applies `f` the same
     * number of times, and evaluates `init` once — inside the inner fold. The
     * folder is duplicated in the IR, never in the work.
     *
     * WHAT THE GUARD IS FOR, and it is not the folder. The rewrite moves WHEN
     * the second source expression is EVALUATED: `chain { a, b }` builds both
     * descriptors before folding anything, and afterwards `b` is built only
     * once the fold of `a` has finished. For a range or a map over a local that
     * is nothing, but an arbitrary expression could perform an effect, and this
     * pass has no effect analysis to lean on — `isEffectSafe` is a stub that
     * returns true. So both operands must be built from a small whitelist of
     * iterator constructors and stages over locals, captures and literals, and
     * anything else declines. A lambda is exempt: this rewrite cannot change
     * how often or in what order a stage's callback runs, only when the
     * descriptor holding it is allocated.
     *
     * Stages BETWEEN the fold and the chain are not handled: distributing them
     * over both halves is sound but duplicates each stage's lambda, and no row
     * measured needs it yet. Such a chain declines and stays as it was.
     */
    private fun trySequenceChainFold(node: NodeIR): NodeIR? {
        if (node !is CallNativeIR) return null
        if (node.name != "__native_iter_fold" || node.isScalarABI) return null
        val mr = node.arg as? MakeRecordIR ?: return null
        var src: NodeIR? = null; var init: NodeIR? = null; var f: NodeIR? = null
        for (fld in mr.fields) when (fld.name) {
            NativeHofNames.IT -> src = fld.value
            "init" -> init = fld.value
            "f" -> f = fld.value
        }
        val chain = src as? CallNativeIR ?: return null
        if (chain.name != "__native_iter_chain" || chain.isScalarABI) return null
        val initExpr = init ?: return null
        val folder = f ?: return null
        val chainRec = chain.arg as? MakeRecordIR ?: return null
        var a: NodeIR? = null; var b: NodeIR? = null
        for (fld in chainRec.fields) when (fld.name) {
            "a" -> a = fld.value
            "b" -> b = fld.value
        }
        val aExpr = a ?: return null
        val bExpr = b ?: return null
        if (!isLaterEvaluationSafe(aExpr) || !isLaterEvaluationSafe(bExpr)) return null

        // THE CARRIED DECISIONS COME ACROSS. Each rewritten half is the SAME
        // operation as `node` over a different source, so it carries `node`'s
        // own kinds verbatim. Omitting them is not cosmetic: `isFoldOp` reads
        // `opKind`/`ownerKind`, so a half without them is not recognised as a
        // fold and does not fuse — which is this rewrite undoing the 46.72x it
        // exists to produce. Measured as 15.6x lost on `chain+fold` before this
        // line carried them.
        fun foldOver(source: NodeIR, seed: NodeIR) = CallNativeIR(
            name = node.name,
            arg = MakeRecordIR(
                fields = listOf(
                    FieldIR(NativeHofNames.IT, source),
                    FieldIR("init", seed),
                    FieldIR("f", folder),
                ),
                src = mr.src,
            ),
            src = node.src,
            isPure = node.isPure,
            producesKind = node.producesKind,
            ownerKind = node.ownerKind,
            opKind = node.opKind,
        )
        return foldOver(bExpr, foldOver(aExpr, initExpr))
    }

    /** Iterator constructors and stages whose evaluation allocates a
     *  descriptor and nothing else — see [trySequenceChainFold]. */
    private val LATER_SAFE_NATIVES = setOf(
        "__native_iter_range", "__native_iter_range_step",
        "__native_iter_from_seq", "__native_iter_from_list",
        "__native_iter_map", "__native_iter_filter", "__native_iter_enumerate",
        "__native_iter_take", "__native_iter_drop",
        "__native_iter_take_while", "__native_iter_drop_while",
        "__native_iter_chain", "__native_iter_zip",
        "__native_iter_empty", "__native_iter_once",
    )

    /** True when evaluating [node] later than written cannot be observed —
     *  see [trySequenceChainFold] for why that is the question. */
    private fun isLaterEvaluationSafe(node: NodeIR): Boolean = when (node) {
        is ReadLocalIR, is ReadCaptureIR, is ReadArgIR -> true
        // A top-level binding, already initialised by the time any of this
        // runs. `let n = 10000000` arriving here as a global read is what
        // declined the first version of this rewrite outright.
        is ReadGlobalByHashIR, is ReadGlobalFnByHashIR -> true
        is LongLitIR, is DoubleLitIR, is BoolLitIR, is StringLitIR, is UnitLitIR -> true
        is MakeLambdaIR -> true
        is MakeRecordIR -> node.fields.all { isLaterEvaluationSafe(it.value) }
        is CallNativeIR ->
            node.name in LATER_SAFE_NATIVES
                && isLaterEvaluationSafe(node.arg)
                && node.args.all { isLaterEvaluationSafe(it) }
        else -> false
    }

    /**
     * Extract (sink, source-expr) from a call to a HOF whose classification
     * is [callee]. Handles both scalar-ABI (positional args, possibly with
     * trailing ability-dict arg) and record-ABI (single MakeRecord arg).
     * Returns null on any shape mismatch (partial application, wrong
     * arity, missing fields, etc.).
     */
    private fun extractSinkAndSource(
        call: CallDirectIR,
        callee: ChainHofClassifier.Callee,
    ): Pair<SinkIR, NodeIR>? = when (callee.kind) {
        ChainHofClassifier.HofKind.FOLD -> extractFold(call)
        ChainHofClassifier.HofKind.SUM -> extractSum(call)
        ChainHofClassifier.HofKind.SUM_FLOAT -> extractUnarySink(call, SinkIR.SumFloat)
        ChainHofClassifier.HofKind.PRODUCT -> extractUnarySink(call, SinkIR.Product)
        ChainHofClassifier.HofKind.PRODUCT_FLOAT -> extractUnarySink(call, SinkIR.ProductFloat)
        ChainHofClassifier.HofKind.FOR_EACH -> extractForEach(call)
        ChainHofClassifier.HofKind.COUNT -> extractCount(call)
        ChainHofClassifier.HofKind.REDUCE -> extractReduce(call)
        ChainHofClassifier.HofKind.ANY -> extractPredicateSink(call) { SinkIR.Any(it) }
        ChainHofClassifier.HofKind.ALL -> extractPredicateSink(call) { SinkIR.All(it) }
        ChainHofClassifier.HofKind.FIND -> extractPredicateSink(call) { SinkIR.Find(it) }
        ChainHofClassifier.HofKind.TO_SEQ -> extractUnarySink(call, SinkIR.ToSeq)
        ChainHofClassifier.HofKind.TO_LIST -> extractUnarySink(call, SinkIR.ToList)
        ChainHofClassifier.HofKind.NONE -> extractPredicateSink(call) { SinkIR.None(it) }
        ChainHofClassifier.HofKind.FIRST -> extractUnarySink(call, SinkIR.First)
        ChainHofClassifier.HofKind.LAST -> extractUnarySink(call, SinkIR.Last)
        ChainHofClassifier.HofKind.MIN -> extractUnarySink(call, SinkIR.Min)
        ChainHofClassifier.HofKind.MAX -> extractUnarySink(call, SinkIR.Max)
        ChainHofClassifier.HofKind.MIN_BY -> extractFunctionSink(call) { SinkIR.MinBy(it) }
        ChainHofClassifier.HofKind.MAX_BY -> extractFunctionSink(call) { SinkIR.MaxBy(it) }
        ChainHofClassifier.HofKind.PARTITION -> extractPredicateSink(call) { SinkIR.Partition(it) }
        ChainHofClassifier.HofKind.SCAN -> extractScan(call)
        ChainHofClassifier.HofKind.FIND_INDEX -> extractPredicateSink(call) { SinkIR.FindIndex(it) }
        // MAP/FILTER/TAKE/DROP/FROM_SEQ/TAKE_WHILE/DROP_WHILE aren't sinks —
        // they're peel targets. If we land here we're processing the wrong
        // callsite kind; refuse silently so the peel step handles it.
        ChainHofClassifier.HofKind.MAP,
        ChainHofClassifier.HofKind.FILTER,
        ChainHofClassifier.HofKind.TAKE,
        ChainHofClassifier.HofKind.DROP,
        ChainHofClassifier.HofKind.TAKE_WHILE,
        ChainHofClassifier.HofKind.DROP_WHILE,
        // A STAGE, never a sink: enumerate belongs to the peel, not here.
        ChainHofClassifier.HofKind.ENUMERATE,
        ChainHofClassifier.HofKind.FROM_SEQ -> null
    }

    /** iter::fold / seq::fold — expects (src, init, f) + optional trailing dict. */
    private fun extractFold(call: CallDirectIR): Pair<SinkIR, NodeIR>? {
        val (src, init, fRaw) = extractThreeArgs(call, srcNames = SRC_NAMES) ?: return null
        val fLambda = asMakeLambda(fRaw) ?: return null
        // Captures OK — emit-side handles them via capture slot remap.
        return SinkIR.Fold(init, fLambda) to src
    }

    /**
     * iter::sum { src = X } — equivalent to Fold(0, +). Since Phase 5c added
     * SinkIR.Sum, we can canonicalize the sum callsite directly without
     * synthesizing a folder lambda: return SinkIR.Sum + the raw src expr.
     * BDSL emit routes the resulting FusedChainIR to BuiltinSumRangeLong /
     * BuiltinSumLongSeq exactly like the seq::sum path.
     *
     * Expects arity 1 (record { src }) or 2 (scalar-ABI [src, dict]).
     */
    private fun extractSum(call: CallDirectIR): Pair<SinkIR, NodeIR>? {
        val args = call.args
        val srcExpr: NodeIR = if (call.isScalarABI) {
            // Scalar-ABI: [src] or [src, dict]
            if (args.size !in 1..2) return null
            args[0]
        } else {
            // Record-ABI: single MakeRecord{src}
            if (args.size != 1) return null
            val rec = args[0] as? MakeRecordIR ?: return null
            var src: NodeIR? = null
            for (fld in rec.fields) {
                if (fld.name in SRC_NAMES) src = fld.value
            }
            src ?: return null
        }
        return SinkIR.Sum to srcExpr
    }

    /** iter::for_each — (src, f) + optional trailing dict. */
    private fun extractForEach(call: CallDirectIR): Pair<SinkIR, NodeIR>? {
        val (src, fRaw) = extractTwoArgs(call, srcNames = SRC_NAMES, secondName = "f") ?: return null
        val fLambda = asMakeLambda(fRaw) ?: return null
        // Captures OK — emit-side handles them via capture slot remap.
        return SinkIR.ForEach(fLambda) to src
    }

    /** iter::count — (src, p) + optional trailing dict.
     *  count(xs, p) = filter(xs, p).count — we DON'T fold the predicate
     *  into a Count-with-predicate sink; instead we return src to the
     *  canonicalizer which will peel the source expression. The predicate
     *  is lost here because extractSinkAndSource only returns (sink, srcExpr);
     *  the caller peels stages from srcExpr. For count-with-predicate to work
     *  properly, the caller would need to inject a Filter stage. For now,
     *  handle the simple case: count is only useful as a sink when the
     *  predicate filtering is already a peeled stage in the chain. */
    private fun extractCount(call: CallDirectIR): Pair<SinkIR, NodeIR>? {
        val args = call.args
        // Try to extract just the source (ignore predicate — it should
        // already be a filter stage peeled by the caller).
        val srcExpr: NodeIR = if (call.isScalarABI) {
            if (args.isEmpty()) return null
            args[0]
        } else {
            if (args.size != 1) return null
            val rec = args[0] as? MakeRecordIR ?: return null
            var src: NodeIR? = null
            for (fld in rec.fields) {
                if (fld.name in SRC_NAMES) src = fld.value
            }
            src ?: return null
        }
        return SinkIR.Count to srcExpr
    }

    /** iter::reduce — (src, f) + optional trailing dict. */
    private fun extractReduce(call: CallDirectIR): Pair<SinkIR, NodeIR>? {
        val (src, fRaw) = extractTwoArgs(call, srcNames = SRC_NAMES, secondName = "f") ?: return null
        val fLambda = asMakeLambda(fRaw) ?: return null
        // Captures OK — emit-side handles them via capture slot remap.
        return SinkIR.Reduce(fLambda) to src
    }

    /** any/all/find/none/partition — (src, p) + optional trailing dict. Predicate sinks. */
    private fun extractPredicateSink(
        call: CallDirectIR,
        wrap: (MakeLambdaIR) -> SinkIR,
    ): Pair<SinkIR, NodeIR>? {
        val (src, pRaw) = extractTwoArgs(call, srcNames = SRC_NAMES, secondName = NativeHofNames.P) ?: return null
        val pLambda = asMakeLambda(pRaw) ?: return null
        return wrap(pLambda) to src
    }

    /** min_by/max_by — (src, f) + optional trailing dict. Function sinks. */
    private fun extractFunctionSink(
        call: CallDirectIR,
        wrap: (MakeLambdaIR) -> SinkIR,
    ): Pair<SinkIR, NodeIR>? {
        val (src, fRaw) = extractTwoArgs(call, srcNames = SRC_NAMES, secondName = NativeHofNames.F) ?: return null
        val fLambda = asMakeLambda(fRaw) ?: return null
        return wrap(fLambda) to src
    }

    /** scan(src, init, f) — fold-like sink producing seq. */
    private fun extractScan(call: CallDirectIR): Pair<SinkIR, NodeIR>? {
        val (src, init, fRaw) = extractThreeArgs(call, srcNames = SRC_NAMES) ?: return null
        val fLambda = asMakeLambda(fRaw) ?: return null
        return SinkIR.Scan(init, fLambda) to src
    }

    /** to_seq/to_list — unary (src) sinks. */
    private fun extractUnarySink(call: CallDirectIR, sink: SinkIR): Pair<SinkIR, NodeIR>? {
        val args = call.args
        val srcExpr: NodeIR = if (call.isScalarABI) {
            if (args.isEmpty()) return null
            args[0]
        } else {
            if (args.size != 1) return null
            val rec = args[0] as? MakeRecordIR ?: return null
            var src: NodeIR? = null
            for (fld in rec.fields) {
                if (fld.name in SRC_NAMES) src = fld.value
            }
            src ?: return null
        }
        return sink to srcExpr
    }

    /** Field names that mean "the collection source position". */
    private val SRC_NAMES = NativeHofNames.SRC_FIELDS

    /**
     * Extract 3 positional or named args (source, init, f) from a call.
     * Accepts trailing extra positional args (ability dict slots).
     */
    private fun extractThreeArgs(
        call: CallDirectIR,
        srcNames: Set<String>,
    ): Triple<NodeIR, NodeIR, NodeIR>? {
        val args = call.args
        if (call.isScalarABI) {
            // Scalar ABI: [src, init, f] or [src, init, f, dict].
            if (args.size != 3 && args.size != 4) return null
            return Triple(args[0], args[1], args[2])
        }
        // Record ABI: single MakeRecord with fields [src|xs|it, init, f].
        if (args.size != 1) return null
        val rec = args[0] as? MakeRecordIR ?: return null
        var src: NodeIR? = null; var init: NodeIR? = null; var f: NodeIR? = null
        for (fld in rec.fields) {
            when (fld.name) {
                in srcNames -> src = fld.value
                "init" -> init = fld.value
                "f" -> f = fld.value
            }
        }
        return if (src != null && init != null && f != null) Triple(src, init, f) else null
    }

    private fun extractTwoArgs(
        call: CallDirectIR,
        srcNames: Set<String>,
        secondName: String,
    ): Pair<NodeIR, NodeIR>? {
        val args = call.args
        if (call.isScalarABI) {
            if (args.size != 2 && args.size != 3) return null
            return args[0] to args[1]
        }
        if (args.size != 1) return null
        val rec = args[0] as? MakeRecordIR ?: return null
        var src: NodeIR? = null; var second: NodeIR? = null
        for (fld in rec.fields) {
            when (fld.name) {
                in srcNames -> src = fld.value
                secondName -> second = fld.value
            }
        }
        return if (src != null && second != null) src to second else null
    }

    /**
     * Fold a `drop` that is applied directly to a counted range into the
     * range's start, so the stage disappears.
     *
     * `range{start, end}` yields `start + i`, so skipping the first k elements
     * is exactly `range{start + k, end}` — and when k exceeds the length the
     * element count `end - start` goes negative, which the loops already treat
     * as empty, so an over-drop needs no clamp.
     *
     * WHY IT IS WORTH A PEEPHOLE: `FusedLongPipeline` has no drop stage at all,
     * so one drop sent the whole pipeline to the general scalar loop — measured
     * 658 ps/elem for `drop+map` against 88 for the same map alone, a 7x cliff
     * bought by a stage that does nothing but move the start. Folding it keeps
     * the vectorised path.
     *
     * ONLY THE FIRST-APPLIED STAGE QUALIFIES. Stages are outer-to-inner, so the
     * innermost is the LAST element: a drop with a map or filter below it
     * applies to transformed or filtered elements, where the range's own
     * positions no longer say which elements to skip.
     *
     * Step ranges are left alone. `drop` on one is `start + k*step`, which is
     * expressible, but its element count is computed differently and that is
     * not verified here — a stepped range keeps the general loop.
     */
    private fun foldLeadingDropIntoRange(
        stages: List<StageIR>,
        source: SourceIR,
    ): Pair<List<StageIR>, SourceIR> {
        var stagesOut = stages
        var src = source
        while (stagesOut.isNotEmpty()) {
            val innermost = stagesOut.last()
            if (innermost !is StageIR.Drop) break
            val range = src as? SourceIR.RangeSeq ?: break
            src = SourceIR.RangeSeq(
                InlineBinaryOpIR(InlineOp.ADD, range.start, innermost.n, range.start.src),
                range.end,
            )
            stagesOut = stagesOut.dropLast(1)
        }
        return stagesOut to src
    }

    /**
     * Peel iter::map / iter::filter / iter::from_seq layers off
     * [sourceExpr] and classify the resulting terminal expression as
     * a [SourceIR].
     *
     * STAGE ORDER IS OUTER-TO-INNER — `stages[0]` is the stage closest to the
     * SINK, i.e. the one applied LAST. The peel walks the nesting inward and
     * `xs.map(f).filter(p)` nests as `filter(map(xs))`, so the predicate is met
     * first and lands at index 0. `BytecodeCompiler.emitCanonicalIterChain`
     * reverses the list once it has classified the stages, and from there on
     * everything downstream — the fused loop's emission order, the
     * `filterFirst` flag, the take-after-filter refusal — reads application
     * order.
     *
     * ANYTHING THAT BUILDS A STAGE LIST BY HAND MUST MATCH THIS. A stage that
     * runs LAST goes at the FRONT. Appending one instead makes it run FIRST,
     * which is how `range{0,5}.map{*10}.count{<40}` counted RAW elements and
     * answered 5 where the answer is 4 — the predicate the user wrote for
     * mapped values was tested against the source. A wrong number, no
     * diagnostic.
     *
     * MVP scope: handles CallDirect to iter::map/filter/from_seq only.
     * Inlined MakeRecord descriptor shapes (post-inliner) are the
     * next step — TODO.
     */
    private fun peelSource(
        sourceExpr: NodeIR,
        classifier: ChainHofClassifier,
        allFunctions: Map<Hash, FunctionIR> = emptyMap(),
        ext: FrameExtender? = null,
    ): Pair<List<StageIR>, SourceIR> {
        val stages = mutableListOf<StageIR>()
        var current = sourceExpr
        var guard = 0
        while (guard < 16) {
            guard++
            // Try each peel in priority order. If any fires, update
            // `current` to the peeled inner expression and re-loop.
            val mapPeeled = tryPeelIterMap(current, classifier)
            if (mapPeeled != null) {
                stages.add(StageIR.Map(mapPeeled.first))
                current = mapPeeled.second
                continue
            }
            val filterPeeled = tryPeelIterFilter(current, classifier)
            if (filterPeeled != null) {
                stages.add(StageIR.Filter(filterPeeled.first))
                current = filterPeeled.second
                continue
            }
            val enumPeeled = tryPeelIterEnumerate(current, classifier)
            if (enumPeeled != null) {
                stages.add(StageIR.Enumerate)
                current = enumPeeled
                continue
            }
            val zipPeeled = tryPeelIterZip(current, classifier, allFunctions, ext)
            if (zipPeeled != null) {
                stages.add(StageIR.Zip(zipPeeled.second))
                current = zipPeeled.first
                continue
            }
            val flatMapPeeled = tryPeelIterFlatMap(current, classifier, allFunctions, ext)
            if (flatMapPeeled != null) {
                stages.add(StageIR.FlatMap(flatMapPeeled.second, flatMapPeeled.third))
                current = flatMapPeeled.first
                continue
            }
            val takePeeled = tryPeelIterTake(current, classifier)
            if (takePeeled != null) {
                stages.add(StageIR.Take(takePeeled.first))
                current = takePeeled.second
                continue
            }
            val dropPeeled = tryPeelIterDrop(current, classifier)
            if (dropPeeled != null) {
                stages.add(StageIR.Drop(dropPeeled.first))
                current = dropPeeled.second
                continue
            }
            val takeWhilePeeled = tryPeelTakeWhile(current, classifier)
            if (takeWhilePeeled != null) {
                stages.add(StageIR.TakeWhile(takeWhilePeeled.first))
                current = takeWhilePeeled.second
                continue
            }
            val dropWhilePeeled = tryPeelDropWhile(current, classifier)
            if (dropWhilePeeled != null) {
                stages.add(StageIR.DropWhile(dropWhilePeeled.first))
                current = dropWhilePeeled.second
                continue
            }
            val fromSeqPeeled = tryPeelIterFromSeq(current, classifier)
            if (fromSeqPeeled != null) {
                // from_seq terminates the iter chain — the peeled inner is
                // now a Seq expression. Classify it and return.
                //
                // AN OPAQUE SEQ IS STILL A SEQ (2026-12-22). `from_seq` takes `['a]` and its native accepts
                // only a MezzeSeq, so whatever the inner expression is, it is indexable — but it came back
                // Opaque for anything that is not a range or a seq native (a parameter, a local), and an
                // ITER sink rejects an Opaque source. `iter::to_seq(iter::filter(iter::from_seq xs))`
                // therefore ran three record-ABI natives: `bench/cases/filtercap` k6 11 462 ps/elem against
                // 807 for the same filter spelled with `seq::`.
                // ONLY WITH A STAGE, the rule the list and set promotions follow: `iter::count(from_seq xs)`
                // with nothing to fuse is faster as the native (iterops k14 285-357 ps/elem) than as a fused
                // generic walk (688-784).
                val terminal = classifyTerminalSource(fromSeqPeeled, allFunctions)
                return foldLeadingDropIntoRange(stages,
                    if (terminal is SourceIR.Opaque && stages.isNotEmpty()) SourceIR.RawSeq(terminal.expr) else terminal)
            }
            // Nothing peeled. If this is a call to a forwarding wrapper,
            // look through it and try again — the stages may be on the other
            // side of the call. Without this retry a pipeline split across a
            // function boundary classified its source as Opaque and fused
            // nothing. Bounded by the same `guard` as every other peel.
            if (current is CallDirectIR) {
                val peeked = peekThroughMonoWrapper(current, allFunctions, ext)
                if (peeked != null) {
                    current = peeked
                    continue
                }
            }
            // Nothing peeled — treat current as the terminal source.
            return foldLeadingDropIntoRange(stages, classifyTerminalSource(current, allFunctions))
        }
        // Guard exhausted — chain too deep. Bail with what we have.
        return foldLeadingDropIntoRange(stages, classifyTerminalSource(current, allFunctions))
    }

    /** Recognize `__native_seq_range` / `__native_iter_range` for a fusable
     *  counted loop, or wrap anything else as RawSeq (seq indexed loop)
     *  or Opaque (unknown). Also peeks through CallDirect mono wrappers
     *  that the TrivialWrapperInliner didn't inline (same pattern as
     *  peekThroughMonoWrapper: baked MakeLambdaIR prevents inlining). */
    private fun classifyTerminalSource(
        expr: NodeIR,
        allFunctions: Map<Hash, FunctionIR> = emptyMap(),
    ): SourceIR {
        val effective = if (expr is CallDirectIR && allFunctions.isNotEmpty()) {
            peekThroughMonoWrapper(expr, allFunctions, /*ext=*/ null) ?: expr
        } else expr
        if (effective is CallNativeIR
            && (effective.name == "__native_seq_range" || effective.name == "__native_iter_range")) {
            // Both scalar-ABI (args=[start, end]) and record-ABI (arg
            // = MakeRecord{start, end}) shapes exist.
            if (effective.isScalarABI && effective.args.size == 2) {
                return SourceIR.RangeSeq(effective.args[0], effective.args[1])
            }
            val rec = effective.arg as? MakeRecordIR
            if (rec != null) {
                var start: NodeIR? = null; var end: NodeIR? = null
                for (fld in rec.fields) {
                    when (fld.name) {
                        "start" -> start = fld.value
                        "end" -> end = fld.value
                    }
                }
                if (start != null && end != null) return SourceIR.RangeSeq(start, end)
            }
        }
        if (effective is CallNativeIR
            && (effective.name == "__native_seq_range_step" || effective.name == "__native_iter_range_step")) {
            if (effective.isScalarABI && effective.args.size == 3) {
                return SourceIR.RangeStepSeq(effective.args[0], effective.args[1], effective.args[2])
            }
            val rec = effective.arg as? MakeRecordIR
            if (rec != null) {
                var start: NodeIR? = null; var end: NodeIR? = null; var step: NodeIR? = null
                for (fld in rec.fields) {
                    when (fld.name) {
                        "start" -> start = fld.value
                        "end" -> end = fld.value
                        "step" -> step = fld.value
                    }
                }
                if (start != null && end != null && step != null) {
                    return SourceIR.RangeStepSeq(start, end, step)
                }
            }
        }
        // Only __native_seq_* calls (except range, handled above) produce
        // MezzeSeq values. __native_list_*, __native_deque_*, etc. produce
        // non-Seq types — BuiltinSumLongSeq/SeqSize would crash on them.
        // A SEQ SOURCE IS ONE THAT RETURNS A SEQ, which the node now says.
        //
        // This used to read the native's NAME —
        // `effective.name.startsWith("__native_seq_")` — and take the module
        // for the return type. Six natives in the seq module hand back a
        // DIFFERENT collection (`to_list`, `to_set`, `to_deque`,
        // `to_sorted_set`, `to_map`, `to_sorted_map`), so a chain whose source
        // peeled down to one of them was tagged RawSeq and the generic fused
        // loop then read it with `SeqSize` and an indexed `SeqGet`:
        //
        //     seq::size { xs = set::to_seq { s = seq::to_set { xs = xs } } }
        //
        // threw `UnsupportedSpecializationException … SeqSize_Node …
        // [MezzeSet]` on a two-element seq. Binding each step to a `let` was
        // fine and `MEZZE_CHAIN_CANONICALIZE=0` answered correctly, which is
        // what placed the fault here rather than in either native.
        //
        // BOTH DECISIONS, and the second one is not redundant.
        //
        // `producesKind == SEQ` alone is NOT enough, which the suite said
        // before this did: a native's declared return type being `[a]` does not
        // make its runtime value a `MezzeSeq`. `__native_nel_to_seq` is typed
        // `[a]` and hands back a bare `Object[]` — a seq is EITHER
        // representation and the natives coerce — so tagging it RawSeq fed
        // `BuiltinSumLongSeq` an `Object[]` and threw. Two
        // `BytesNelIterableTest` cases caught exactly that.
        //
        // So the rule stays what it always was — a native of the SEQ module,
        // whose values are MezzeSeq — and only stops being wrong about the six
        // `seq::to_*` conversions, which are owned by seq and produce something
        // else. Both halves are carried decisions; neither reads the spelling.
        if (effective is CallNativeIR
            && effective.ownerKind == CollectionKind.SEQ
            && effective.producesKind == CollectionKind.SEQ
        ) {
            return SourceIR.RawSeq(effective)
        }
        return SourceIR.Opaque(expr)
    }

    /**
     * iter::map has params `[src, f]`. Recognize both call forms:
     * - CallDirectIR(iter::map) with args [srcExpr, fExpr] (scalar-ABI)
     *   or single MakeRecord{src, f} (record-ABI)
     * - CallDirectIR may also have a trailing ability-dict arg (3 args
     *   scalar-ABI, 2 fields record-ABI + extra…) — accept.
     */
    private fun tryPeelIterMap(
        node: NodeIR,
        classifier: ChainHofClassifier,
    ): Pair<MakeLambdaIR, NodeIR>? {
        // Native map stage for any element-based collection — record-ABI only.
        if (node is CallNativeIR
            && node.isElementOp(NativeOp.MAP)
            && !node.isScalarABI) {
            // A SET'S OR SORTED SET'S `map` IS NOT A MAP STAGE. Both REBUILD
            // under their own notion of element identity: a sorted set re-sorts
            // by `'b`'s comparator, a set re-buckets by `'b`'s equality so two
            // sources mapping to one value become one element. A map stage does
            // neither — one element out per element in, in source order.
            //
            // Measured, each by rebuilding the same program with
            // MEZZE_CHAIN_CANONICALIZE=0: `sorted_set::map` from a descending
            // set to an ascending target came out descending (known-bugs.md
            // BUG 46), and `set::size(set::map(from_seq [2,3], _ -> 7))`
            // answered 2 for a set holding one element.
            //
            // The ORDERING half was found first and fixed with
            // `ownsItsOrdering`, which the MIN and MAX sinks already consulted;
            // the identity half followed from asking what else that reasoning
            // covers. Refusing declines the chain to the native call, which is
            // what the expression means.
            if (mapRebuildsUnderOwnIdentity(node.ownerKind)) return null
            val mr = node.arg as? MakeRecordIR ?: return null
            val srcField = NativeHofNames.srcFieldFor(node.ownerKind)
            var src: NodeIR? = null; var f: NodeIR? = null
            for (fld in mr.fields) when (fld.name) {
                srcField -> src = fld.value
                "f"  -> f  = fld.value
            }
            val srcInner = src ?: return null
            val fLambda = asMakeLambda(f) ?: return null
            // Captures are OK: emit-side classifier + emit remap captured
            // reads to the enclosing frame slots (captures[i].slot).
            return fLambda to srcInner
        }
        if (node !is CallDirectIR) return null
        val callee = classifier.lookup(node.targetHash) ?: return null
        if (callee.kind != ChainHofClassifier.HofKind.MAP) return null
        val extracted = extractTwoArgs(node, srcNames = SRC_NAMES, secondName = "f") ?: return null
        val (srcInner, fRaw) = extracted
        val fLambda = asMakeLambda(fRaw) ?: return null
        // Captures OK; see comment above.
        return fLambda to srcInner
    }

    private fun tryPeelIterFilter(
        node: NodeIR,
        classifier: ChainHofClassifier,
    ): Pair<MakeLambdaIR, NodeIR>? {
        // Native filter stage for any element-based collection — record-ABI only.
        if (node is CallNativeIR
            && node.isElementOp(NativeOp.FILTER)
            && !node.isScalarABI) {
            val mr = node.arg as? MakeRecordIR ?: return null
            val srcField = NativeHofNames.srcFieldFor(node.ownerKind)
            var src: NodeIR? = null; var p: NodeIR? = null
            for (fld in mr.fields) when (fld.name) {
                srcField -> src = fld.value
                "p"  -> p  = fld.value
            }
            val srcInner = src ?: return null
            val pLambda = asMakeLambda(p) ?: return null
            // Captures OK; see comment on tryPeelIterMap.
            return pLambda to srcInner
        }
        if (node !is CallDirectIR) return null
        val callee = classifier.lookup(node.targetHash) ?: return null
        if (callee.kind != ChainHofClassifier.HofKind.FILTER) return null
        val extracted = extractTwoArgs(node, srcNames = SRC_NAMES, secondName = "p") ?: return null
        val (srcInner, pRaw) = extracted
        val pLambda = asMakeLambda(pRaw) ?: return null
        // Captures OK; see comment above.
        return pLambda to srcInner
    }

    /** take { src = <src>, n = <count> } — returns (nExpr, srcExpr). */
    /**
     * Peel an `enumerate` layer, which has a source and no callback.
     *
     * Returns the inner source. The stage itself carries nothing: the index is
     * the loop's counter, and the `{i, val}` record it nominally produces is
     * never built — the emitter resolves a downstream `x.val` to the element and
     * `x.i` to that counter. A chain containing `.enumerate{}` previously could
     * not be peeled at all, so it fused nothing and allocated a record per
     * element: 124247 ps/elem against 93 for the shapes that fuse.
     */
    private fun tryPeelIterEnumerate(
        node: NodeIR,
        classifier: ChainHofClassifier,
    ): NodeIR? {
        if (node is CallNativeIR
            && node.isElementOp(NativeOp.ENUMERATE)
            && !node.isScalarABI) {
            val mr = node.arg as? MakeRecordIR ?: return null
            if (mr.fields.size != 1) return null
            val fld = mr.fields[0]
            if (fld.name !in NativeHofNames.SRC_FIELDS) return null
            return fld.value
        }
        if (node !is CallDirectIR) return null
        val callee = classifier.lookup(node.targetHash) ?: return null
        if (callee.kind != ChainHofClassifier.HofKind.ENUMERATE) return null
        if (node.isScalarABI) {
            if (node.args.size != 1) return null
            return node.args[0]
        }
        val rec = node.args.singleOrNull() as? MakeRecordIR ?: return null
        val srcFld = rec.fields.singleOrNull { it.name in SRC_NAMES } ?: return null
        return srcFld.value
    }

    /**
     * `zip(a, b)` as its FIRST source plus the second, or null.
     *
     * The second source is classified by this same machinery, recursively, and
     * must come back with no stages of its own — `zip(a, map(f, b))` would need
     * b's pipeline driven through the same loop, which is separate work.
     * Declining sends the chain to the real pipeline: correct, merely slower.
     *
     * An Opaque second source is refused for the reason every Opaque is: the
     * runtime value could be any collection and the loop reads it by index.
     *
     * Only the record ABI. A scalar-ABI zip has its two sources in positional
     * args and nothing downstream has been taught that shape yet.
     */
    private fun tryPeelIterZip(
        node: NodeIR,
        classifier: ChainHofClassifier,
        allFunctions: Map<Hash, FunctionIR>,
        ext: FrameExtender?,
    ): Pair<NodeIR, SourceIR>? {
        if (node !is CallNativeIR) return null
        if (!node.isElementOp(NativeOp.ZIP) || node.isScalarABI) return null
        val mr = node.arg as? MakeRecordIR ?: return null
        var a: NodeIR? = null
        var b: NodeIR? = null
        for (fld in mr.fields) when (fld.name) {
            "a" -> a = fld.value
            "b" -> b = fld.value
            // An unexpected field means this is not the shape being priced.
            else -> return null
        }
        val first = a ?: return null
        val secondExpr = b ?: return null
        val (secondStages, secondSource) = peelSource(secondExpr, classifier, allFunctions, ext)
        if (secondStages.isNotEmpty()) return null
        if (secondSource is SourceIR.Opaque) return null
        return first to secondSource
    }

    /**
     * `flat_map { it, f }` — the outer source, the lambda, and the lambda's
     * body classified AS A SOURCE.
     *
     * The body is looked up rather than read off the call because `f` arrives
     * as a [MakeLambdaIR], a hash into [allFunctions]; its body is what has to
     * classify. `{ x } -> iter::range { start = x, end = x + 10 }` becomes
     * `RangeSeq(ReadLocal(x), x + 10)`, whose expressions READ THE LAMBDA'S
     * PARAMETER — the outer element — which the emitter binds before evaluating
     * them.
     *
     * REFUSALS, each because the emitter cannot express it:
     *  - a lambda with CAPTURES, since the inner bounds are emitted inline into
     *    the loop and a capture has no frame there;
     *  - an inner pipeline with STAGES of its own, as `tryPeelIterZip` refuses
     *    for the same reason: `flat_map(xs, map(f, range))` would need a second
     *    stage list threaded through the inner loop;
     *  - an Opaque inner, which is a value typed `Iter` that the pass cannot
     *    see into.
     * A refusal declines the whole chain, which is the behaviour before this
     * peel existed, so nothing it rejects gets worse.
     */
    private fun tryPeelIterFlatMap(
        node: NodeIR,
        classifier: ChainHofClassifier,
        allFunctions: Map<Hash, FunctionIR>,
        ext: FrameExtender?,
    ): Triple<NodeIR, MakeLambdaIR, SourceIR>? {
        if (node !is CallNativeIR) return null
        if (!node.isElementOp(NativeOp.FLAT_MAP) || node.isScalarABI) return null
        val mr = node.arg as? MakeRecordIR ?: return null
        var outer: NodeIR? = null
        var f: NodeIR? = null
        for (fld in mr.fields) when (fld.name) {
            "it" -> outer = fld.value
            "f" -> f = fld.value
            // An unexpected field means this is not the shape being priced.
            else -> return null
        }
        val outerExpr = outer ?: return null
        val lambda = f as? MakeLambdaIR ?: return null
        if (lambda.captures.isNotEmpty()) return null
        val fnIr = allFunctions[lambda.functionHash] ?: return null
        if (fnIr.paramSlots.size != 1 || fnIr.captureSlots.isNotEmpty()) return null
        val (innerStages, innerSource) = peelSource(fnIr.body, classifier, allFunctions, ext)
        if (innerStages.isNotEmpty()) return null
        if (innerSource is SourceIR.Opaque) return null
        return Triple(outerExpr, lambda, innerSource)
    }

    private fun tryPeelIterTake(
        node: NodeIR,
        classifier: ChainHofClassifier,
    ): Pair<NodeIR, NodeIR>? {
        // Native take for any element-based collection — record-ABI only.
        if (node is CallNativeIR
            && node.isElementOp(NativeOp.TAKE)
            && !node.isScalarABI) {
            val mr = node.arg as? MakeRecordIR ?: return null
            val srcField = NativeHofNames.srcFieldFor(node.ownerKind)
            var src: NodeIR? = null; var n: NodeIR? = null
            for (fld in mr.fields) when (fld.name) {
                srcField -> src = fld.value
                "n"  -> n  = fld.value
            }
            val srcInner = src ?: return null
            val nExpr = n ?: return null
            return nExpr to srcInner
        }
        if (node !is CallDirectIR) return null
        val callee = classifier.lookup(node.targetHash) ?: return null
        if (callee.kind != ChainHofClassifier.HofKind.TAKE) return null
        val extracted = extractTwoArgs(node, srcNames = SRC_NAMES, secondName = "n") ?: return null
        return extracted.second to extracted.first
    }

    /** drop { src = <src>, n = <count> } — returns (nExpr, srcExpr). */
    private fun tryPeelIterDrop(
        node: NodeIR,
        classifier: ChainHofClassifier,
    ): Pair<NodeIR, NodeIR>? {
        // Native drop for any element-based collection — record-ABI only.
        if (node is CallNativeIR
            && node.isElementOp(NativeOp.DROP)
            && !node.isScalarABI) {
            val mr = node.arg as? MakeRecordIR ?: return null
            val srcField = NativeHofNames.srcFieldFor(node.ownerKind)
            var src: NodeIR? = null; var n: NodeIR? = null
            for (fld in mr.fields) when (fld.name) {
                srcField -> src = fld.value
                "n"  -> n  = fld.value
            }
            val srcInner = src ?: return null
            val nExpr = n ?: return null
            return nExpr to srcInner
        }
        if (node !is CallDirectIR) return null
        val callee = classifier.lookup(node.targetHash) ?: return null
        if (callee.kind != ChainHofClassifier.HofKind.DROP) return null
        val extracted = extractTwoArgs(node, srcNames = SRC_NAMES, secondName = NativeHofNames.N) ?: return null
        return extracted.second to extracted.first
    }

    /** take_while { src = <src>, p = <pred> } — returns (predLambda, srcExpr). */
    private fun tryPeelTakeWhile(
        node: NodeIR,
        classifier: ChainHofClassifier,
    ): Pair<MakeLambdaIR, NodeIR>? {
        if (node is CallNativeIR
            && node.isElementOp(NativeOp.TAKE_WHILE)
            && !node.isScalarABI) {
            val mr = node.arg as? MakeRecordIR ?: return null
            var src: NodeIR? = null; var p: NodeIR? = null
            for (fld in mr.fields) when (fld.name) {
                in SRC_NAMES -> src = fld.value
                NativeHofNames.P -> p = fld.value
            }
            val srcInner = src ?: return null
            val pLambda = asMakeLambda(p) ?: return null
            return pLambda to srcInner
        }
        if (node !is CallDirectIR) return null
        val callee = classifier.lookup(node.targetHash) ?: return null
        if (callee.kind != ChainHofClassifier.HofKind.TAKE_WHILE) return null
        val extracted = extractTwoArgs(node, srcNames = SRC_NAMES, secondName = NativeHofNames.P) ?: return null
        val pLambda = asMakeLambda(extracted.second) ?: return null
        return pLambda to extracted.first
    }

    /** drop_while { src = <src>, p = <pred> } — returns (predLambda, srcExpr). */
    private fun tryPeelDropWhile(
        node: NodeIR,
        classifier: ChainHofClassifier,
    ): Pair<MakeLambdaIR, NodeIR>? {
        if (node is CallNativeIR
            && node.isElementOp(NativeOp.DROP_WHILE)
            && !node.isScalarABI) {
            val mr = node.arg as? MakeRecordIR ?: return null
            var src: NodeIR? = null; var p: NodeIR? = null
            for (fld in mr.fields) when (fld.name) {
                in SRC_NAMES -> src = fld.value
                NativeHofNames.P -> p = fld.value
            }
            val srcInner = src ?: return null
            val pLambda = asMakeLambda(p) ?: return null
            return pLambda to srcInner
        }
        if (node !is CallDirectIR) return null
        val callee = classifier.lookup(node.targetHash) ?: return null
        if (callee.kind != ChainHofClassifier.HofKind.DROP_WHILE) return null
        val extracted = extractTwoArgs(node, srcNames = SRC_NAMES, secondName = NativeHofNames.P) ?: return null
        val pLambda = asMakeLambda(extracted.second) ?: return null
        return pLambda to extracted.first
    }

    /**
     * iter::from_seq has params `[xs]`. Recognize:
     * - CallDirectIR(iter::from_seq) with arg [xsExpr] (scalar) or
     *   MakeRecord{xs} (record)
     * - Also the inlined descriptor form: MakeRecordIR{xs, i=0} —
     *   TrivialWrapperInliner may unfold from_seq at the call site.
     */
    private fun tryPeelIterFromSeq(
        node: NodeIR,
        classifier: ChainHofClassifier,
    ): NodeIR? {
        // Native iter::from_seq { xs = ... }
        if (node is CallNativeIR
            && node.ownerKind == CollectionKind.ITER
            && node.opKind == NativeOp.FROM_SEQ
            && !node.isScalarABI) {
            val mr = node.arg as? MakeRecordIR ?: return null
            for (fld in mr.fields) {
                if (fld.name == "xs") return fld.value
            }
            return null
        }
        if (node is CallDirectIR) {
            val callee = classifier.lookup(node.targetHash)
            if (callee != null && callee.kind == ChainHofClassifier.HofKind.FROM_SEQ) {
                if (node.isScalarABI && node.args.size == 1) return node.args[0]
                val rec = node.args.firstOrNull() as? MakeRecordIR
                if (rec != null) {
                    for (fld in rec.fields) {
                        if (fld.name == "xs") return fld.value
                    }
                }
            }
        }
        // Inlined SeqIter descriptor: MakeRecord{xs, i=0}.
        if (node is MakeRecordIR && node.fields.size == 2) {
            var xsField: NodeIR? = null
            var iIsZero = false
            var sawI = false
            for (fld in node.fields) {
                when (fld.name) {
                    "xs" -> xsField = fld.value
                    "i" -> {
                        sawI = true
                        if (fld.value is LongLitIR && (fld.value as LongLitIR).value == 0L) iIsZero = true
                    }
                }
            }
            if (xsField != null && sawI && iIsZero) return xsField
        }
        return null
    }

    /**
     * Generic structural recursion — same shape as
     * [TrivialWrapperInliner.recurseChildren]. Small duplication rather
     * than exposing a public util until we have more consumers.
     */
    private fun recurseChildren(node: NodeIR, f: (NodeIR) -> NodeIR): NodeIR =
        when (node) {
            is LongLitIR, is DoubleLitIR, is BoolLitIR, is StringLitIR,
            is UnitLitIR, is CharLitIR, is FracLitIR,
            is ReadLocalIR, is ReadCaptureIR, is ReadArgIR,
            is ReadGlobalByHashIR, is ReadGlobalFnByHashIR,
            is EffectBindingIR, is MakeLambdaIR -> node

            is InterpolatedStringIR -> {
                var anyChanged = false
                val newParts = node.parts.map { p ->
                    when (p) {
                        is StringPartIR.Lit -> p
                        is StringPartIR.Expr -> {
                            val nn = f(p.node)
                            if (nn !== p.node) { anyChanged = true; StringPartIR.Expr(nn) } else p
                        }
                    }
                }
                if (anyChanged) node.copy(parts = newParts) else node
            }
            is WriteLocalIR -> { val nv = f(node.value); if (nv !== node.value) node.copy(value = nv) else node }
            is CallDirectIR -> {
                val newArgs = mapIfChanged(node.args, f)
                if (newArgs !== node.args) node.copy(args = newArgs) else node
            }
            is PartialApplyDirectIR -> {
                val newFields = mapFieldsIfChanged(node.partialFields, f)
                if (newFields !== node.partialFields) node.copy(partialFields = newFields) else node
            }
            is CallLocalIR -> { val na = f(node.arg); if (na !== node.arg) node.copy(arg = na) else node }
            is CallNativeIR -> {
                val na = f(node.arg)
                var changed = na !== node.arg
                val newArgs = if (node.args.isNotEmpty()) node.args.map { c -> val nc = f(c); if (nc !== c) changed = true; nc } else node.args
                if (changed) node.copy(arg = na, args = newArgs) else node
            }
            is CallIndirectIR -> {
                val nf = f(node.function); val na = f(node.arg)
                if (nf !== node.function || na !== node.arg) node.copy(function = nf, arg = na) else node
            }
            is InspectIR -> { val nv = f(node.value); if (nv !== node.value) node.copy(value = nv) else node }
            is CallIndirectScalarIR -> {
                val nf = f(node.function); val newArgs = mapIfChanged(node.args, f)
                if (nf !== node.function || newArgs !== node.args) node.copy(function = nf, args = newArgs) else node
            }
            is DictMethodCallIR -> { val na = f(node.arg); if (na !== node.arg) node.copy(arg = na) else node }
            is InlineBinaryOpIR -> {
                val nl = f(node.left); val nr = f(node.right)
                if (nl !== node.left || nr !== node.right) node.copy(left = nl, right = nr) else node
            }
            is SpecializedCallIR -> { val newArgs = mapIfChanged(node.args, f); if (newArgs !== node.args) node.copy(args = newArgs) else node }
            is MakeRecordIR -> { val newFields = mapFieldsIfChanged(node.fields, f); if (newFields !== node.fields) node.copy(fields = newFields) else node }
            is ReadFieldIR -> { val nr = f(node.record); if (nr !== node.record) node.copy(record = nr) else node }
            is RecordUpdateIR -> {
                val nr = f(node.record); val newUpdates = mapFieldsIfChanged(node.updates, f)
                if (nr !== node.record || newUpdates !== node.updates) node.copy(record = nr, updates = newUpdates) else node
            }
            is MakeVariantIR -> { val np = node.payload?.let(f); if (np !== node.payload) node.copy(payload = np) else node }
            is MatchIR -> {
                val ns = f(node.scrutinee)
                var anyChanged = ns !== node.scrutinee
                val newCases = node.cases.map { c ->
                    val nb = f(c.body); val ng = c.guard?.let(f)
                    var ilbChanged = false
                    val newIlbs = c.ifLetBindings.map { ilb ->
                        val ne = f(ilb.expr)
                        if (ne !== ilb.expr) { ilbChanged = true; ilb.copy(expr = ne) } else ilb
                    }
                    if (nb !== c.body || ng !== c.guard || ilbChanged) {
                        anyChanged = true
                        c.copy(body = nb, guard = ng, ifLetBindings = newIlbs)
                    } else c
                }
                if (anyChanged) node.copy(scrutinee = ns, cases = newCases) else node
            }
            is IfIR -> {
                val nc = f(node.cond); val nt = f(node.thenBr); val ne = f(node.elseBr)
                if (nc !== node.cond || nt !== node.thenBr || ne !== node.elseBr) node.copy(cond = nc, thenBr = nt, elseBr = ne) else node
            }
            is BlockIR -> {
                var stmtsChanged = false
                val newStmts = node.stmts.map { s ->
                    when (s) {
                        is StmtIR.Let -> { val nv = f(s.value); if (nv !== s.value) { stmtsChanged = true; s.copy(value = nv) } else s }
                        is StmtIR.Expr -> { val nn = f(s.node); if (nn !== s.node) { stmtsChanged = true; s.copy(node = nn) } else s }
                    }
                }
                val newResult = f(node.result)
                if (stmtsChanged || newResult !== node.result) node.copy(stmts = newStmts, result = newResult) else node
            }
            is HandleIR -> { val nb = f(node.body); if (nb !== node.body) node.copy(body = nb) else node }
            is PerformOpIR -> { val na = f(node.arg); if (na !== node.arg) node.copy(arg = na) else node }
            is MakeSeqIR -> {
                var anyChanged = false
                val newEls = node.elements.map { el ->
                    when (el) {
                        is SeqElementIR.Regular -> { val nn = f(el.node); if (nn !== el.node) { anyChanged = true; SeqElementIR.Regular(nn) } else el }
                        is SeqElementIR.Spread -> { val nn = f(el.node); if (nn !== el.node) { anyChanged = true; SeqElementIR.Spread(nn) } else el }
                    }
                }
                if (anyChanged) node.copy(elements = newEls) else node
            }
            is SeqGetIR -> {
                val ns = f(node.seq); val ni = f(node.index)
                if (ns !== node.seq || ni !== node.index) node.copy(seq = ns, index = ni) else node
            }
            is FusedChainIR -> {
                // Inner canonicalization already done bottom-up; descend
                // into source expression, sink init, and take/drop count exprs.
                val newSource: SourceIR = when (val s = node.source) {
                    is SourceIR.RangeSeq -> {
                        val nStart = f(s.start); val nEnd = f(s.end)
                        if (nStart !== s.start || nEnd !== s.end) SourceIR.RangeSeq(nStart, nEnd) else s
                    }
                    is SourceIR.RangeStepSeq -> {
                        val nStart = f(s.start); val nEnd = f(s.end); val nStep = f(s.step)
                        if (nStart !== s.start || nEnd !== s.end || nStep !== s.step) SourceIR.RangeStepSeq(nStart, nEnd, nStep) else s
                    }
                    is SourceIR.RawSeq -> { val nXs = f(s.xs); if (nXs !== s.xs) SourceIR.RawSeq(nXs) else s }
                    is SourceIR.RawList -> { val nXs = f(s.xs); if (nXs !== s.xs) SourceIR.RawList(nXs) else s }
                    is SourceIR.RawBytes -> { val nXs = f(s.xs); if (nXs !== s.xs) SourceIR.RawBytes(nXs) else s }
                    is SourceIR.RawCursor -> { val nXs = f(s.xs); if (nXs !== s.xs) s.copy(xs = nXs) else s }
                    is SourceIR.Opaque -> { val nE = f(s.expr); if (nE !== s.expr) SourceIR.Opaque(nE) else s }
                }
                var stagesChanged = false
                val newStages: List<StageIR> = node.stages.map { stage ->
                    when (stage) {
                        StageIR.Enumerate -> stage
                        is StageIR.Map, is StageIR.Filter,
                        is StageIR.TakeWhile, is StageIR.DropWhile -> stage
                        is StageIR.Take -> { val nn = f(stage.n); if (nn !== stage.n) { stagesChanged = true; StageIR.Take(nn) } else stage }
                        is StageIR.Drop -> { val nn = f(stage.n); if (nn !== stage.n) { stagesChanged = true; StageIR.Drop(nn) } else stage }
                        is StageIR.Zip -> {
                            val ns = mapSourceIR(stage.second, f)
                            if (ns != stage.second) { stagesChanged = true; StageIR.Zip(ns) } else stage
                        }
                        is StageIR.FlatMap -> {
                            val ns = mapSourceIR(stage.inner, f)
                            if (ns != stage.inner) { stagesChanged = true; StageIR.FlatMap(stage.f, ns) } else stage
                        }
                    }
                }
                val newSink: SinkIR = when (val sk = node.sink) {
                    is SinkIR.Fold -> { val nInit = f(sk.init); if (nInit !== sk.init) SinkIR.Fold(nInit, sk.f) else sk }
                    is SinkIR.Scan -> { val nInit = f(sk.init); if (nInit !== sk.init) SinkIR.Scan(nInit, sk.f) else sk }
                    is SinkIR.ForEach, is SinkIR.Reduce, is SinkIR.Any, is SinkIR.All, is SinkIR.Find -> sk
                    is SinkIR.FindIndex, is SinkIR.None, is SinkIR.MinBy, is SinkIR.MaxBy, is SinkIR.Partition -> sk
                    SinkIR.Sum, SinkIR.SumFloat, SinkIR.Product, SinkIR.ProductFloat -> sk
                    SinkIR.Count, SinkIR.ToSeq, SinkIR.ToList -> sk
                    SinkIR.First, SinkIR.Last, SinkIR.Min, SinkIR.Max -> sk
                }
                val newFallback = node.fallback?.let(f)
                if (newSource !== node.source || newSink !== node.sink || stagesChanged || newFallback !== node.fallback)
                    node.copy(source = newSource, stages = if (stagesChanged) newStages else node.stages, sink = newSink, fallback = newFallback) else node
            }
        }

    private fun mapIfChanged(xs: List<NodeIR>, f: (NodeIR) -> NodeIR): List<NodeIR> {
        var changed = false
        val out = xs.map { x -> val n = f(x); if (n !== x) changed = true; n }
        return if (changed) out else xs
    }

    private fun mapFieldsIfChanged(xs: List<FieldIR>, f: (NodeIR) -> NodeIR): List<FieldIR> {
        var changed = false
        val out = xs.map { fld -> val nv = f(fld.value); if (nv !== fld.value) { changed = true; fld.copy(value = nv) } else fld }
        return if (changed) out else xs
    }
}


/**
 * Fingerprint-based classifier for stdlib iter/seq HOFs. Built once per
 * canonicalizer run. Keyed on FunctionIR.targetHash; the fingerprint
 * check (module basename + paramNames + fn name) is applied at build
 * time so the run-loop is a cheap map lookup.
 */
internal class ChainHofClassifier private constructor(
    private val table: Map<Hash, Callee>,
    /** Asked a hash the table does not hold (a lazy classifier's table is what it has been asked). */
    private val miss: ((Hash) -> Callee?)? = null,
) {

    internal enum class HofKind {
        FOLD, SUM, SUM_FLOAT, PRODUCT, PRODUCT_FLOAT, FOR_EACH, MAP, FILTER, TAKE, DROP, FROM_SEQ,
        COUNT, REDUCE, ANY, ALL, FIND, FIND_INDEX, TO_SEQ, TO_LIST,
        TAKE_WHILE, DROP_WHILE, NONE, FIRST, LAST, MIN, MAX,
        MIN_BY, MAX_BY, PARTITION, SCAN,
        ENUMERATE
    }
    internal data class Callee(val kind: HofKind)

    fun isEmpty(): Boolean = table.isEmpty()

    fun lookup(hash: Hash?): Callee? = when {
        hash == null -> null
        miss == null -> table[hash]
        else -> synchronized(table) { (table as HashMap<Hash, Callee?>).getOrPut(hash) { miss.invoke(hash) } }
    }

    /** The classified functions (of a classifier built by walking). */
    fun known(): Collection<Hash> = table.keys.toList()

    companion object {
        /**
         * Build the classifier from both maps. Classifies ANY function
         * whose (name, paramNames) structurally matches a known HOF
         * shape — generic stdlib originals AND monomorphized
         * specializations (which have empty names but identical param
         * layouts). The structural fingerprint is restrictive enough
         * that accidental matches on user code are harmless: downstream
         * extractors + source peelers reject anything that isn't a real
         * fusable chain.
         */
        /** [build]'s classifier, asked of each callee: the snapshot's classification first, as [build] gives it. */
        fun lazy(functions: Map<Hash, FunctionIR>, stdlibSnapshot: Map<Hash, FunctionIR>): ChainHofClassifier =
            ChainHofClassifier(HashMap<Hash, Callee?>() as Map<Hash, Callee>) { h ->
                (stdlibSnapshot[h]?.let { classifyStructural(it) } ?: functions[h]?.let { classifyStructural(it) })?.let { Callee(it) }
            }

        fun build(
            functions: Map<Hash, FunctionIR>,
            stdlibSnapshot: Map<Hash, FunctionIR>,
        ): ChainHofClassifier {
            val out = HashMap<Hash, Callee>()
            for ((hash, fn) in stdlibSnapshot) {
                val kind = classifyStructural(fn) ?: continue
                out[hash] = Callee(kind)
            }
            for ((hash, fn) in functions) {
                if (hash in out) continue
                val kind = classifyStructural(fn) ?: continue
                out[hash] = Callee(kind)
            }
            return ChainHofClassifier(out)
        }

        /**
         * Purely structural classifier — matches by (name, paramNames).
         * No source-file matching: stdlib membership is enforced by the
         * caller ([build]), so only known-stdlib functions reach this.
         *
         * Both the pre-mono generic decl and post-mono spec (empty name)
         * are accepted, mirroring KnownHofs's mono-aware fingerprint.
         */
        fun classifies(fn: FunctionIR): Boolean = classifyStructural(fn) != null

        private fun classifyStructural(fn: FunctionIR): HofKind? {
            val name = fn.name
            val params = fn.paramNames
            val p0 = params.getOrNull(0) ?: return null
            if (p0 !in NativeHofNames.SRC_FIELDS) return null
            val p1 = params.getOrNull(1)
            val p2 = params.getOrNull(2)
            // ── Ordering matters! ──
            // Mono specializations have empty names, so disambiguation
            // relies entirely on param layout. More specific patterns
            // (those constraining params[1]) MUST come before less
            // specific ones (SUM/FROM_SEQ which accept any params[1]).
            // #446 fix: SUM was matching mono map/filter/for_each before
            // they could reach their own branches.
            return when {
                // ── 3-param HOFs (most specific) ──
                // fold/fold_left(src, init, f [, dict])
                params.size in 3..4
                    && (name == NativeHofNames.OP_FOLD || name == NativeHofNames.OP_FOLD_LEFT || name.isEmpty())
                    && p1 == NativeHofNames.INIT && p2 == NativeHofNames.F -> HofKind.FOLD
                // scan(src, init, f [, dict]) — fold-like, produces seq
                params.size in 3..4 && name == NativeHofNames.OP_SCAN
                    && p1 == NativeHofNames.INIT && p2 == NativeHofNames.F -> HofKind.SCAN

                // ── 2-param HOFs with function callback ──
                // All (src, f) HOFs share the same param layout, so mono
                // specializations (empty name) are ambiguous — body-inspect
                // to disambiguate (same pattern as predicate HOFs below).
                // Named functions match exactly; flat_map is explicitly
                // excluded (its callback returns Iter, not an element).
                params.size in 2..3 && p1 == NativeHofNames.F -> when (name) {
                    NativeHofNames.OP_MAP      -> HofKind.MAP
                    NativeHofNames.OP_FOR_EACH -> HofKind.FOR_EACH
                    NativeHofNames.OP_REDUCE   -> HofKind.REDUCE
                    NativeHofNames.OP_MIN_BY   -> HofKind.MIN_BY
                    NativeHofNames.OP_MAX_BY   -> HofKind.MAX_BY
                    ""   -> classifyFCallbackByBody(fn)
                    else -> null
                }

                // ── 2-param HOFs with predicate callback ──
                // All (src, p) HOFs share the same param layout, so mono
                // specializations (empty name) are ambiguous.  When the name
                // IS present we match it exactly; when empty we fall through
                // to body-inspection (classifyPredicateByBody).
                params.size in 2..3 && p1 == NativeHofNames.P -> when (name) {
                    NativeHofNames.OP_FILTER     -> HofKind.FILTER
                    NativeHofNames.OP_COUNT      -> HofKind.COUNT
                    NativeHofNames.OP_ANY        -> HofKind.ANY
                    NativeHofNames.OP_ALL        -> HofKind.ALL
                    NativeHofNames.OP_FIND       -> HofKind.FIND
                    NativeHofNames.OP_NONE       -> HofKind.NONE
                    NativeHofNames.OP_PARTITION  -> HofKind.PARTITION
                    NativeHofNames.OP_TAKE_WHILE -> HofKind.TAKE_WHILE
                    NativeHofNames.OP_DROP_WHILE -> HofKind.DROP_WHILE
                    ""   -> classifyPredicateByBody(fn)
                    else -> null
                }

                // ── 2-param HOFs with count ──
                // take(src, n [, dict]) — named only; mono specs with (src, n)
                // are ambiguous with drop (same fingerprint) so not classified.
                params.size in 2..3
                    && name == NativeHofNames.OP_TAKE
                    && p1 == NativeHofNames.N -> HofKind.TAKE
                // drop(src, n [, dict]) — named only (same reason as take)
                params.size in 2..3
                    && name == NativeHofNames.OP_DROP
                    && p1 == NativeHofNames.N -> HofKind.DROP

                // ── 2-param HOFs with predicate: find_index ──
                params.size in 2..3 && name == NativeHofNames.OP_FIND_INDEX
                    && p1 == NativeHofNames.P -> HofKind.FIND_INDEX

                // ── 1-param unary sinks / stages ──
                params.size == 1 && name == NativeHofNames.OP_TO_SEQ -> HofKind.TO_SEQ
                params.size == 1 && name == NativeHofNames.OP_TO_LIST -> HofKind.TO_LIST
                params.size == 1 && name == NativeHofNames.OP_FIRST -> HofKind.FIRST
                params.size == 1 && name == NativeHofNames.OP_LAST -> HofKind.LAST
                params.size == 1 && name == NativeHofNames.OP_MIN -> HofKind.MIN
                params.size == 1 && name == NativeHofNames.OP_MAX -> HofKind.MAX
                params.size == 1 && name == NativeHofNames.OP_SUM_FLOAT -> HofKind.SUM_FLOAT
                params.size == 1 && name == NativeHofNames.OP_PRODUCT -> HofKind.PRODUCT
                params.size == 1 && name == NativeHofNames.OP_PRODUCT_FLOAT -> HofKind.PRODUCT_FLOAT

                // ── Catch-all: least specific patterns LAST ──
                // sum(src [, dict]) and from_seq(xs). A NAMED function says what it
                // is; a mono specialisation has no name, and its param layout alone
                // says nothing — `(it, r)` is just as much `Eq.eq` on a seq, which
                // was classified SUM here and, once its source peeled to a real seq,
                // fused `[1,2,3].reverse {} == [3,2,1]` into a sum: 6, not True. So
                // an unnamed one is classified by the native its body calls, like
                // the predicate and callback kinds above.
                params.size in 1..2 && name == NativeHofNames.OP_SUM -> HofKind.SUM
                params.size in 1..2 && name.isEmpty()
                    && classifyByBody(fn, mapOf(NativeHofNames.OP_SUM to HofKind.SUM), null) == HofKind.SUM -> HofKind.SUM
                // enumerate(src) — one param and no callback, so it needs its own
                // arm before the catch-alls below.
                params.size == 1 && name == NativeHofNames.OP_ENUMERATE -> HofKind.ENUMERATE
                params.size == 1 && name.isEmpty()
                    && classifyByBody(fn, mapOf(NativeHofNames.OP_ENUMERATE to HofKind.ENUMERATE), null) == HofKind.ENUMERATE -> HofKind.ENUMERATE
                params.size == 1 && name == NativeHofNames.OP_FROM_SEQ -> HofKind.FROM_SEQ
                params.size == 1 && name.isEmpty()
                    && classifyByBody(fn, mapOf(NativeHofNames.OP_FROM_SEQ to HofKind.FROM_SEQ), null) == HofKind.FROM_SEQ -> HofKind.FROM_SEQ
                else -> null
            }
        }

        /**
         * Disambiguate empty-name (mono-specialized) `(src, p)` HOFs by
         * inspecting the function body. Mono specs are thin wrappers that
         * delegate to a single `CallNativeIR`; the native name encodes the
         * operation (`__native_seq_filter`, `__native_seq_drop_while`, …).
         *
         * Falls back to FILTER for unrecognized bodies so that existing
         * mono-spec filter chains keep fusing.
         */
        private fun classifyPredicateByBody(fn: FunctionIR): HofKind? =
            classifyByBody(fn, PREDICATE_OPS, HofKind.FILTER)

        /** Disambiguate mono-spec (src, f) HOFs by inspecting the native
         *  call in the function body. flat_map, for_each, reduce, min_by,
         *  max_by all share the same (src, f) fingerprint as map. Returns
         *  null for unrecognized bodies (flat_map, unknown) — they must
         *  NOT be fused as MAP. */
        private fun classifyFCallbackByBody(fn: FunctionIR): HofKind? =
            classifyByBody(fn, F_CALLBACK_OPS, null)

        private val PREDICATE_OPS = mapOf(
            NativeHofNames.OP_FILTER     to HofKind.FILTER,
            NativeHofNames.OP_DROP_WHILE to HofKind.DROP_WHILE,
            NativeHofNames.OP_TAKE_WHILE to HofKind.TAKE_WHILE,
            NativeHofNames.OP_COUNT      to HofKind.COUNT,
            NativeHofNames.OP_ANY        to HofKind.ANY,
            NativeHofNames.OP_ALL        to HofKind.ALL,
            NativeHofNames.OP_FIND       to HofKind.FIND,
            NativeHofNames.OP_NONE       to HofKind.NONE,
            NativeHofNames.OP_PARTITION  to HofKind.PARTITION,
            NativeHofNames.OP_FIND_INDEX to HofKind.FIND_INDEX,
        )

        private val F_CALLBACK_OPS = mapOf(
            NativeHofNames.OP_MAP      to HofKind.MAP,
            NativeHofNames.OP_FOR_EACH to HofKind.FOR_EACH,
            NativeHofNames.OP_REDUCE   to HofKind.REDUCE,
            NativeHofNames.OP_MIN_BY   to HofKind.MIN_BY,
            NativeHofNames.OP_MAX_BY   to HofKind.MAX_BY,
            // flat_map intentionally absent — its callback returns Iter,
            // not an element, so fusing it as MAP would be unsound.
        )

        /** Shared body-inspection logic: extract the native-call operation
         *  name from the function body and look it up in [ops]. Returns
         *  [fallback] when the body isn't a native call or the op isn't
         *  in [ops]. */
        private fun classifyByBody(
            fn: FunctionIR,
            ops: Map<String, HofKind>,
            fallback: HofKind?,
        ): HofKind? {
            val body = fn.body
            // When the body IS a native call, inspect its name.
            // When it isn't (e.g., list::take_while calling take_while_go),
            // return null — we can't distinguish the HOF variants from a
            // CallDirect body.
            val nativeName = (body as? CallNativeIR)?.name ?: return null
            val op = extractNativeOp(nativeName) ?: return fallback
            return ops[op] ?: fallback
        }

        /** Extract the operation suffix from a native name like
         *  `__native_seq_drop_while` → `"drop_while"`. */
        private fun extractNativeOp(nativeName: String): String? {
            for (coll in NativeHofNames.ELEMENT_COLLECTION_PREFIXES) {
                val prefix = "${com.mezze.language.ast.MagicParams.NATIVE_PREFIX}${coll}_"
                if (nativeName.startsWith(prefix)) return nativeName.substring(prefix.length)
            }
            return null
        }
    }
}
