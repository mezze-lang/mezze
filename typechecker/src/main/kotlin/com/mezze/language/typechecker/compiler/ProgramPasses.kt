package com.mezze.language.typechecker.compiler

import com.mezze.language.truffleir.FunctionIR
import com.mezze.language.typedast.Hash

/**
 * The whole-program passes over a program's lowered functions, after each
 * declaration is lowered on its own ([TypedASTCompiler.compile]): they read across
 * functions — a callee's body to inline, a closure's every use — so they run over
 * the program, not a declaration.
 */
internal object ProgramPasses {
    /**
     * What a run found that only a walk of the whole program can tell — which
     * functions are wrappers, which a second fold changed, the parameter plans and
     * who mentions each candidate, which are HOFs — and every function's mentions
     * after the folds: what a later build needs to rerun the passes over part of the
     * program ([FinalPrograms]).
     */
    class Record {
        var wrappers: Collection<Hash> = emptyList()
        var refolded: Collection<Hash> = emptyList()
        var pscalar: com.mezze.language.truffleir.ParamScalarizer.Report? = null
        var hofs: Collection<Hash> = emptyList()
        /** A user function's mentions before parameter scalarization. */
        var mentions: Map<Hash, Set<Hash>> = emptyMap()
    }

    /** [deduped] — the program's functions, one per hash — after the passes, in the same order; [preloweredFunctions] are read, never rewritten. */
    fun run(deduped: List<FunctionIR>, preloweredFunctions: Map<Hash, FunctionIR>, record: Record? = null): List<FunctionIR> {
        // β-reduce `Mut.mutate { act = λ }` in every compiled function.
        // Mut is hermetic — the type system already proves no Mut value
        // escapes its handler region — so the effect-dispatch dance is
        // statically unobservable when LocalMut is on top of the chain.
        // After this pass, e.g. `incr1` directly calls `__native_mut_int_incr`
        // with no OpCallNode, no fiber, no marker. Same function hash; only
        // the body changes. The lookup map seeds from PrecompiledStdlib so
        // act-lambdas in already-precompiled stdlib functions resolve.
        val erasureMap = HashMap<Hash, FunctionIR>(deduped.size + 1200)
        for ((h, fnIR) in preloweredFunctions) erasureMap[h] = fnIR
        for (fn in deduped) erasureMap[fn.hash] = fn
        val erasedMap = com.mezze.language.typechecker.PhaseTiming.phase(null, "lp-muterase") { com.mezze.language.truffleir.MutEraser.erase(erasureMap) }
        // Trivial-wrapper inlining for user code. Stdlib already
        // inlined its own intra-stdlib calls at precompile time; this
        // pass picks up user-side calls into stdlib wrappers. Disable
        // with MEZZE_INLINE_WRAPPERS=0. See TrivialWrapperInliner.
        val inlinedMap = if (System.getenv("MEZZE_INLINE_WRAPPERS") == "0") erasedMap
            // No `doNotInline` any more: that existed to stop the inliner deleting
            // `comptime`'s `{ eval } -> eval {}` body, which is a textbook trivial
            // wrapper. As an effect operation there is no wrapper to delete.
            else com.mezze.language.typechecker.PhaseTiming.phase(null, "lp-inline") {
                com.mezze.language.truffleir.TrivialWrapperInliner.inline(erasedMap, onWrappers = record?.let { r -> { w: Collection<Hash> -> r.wrappers = w } })
            }
        // A record that never escapes its binding is not built: its fields
        // become locals. AFTER the inliner, because the shape it matches —
        // `let p = { … }` with every use a field read — is what a helper
        // returning a record looks like once that helper is inlined. It needs
        // boxing elimination on to pay, and an inlined producer to see anything
        // A variant built as the scrutinee of the match that destructures it is
        // not built: the match folds to the case carrying its tag and the
        // payload's fields bind straight to that case's slots. BEFORE the
        // record scalarizer, because the fold's result is ordinary `let`s that
        // the passes below then handle — and in a loop branch that is exactly
        // what LetCopyPropagation collapses, after which the tier fuses.
        val variantFoldedMap = com.mezze.language.typechecker.PhaseTiming.phase(null, "lp-vfold") { com.mezze.language.truffleir.VariantMatchFolder.fold(inlinedMap) }
        val scalarizedMap = com.mezze.language.typechecker.PhaseTiming.phase(null, "lp-rscalar") { com.mezze.language.truffleir.RecordScalarizer.scalarize(variantFoldedMap) }
        // A binding read once, holding a value that can be recomputed at the
        // read, is substituted and dropped. AFTER the scalarizer, whose
        // per-field locals are exactly that shape, and before canonicalization
        // so the chain matcher sees the collapsed form. The point is not the
        // slot: the fastest self-tail-loop tier matches on the branch BEING the
        // tail call, and a `do` block around it declined the whole tier — 3x on
        // a formatting choice. Off with MEZZE_LET_PROPAGATE=0.
        // FOLD AGAIN AFTER PROPAGATING, then propagate the fold's own output. The
        // fold above runs BEFORE propagation by design, so a variant BOUND TO A
        // NAME is not yet adjacent to its match when the folder first looks, and
        // propagation is what makes it so. Worth 5.9x and 10.4x — the
        // measurement is in LetCopyPropagation's note on constructions.
        val p0 = com.mezze.language.typechecker.PhaseTiming.phase(null, "lp-prop") { com.mezze.language.truffleir.LetCopyPropagation.propagate(scalarizedMap) }
        val refolded = com.mezze.language.typechecker.PhaseTiming.phase(null, "lp-vfold2") { com.mezze.language.truffleir.VariantMatchFolder.fold(p0) }
        val propagatedMap = if (refolded !== p0)
            com.mezze.language.truffleir.LetCopyPropagation.propagate(refolded) else p0
        if (record != null) {
            if (refolded !== p0) record.refolded = refolded.keys.filter { refolded[it] !== p0[it] }
            record.mentions = deduped.parallelStream().map { it.hash to com.mezze.language.truffleir.ParamScalarizer.mentions(propagatedMap.getValue(it.hash)) }
                .toList().toMap()
        }
        // A parameter only ever FIELD-READ becomes one parameter per field, and
        // the record its callers built stops existing — the loop-state shape
        // `go { st = { i = …, acc = … } }`, which allocates once per iteration
        // and costs 12x. Changing a function's arity is sound only if every
        // caller is rewritten with it, so this one takes the WHOLE map and
        // refuses any candidate whose references it cannot classify.
        val paramScalarizedMap = com.mezze.language.typechecker.PhaseTiming.phase(null, "lp-pscalar") { com.mezze.language.truffleir.ParamScalarizer.scalarize(propagatedMap, record?.let { r -> { rep: com.mezze.language.truffleir.ParamScalarizer.Report -> r.pscalar = rep } }) }

        // A pipeline step bound to a `let` is still a pipeline step. Must run
        // BEFORE the canonicalizer; see ChainLetInliner.
        val chainInlinedMap = com.mezze.language.typechecker.PhaseTiming.phase(null, "lp-chaininl") { com.mezze.language.truffleir.ChainLetInliner.inline(paramScalarizedMap) }

        // #446 — canonicalize iter chains into FusedChainIR so the BDSL
        // fusion peel matches one shape. Only user-compiled functions
        // go through; stdlib was already canonicalized at precompile time
        // (StdlibPrecompiler). Passing the full inlinedMap (which merges
        // stdlib for MutEraser/TrivialWrapperInliner lookups) would re-
        // canonicalize stdlib functions without the precompiler's context,
        // producing Opaque sources for param-references that crash at
        // runtime (list::sum → BuiltinSumLongSeq with List input).
        val userHashes = deduped.map { it.hash }.toHashSet()
        val userFunctions = HashMap<Hash, FunctionIR>(userHashes.size)
        for ((h, fn) in chainInlinedMap) {
            if (h in userHashes) userFunctions[h] = fn
        }
        // Before the canonicalizer, so a rewritten `sum` takes its ordinary sum
        // handling. See FoldToSumRewriter for the measurements and the guard.
        for ((h, fn) in userFunctions.entries.toList()) {
            val nb = com.mezze.language.truffleir.FoldToSumRewriter.rewrite(fn.body, chainInlinedMap)
            if (nb !== fn.body) userFunctions[h] = fn.copy(body = nb)
        }
        // Same idea for a bytes map whose mapper is one arithmetic operation
        // against a literal: recognise it instead of calling it per byte.
        // 17.2x, with `bytes::reverse` as the measured ceiling — see
        // BytesMapArithRewriter, which also records the via-seq route that
        // looks like the answer and is 1.63x WORSE.
        for ((h, fn) in userFunctions.entries.toList()) {
            val nb = com.mezze.language.truffleir.BytesMapArithRewriter
                .rewrite(fn.body, chainInlinedMap)
            if (nb !== fn.body) userFunctions[h] = fn.copy(body = nb)
        }

        val canonicalizedUser = com.mezze.language.typechecker.PhaseTiming.phase(null, "lp-canon") { com.mezze.language.truffleir.ChainCanonicalizer
            .canonicalize(userFunctions, chainInlinedMap, onHofs = record?.let { r -> { h: Collection<Hash> -> r.hofs = h } }) }
        // Merge back: canonicalized user functions over the full inlined map.
        val canonicalizedMap = HashMap(chainInlinedMap)
        canonicalizedMap.putAll(canonicalizedUser)
        // Dead-let elimination is opt-in: MEZZE_DEAD_LET_ELIMINATION=1.
        // The pass exists but its purity check needs work — see
        // DeadLetEliminator's file comment for the design notes.
        val cleanedMap = if (System.getenv("MEZZE_DEAD_LET_ELIMINATION") == "1")
            com.mezze.language.truffleir.DeadLetEliminator.eliminate(canonicalizedMap)
            else canonicalizedMap
        val final = deduped.map { cleanedMap[it.hash] ?: it }
        return final
    }
}
