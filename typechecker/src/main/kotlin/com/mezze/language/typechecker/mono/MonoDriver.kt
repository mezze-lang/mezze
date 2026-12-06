package com.mezze.language.typechecker.mono

import com.mezze.language.ast.MezzeType
import com.mezze.language.ast.TypeVar
import com.mezze.language.parsedast.Loc
import com.mezze.language.typechecker.debug.DebugLogger
import com.mezze.language.typedast.AbilityImplRef
import com.mezze.language.typedast.BindingRef
import com.mezze.language.typedast.Hash
import com.mezze.language.typedast.TypeKind
import com.mezze.language.typedast.TypeParam
import com.mezze.language.typedast.TypeScheme
import com.mezze.language.typedast.TypedAbilityImpl
import com.mezze.language.typedast.TypedBlock
import com.mezze.language.typedast.TypedCall
import com.mezze.language.typedast.TypedExpr
import com.mezze.language.typedast.TypedFieldAccess
import com.mezze.language.typedast.TypedIf
import com.mezze.language.typedast.TypedLambda
import com.mezze.language.typedast.TypedLetDecl
import com.mezze.language.typedast.TypedMatch
import com.mezze.language.typedast.TypedModule
import com.mezze.language.typedast.TypedPerform
import com.mezze.language.typedast.TypedPerformOp
import com.mezze.language.typedast.TypedPipe
import com.mezze.language.typedast.TypedRecord
import com.mezze.language.typedast.TypedRecordEntry
import com.mezze.language.typedast.TypedRecordUpdate
import com.mezze.language.typedast.TypedSeq
import com.mezze.language.typedast.TypedSeqElement
import com.mezze.language.typedast.TypedStatement
import com.mezze.language.typedast.TypedStringPart
import com.mezze.language.typedast.TypedStringLit
import com.mezze.language.typedast.TypedVar
import com.mezze.language.typedast.TypedVariantConstruct

/**
 * Phase 1 hybrid driver — gathers seed call sites from a TypedModule
 * (and its imported modules), runs the [Monomorphizer], and returns the
 * result for [com.mezze.language.typechecker.compiler.TypedASTCompiler].
 *
 * Gating is deliberately external: callers consult [enabled] before doing
 * any of this work. Default off.
 *
 * **Seed selection — two flavors**:
 *
 * 1. *Direct generic call*: `TypedCall(TypedVar(ByHash(genericHash)), arg)`
 *    where the callee's `typeParams` is non-empty. Type args derived by
 *    unifying `callee.scheme.type` against the call-site `fn.type`.
 *
 * 2. *Method call*: `TypedCall(TypedFieldAccess(receiver, methodName), arg)`
 *    where `(receiver.type, methodName)` resolves to a [TypedAbilityImpl]
 *    operation. The op's hash is `Hash.computeOpHash(impl.hash, methodName)`,
 *    its typeParams are `impl.forallVars`. Type args derived by unifying
 *    the op's lambda param type (a record `{it: T_self, …op-args}`) against
 *    the actual call-site argument record `{it: receiver.type, …arg-types}`.
 *
 * Calls inside generic decls' own bodies are skipped: those are still
 * polymorphic, and the unification would yield VarType bindings (not
 * usable for specialization). Their concrete callers will reach them
 * transitively through the Monomorphizer's worklist.
 */
object MonoDriver {
    /**
     * Declared generic record / variant shapes of the run: name → (type-param
     * names, generic shape over those params). An impl target `Box 'a` is opened
     * through this before unifying against a receiver that arrived EXPANDED
     * (`RecordType{v: P}` — the two-representations landmine), so `'a = P` binds.
     */
    private val currentDeclShapes = ThreadLocal<Map<String, Pair<List<String>, MezzeType>>>()

    /**
     * Whether a declared variant NAMED [name] has all of [ctors] among its
     * constructors. Task F's shared `typeMatchesTarget` takes this as a
     * parameter because it is the one capability the two merged copies did not
     * share — the compiler could consult its decl index and mono could not. Mono
     * answers it from the declared shapes it already collects, so the check is
     * really performed on both sides rather than stubbed away.
     *
     * False means "no declared variant by that name, or it lacks a constructor" —
     * an answer, not a shrug.
     */
    internal fun variantDeclHasConstructors(name: String, ctors: Set<String>): Boolean {
        val shape = currentDeclShapes.get()?.get(name)?.second ?: return false
        val variant = shape as? MezzeType.VariantType ?: return false
        return ctors.isNotEmpty() && ctors.all { it in variant.constructors }
    }

    private fun openDeclaredTarget(target: MezzeType): MezzeType {
        if (target !is MezzeType.TypeApplication) return target
        // The declaration the target IS, by its identity: this module may declare another type of its name.
        val want = (target.identity as? com.mezze.language.ast.TypeIdentity.Declared)?.hash
        val shapes = currentDeclShapes.get() ?: return target
        fun hashOf(t: MezzeType) = com.mezze.language.typechecker.util.declaredHashOf(t)
        val (params, shape) = shapes[target.constructor]?.takeIf { want == null || hashOf(it.second) == want }
            ?: want?.let { w -> shapes.values.firstOrNull { hashOf(it.second) == w } }
            ?: return target
        if (params.size != target.args.size) return target
        val subst = params.zip(target.args).toMap()
        return com.mezze.language.typechecker.types.substituteTypeParamsByName(shape, subst)
    }

    /**
     * @param entry the post-`wrapTopLevel` user module being compiled.
     * @param imported user-side imported modules. Their decls participate
     *   in seeding AND in resolution.
     * @param resolutionOnly modules whose decls are looked up but NOT
     *   seeded. Stdlib goes here.
     */
    /**
     * Augmented driver result. Wraps [Monomorphizer.Result] and adds a
     * per-call-site loc → specialized hash map so the compiler can rewrite
     * call sites by location, without re-deriving SpecRequest tuples.
     *
     * `bySiteLoc` is keyed by the `TypedCall`'s loc — same loc the compiler
     * sees when emitting IR for that call. If a call site appears in the
     * map, the compiler emits `CallDirectIR(specializedHash)` instead of
     * `CallDirectIR(genericHash)`.
     */
    data class Result(
        val mono: Monomorphizer.Result,
        val bySiteLoc: Map<Loc, Hash>,
        /** #424 Piece 5 — per SEED call-site loc, the set of arg-record
         *  field names to strip when the compiler routes the call to
         *  the specialized decl. Populated for HOF call sites whose
         *  callee's closure params were dead-code eliminated. */
        val stripBySiteLoc: Map<Loc, Set<String>> = emptyMap(),
        /**
         * The entry module's decls with polymorphic LOCAL lambdas monomorphised
         * in place. Null when the pass did not run. The caller compiles THESE
         * rather than the module it passed in — see [LocalLambdaSpecializer].
         */
        val entryDecls: List<com.mezze.language.typedast.TypedDecl>? = null,
    ) {
        val specializations get() = mono.specializations
        val fallbacks get() = mono.fallbacks
    }

