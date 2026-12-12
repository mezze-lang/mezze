package com.mezze.language.typechecker.mono

import com.mezze.language.ast.MezzeType
import com.mezze.language.ast.TypeVar
import com.mezze.language.ast.collectTypeVarsInOrder
import com.mezze.language.typedast.AbilityImplRef
import com.mezze.language.typedast.BindingRef
import com.mezze.language.typedast.Hash
import com.mezze.language.typedast.TypedAbilityImpl
import com.mezze.language.typedast.TypedBlock
import com.mezze.language.typedast.TypedCall
import com.mezze.language.typedast.TypedDecl
import com.mezze.language.typedast.TypedExpr
import com.mezze.language.typedast.TypedLambda
import com.mezze.language.typedast.TypedLetDecl
import com.mezze.language.typedast.TypedStatement
import com.mezze.language.typedast.TypedVar
import com.mezze.language.typedast.forEachChild
import com.mezze.language.typedast.mapChildren

/**
 * Monomorphise a POLYMORPHIC LOCAL LAMBDA at the type its uses ask for.
 *
 * A do-block `let` bound to a lambda generalizes (#76), and generalization is
 * suppressed only for a NON-GROUND capture (#15). So the ordinary way of naming
 * a step in a pipeline
 *
 *     let scaled = { xs } -> iter::map { it = xs, f = { x } -> x * factor }
 *
 * produces a local POLYMORPHIC function. Its body is compiled once, generically:
 *
 *     LET  scaled  ({xs: Iter['h660]} -> Iter['o659])  with <NumMul Int 'h660 having out='o659>
 *     CALL scaled  ({xs: Iter[Int]}   -> Iter[Int])    with <NumMul Int Int    having out=Int>
 *
 * The call site is already fully concrete and already names the impl that
 * discharges the obligation — but the BODY keeps the variables, so `x * factor`
 * stays a dictionary field read, `classifyUnaryLiteralLambda` cannot classify
 * it, the chain does not fuse, and the pipeline runs element-at-a-time.
 * `bench/cases/dotprobe` measures the two spellings at 63 456 ps/elem against
 * 136.
 *
 * `Monomorphizer` cannot reach this. It specializes DECLS, keyed by content
 * hash, and emits new ones; a local binding is not a decl, and the function it
 * sits inside is already concrete so no specialization of it is ever produced.
 * Hence a pass of its own — but one that reuses the decl path's two real steps:
 * substitute the type arguments into the body ([TypeSubstitution.applyExpr]) and
 * rewrite the constraint-driven method calls against the resolved impls
 * (`rewriteConstrainedMethodCalls`, handed in as [rewriteOps]).
 *
 * WHAT IT DELIBERATELY DOES NOT DO. No lambda lifting and no closure
 * conversion: the binding stays exactly where it is, so its captures are
 * untouched — which is the whole reason to specialize in place rather than
 * hoist. And a lambda whose uses disagree on the type keeps its polymorphism;
 * this pass only ever removes polymorphism that nothing was using.
 */
internal object LocalLambdaSpecializer {

    fun specializeDecls(
        decls: List<TypedDecl>,
        abilityImpls: List<TypedAbilityImpl>,
        recordShapes: Map<Hash, Map<String, MezzeType>>,
        rewriteOps: (TypedExpr, List<AbilityImplRef>) -> TypedExpr,
    ): List<TypedDecl> {
        val ctx = Ctx(abilityImpls, recordShapes, rewriteOps)
        return decls.map { d -> if (d is TypedLetDecl) d.copy(value = rewrite(d.value, ctx)) else d }
    }

    private class Ctx(
        val abilityImpls: List<TypedAbilityImpl>,
        val recordShapes: Map<Hash, Map<String, MezzeType>>,
        val rewriteOps: (TypedExpr, List<AbilityImplRef>) -> TypedExpr,
    ) {
        var specialized = 0
    }

    /** Bottom-up, so a block nested in a specialized lambda is handled too. */
    private fun rewrite(expr: TypedExpr, ctx: Ctx): TypedExpr {
        val mapped = expr.mapChildren { child -> rewrite(child, ctx) }
        return if (mapped is TypedBlock) specializeBlock(mapped, ctx) else mapped
    }


    /** TEMPORARY PROBE: `MEZZE_TRACE_LLS=1` names the gate that declined each
     *  local lambda. Seven `continue`s with no tracing is why removing the
     *  `isRecursive` guard looked like the fix and changed nothing. */
    private fun lls(name: String, gate: String, extra: String = "") {
        if (System.getenv("MEZZE_TRACE_LLS") != null) {
            System.err.println("[lls] $name DECLINED at $gate" + if (extra.isEmpty()) "" else "  $extra")
        }
    }