    internal fun run(
        entry: TypedModule,
        imported: List<TypedModule> = emptyList(),
        resolutionOnly: List<TypedModule> = emptyList(),
        /** BUG B / #333: declared record-type field shapes, keyed by the type decl's
         *  content hash. Supplied by the caller because `entry` is post-`wrapTopLevel`,
         *  which strips `TypedTypeDecl`s — so shapes must come from the un-wrapped
         *  modules. Used to structurally recover the nominal identity of an
         *  identity-less record receiver at ability-impl resolution. */
        recordShapes: Map<Hash, Map<String, MezzeType>> = emptyMap(),
        /** Declared generic record / variant shapes by name: name → (type-param
         *  names, shape over those params). See [openDeclaredTarget]. */
        declShapes: Map<String, Pair<List<String>, MezzeType>> = emptyMap(),
        /**
         * callLoc -> the callee's arrow AS INSTANTIATED AT THAT SITE, already
         * substituted and already known to be fully concrete.
         *
         * `fn.type` on the emitted node is per-site in its ordinary positions
         * but NOT in the ones only an ability constraint mentions: a callback's
         * RESULT type stays the var the solver left, because
         * `resolveIdentifierType` builds a reference's type from the
         * declaration's scheme and the argument is another scheme. So
         * `deriveTypeArgs` saw `f: {x: Int} -> 'out#1983` at two different call
         * sites of one HOF and refused both — `apply_fold` compiled as
         * `[n, f, __dict_add]`, and kernel 3 of `bench/cases/defunc` differed
         * from kernel 7 only in whether its callback carried an annotation.
         *
         * The solver HAD resolved it per site; this is that answer, recorded at
         * the call site and carried here rather than stamped onto `fn.type`,
         * which is read by much more than mono (measured: seven receiver-less
         * dictionary tests fail when that type changes).
         */
        callSiteArrows: Map<Loc, MezzeType.FunctionType> = emptyMap(),
        /** An imported module's seeds as kept in the project store, or worked out by the function it is handed. */
        seedsOf: ((TypedModule, () -> List<com.mezze.language.typechecker.compiler.LoweringFacts.Seed>) -> List<com.mezze.language.typechecker.compiler.LoweringFacts.Seed>)? = null,
    ): Result {
        // Index ordinary let decls.
        val declIndex = HashMap<Hash, TypedLetDecl>()
        // Merge any record shapes still present on the passed modules (defensive; the
        // caller's map is the authoritative source since `entry` is wrapped).
        val recordShapeByHash = HashMap<Hash, Map<String, MezzeType>>(recordShapes)
        val declShapes = HashMap<String, Pair<List<String>, MezzeType>>(declShapes)
        currentDeclShapes.set(declShapes)
        for (m in (listOf(entry) + imported + resolutionOnly)) {
            for (d in m.decls) {
                if (d is TypedLetDecl) declIndex[d.hash] = d
                if (d is com.mezze.language.typedast.TypedTypeDecl) {
                    val def = d.definition
                    if (def is com.mezze.language.typedast.TypedRecordDef) {
                        recordShapeByHash.putIfAbsent(d.hash, def.fields)
                        declShapes.putIfAbsent(d.name, d.typeParams.map { it.name } to
                            MezzeType.RecordType(def.fields, identity = com.mezze.language.ast.TypeIdentity.declared(d.name, d.hash)))
                    }
                    if (def is com.mezze.language.typedast.TypedVariantDef) {
                        declShapes.putIfAbsent(d.name, d.typeParams.map { it.name } to
                            MezzeType.VariantType(def.constructors, identity = com.mezze.language.ast.TypeIdentity.declared(d.name, d.hash)))
                    }
                }
            }
        }

        // Index ability impl operation bodies as synthetic generic decls.
        // Each `(implHash, opName)` pair becomes a TypedLetDecl whose
        // `typeParams` are `impl.forallVars`, scheme.type is the op body's
        // function type, and value is the op body. The Monomorphizer
        // resolves `Hash.computeOpHash(impl.hash, opName)` through the
        // same `declIndex` interface as ordinary decls.
        val abilityImpls = collectAbilityImpls(entry, imported, resolutionOnly)
        for (impl in abilityImpls) {
            for ((opName, opBody) in impl.operations) {
                val opHash = Hash.computeOpHash(impl.hash, opName)
                val opType = when (opBody) {
                    is TypedLambda -> opBody.type
                    else -> opBody.type
                }
                // Typechecker stamps op bodies with fresh VarTypes (`'t145`,
                // `'u145`, …) that don't correspond to `impl.forallVars`
                // (`'a`, `'b`). Using `impl.forallVars` as the synthetic
                // decl's typeParams makes seeding impossible: unify binds
                // the fresh names but `deriveTypeArgs` iterates
                // `impl.forallVars` and finds no bindings for them.
                //
                // Collect the actual VarType names appearing in the op's
                // typechecked type and use those as typeParams. Preserve
                // `impl.forallVars` order first so any impl-declared var
                // that also appears keeps its identity; then append any
                // extra typechecker-fresh names.
                // Include element-level forallVars (`'a`) that the laundered op
                // surface type omits, so the substitution reaches an inner comparator
                // closure's `a < b`. Must match the request-side typeParams in
                // seedFromMethodCall (both via opDeclTypeParamsWithForall).
                val (typeParams, _) = opDeclTypeParamsWithForall(opType, impl, null)
                val synthetic = TypedLetDecl(
                    hash = opHash,
                    name = opName,
                    typeParams = typeParams,
                    value = opBody,
                    scheme = TypeScheme(
                        typeParams = typeParams,
                        abilityConstraints = emptyList(),
                        type = opType
                    ),
                    isPublic = true,
                    loc = impl.loc
                )
                declIndex[opHash] = synthetic
            }
        }

        // Build method index: methodName → list of impls (with their op hashes).
        val abilityOpIndex = HashMap<String, MutableList<AbilityOpEntry>>()
        for (impl in abilityImpls) {
            for ((opName, _) in impl.operations) {
                val opHash = Hash.computeOpHash(impl.hash, opName)
                abilityOpIndex.getOrPut(opName) { mutableListOf() }.add(
                    AbilityOpEntry(impl, opHash)
                )
            }
        }

        // Seed only from concrete (non-generic) decls. Track per-seed call
        // site loc in a parallel list so we can map back from each
        // SpecRequest to the originating TypedCall after mono runs.
        //
        // #441 Day 8 (Mono Gap B): env-gated stdlib seed walk. When
        // MEZZE_MONO_SEED_STDLIB=1, also walk stdlib CONCRETE decls
        // (typeParams.isEmpty()) for callsites — no seeding from generic
        // decls' bodies (still polymorphic; would produce VarType bindings).
        // Off by default. The gate exists so we can measure the coverage
        // lift without risking a default-on regression on the ~496 generic
        // decls in stdlib (bulk unification cost).
        // Index impls by their content hash so the constraint-aware
        // rewriter (Piece 2 of #267) can look up operation names from the
        // AbilityImplRefs in each SpecRequest.
        val implIndex = HashMap<Hash, TypedAbilityImpl>(abilityImpls.size)
        for (impl in abilityImpls) implIndex[impl.hash] = impl
        val monomorphizer = Monomorphizer(
            resolveDecl = declIndex::get,
            implIndex = implIndex,
            // C.1 — let a transitive specialization resolve its OWN constraints
            // instead of inheriting the caller's. Same function the by-hash seed
            // path already uses, so there is one rule for what discharges a
            // constraint, not two.
            resolveEvidence = { decl, args ->
                resolveAbilityConstraints(decl, args, abilityImpls, recordShapeByHash)
            },
            // The same `having 'out` filler the seed path uses, so the TRANSITIVE
            // path resolves an out-var it cannot reach from the parameter type.
            // One rule for completing type args, not two.
            fillHavingOut = { decl, args -> fillHavingOutTypeArgs(decl, args, abilityImpls) },
        )

        // Monomorphise POLYMORPHIC LOCAL LAMBDAS before seeding.
        //
        // Monomorphizer specializes DECLS, keyed by content hash, and emits new
        // ones. A do-block `let` bound to a lambda generalizes (#76), which makes
        // a local polymorphic function that is not a decl and sits inside a
        // function that is already concrete — so no specialization of it is ever
        // produced and its body keeps its dictionary. That is worth two orders of
        // magnitude on a named pipeline step; see [LocalLambdaSpecializer].
        //
        // BEFORE the seed walk, not after, and that ordering is the whole point.
        // Making the body concrete is only half the job: the `iter::map` inside it
        // must then be SEEDED at the now-known element type, or it stays a generic
        // call, never lowers to `__native_iter_map`, and the chain the pass was
        // meant to free still cannot fuse. Seeding therefore walks the specialized
        // decls.
        //
        // It also reuses `rewriteConstrainedMethodCalls`, the same step the decl
        // path uses to turn a constraint-driven method call into a direct one, so
        // there is one rule for discharging a constraint and not two.
        val entryDecls = com.mezze.language.typechecker.PhaseTiming.phase(null, "mono-local") { LocalLambdaSpecializer.specializeDecls(
            entry.decls, abilityImpls, recordShapeByHash,
        ) { expr, impls -> monomorphizer.rewriteConstrainedMethodCalls(expr, impls) } }
        // Point the index at the specialized bodies so a TRANSITIVE
        // specialization is cloned from one too. `resolveDecl` is a function
        // reference into this same map, so updating it now is seen by the
        // monomorphizer constructed above. The pass preserves each decl's hash —
        // it rewrites a local binding inside a body, not the decl's identity — so
        // these replace rather than add.
        for (d in entryDecls) if (d is TypedLetDecl) declIndex[d.hash] = d

        // Seed only from concrete (non-generic) decls. Track per-seed call
        // site loc in a parallel list so we can map back from each
        // SpecRequest to the originating TypedCall after mono runs.
        //
        // #441 Day 8 (Mono Gap B): env-gated stdlib seed walk. When
        // MEZZE_MONO_SEED_STDLIB=1, also walk stdlib CONCRETE decls
        // (typeParams.isEmpty()) for callsites — no seeding from generic
        // decls' bodies (still polymorphic; would produce VarType bindings).
        // Off by default. The gate exists so we can measure the coverage
        // lift without risking a default-on regression on the ~496 generic
        // decls in stdlib (bulk unification cost).
        val seeds = ArrayList<Monomorphizer.SpecRequest>()
        val seedLocs = ArrayList<Loc>()
        val counters = Counters()
        val seedStdlib = System.getenv("MEZZE_MONO_SEED_STDLIB") == "1"
        // Decl LISTS, not modules: the entry's contribution is the specialized
        // list above, which no TypedModule holds.
        val seedFrom: List<List<com.mezze.language.typedast.TypedDecl>> =
            if (seedStdlib) listOf(entryDecls) + (imported + resolutionOnly).map { it.decls }
            else            listOf(entryDecls)
        val seedT = com.mezze.language.typechecker.PhaseTiming.begin()
        fun seedDecls(declList: List<com.mezze.language.typedast.TypedDecl>, seeds: MutableList<Monomorphizer.SpecRequest>, seedLocs: MutableList<Loc>) {
            for (d in declList) {
                if (d !is TypedLetDecl) continue
                if (d.typeParams.isNotEmpty()) continue
                collectSeedsFromExpr(d.value, declIndex, abilityOpIndex, abilityImpls, seeds, seedLocs, counters, recordShapeByHash,
                    callSiteArrows)
            }
        }
        for (declList in seedFrom) seedDecls(declList, seeds, seedLocs)
        // An imported module's seeds are its own: worked out from its declarations, or read back.
        if (!seedStdlib) for (m in imported) {
            fun compute(): List<com.mezze.language.typechecker.compiler.LoweringFacts.Seed> {
                val s = ArrayList<Monomorphizer.SpecRequest>()
                val l = ArrayList<Loc>()
                seedDecls(m.decls, s, l)
                return s.indices.map { com.mezze.language.typechecker.compiler.LoweringFacts.Seed.of(l[it], s[it]) }
            }
            if (seedsOf == null) seedDecls(m.decls, seeds, seedLocs)
            else for (seed in seedsOf(m, ::compute)) { seeds.add(seed.request()); seedLocs.add(seed.loc) }
        }

        // An impl's operations, where the impl is for concrete types, are concrete bodies like any `let`: a call in one to a
        // generic whose constraint only a structure answers (`==` at `Option (| A, B |)`) has no dictionary to be handed and
        // is right only when specialized. Unseeded, such a call ran the generic body against no evidence and died at runtime.
        for (impl in entry.abilityImpls) {
            if (impl.forallVars.isNotEmpty()) continue
            for (op in impl.operations.values) {
                collectSeedsFromExpr(op, declIndex, abilityOpIndex, abilityImpls, seeds, seedLocs, counters, recordShapeByHash, callSiteArrows)
            }
        }

        com.mezze.language.typechecker.PhaseTiming.end(null, "mono-seed", seedT)
        val result = com.mezze.language.typechecker.PhaseTiming.phase(null, "mono-run") { monomorphizer.run(seeds) }

        // Build the per-call-site lookup the compiler consumes. For each
        // seed loc, look up the SpecRequest in the rewrite map; if mono
        // produced a specialization for that request, the compiler will
        // emit CallDirectIR(specializedHash) instead of the generic call.
        val bySiteLoc = HashMap<Loc, Hash>(seeds.size)
        // #424 Piece 5 — mirror stripMap onto seed sites so the compiler
        // drops the same fields from user-code call sites.
        val stripBySiteLoc = HashMap<Loc, Set<String>>()
        for (i in seeds.indices) {
            val sh = result.callSiteRewrites[seeds[i]] ?: continue
            bySiteLoc[seedLocs[i]] = sh
            result.stripMap[sh]?.let { keys ->
                if (keys.isNotEmpty()) stripBySiteLoc[seedLocs[i]] = keys
            }
        }
        if (DebugLogger.isCategoryEnabled(DebugLogger.Category.Monomorphization)) {
            val concreteDecls = (listOf(entry) + imported).sumOf {
                it.decls.count { d -> d is TypedLetDecl && d.typeParams.isEmpty() }
            }
            val genericDecls = (listOf(entry) + imported + resolutionOnly).sumOf {
                it.decls.count { d -> d is TypedLetDecl && d.typeParams.isNotEmpty() }
            }
            val genericImpls = abilityImpls.count { it.forallVars.isNotEmpty() }
            val genericSeeds = seeds.count { req ->
                declIndex[req.genericHash]?.typeParams?.isNotEmpty() == true
            }
            DebugLogger.debug(DebugLogger.Category.Monomorphization) {
                "[mono] entry=${entry.path} userMods=${1 + imported.size} stdlibMods=${resolutionOnly.size} " +
                "impls=${abilityImpls.size}(generic=$genericImpls) concreteDecls=$concreteDecls genericDecls=$genericDecls " +
                "seeds=${seeds.size}(generic=$genericSeeds) specs=${result.specializations.size} fallbacks=${result.fallbacks.size} " +
                "siteHits=${bySiteLoc.size}"
            }
            // Per-call-shape miss breakdown — surfaces opportunities to
            // tighten coverage. Only print when something interesting
            // happened (any visit > 0).
            if (counters.byHashGenericVisited + counters.methodGenericVisited > 0) {
                DebugLogger.debug(DebugLogger.Category.Monomorphization) {
                    "[mono]   byHash visited=${counters.byHashGenericVisited} seeded=${counters.byHashSeeded} " +
                    "(fnType=${counters.byHashFnTypeOk} argType=${counters.byHashArgTypeOk} fail=${counters.byHashUnifyFail})"
                }
                DebugLogger.debug(DebugLogger.Category.Monomorphization) {
                    "[mono]   method visited=${counters.methodGenericVisited} seeded=${counters.methodSeeded} " +
                    "(rcvVarType=${counters.methodReceiverNotConcrete} noImpl=${counters.methodNoMatchingImpl} unifyFail=${counters.methodUnifyFail})"
                }
            }
        }
        return Result(mono = result, bySiteLoc = bySiteLoc, stripBySiteLoc = stripBySiteLoc, entryDecls = entryDecls)
    }

    private data class AbilityOpEntry(val impl: TypedAbilityImpl, val opHash: Hash)

    /** Coverage counters accumulated by the seed walker. Reported via
     *  `DebugLogger.Category.Monomorphization` so we can tell at a glance how
     *  much of the generic-call surface mono actually reaches. */
    private class Counters {
        // ByHash direct generic calls (TypedCall(TypedVar(ByHash, …))):
        var byHashGenericVisited = 0   // calls to a generic decl
        var byHashSeeded = 0           // produced a seed
        var byHashFnTypeOk = 0         // fn.type derivation worked
        var byHashArgTypeOk = 0        // had to fall back to arg-type derivation
        var byHashUnifyFail = 0        // both unification paths failed

        // Method-style calls (TypedCall(TypedFieldAccess, …)):
        var methodGenericVisited = 0   // resolved to a generic impl op
        var methodSeeded = 0           // produced a seed
        var methodReceiverNotConcrete = 0  // bailed on VarType receiver
        var methodNoMatchingImpl = 0   // multi-candidate, no targetType match
        var methodUnifyFail = 0        // unification produced VarType / null
    }

    /** Pull all ability impls from every visible module. */
    private fun collectAbilityImpls(
        entry: TypedModule,
        imported: List<TypedModule>,
        resolutionOnly: List<TypedModule>
    ): List<TypedAbilityImpl> {
        val all = ArrayList<TypedAbilityImpl>()
        for (m in listOf(entry) + imported + resolutionOnly) {
            all.addAll(m.abilityImpls)
        }
        return all
    }

    /** Walk a TypedExpr collecting concrete generic call sites. The
     *  `out` and `outLocs` lists are kept in lockstep — `outLocs[i]` is
     *  the loc of the call site that produced `out[i]`. */
    private fun collectSeedsFromExpr(
        expr: TypedExpr,
        declIndex: Map<Hash, TypedLetDecl>,
        abilityOpIndex: Map<String, List<AbilityOpEntry>>,
        allImpls: List<TypedAbilityImpl>,
        out: MutableList<Monomorphizer.SpecRequest>,
        outLocs: MutableList<Loc>,
        counters: Counters,
        recordShapes: Map<Hash, Map<String, MezzeType>>,
        callSiteArrows: Map<Loc, MezzeType.FunctionType> = emptyMap(),
    ) {
        if (expr is TypedCall) {
            val fn = expr.function

            // Direct generic call: callee is a TypedVar(ByHash(genericHash))
            if (fn is TypedVar && fn.binding is BindingRef.ByHash) {
                val calleeHash = (fn.binding as BindingRef.ByHash).hash
                val callee = declIndex[calleeHash]
                if (callee != null && callee.typeParams.isNotEmpty()) {
                    counters.byHashGenericVisited++
                    // `fn.type` decides every position it already knows, and the
                    // site's own arrow fills ONLY the ones it left open.
                    //
                    // NOT a wholesale preference for the arrow, which is what I
                    // tried first on the theory that it differs from `fn.type`
                    // only where `fn.type` is open. It also differs in
                    // IDENTITY: a record literal reaching a generic parameter is
                    // EXPANDED and anonymous in the arrow where `fn.type` has
                    // the nominal type. `resolveAbilityConstraints` matches an
                    // impl target by nominal identity, so taking the arrow's
                    // version dropped the impl ref, and a dropped ref makes
                    // `x.op {}` fall back to a raw field read — `Field not
                    // found: speak` on the second of two same-named constraints,
                    // while the first still resolved.
                    val siteArrow = callSiteArrows[expr.loc]
                    val fromNode = deriveTypeArgs(callee.scheme.type, callee.typeParams, fn.type)
                    val fromArrow = siteArrow
                        ?.let { deriveTypeArgs(callee.scheme.type, callee.typeParams, it) }
                    val fromFn = when {
                        fromNode == null -> fromArrow
                        fromArrow == null -> fromNode
                        fromNode.size != fromArrow.size -> fromNode
                        else -> fromNode.zip(fromArrow).map { (node, arrow) ->
                            if (isConcrete(node)) node else arrow
                        }
                    }?.takeIf { it.all { t -> isConcrete(t) } }
                    val args = if (fromFn != null) {
                        counters.byHashFnTypeOk++
                        fromFn
                    } else {
                        val fromArg = deriveTypeArgsFromArg(callee, expr.arg.type, allowPartial = true)
                        // A `having 'out` typeParam (e.g. `NumAdd Int 'a having 'out='b`,
                        // from a constrained fn propagated through a HOF) is not derivable
                        // from the argument alone — `'b` only becomes concrete once the
                        // NumAdd impl is resolved for the (now-concrete) receiver+class
                        // args. Fill those remaining out-vars from the ability's `having`
                        // bindings BEFORE the all-concrete gate, so mono can specialize a
                        // HOF-propagated constrained fn (`g = wrap {f = addTen}`; `g{x=5}`).
                        val filled = fromArg?.let { fillHavingOutTypeArgs(callee, it, allImpls) }
                        if (filled != null && filled.all { isConcrete(it) }) {
                            counters.byHashArgTypeOk++
                            filled
                        } else null
                    }
                    if (args != null && args.all { isConcrete(it) }) {
                        // Resolve ability constraints on the callee's surface
                        // type now that we have concrete typeArgs. Each
                        // <Show 'a> on the function type resolves to an
                        // AbilityImplRef using the binding for 'a.
                        val resolvedImpls = resolveAbilityConstraints(
                            callee, args, abilityImpls = allImpls, recordShapes = recordShapes
                        )
                        // #424: if the flag is on, harvest closure args
                        // from this call site — mono keys the spec on
                        // (typeArgs, closureHashes) and Piece 3 splices
                        // the lambda bodies into the specialized body.
                        val closureArgs: Map<String, com.mezze.language.typedast.Hash>
                        val closureBodies: Map<String, com.mezze.language.typedast.TypedLambda>
                        if (Monomorphizer.closuresEnabled) {
                            closureArgs = Monomorphizer.closureArgsAt(expr, declIndex)
                            closureBodies = Monomorphizer.closureBodiesAt(expr, declIndex)
                        } else {
                            closureArgs = emptyMap()
                            closureBodies = emptyMap()
                        }
                        out.add(Monomorphizer.SpecRequest(
                            calleeHash, args, resolvedImpls, closureArgs, closureBodies
                        ))
                        outLocs.add(expr.loc)
                        counters.byHashSeeded++
                        seedFunctionValuedArgs(
                            callee, args, expr, declIndex, allImpls, recordShapes, out, outLocs)
                    } else {
                        counters.byHashUnifyFail++
                        DebugLogger.debug(DebugLogger.Category.Monomorphization) {
                            "[mono-trace] byHash-fail callee=${callee.name} " +
                                "typeParams=${callee.typeParams.map { it.name }} " +
                                "scheme=${detailed(callee.scheme.type)} " +
                                "fn.type=${detailed(fn.type)} " +
                                "arg.type=${detailed(expr.arg.type)}"
                        }
                    }
                }
            }

            // Method-style call: fn is a TypedFieldAccess. Resolve the
            // (receiver.type, methodName) pair to an ability op and seed
            // the op for specialization.
            if (fn is TypedFieldAccess) {
                seedFromMethodCall(fn, expr, abilityOpIndex, allImpls, out, outLocs, counters, recordShapes)
            }

            collectSeedsFromExpr(fn, declIndex, abilityOpIndex, allImpls, out, outLocs, counters, recordShapes, callSiteArrows)
            collectSeedsFromExpr(expr.arg, declIndex, abilityOpIndex, allImpls, out, outLocs, counters, recordShapes, callSiteArrows)
            return
        }
        // Recurse through every other expression shape.
        when (expr) {
            is TypedLambda -> collectSeedsFromExpr(expr.body, declIndex, abilityOpIndex, allImpls, out, outLocs, counters, recordShapes, callSiteArrows)
            is TypedRecord -> for (e in expr.entries) when (e) {
                is TypedRecordEntry.Field -> collectSeedsFromExpr(e.value, declIndex, abilityOpIndex, allImpls, out, outLocs, counters, recordShapes, callSiteArrows)
                is TypedRecordEntry.Spread -> collectSeedsFromExpr(e.expr, declIndex, abilityOpIndex, allImpls, out, outLocs, counters, recordShapes, callSiteArrows)
            }
            is TypedRecordUpdate -> {
                collectSeedsFromExpr(expr.record, declIndex, abilityOpIndex, allImpls, out, outLocs, counters, recordShapes, callSiteArrows)
                for (e in expr.updates) when (e) {
                    is TypedRecordEntry.Field -> collectSeedsFromExpr(e.value, declIndex, abilityOpIndex, allImpls, out, outLocs, counters, recordShapes, callSiteArrows)
                    is TypedRecordEntry.Spread -> collectSeedsFromExpr(e.expr, declIndex, abilityOpIndex, allImpls, out, outLocs, counters, recordShapes, callSiteArrows)
                }
            }
            is TypedFieldAccess -> collectSeedsFromExpr(expr.record, declIndex, abilityOpIndex, allImpls, out, outLocs, counters, recordShapes, callSiteArrows)
            is TypedVariantConstruct -> expr.payload?.let { collectSeedsFromExpr(it, declIndex, abilityOpIndex, allImpls, out, outLocs, counters, recordShapes, callSiteArrows) }
            is TypedMatch -> {
                collectSeedsFromExpr(expr.scrutinee, declIndex, abilityOpIndex, allImpls, out, outLocs, counters, recordShapes, callSiteArrows)
                for (c in expr.cases) {
                    c.guard?.let { collectSeedsFromExpr(it, declIndex, abilityOpIndex, allImpls, out, outLocs, counters, recordShapes, callSiteArrows) }
                    collectSeedsFromExpr(c.body, declIndex, abilityOpIndex, allImpls, out, outLocs, counters, recordShapes, callSiteArrows)
                }
            }
            is TypedIf -> {
                collectSeedsFromExpr(expr.condition, declIndex, abilityOpIndex, allImpls, out, outLocs, counters, recordShapes, callSiteArrows)
                collectSeedsFromExpr(expr.thenBranch, declIndex, abilityOpIndex, allImpls, out, outLocs, counters, recordShapes, callSiteArrows)
                collectSeedsFromExpr(expr.elseBranch, declIndex, abilityOpIndex, allImpls, out, outLocs, counters, recordShapes, callSiteArrows)
            }
            is TypedBlock -> {
                for (s in expr.statements) when (s) {
                    is TypedStatement.Let -> collectSeedsFromExpr(s.value, declIndex, abilityOpIndex, allImpls, out, outLocs, counters, recordShapes, callSiteArrows)
                    is TypedStatement.Expr -> collectSeedsFromExpr(s.expr, declIndex, abilityOpIndex, allImpls, out, outLocs, counters, recordShapes, callSiteArrows)
                }
                collectSeedsFromExpr(expr.result, declIndex, abilityOpIndex, allImpls, out, outLocs, counters, recordShapes, callSiteArrows)
            }
            is TypedSeq -> for (el in expr.elements) when (el) {
                is TypedSeqElement.Regular -> collectSeedsFromExpr(el.expr, declIndex, abilityOpIndex, allImpls, out, outLocs, counters, recordShapes, callSiteArrows)
                is TypedSeqElement.Spread -> collectSeedsFromExpr(el.expr, declIndex, abilityOpIndex, allImpls, out, outLocs, counters, recordShapes, callSiteArrows)
            }
            is TypedPipe -> {
                collectSeedsFromExpr(expr.left, declIndex, abilityOpIndex, allImpls, out, outLocs, counters, recordShapes, callSiteArrows)
                collectSeedsFromExpr(expr.right, declIndex, abilityOpIndex, allImpls, out, outLocs, counters, recordShapes, callSiteArrows)
            }
            is TypedPerform -> collectSeedsFromExpr(expr.body, declIndex, abilityOpIndex, allImpls, out, outLocs, counters, recordShapes, callSiteArrows)
            is TypedPerformOp -> collectSeedsFromExpr(expr.arg, declIndex, abilityOpIndex, allImpls, out, outLocs, counters, recordShapes, callSiteArrows)
            is com.mezze.language.typedast.TypedBuildTime -> collectSeedsFromExpr(expr.expr, declIndex, abilityOpIndex, allImpls, out, outLocs, counters, recordShapes, callSiteArrows)
            is TypedStringLit -> for (part in expr.parts) {
                if (part is TypedStringPart.Interpolation) collectSeedsFromExpr(part.expr, declIndex, abilityOpIndex, allImpls, out, outLocs, counters, recordShapes, callSiteArrows)
            }
            else -> Unit
        }
    }