    private fun specializeBlock(block: TypedBlock, ctx: Ctx): TypedBlock {
        var statements = block.statements
        for (i in statements.indices) {
            val stmt = statements[i] as? TypedStatement.Let ?: continue
            val lambda = stmt.value as? TypedLambda ?: continue
            val generic = stmt.type as? MezzeType.FunctionType ?: continue

            // Only a binding that carries an obligation is worth specializing: a
            // polymorphic local with no ability constraint has no dictionary to
            // remove, and substituting its element type would buy nothing while
            // costing a tree rebuild.
            if (generic.abilityConstraints.isEmpty()) { lls(stmt.name, "no-ability-constraints", "type=" + generic); continue }

            val vars = collectTypeVarsInOrder(generic, sortFields = false).distinctBy { it.name }
            if (vars.isEmpty()) { lls(stmt.name, "no-type-vars"); continue }

            // RECURSIVE BINDINGS ARE SPECIALIZED TOO, as of 2026-12-12. The old
            // guard here read "its self-call would have to be rewritten to the
            // specialized version too, which this pass does not do" — but this
            // pass pins the binding IN PLACE, under its own name, so there is no
            // second version for a self-call to be pointed at. Three things make
            // it safe, each checked rather than assumed:
            //
            //  * The self-call lives inside `stmt.value`, at index `i`.
            //    `useTypes` scans statements from `i + 1` on plus the block's
            //    result, so a self-call never enters `uses` and cannot make the
            //    `uses.size != 1` test refuse.
            //  * `TypeSubstitution.applyExpr` rewrites types THROUGHOUT the
            //    lambda, the self-call's among them, so the recursive call's
            //    arrow is substituted with everything else.
            //  * Lowering keeps the two concerns apart: `recursiveLetLambdas`
            //    wires the self-reference and is keyed by NAME, while
            //    `localConstrainedLambdas`/`ownDicts` carries the dictionary
            //    (`TypedASTCompiler`, the `stmt.isRecursive && stmtValue is
            //    TypedLambda` branch). Dropping the constraints empties
            //    `ownDicts` without touching the recursion wiring.
            //
            // Uniform substitution is right because the recursion is
            // monomorphic: polymorphic recursion is not inferable without an
            // annotation, so an unannotated binding's self-call is at the
            // binding's own type.
            //
            // WHY IT MATTERS. `bench/cases/coresurface` puts the same ability
            // call in four loop shapes: a do-block `let`, UNANNOTATED, reads
            // 3 027 ps/iter; the SAME loop annotated reads 627, and at top level
            // 624-629. 4.8x, and an annotation fixing it is a bug by the
            // project's own rule. `MEZZE_DUMP_BC` shows exactly why — the
            // unannotated enclosing function lowers to `params=[n, __dict_step]`
            // with a `CallDirect` per iteration, the annotated one to
            // `params=[n]` with none. This guard was the whole difference,
            // because a recursive local lambda IS the ordinary shape of a hot
            // loop.

            val uses = useTypes(stmt.name, statements, i + 1, block.result)
            if (uses == null) { lls(stmt.name, "useTypes-null (shadowed or non-call use)"); continue }
            if (uses.size != 1) { lls(stmt.name, "uses!=1", "n=" + uses.size); continue }
            val concrete = uses.first() as? MezzeType.FunctionType
            if (concrete == null) { lls(stmt.name, "use-not-a-function-type"); continue }

            val byName = HashMap<String, MezzeType>()
            if (!unify(generic, concrete, byName)) { lls(stmt.name, "unify-failed", "generic=" + generic + " concrete=" + concrete); continue }
            // A `having 'out` INTERMEDIATE is not reachable by unifying the
            // arrow, so pin those from the impls before the gate below.
            pinHavingOutVars(generic, byName, ctx.abilityImpls)
            // Every variable the generic type names must be pinned. A partial
            // binding would leave a variable behind and the dictionary with it.
            if (vars.any { it.name !in byName }) { lls(stmt.name, "vars-unpinned", "missing=" + vars.filter { it.name !in byName }.map { it.name } + " bound=" + byName.keys); continue }
            if (byName.values.any { !isConcrete(it) }) { lls(stmt.name, "binding-not-concrete", "bound=" + byName); continue }

            // Resolve the obligations from the GENERIC type with the bindings
            // just derived, NOT from the call site with no bindings at all.
            //
            // The call site's ARROW is concrete, which is what the previous
            // version relied on — "no typeParam/typeArg mapping is needed to
            // read them". But its CONSTRAINTS are not: they still name the
            // scheme's vars, because the solver's per-site types are never
            // carried into the emitted AST ([[dict_through_function_value_57x]]
            // measured exactly that). And `resolveAbilityConstraintsOf` SKIPS a
            // constraint whose args still hold a var unless the ability has
            // exactly one impl —
            //
            //     if (concreteArgs.any { it is VarType } && implsForHash.size != 1) continue
            //
            // — so one constraint of three went unresolved and the size gate
            // below refused: `MEZZE_TRACE_LLS` reported
            // `DECLINED at impls-unresolved got=2 want=3`.
            //
            // `byName` is the mapping that call was missing, and by this point
            // it is complete: `unify` pinned everything the arrow reaches,
            // `pinHavingOutVars` pinned the constraint-only intermediates, and
            // the two gates above refuse unless every var the type names is
            // bound to something concrete. So pass it.
            val varNames = vars.map { it.name }
            val impls = MonoDriver.resolveAbilityConstraintsOf(
                generic, varNames, varNames.map { byName.getValue(it) },
                ctx.abilityImpls, ctx.recordShapes,
            )
            if (impls.size != generic.abilityConstraints.size) {
                lls(stmt.name, "impls-unresolved",
                    "got=" + impls.size + " want=" + concrete.abilityConstraints.size +
                    "\n      siteConstraints=" + concrete.abilityConstraints.map {
                        it.abilityName + "(" + it.typeArgs + ") having " + it.associatedTypeBindings
                    } +
                    "\n      genericConstraints=" + generic.abilityConstraints.map {
                        it.abilityName + "(" + it.typeArgs + ")"
                    } +
                    "\n      resolved=" + impls.map { it.abilityHash } +
                    "\n      byName=" + byName)
                continue
            }

            val sub = substitutionFor(generic, lambda, byName)
            if (sub.isEmpty()) { lls(stmt.name, "empty-substitution"); continue }

            // Drop the discharged constraints from the signature. They are now
            // evidence in the body, not a demand on the caller, and leaving them
            // on the type would have lowering thread a dictionary that the
            // rewritten body no longer reads.
            val newType = (TypeSubstitution.applyType(generic, sub) as? MezzeType.FunctionType)
                ?.copy(abilityConstraints = emptyList())
                ?: continue
            val newValue = ctx.rewriteOps(TypeSubstitution.applyExpr(lambda, sub), impls)

            statements = statements.toMutableList().also {
                it[i] = stmt.copy(value = newValue, type = newType)
            }
            ctx.specialized++
        }
        return if (statements === block.statements) block else block.copy(statements = statements)
    }