    /**
     * Resolve a method call `receiver.methodName { args }` to an ability
     * op and emit a seed if the type args come out concrete.
     *
     * The op body is a lambda whose param type is a record like
     * `{it: T_self, …op-fields}`. The call-site argument is a record
     * with the same fields (TypedAstBuilder injects `it = receiver`).
     * Unifying these recovers the type variable bindings.
     */
    private fun seedFromMethodCall(
        fa: TypedFieldAccess,
        call: TypedCall,
        abilityOpIndex: Map<String, List<AbilityOpEntry>>,
        allImpls: List<TypedAbilityImpl>,
        out: MutableList<Monomorphizer.SpecRequest>,
        outLocs: MutableList<Loc>,
        counters: Counters,
        recordShapes: Map<Hash, Map<String, MezzeType>>,
    ) {
        val callLoc = call.loc
        val callArg = call.arg
        val candidates = abilityOpIndex[fa.field] ?: return
        // Codec ENTRY-POINT ops (from_json / a user codec's entry op) dispatch
        // their inner decode on the TARGET type, which stays a bare var here —
        // mono can't resolve that inner op, so a specialized copy would bake it
        // as a failing field access. Leave them GENERIC: the compiler's
        // per-call-site decoder wiring handles them. Identified by the op's own
        // decode-flavored ability-constraint HASH, never by op name.
        if (candidates.any { entry ->
                (entry.impl.operations[fa.field]?.type as? MezzeType.FunctionType)
                    ?.abilityConstraints?.any {
                        com.mezze.language.typechecker.WellKnownHashConstants
                            .isDecodeFlavoredCodec(it.abilityHash)
                    } == true
            }) return
        val genericCandidates = candidates.filter { it.impl.forallVars.isNotEmpty() }
        if (genericCandidates.isEmpty()) return
        counters.methodGenericVisited++

        // Recover the concrete receiver type. Prefer `fa.record.type`
        // (the receiver expression's stamped type), but fall back to
        // extracting the receiver field from the call's arg record —
        // TypedAstBuilder injects the receiver as `it` (or whatever
        // `receiverFieldName` the impl uses) into the wrapped arg
        // record, and arg field types are stamped per-loc more
        // reliably than receiver expression types.
        val receiverType = if (isConcrete(fa.record.type)) {
            fa.record.type
        } else {
            extractReceiverFromArgRecord(callArg.type)
        }
        if (receiverType == null || !isConcrete(receiverType)) {
            counters.methodReceiverNotConcrete++
            return
        }

        val match = genericCandidates.firstOrNull { entry ->
            entry.impl.targetTypes.any { typeMatchesTarget(receiverType, it, MonoDriver::variantDeclHasConstructors) }
        } ?: run {
            if (genericCandidates.size == 1) genericCandidates.first()
            // BUG B / #333: an identity-less record receiver never matches a nominal
            // record target via typeMatchesTarget (which keys records on identity).
            // Recover it structurally, but ONLY when exactly one candidate impl's
            // declared record shape claims the receiver — never force an ambiguous choice.
            else genericCandidates.singleOrNull { entry ->
                entry.impl.targetTypes.any { anonymousRecordMatchesDeclaredRecord(receiverType, it, recordShapes) }
            } ?: run {
                counters.methodNoMatchingImpl++
                // NOT NECESSARILY A MISS, despite the counter's name. A
                // receiver whose impl is CONCRETE (`impl NumAdd Int for Int`)
                // has no entry in `genericCandidates` at all — only impls with
                // `forallVars` are candidates — so it lands here legitimately,
                // needing no specialisation. Measured on a dispatch benchmark:
                // 105 of 110 method sites land here and the top entries are
                // `add`/`ge`/`eq` on Int, Float and Str against Seq/Option/List
                // candidates, i.e. primitives already resolved statically
                // (`via_ability` costs 0.30 ns/iter, the same as a direct call).
                // Read this trace before treating the count as a gap: it cost
                // one wrong hypothesis already.
                DebugLogger.debug(DebugLogger.Category.Monomorphization) {
                    "[mono-trace] method-noImpl field=${fa.field} " +
                        "receiver=${detailed(receiverType)} " +
                        "candidates=" + genericCandidates.joinToString("; ") { c ->
                            c.impl.targetTypes.joinToString(",") { detailed(it) }
                        }
                }
                return
            }
        }

        val opBody = match.impl.operations[fa.field] ?: return
        if (opBody !is TypedLambda) {
            counters.methodUnifyFail++
            return
        }
        // Bug B (#86): unify against the arrow's paramType (the arg record),
        // not the FIRST destructured param's type. For a blanket-impl body
        // `{it: 'a} with … -> Json = { it } -> …`, `params[0].type` is a bare
        // 'a (or a fresh var when ctxType didn't carry structure); unifying
        // that against the call-site's arg record `{it: Point}` binds
        // 'a→{it: Point} — the wrong substitution that surfaces as an
        // ".encode field-not-found" runtime pattern in the spec body. Falls
        // back to the old path when the arrow shape isn't a FunctionType.
        val opParamType = (opBody.type as? MezzeType.FunctionType)?.paramType
            ?: opBody.params.firstOrNull()?.type
            ?: run {
                counters.methodUnifyFail++
                return
            }

        // Use the actual VarType names appearing in the op's body — this
        // is what MonoDriver stamped as the synthetic decl's typeParams
        // (see the Gap A fix at collectVarTypeNames above). Passing
        // `match.impl.forallVars` here would produce SpecRequest.typeArgs
        // sized to `impl.forallVars` but the synthetic decl's `typeParams`
        // is sized differently, triggering Monomorphizer's arity-mismatch
        // fallback for every method-style seed on this impl.
        // Element-typevar recovery: the op's laundered surface type names its
        // params after RECORD FIELDS (`it`/`r`/`ret`), not the impl's real element
        // type var (`'a`). So `deriveTypeArgs` binds it/r/ret but leaves the body's
        // `'a` (used by an inner comparator closure's `a < b`) unbound — mono then
        // strips the dict AND leaves `'a` generic, so `a < b` falls to a primitive
        // node and crashes on user records ([P] < [P]). Recover `'a` by unifying the
        // impl TARGET (e.g. `['a]`) against the concrete receiver (`[P]`) and append
        // those forallVars to the synthetic decl's typeParams (same shape the decl
        // uses in MonoDriver.buildOpDecls). See project_impl_op_with_constraint_dropped.
        val (opTypeParams, extraForallArgs) = opDeclTypeParamsWithForall(
            opBody.type, match.impl, receiverType)
        // The op's parameter record names the receiver (`{ it, r }`); a call
        // whose callee reads the method off the receiver carries it there, not
        // in the argument (CallEmit builds it once). Unify against the record
        // the op is actually applied to.
        val receiverParam = opBody.params.firstOrNull()?.name
        val appliedArgType = (callArg.type as? MezzeType.RecordType)
            ?.takeIf { receiverParam != null && receiverParam !in it.fields }
            ?.let { it.copy(fields = mapOf(receiverParam!! to receiverType) + it.fields) }
            ?: callArg.type
        // The impl's own variables, read off its TARGET against the receiver. The
        // op's laundered surface may name none of them in its parameter —
        // `Iterable for Map 'k 'v`'s `to_iter` is typed `{it: 'it} -> Iter {k: 'k,
        // v: 'v}` — so the argument alone binds only `'it`, and `'k`/`'v`, absent
        // from the parameter, read as PHANTOM and were filled with `Int`: the
        // specialization for a `Map Str Int` was cut at `{k: Int, v: Int}`, and its
        // `map::to_seq` call carried that type (the native contract caught it).
        // The phantom test reads the op's WHOLE type for the same reason.
        val fromTarget = HashMap<String, MezzeType>()
        for (target in match.impl.targetTypes) {
            val b = HashMap<String, MezzeType>()
            if (unify(target, receiverType, b)) b.forEach { (k, v) -> fromTarget.putIfAbsent(k, v) }
        }
        val baseArgs = deriveTypeArgs(opParamType, opTypeParams.dropLast(extraForallArgs.size), appliedArgType,
            fullSchemeType = opBody.type, seed = fromTarget)
        val args = if (baseArgs != null) baseArgs + extraForallArgs else null
        if (args != null && args.all { isConcrete(it) }) {
            // #424: harvest closure args from the method-style call too.
            // For `xs.fold {init = 0, f = {acc,x} -> ...}`, `f` here is
            // a lambda literal — spec keyed on its hash gets a separate
            // specialization from `xs.fold {init = 0, f = {acc,x} -> ...*2}`.
            val closureArgs: Map<String, com.mezze.language.typedast.Hash>
            val closureBodies: Map<String, com.mezze.language.typedast.TypedLambda>
            if (Monomorphizer.closuresEnabled) {
                closureArgs = Monomorphizer.closureArgsAt(call)
                closureBodies = Monomorphizer.closureBodiesAt(call)
            } else {
                closureArgs = emptyMap()
                closureBodies = emptyMap()
            }
            // C.4 — a method-style seed records its evidence too. This was
            // `emptyList()`: an op seeded through a method call carried NO record
            // of which impls discharge its constraints, so a specialization cut
            // from it had nothing to dispatch through and had to re-derive the
            // instance from surface types further down.
            val resolvedImpls = resolveAbilityConstraintsOf(
                opBody.type as? MezzeType.FunctionType,
                opTypeParams.map { it.name },
                args,
                allImpls,
                recordShapes,
            )
            out.add(Monomorphizer.SpecRequest(
                match.opHash, args, resolvedImpls, closureArgs, closureBodies
            ))
            outLocs.add(callLoc)
            counters.methodSeeded++
        } else {
            counters.methodUnifyFail++
        }
    }