    /**
     * Pin the type vars that exist ONLY inside the ability constraints, by
     * reading each resolved impl's associated type — the `having 'out = 'c`
     * forward solve.
     *
     * WHY THE GATE BELOW NEEDED THIS. Unifying the binding's generic arrow
     * against its call site reaches every var that appears in a PARAMETER or in
     * the RESULT, and nothing else. A chain like
     *
     *     { c: 'b, i: Int, acc: 'a }
     *       with NumAdd Int 'a having 'out = 'c, NumSub Int 'c having 'out = 'a, Step 'b
     *
     * names `'c` only inside the constraints, so the arrow cannot pin it, the
     * all-vars-pinned gate refuses, and the dictionary stays — which is exactly
     * what `MEZZE_TRACE_LLS` reported for `coresurface`'s unannotated loop:
     * `DECLINED at vars-unpinned missing=['a8] bound=['z7, 'y7]`. One loose
     * variable out of three held a 4.8x.
     *
     * `'c` IS derivable: `NumAdd Int Int` resolves to the Int impl whose
     * `out` is Int, which then makes `NumSub Int Int` resolvable in turn. Hence
     * the fixpoint loop — a later constraint's operands can be a var an earlier
     * one bound.
     *
     * THE IMPL IS READ, NEVER DEFAULTED. A homogeneous default would answer
     * Float at a Float-accumulator site whose true operand is Int, which is the
     * trap recorded in [[dict_through_function_value_57x]]. Each binding also
     * names its own target var, so an ability with several associated types
     * needs no guessing about which one is being pinned.
     *
     * FORWARD ONLY. `MonoDriver.fillHavingOutTypeArgs` does the same job for
     * DECLS and additionally runs a backward pass from evidence — which its own
     * comment limits to "only here in mono, where every caller is known". A
     * local binding has no such guarantee, so this takes the forward direction
     * alone: it can only ever pin MORE vars than before, never fewer, so the
     * gate below accepts a superset of what it used to and refuses everything it
     * used to refuse for any other reason.
     */
    private fun pinHavingOutVars(
        generic: MezzeType.FunctionType,
        byName: MutableMap<String, MezzeType>,
        abilityImpls: List<TypedAbilityImpl>,
    ) {
        val constraints = generic.abilityConstraints
        if (constraints.isEmpty()) return
        val settled = HashSet<Int>()
        var progress = true
        while (progress) {
            progress = false
            for ((ci, c) in constraints.withIndex()) {
                if (ci in settled) continue
                val abilityHash = c.abilityHash ?: continue
                if (c.associatedTypeBindings.isEmpty()) continue
                val args = c.typeArgs.map { ta ->
                    if (ta is MezzeType.VarType) byName[ta.variable.name] ?: ta else ta
                }
                if (args.isEmpty() || args.any { !isConcrete(it) }) continue
                val impl = abilityImpls.firstOrNull { im ->
                    im.abilityHash == abilityHash &&
                        im.targetTypes.size == args.size &&
                        im.targetTypes.zip(args).all { (target, conc) ->
                            typeMatchesTarget(conc, target, MonoDriver::variantDeclHasConstructors)
                        }
                } ?: continue
                settled.add(ci)
                for ((assocName, boundTo) in c.associatedTypeBindings) {
                    val target = (boundTo as? MezzeType.VarType) ?: continue
                    if (byName[target.variable.name]?.let { isConcrete(it) } == true) continue
                    val implOut = impl.associatedTypeBindings[assocName]
                        ?: impl.associatedTypeBindings["'" + assocName.removePrefix("'")]
                        ?: impl.associatedTypeBindings[assocName.removePrefix("'")]
                        ?: continue
                    if (!isConcrete(implOut)) continue
                    byName[target.variable.name] = implOut
                    progress = true
                }
            }
        }
    }