    /**
     * A generic function PASSED AS AN ARGUMENT is needed at the type the callee
     * declares for that parameter, so seed it there.
     *
     * Nothing else will. A seed comes from a CALL, and a function handed over as a
     * value is not called at the site that hands it over — so `apply_fold { n = n,
     * f = step }` seeded `apply_fold` and left `step` generic. The compiler then
     * cannot reference an instantiation that does not exist and builds
     * `dict_wrapper_step` instead: a closure capturing the resolved operations,
     * forwarding to the generic function, indirect on every call of the callback.
     *
     * The type to seed at is not a guess — the callee's own signature states it.
     * `apply_fold`'s parameter record declares `f: {x: Int} -> 'd`, and `'d` is
     * among the type args just derived for this site, so substituting them in gives
     * `{x: Int} -> Int` and `step`'s arguments follow by ordinary derivation. A
     * declared field that is still open after substitution is skipped: then the site
     * genuinely does not say what the function is needed at.
     *
     * MEASURED, `bench/cases/defunc` kernel 3 at n=2e7, min of 3: 82 873 -> 12 537
     * ps/iter with the reference pointed at the specialization, level with kernel 7
     * (the same HOF with the callback's type written down). Before this seeding,
     * that only happened when some OTHER call site had already caused the
     * specialization to exist — in the bench, `k_named` calling `step` directly —
     * so the win was incidental. A program that only ever passes the function got
     * nothing.
     */
    private fun seedFunctionValuedArgs(
        callee: TypedLetDecl,
        calleeArgs: List<MezzeType>,
        call: TypedCall,
        declIndex: Map<Hash, TypedLetDecl>,
        allImpls: List<TypedAbilityImpl>,
        recordShapes: Map<Hash, Map<String, MezzeType>>,
        out: MutableList<Monomorphizer.SpecRequest>,
        outLocs: MutableList<Loc>,
    ) {
        val argRec = call.arg as? com.mezze.language.typedast.TypedRecord ?: return
        val paramRec = (callee.scheme.type as? MezzeType.FunctionType)?.paramType
            as? MezzeType.RecordType ?: return
        val nameToArg = HashMap<String, MezzeType>(callee.typeParams.size)
        for (i in callee.typeParams.indices) {
            calleeArgs.getOrNull(i)?.let { nameToArg[callee.typeParams[i].name] = it }
        }
        for (entry in argRec.entries) {
            if (entry !is com.mezze.language.typedast.TypedRecordEntry.Field) continue
            val v = entry.value as? com.mezze.language.typedast.TypedVar ?: continue
            val b = v.binding as? BindingRef.ByHash ?: continue
            val target = declIndex[b.hash] ?: continue
            if (target.typeParams.isEmpty()) continue
            val declared = paramRec.fields[entry.name] ?: continue
            val wanted = substituteByName(declared, nameToArg)
            if (!isConcrete(wanted)) continue
            val targs = deriveTypeArgs(target.scheme.type, target.typeParams, wanted)
                ?.let { fillHavingOutTypeArgs(target, it, allImpls) } ?: continue
            if (!targs.all { isConcrete(it) }) continue
            out.add(Monomorphizer.SpecRequest(
                b.hash,
                targs,
                resolveAbilityConstraints(target, targs, allImpls, recordShapes),
                emptyMap(),
                emptyMap(),
            ))
            outLocs.add(v.loc)
        }
    }

    /** Substitute by type-param NAME, the convention mono uses throughout: the
     *  solver hands out a fresh id per binding site, so the same parameter appears
     *  as several [TypeVar] instances sharing one name. */
    private fun substituteByName(t: MezzeType, nameToArg: Map<String, MezzeType>): MezzeType {
        if (nameToArg.isEmpty()) return t
        val map = HashMap<TypeVar, MezzeType>()
        for (tv in com.mezze.language.ast.collectTypeVarsInOrder(t, sortFields = false)) {
            nameToArg[tv.name]?.let { map[tv] = it }
        }
        if (map.isEmpty()) return t
        return TypeSubstitution.applyType(t, map)
    }

    /** TypedAstBuilder wraps method-call args as a record with the
     *  receiver injected as a field (`it` for ability methods).
     *  When the receiver expression's own type is unresolved, the
     *  arg-record version is more often concrete because the
     *  typechecker stamps arg field types per-loc. */
    private fun extractReceiverFromArgRecord(argType: MezzeType): MezzeType? {
        if (argType !is MezzeType.RecordType) return null
        // Common receiver field names in order of likelihood.
        for (field in listOf("it", "self", "this")) {
            argType.fields[field]?.let { if (isConcrete(it)) return it }
        }
        return null
    }

    /** Derive concrete type args for `typeParams` by unifying the generic
     *  pattern against the call-site value type. Returns args in
     *  `typeParams` order, or null if some param remains unbound.
     *
     *  [fullSchemeType], if provided, is the callee's ENTIRE scheme type
     *  (param+return). Used only for the phantom-typeParam check — a
     *  typeParam that doesn't appear anywhere in the scheme is truly
     *  phantom and safe to fill with a stable placeholder. When null,
     *  falls back to [genericType] for that check, which is fine when
     *  the caller passes the full scheme as [genericType]. */
    private fun deriveTypeArgs(
        genericType: MezzeType,
        typeParams: List<TypeParam>,
        siteType: MezzeType,
        fullSchemeType: MezzeType? = null,
        // When true, a non-phantom typeParam that the site couldn't bind is left as
        // its own VarType (unresolved) instead of aborting with null — so a caller
        // can complete it afterwards (e.g. filling a `having 'out` var via the
        // resolved ability impl). The caller is responsible for the final
        // all-concrete check.
        allowPartial: Boolean = false,
        // Bindings already known from elsewhere (an impl target against its
        // receiver); the site must agree with them.
        seed: Map<String, MezzeType> = emptyMap(),
    ): List<MezzeType>? {
        if (typeParams.isEmpty()) return emptyList()
        val phantomProbe = fullSchemeType ?: genericType
        val nameToBinding = HashMap<String, MezzeType>(seed)
        if (!unify(genericType, siteType, nameToBinding)) return null
        val args = ArrayList<MezzeType>(typeParams.size)
        for (tp in typeParams) {
            val binding = nameToBinding[tp.name]
            if (binding != null) {
                args.add(binding)
            } else if (isEffectVarName(tp.name)) {
                // Effect-var type params (named 'eNNN by generalize) don't
                // appear in the value-type signature — they live only in
                // EffectRow.rowVar. When the caller doesn't add extra
                // effects, safely default to the empty effect row so mono
                // can still specialize. This unlocks specialization for
                // any user-defined helper that internally calls an
                // effect-polymorphic stdlib function (very common: `sum_to
                // = {n} -> range.fold {...}` inherits `<'e>` from fold).
                args.add(MezzeType.EffectRow.simple(emptySet()))
            } else if (!typeParamAppearsIn(tp.name, phantomProbe)) {
                // "Phantom" type param — declared in the scheme but never
                // referenced by the actual type. This happens for ability
                // impl op bodies where the impl's forallVars include a
                // param that the specific op's typechecked body has
                // already resolved to a concrete type (e.g.
                // `impl Seq 'a where { sum = {it} -> sum {xs = it} }` —
                // the top-level `sum` requires `[Int]`, so the op's `'a`
                // is already pinned to `Int` in the op body's type, but
                // `impl.forallVars` still lists `'a`).
                //
                // Substitution over an absent name is a no-op, so any
                // placeholder yields the same specialized body. Pick a
                // stable value so the spec-hash is deterministic.
                args.add(MezzeType.IntType)
            } else if (allowPartial) {
                // Leave this typeParam unresolved (a var carrying its param name); the
                // caller will try to complete it (e.g. a `having 'out` via ability
                // resolution), then run the final all-concrete check.
                args.add(MezzeType.VarType(com.mezze.language.ast.TypeVar.freshWithName(tp.name)))
            } else {
                return null
            }
        }
        return args
    }

    /** Public alias for `detailed` — external tracing (Monomorphizer) uses this. */
    fun detailedPublic(t: MezzeType?): String = detailed(t)

    /** Verbose type printer for mono tracing — MezzeType.toString() is
     *  depth-truncated, which hides the exact TypeVar names / element types
     *  we need when diagnosing unify failures. */
    private fun detailed(t: MezzeType?): String {
        if (t == null) return "null"
        return when (t) {
            is MezzeType.VarType -> "'${t.variable.name}#${t.variable.id}"
            // Print the ability constraints. They are part of what the seed gate
            // reads: `collectTypeVarsInOrder` walks `abilityConstraints[].typeArgs`,
            // so a constraint on a variable the signature never mentions still
            // becomes a decl typeParam. Omitting them here printed
            // `typeParams=['n11] scheme=({n: Int} -> Int)` — a phantom parameter
            // beside a type with nowhere to put it, which reads as a printer bug
            // rather than the leak it is.
            is MezzeType.FunctionType -> buildString {
                append("(${detailed(t.paramType)} -> ${detailed(t.returnType)})")
                if (t.abilityConstraints.isNotEmpty()) {
                    append(t.abilityConstraints.joinToString(", ", prefix = " with <", postfix = ">") { c ->
                        c.abilityName + c.typeArgs.joinToString("") { " ${detailed(it)}" } +
                            c.associatedTypeBindings.entries.joinToString("") {
                                " having ${it.key}=${detailed(it.value)}"
                            }
                    })
                }
            }
            is MezzeType.RecordType -> t.fields.entries.joinToString(prefix = "{", postfix = "}") { "${it.key}: ${detailed(it.value)}" }
            is MezzeType.VariantType -> t.constructors.entries.joinToString(prefix = "V<${t.identity.displayNameOrNull() ?: "?"}: ", postfix = ">") { "${it.key}(${detailed(it.value ?: MezzeType.RecordType(emptyMap()))})" }
            is MezzeType.NewtypeType -> "New(${t.name})[${detailed(t.wrappedType)}]"
            is MezzeType.TypeApplication -> "App(${t.constructor})[${t.args.joinToString { detailed(it) }}]"
            is MezzeType.IntType -> "Int"
            is MezzeType.FloatType -> "Float"
            is MezzeType.StringType -> "Str"
            is MezzeType.FracType -> "Frac"
            is MezzeType.CharType -> "Char"
            is MezzeType.BytesType -> "Bytes"
            is MezzeType.EffectRow -> "<eff>"
        }
    }

    private fun opDeclTypeParamsWithForall(
        opType: MezzeType,
        impl: TypedAbilityImpl,
        receiverType: MezzeType?
    ): Pair<List<TypeParam>, List<MezzeType>> {
        val base = buildList {
            val seen = HashSet<String>()
            val actualNames = collectVarTypeNames(opType)
            for (tp in impl.forallVars) if (tp.name in actualNames && seen.add(tp.name)) add(tp)
            for (name in actualNames) if (seen.add(name)) add(TypeParam(name = name, kind = TypeKind.Star))
        }
        val baseNames = base.map { it.name }.toHashSet()
        // NARROW to the exact laundering case: a CONTAINER target (Seq/List/Set/…)
        // whose element type var is dropped from the op's laundered surface type. Other
        // impls (variant/record like `impl Eq for Option 'a`) keep their existing
        // typeParams untouched — appending a forallVar there changes the spec arity and
        // corrupts an already-working derived op. Only recover forallVars that (a) are
        // missing from the base AND (b) actually appear as the container's element var.
        // Any forall var the laundered op surface dropped but the impl TARGET still
        // names (`['a]`, `List 'a`, `Option 'a`, `Box 'a`, `Result 'a 'e`) is
        // recovered from the receiver through the instance head. (Formerly only
        // the six builtin containers.)
        val targetVarNames = impl.targetTypes.flatMap { collectVarTypeNames(it) }.toHashSet()
        // A forallVar the op's surface merely RENAMED is not missing.
        //
        // `name !in baseNames` is a NAME comparison, and the typechecker stamps op
        // bodies with its own fresh names — `impl Map 'k 'v`'s `insert` comes back
        // typed over `'k433`/`'l433`. Both of the impl's vars then looked absent and
        // were appended, so the op carried FOUR type params for two things:
        //
        //     type   = ({it: Map['k433,'l433], k: 'k433, …} -> Map['k433,'l433])
        //     params = ['k433, 'l433, 'k, 'v]
        //
        // The map's key is one written variable and became two independent params,
        // which then received two different answers — `'k433 → P` and `'k → Int`,
        // the VALUE type filling the key slot. Downstream the call specialized at
        // the wrong key type, so a `Map P Int` reached its native as `Map Int Int`
        // and the key's own `Eq`/`Hash` were never asked.
        //
        // Ask the structural question instead: unify the impl target against the
        // op's OWN receiver type. A var that binds to one already in `base` is that
        // same variable under the typechecker's name, and appending it would split
        // it in two. Only a var that binds to nothing is genuinely dropped from the
        // laundered surface — which is the case this recovery exists for.
        // The impl target and the op's own receiver describe the SAME type — the
        // target as written (`Map 'k 'v`), the receiver as the typechecker stamped
        // it (`Map 'z434 'a435`). Their variables correspond by position, so zipping
        // the two encounter orders says which of the impl's vars the op merely
        // RENAMED. (Unifying the two binds nothing: the unifier in scope does not
        // relate two distinct free vars.)
        //
        // Both sides must carry STRUCTURE for that to mean anything. A bare type
        // variable matches any other bare type variable, so reading a rename off one
        // would call every impl var a rename of whatever the op happened to name its
        // receiver — and an op receiver that is still an unsolved var has not been
        // resolved to the target at all. The zip is then VERIFIED: substituting the
        // candidates into the target has to reproduce the receiver exactly, or the
        // two were never the same type and no var was renamed.
        val opReceiver = ((opType as? MezzeType.FunctionType)?.paramType as? MezzeType.RecordType)
            ?.fields?.get(com.mezze.language.ast.Keywords.IT)
        val renamedTo = HashMap<String, String>()
        if (opReceiver != null && opReceiver !is MezzeType.VarType) {
            val receiverVars = collectVarTypes(opReceiver)
            for (target in impl.targetTypes) {
                if (target is MezzeType.VarType) continue
                val targetVars = collectVarTypes(target)
                if (targetVars.size != receiverVars.size) continue
                val subst = targetVars.zip(receiverVars)
                    .associate { (t, r) -> t.variable.name to (r as MezzeType) }
                val renamedTarget =
                    com.mezze.language.typechecker.types.substituteTypeParamsByName(target, subst)
                if (renamedTarget != opReceiver) continue
                targetVars.zip(receiverVars).forEach { (t, r) ->
                    renamedTo[t.variable.name] = r.variable.name
                }
            }
        }
        val missing = impl.forallVars.filter {
            it.name !in baseNames && it.name in targetVarNames && renamedTo[it.name] !in baseNames
        }
        if (missing.isEmpty()) return base to emptyList()
        // Recover each missing forallVar's concrete type by unifying the impl target
        // against the receiver (e.g. `['a]` vs `[P]` → `'a = P`).
        val bindings = HashMap<String, MezzeType>()
        if (receiverType != null) {
            for (target in impl.targetTypes) {
                if (!unify(target, receiverType, bindings)) unify(openDeclaredTarget(target), receiverType, bindings)
            }
        }
        val extraArgs = missing.map { tp ->
            bindings[tp.name] ?: MezzeType.VarType(TypeVar.freshWithName(tp.name))
        }
        return (base + missing) to extraArgs
    }

    /** The var nodes of [type] in encounter order, each name once. Kept as nodes
     *  so two types' variables can be PAIRED, not merely counted. [collectVarTypeNames]
     *  reads the same walk for names — one traversal, two views. */
    private fun collectVarTypes(type: MezzeType): List<MezzeType.VarType> {
        val seen = LinkedHashMap<String, MezzeType.VarType>()
        fun go(t: MezzeType) {
            when (t) {
                is MezzeType.VarType -> seen.putIfAbsent(t.variable.name, t)
                is MezzeType.FunctionType -> { go(t.paramType); go(t.returnType) }
                is MezzeType.RecordType -> t.fields.values.forEach(::go)
                is MezzeType.VariantType -> t.constructors.values.forEach { it?.let(::go) }
                is MezzeType.NewtypeType -> go(t.wrappedType)
                is MezzeType.TypeApplication -> t.args.forEach(::go)
                is MezzeType.IntType, is MezzeType.FloatType, is MezzeType.StringType,
                is MezzeType.FracType,
                is MezzeType.BytesType,
                is MezzeType.CharType, is MezzeType.EffectRow -> Unit
            }
        }
        go(type)
        return seen.values.toList()
    }

    private fun collectVarTypeNames(type: MezzeType): List<String> =
        collectVarTypes(type).map { it.variable.name }

    /** True if `typeParamName` appears anywhere in `type`. Used to
     *  distinguish "phantom" type params (declared but unreferenced)
     *  from real ones that must be bound by unification.
     *
     *  This descends into an effect row's ASSOCIATED TYPES, and it must: a
     *  thrown error type lives nowhere else. `catching_any`'s signature is
     *
     *      { handler: { m: Matched } -> 'r <Exception having 'error = 'e, ...> }
     *      with IntoResponse 'r, IntoErrorResponse 'e -> …
     *
     *  and `'e` appears in no parameter, no return and no record — only in
     *  `having 'error = 'e`. Stopping at the row made `'e` read as PHANTOM, so
     *  [deriveTypeArgs] filled it with its stable `Int` placeholder on the
     *  stated grounds that "substitution over an absent name is a no-op, so any
     *  placeholder yields the same specialized body". That is false for a name
     *  a `with` constraint mentions: `resolveAbilityConstraints` substitutes it
     *  and then picks the impl, `IntoErrorResponse Int` has none, the evidence
     *  was dropped, and the specialization was emitted anyway — with
     *  `error.into_error_response {}` left as a raw FIELD READ. The call site
     *  took the mono rewrite and returned before injecting any dictionary, so
     *  the program died at run time with `Field not found: into_error_response`.
     *
     *  Found by println: the probe printed the constraint as `args=[Int]` with
     *  targets `[Str], [HttpError], [BadInput]`, which named the substitution
     *  rather than the dispatch. It had hidden behind `MezzeTestHelper`'s SHARED
     *  static `TypeChecker` — a program run after one that already compiled this
     *  route worked, so the same source passed in one test class and failed in
     *  another.
     *
     *  [collectVarTypes] stops at the row the same way. That one PAIRS vars for
     *  unification, so widening it changes what unifies, and it is left alone:
     *  this fix only reclassifies a param as real, after which the ordinary
     *  generic path (dictionary injection at the call site) handles the call.
     */
    private fun typeParamAppearsIn(typeParamName: String, type: MezzeType): Boolean {
        return when (type) {
            is MezzeType.VarType -> type.variable.name == typeParamName
            is MezzeType.FunctionType -> typeParamAppearsIn(typeParamName, type.paramType) ||
                typeParamAppearsIn(typeParamName, type.returnType) ||
                type.abilityConstraints.any { c ->
                    c.typeArgs.any { typeParamAppearsIn(typeParamName, it) } ||
                        c.associatedTypeBindings.values.any { typeParamAppearsIn(typeParamName, it) }
                } ||
                (type.effects?.let { typeParamAppearsIn(typeParamName, it) } ?: false)
            is MezzeType.RecordType -> type.fields.values.any { typeParamAppearsIn(typeParamName, it) }
            // #194: an applied variant carries the args that complete its nominal
            // identity in `typeArgs`, and a param NO payload mentions lives only
            // there. `MezzeType.anyChild` and `transformChildren` both walk them;
            // this walk did not, so such a param read as absent and
            // [deriveTypeArgs] filled it with its stable `Int` placeholder.
            is MezzeType.VariantType -> type.constructors.values.any {
                it != null && typeParamAppearsIn(typeParamName, it)
            } || type.typeArgs.any { typeParamAppearsIn(typeParamName, it) }
            is MezzeType.NewtypeType -> typeParamAppearsIn(typeParamName, type.wrappedType)
            is MezzeType.TypeApplication -> type.args.any { typeParamAppearsIn(typeParamName, it) }
            is MezzeType.EffectRow -> type.effectInstances.any { instance ->
                instance.associatedTypes.values.any { typeParamAppearsIn(typeParamName, it) }
            }
            is MezzeType.IntType, is MezzeType.FloatType, is MezzeType.StringType,
            is MezzeType.FracType,
            is MezzeType.BytesType,
            is MezzeType.CharType -> false
        }
    }