    /**
     * The types [name] is CALLED at, over the statements from [from] on and the
     * block's result — or null if the question cannot be answered safely.
     *
     * Null, not an empty set, for the cases where specializing would be wrong:
     * a rebinding of the same name further down the block (the later uses are a
     * different thing), or a reference to the name that is not a call (it is
     * passed on, or returned, and its type there is not this pass's to pin).
     */
    private fun useTypes(
        name: String,
        statements: List<TypedStatement>,
        from: Int,
        result: TypedExpr,
    ): Set<MezzeType>? {
        val found = LinkedHashSet<MezzeType>()
        val region = ArrayList<TypedExpr>()
        for (j in from until statements.size) {
            when (val s = statements[j]) {
                is TypedStatement.Let -> {
                    if (s.name == name) return null   // shadowed from here on
                    region.add(s.value)
                }
                is TypedStatement.Expr -> region.add(s.expr)
            }
        }
        region.add(result)
        for (e in region) if (!collectUses(e, name, found)) return null
        return found
    }

    /** False as soon as the name is met anywhere other than in call position. */
    private fun collectUses(expr: TypedExpr, name: String, out: MutableSet<MezzeType>): Boolean {
        if (expr is TypedCall) {
            val fn = expr.function
            if (fn is TypedVar && fn.name == name && fn.binding is BindingRef.Local) {
                out.add(fn.type)
                return collectUses(expr.arg, name, out)
            }
        }
        if (expr is TypedVar && expr.name == name && expr.binding is BindingRef.Local) return false
        // A lambda that rebinds the name as a parameter hides ours; anything
        // under it is not a use of this binding, and this pass does not try to
        // tell the two apart.
        if (expr is TypedLambda && expr.params.any { it.name == name }) return true
        var ok = true
        expr.forEachChild { child -> if (ok && !collectUses(child, name, out)) ok = false }
        return ok
    }

    /**
     * Point every `TypeVar` the lambda mentions at its concrete type.
     *
     * By NAME, exactly as [Monomorphizer.buildSubstitution] does and for the
     * same reason: the solver mints a fresh id per binding site, so one written
     * variable appears as several `TypeVar` instances sharing a name.
     */
    private fun substitutionFor(
        generic: MezzeType.FunctionType,
        lambda: TypedLambda,
        byName: Map<String, MezzeType>,
    ): Map<TypeVar, MezzeType> {
        val sub = HashMap<TypeVar, MezzeType>()
        for (tv in collectTypeVarsInOrder(generic, sortFields = false)) {
            byName[tv.name]?.let { sub[tv] = it }
        }
        fun walk(e: TypedExpr) {
            for (tv in collectTypeVarsInOrder(e.type, sortFields = false)) {
                byName[tv.name]?.let { sub[tv] = it }
            }
            if (e is TypedLambda) for (p in e.params) {
                for (tv in collectTypeVarsInOrder(p.type, sortFields = false)) {
                    byName[tv.name]?.let { sub[tv] = it }
                }
            }
            e.forEachChild { walk(it) }
        }
        walk(lambda)
        return sub
    }
}