    /** Effect-var type params are named `'eNNN` by generalization —
     *  the leading `e` after the tick is the convention. Value-type
     *  params start with `'a`, `'b`, ..., `'x`, etc. */
    private fun isEffectVarName(name: String): Boolean {
        // Names arrive with the tick, e.g. "'e271".
        val stripped = name.removePrefix("'")
        return stripped.length >= 2 && stripped.startsWith("e") && stripped[1].isDigit()
    }

    /** Fallback: derive type args by unifying the callee's declared param
     *  type against the call-site arg type. Useful when the function-
     *  reference's `fn.type` was instantiated with fresh VarTypes the
     *  typechecker didn't push back into the AST.
     *
     *  Only works when the callee's `scheme.type` is a FunctionType. */
    private fun deriveTypeArgsFromArg(
        callee: TypedLetDecl,
        argSiteType: MezzeType,
        allowPartial: Boolean = false,
    ): List<MezzeType>? {
        val genericFn = callee.scheme.type as? MezzeType.FunctionType ?: return null
        return deriveTypeArgs(
            genericFn.paramType, callee.typeParams, argSiteType,
            fullSchemeType = callee.scheme.type,
            allowPartial = allowPartial,
        )
    }

    /**
     * Fill any typeParam still left as a VarType by [deriveTypeArgsFromArg] using
     * the callee's `having 'out` ability bindings. A class-param ability like
     * `NumAdd 'r for 'l having 'out` has an `out` type var that the ARGUMENT can't
     * pin — it only becomes concrete once the impl is resolved for the (now-derived)
     * receiver + class args. Without this, a constrained fn propagated through a HOF
     * (`g = wrap {f = addTen}` : `{x:'a} with NumAdd Int 'a having 'out='b -> 'b`)
     * has `'b` unresolved at `g{x=5}`, the strict all-concrete gate rejects it, and
     * no `__dict_add` gets seeded → the dict fn lands in a value slot at runtime.
     *
     * For each ability constraint whose args are all concrete after derivation, we
     * resolve the matching impl and read its `associatedTypeBindings` (the impl's
     * concrete `out`). We then substitute the constraint's `out` binding var (which
     * points at the callee's `out` typeParam) with that concrete type in the derived
     * arg list. Returns [derived] unchanged if there is nothing to fill.
     */
    private fun fillHavingOutTypeArgs(
        callee: TypedLetDecl,
        derived: List<MezzeType>,
        abilityImpls: List<TypedAbilityImpl>,
    ): List<MezzeType> {
        // Nothing to do if everything is already concrete.
        if (derived.all { isConcrete(it) }) return derived
        // THE CONSTRAINTS OFF THE TYPE, not off the mono scheme. Both carry
        // abilityHash + typeArgs, but only the type-level `AbilityConstraint`
        // carries `associatedTypeBindings` — the `having 'out = 'c` map whose
        // VALUE is the var this constraint's output IS. Without it there is
        // nothing to say WHICH param a resolved impl's `out` belongs to, and the
        // previous version guessed: "the first unresolved param that is not among
        // this constraint's own args".
        //
        // That guess is right for one constraint and wrong for a chain. In
        //
        //     { i } -> i + 0 + 0 + …
        //     'y12 -> NumAdd Int 'y12 having 'out = 'b13
        //             NumAdd Int 'b13 having 'out = 'e13        … -> 'out
        //
        // the typeParams are ['y12, out, 'b13, 'e13, …] and the first unresolved
        // one is the function's RETURN, so constraint #1's output was assigned to
        // the return instead of to `'b13`. `'b13` then stayed a variable, every
        // later constraint was skipped for having a non-concrete argument, the
        // all-concrete gate failed, and nothing was specialised.
        //
        // MEASURED, `bench/cases/letcost` kernel 6 at n=2e7: the unspecialised
        // form costs 161 285 ps/iter with ~400 young collections — eight
        // dictionary PARAMETERS and eight DictMethodCallIR, each allocating a
        // three-field record — against 222 ps for the same function written
        // `{ i: Int } -> Int`. 700x, on an annotation.
        //
        // AND TO A FIXPOINT, because one constraint's `out` is the next one's
        // operand: each fill is fed back into `nameToConcrete` so the following
        // round can read it as concrete. Order-independent, so it does not matter
        // which order the constraints arrive in.
        val typeConstraints = (callee.scheme.type as? MezzeType.FunctionType)
            ?.abilityConstraints ?: return derived
        if (typeConstraints.isEmpty()) return derived

        // name -> concrete, from what we've derived so far.
        val nameToConcrete = HashMap<String, MezzeType>(callee.typeParams.size)
        for (i in callee.typeParams.indices) nameToConcrete[callee.typeParams[i].name] = derived[i]
        val indexOfParam = HashMap<String, Int>(callee.typeParams.size)
        for (i in callee.typeParams.indices) indexOfParam[callee.typeParams[i].name] = i

        val filled = derived.toMutableList()
        val settled = HashSet<Int>()
        var progress = true
        while (progress && filled.any { !isConcrete(it) }) {
            progress = false
            for ((ci, c) in typeConstraints.withIndex()) {
                if (ci in settled) continue
                val abilityHash = c.abilityHash ?: continue
                val concreteArgs = c.typeArgs.map { ta ->
                    if (ta is MezzeType.VarType) nameToConcrete[ta.variable.name] ?: ta else ta
                }
                if (concreteArgs.isEmpty()) continue
                if (concreteArgs.any { !isConcrete(it) }) {
                    // BACKWARD, and only here in mono, where every caller is known.
                    if (fillOperandsFromEvidence(
                            c, concreteArgs, abilityHash, abilityImpls, callee,
                            nameToConcrete, indexOfParam, filled)) {
                        progress = true
                    }
                    continue
                }
                // The FORWARD direction reads the impl's `having out`, so it needs
                // one. The backward direction above does not — and must be tried
                // first, because an obligation inherited from a callee whose own out
                // was already discharged arrives with an EMPTY binding map, which is
                // exactly the one type param this was left unable to fill.
                if (c.associatedTypeBindings.isEmpty()) continue
                val candidates = abilityImpls.filter {
                    it.abilityHash == abilityHash && it.targetTypes.size == concreteArgs.size
                }
                val m = candidates.firstOrNull { impl ->
                    impl.targetTypes.zip(concreteArgs).all { (target, concrete) -> typeMatchesTarget(concrete, target, MonoDriver::variantDeclHasConstructors) }
                } ?: continue
                settled.add(ci)
                // Each binding names its own target var, so there is no guessing
                // even when an ability has several associated types.
                for ((assocName, boundTo) in c.associatedTypeBindings) {
                    val target = (boundTo as? MezzeType.VarType) ?: continue
                    val idx = indexOfParam[target.variable.name] ?: continue
                    if (isConcrete(filled[idx])) continue
                    val implOut = m.associatedTypeBindings[assocName]
                        ?: m.associatedTypeBindings["'" + assocName.removePrefix("'")]
                        ?: m.associatedTypeBindings[assocName.removePrefix("'")]
                        ?: continue
                    if (!isConcrete(implOut)) continue
                    filled[idx] = implOut
                    nameToConcrete[target.variable.name] = implOut
                    progress = true
                }
            }
        }
        return filled
    }

    /**
     * Determine a type param from the OTHER side of a constraint — the output, or a
     * concrete co-operand — for the params a call site can never supply.
     *
     * THIS IS THE MONO-ONLY HALF OF THE RULE, and the distinction matters. The
     * typechecker does the same thing but refuses to default on a concrete OPERAND,
     * because `nested = {a,b} -> do { let inner = do { let temp = a + b; temp * 2 };
     * inner + 10 }` is structurally identical to the chain this unlocks and its `a`
     * and `b` belong to a caller that has not arrived yet. HERE every caller HAS
     * arrived: this runs against one specialization request, for a type param that
     * appears nowhere in the callee's surface type, so there is no call site that
     * could ever say what it is and no other instantiation to be wrong about. The
     * only thing left to be consistent with is the specialization's own body, and
     * the answer is self-consistent by construction — choosing Float for the
     * operands also chooses Float's impls for the operations that PRODUCE them,
     * which produce Floats.
     *
     * Restricted to non-surface params for the same reason the typechecker
     * restricts it: a surface param is the call site's to supply, and if the site
     * did not supply it the gate should refuse the site rather than invent one.
     *
     * MEASURED, `bench/cases/mandelannot` kernel 1: `grid_poly` reaches the gate
     * with `span` concrete and two intermediates open; filling them lets it
     * specialize, which makes the `pixel_poly` call inside it concrete, which makes
     * the `escape_poly` call inside THAT concrete — the root unblocks the leaves,
     * and the leaves are where the loop is.
     *
     * Returns true when it bound something.
     */
    private fun fillOperandsFromEvidence(
        c: MezzeType.FunctionAbilityConstraint,
        concreteArgs: List<MezzeType>,
        abilityHash: Hash,
        abilityImpls: List<TypedAbilityImpl>,
        callee: TypedLetDecl,
        nameToConcrete: MutableMap<String, MezzeType>,
        indexOfParam: Map<String, Int>,
        filled: MutableList<MezzeType>,
    ): Boolean {
        val open = concreteArgs.indices.filter { !isConcrete(concreteArgs[it]) }
        if (open.isEmpty()) return false
        // Every open position must name a type param of this callee that the
        // surface type does not mention. One that does is the site's to supply.
        val surface = surfaceTypeParamNames(callee)
        val openParams = ArrayList<Pair<Int, Int>>(open.size)   // (position, param index)
        for (i in open) {
            val v = c.typeArgs.getOrNull(i) as? MezzeType.VarType ?: return false
            val idx = indexOfParam[v.variable.name] ?: return false
            if (v.variable.name in surface) return false
            openParams.add(i to idx)
        }
        // EVIDENCE: a concrete co-operand or a known output. With neither, the impl
        // table is the only input and that is not resolution.
        val knownOuts = HashMap<String, MezzeType>(c.associatedTypeBindings.size)
        for ((assocName, boundTo) in c.associatedTypeBindings) {
            val resolved = if (boundTo is MezzeType.VarType)
                nameToConcrete[boundTo.variable.name] ?: boundTo else boundTo
            if (isConcrete(resolved)) knownOuts[assocName] = resolved
        }
        if (open.size == concreteArgs.size && knownOuts.isEmpty()) return false

        val answers = ArrayList<List<MezzeType>>(2)
        for (impl in abilityImpls) {
            if (impl.abilityHash != abilityHash) continue
            if (impl.targetTypes.size != concreteArgs.size) continue
            var ok = true
            for (i in concreteArgs.indices) {
                if (i in open) continue
                if (!typeMatchesTarget(concreteArgs[i], impl.targetTypes[i],
                        MonoDriver::variantDeclHasConstructors)) {
                    ok = false
                    break
                }
            }
            if (!ok) continue
            for ((assocName, want) in knownOuts) {
                val implOut = implAssociatedBinding(impl, assocName)
                if (implOut == null || !isConcrete(implOut) || implOut != want) {
                    ok = false
                    break
                }
            }
            if (!ok) continue
            // ONE answer per variable: `zr * zr` is `NumMul 's 's`, so an impl whose
            // two targets differ cannot serve it at all.
            val perVar = HashMap<String, MezzeType>(open.size)
            val determined = ArrayList<MezzeType>(concreteArgs.size)
            for (i in concreteArgs.indices) {
                if (i !in open) {
                    determined.add(concreteArgs[i])
                    continue
                }
                val t = impl.targetTypes[i]
                if (!isConcrete(t)) {
                    ok = false
                    break
                }
                val name = (c.typeArgs[i] as MezzeType.VarType).variable.name
                val prior = perVar.put(name, t)
                if (prior != null && prior != t) {
                    ok = false
                    break
                }
                determined.add(t)
            }
            if (!ok) continue
            if (answers.none { it == determined }) answers.add(determined)
        }
        val answer = answers.singleOrNull()
            // Several impls fit. Prefer the HOMOGENEOUS one — `Float + Float` over
            // the mixed-mode adds that are written down precisely because they are
            // the exception. Same default the typechecker applies; see
            // AbilityChecker.chooseDeterminedTuple.
            ?: answers.filter { d -> d.all { it == d[0] } }.singleOrNull()
            ?: return false

        var bound = false
        for ((pos, idx) in openParams) {
            if (isConcrete(filled[idx])) continue
            filled[idx] = answer[pos]
            nameToConcrete[(c.typeArgs[pos] as MezzeType.VarType).variable.name] = answer[pos]
            bound = true
        }
        return bound
    }

    /** One associated binding off an impl, under the spellings the two sides use. */
    private fun implAssociatedBinding(impl: TypedAbilityImpl, assocName: String): MezzeType? =
        impl.associatedTypeBindings[assocName]
            ?: impl.associatedTypeBindings["'" + assocName.removePrefix("'")]
            ?: impl.associatedTypeBindings[assocName.removePrefix("'")]

    /**
     * The callee's type params that its PARAMETER and RETURN types mention — the
     * ones a call site can supply.
     *
     * Its own `abilityConstraints` are deliberately not walked: a param that occurs
     * only there is exactly the kind no caller can reach, which is the whole
     * distinction [fillOperandsFromEvidence] turns on.
     */
    private fun surfaceTypeParamNames(callee: TypedLetDecl): Set<String> {
        val ft = callee.scheme.type as? MezzeType.FunctionType
            ?: return callee.typeParams.map { it.name }.toSet()
        val names = HashSet<String>(callee.typeParams.size)
        for (tv in com.mezze.language.ast.collectTypeVarsInOrder(ft.paramType, sortFields = false)) names.add(tv.name)
        for (tv in com.mezze.language.ast.collectTypeVarsInOrder(ft.returnType, sortFields = false)) names.add(tv.name)
        return names
    }

    /**
     * Resolve every `<Show 'a>` (etc.) ability constraint on the callee's
     * function type to a concrete `AbilityImplRef` using the type-arg
     * bindings we just derived.
     *
     * Mirrors the typechecker's `ConstraintSolver.findMatchingAbilityImpl`
     * logic, but operates on `TypedAbilityImpl` (the post-typecheck side)
     * instead of `TypingContext.AbilityImplInfo` (the pre-typecheck side).
     * The matching is the same shape — by ability hash + targetTypes.
     *
     * Returns one `AbilityImplRef` per resolved constraint. Constraints
     * we can't resolve are silently dropped — the worklist falls back
     * gracefully (the specialized body still has the constraint, mono
     * just can't pin it; dict-passing catches it at runtime).
     */
    private fun resolveAbilityConstraints(
        callee: TypedLetDecl,
        typeArgs: List<MezzeType>,
        abilityImpls: List<TypedAbilityImpl>,
        recordShapes: Map<Hash, Map<String, MezzeType>>,
    ): List<AbilityImplRef> = resolveAbilityConstraintsOf(
        callee.scheme.type as? MezzeType.FunctionType,
        callee.typeParams.map { it.name },
        typeArgs,
        abilityImpls,
        recordShapes,
    )

    /**
     * C.4 — the constraint-discharging rule, independent of whether the callee is
     * a top-level `let` or an ability-impl OPERATION. A method-style call seeds a
     * spec for an op, which has a declared arrow and type parameters of its own
     * but no `TypedLetDecl` behind it, so it could not reach the decl-shaped entry
     * point above and recorded NO evidence at all.
     */
    internal fun resolveAbilityConstraintsOf(
        fnType: MezzeType.FunctionType?,
        typeParamNames: List<String>,
        typeArgs: List<MezzeType>,
        abilityImpls: List<TypedAbilityImpl>,
        recordShapes: Map<Hash, Map<String, MezzeType>>,
    ): List<AbilityImplRef> {
        if (fnType == null) return emptyList()
        if (fnType.abilityConstraints.isEmpty()) return emptyList()

        // Build name → concrete-type map from the derived typeArgs. A shorter
        // typeArgs list than typeParams is not an error here — an op's recovered
        // forall vars are appended, so only the prefix is bound.
        val nameToConcrete = HashMap<String, MezzeType>(typeParamNames.size)
        for (i in typeParamNames.indices) {
            if (i >= typeArgs.size) break
            nameToConcrete[typeParamNames[i]] = typeArgs[i]
        }

        val out = ArrayList<AbilityImplRef>(fnType.abilityConstraints.size)
        for (constraint in fnType.abilityConstraints) {
            val abilityHash = constraint.abilityHash ?: continue
            // Substitute type vars in the constraint's typeArgs to concrete.
            val concreteArgs = constraint.typeArgs.map { ta ->
                if (ta is MezzeType.VarType) nameToConcrete[ta.variable.name] ?: ta else ta
            }
            // Find an impl whose abilityHash and targetTypes match.
            val abilityImplsForHash = abilityImpls.filter {
                it.abilityHash == abilityHash && it.targetTypes.size == concreteArgs.size
            }
            // An UNBOUND constraint variable must not pick an impl: a VarType matches
            // every target, so `firstOrNull` handed back whatever impl came first —
            // for `impl Eq for Box 'a` that was Box's own eq, then applied to its
            // payload. Leave the call for the compiler, which binds the variable
            // through the instance head at spec-compile time. Only an ability with
            // a single instance is not a guess.
            if (concreteArgs.any { it is MezzeType.VarType } && abilityImplsForHash.size != 1) continue
            val match = abilityImplsForHash.firstOrNull { impl ->
                impl.targetTypes.zip(concreteArgs).all { (target, concrete) ->
                    typeMatchesTarget(concrete, target, MonoDriver::variantDeclHasConstructors)
                }
            }
            // BUG B / #333: an identity-less record receiver (a `{..}` literal that
            // flowed into a generic `x: 'a` param) carries `TypeIdentity.Anonymous`, so
            // `typeMatchesTarget` — which keys on nominal identity for record targets —
            // never matches it against a nominal `impl Ability for T` target, and the
            // impl ref is dropped (the `x.total{}` method call then falls back to a raw
            // field read → runtime "Field not found"). Recover the nominal impl by
            // structurally matching the anonymous receiver against the impls' declared
            // record targets, but ONLY when EXACTLY ONE impl of this ability claims the
            // receiver's shape — never force a choice when the shape is ambiguous.
            val resolvedMatch = match ?: run {
                val structural = abilityImplsForHash.filter { impl ->
                    impl.targetTypes.zip(concreteArgs).all { (target, concrete) ->
                        anonymousRecordMatchesDeclaredRecord(concrete, target, recordShapes)
                    }
                }
                structural.singleOrNull()
            } ?: continue
            // The "primary" type for AbilityImplRef.targetType is the
            // first type arg — same convention used elsewhere.
            out.add(AbilityImplRef(
                abilityHash = abilityHash,
                implHash = resolvedMatch.hash,
                targetType = concreteArgs.firstOrNull() ?: MezzeType.IntType
            ))
        }
        return out
    }

    /**
     * BUG B / #333: structural match of an IDENTITY-LESS record receiver against a
     * NOMINAL record impl target.
     *
     * [concrete] qualifies only when it is a [MezzeType.RecordType] carrying
     * `TypeIdentity.Anonymous` — a `{..}` literal that lost its nominal label flowing
     * into a generic `x: 'a` param. [target] is the impl's `for T` shape; when T is a
     * declared record it appears here as a `TypeApplication`/`RecordType` carrying a
     * `Declared` identity, so we look T's declared field shape up in [recordShapes]
     * (keyed by the Declared content hash) and accept when the receiver's fields are a
     * SUPERSET of T's declared fields with matching field types — the same "written
     * shape satisfies the declared shape" rule ability-impl matching uses everywhere.
     *
     * This deliberately re-introduces a STRUCTURAL match (mono normally dispatches
     * records by nominal identity). It is confined to the identity-less-receiver case
     * and, at both call sites, is gated on EXACTLY ONE impl of the ability claiming the
     * receiver — so it can never silently pick between two same-shaped nominal impls.
     */
    private fun anonymousRecordMatchesDeclaredRecord(
        concrete: MezzeType,
        target: MezzeType,
        recordShapes: Map<Hash, Map<String, MezzeType>>,
    ): Boolean {
        if (concrete !is MezzeType.RecordType) return false
        if (concrete.identity != com.mezze.language.ast.TypeIdentity.Anonymous) return false
        // The target must denote a DECLARED record type (a nominal `for T`). Its declared
        // field shape is looked up by the target's Declared content hash.
        val targetIdentity = when (target) {
            is MezzeType.TypeApplication -> target.identity
            is MezzeType.RecordType -> target.identity
            is MezzeType.VariantType -> target.identity
            else -> return false
        }
        val declaredHash = (targetIdentity as? com.mezze.language.ast.TypeIdentity.Declared)?.hash
            ?: return false
        val declaredFields = recordShapes[declaredHash] ?: return false
        // Superset match: every declared field is present in the receiver with a matching
        // field type. Extra receiver fields are permitted — they cannot make a declared
        // shape stop being satisfied.
        return declaredFields.all { (name, declaredFieldType) ->
            concrete.fields[name] == declaredFieldType
        }
    }

}
