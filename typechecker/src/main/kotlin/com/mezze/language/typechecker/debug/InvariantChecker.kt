package com.mezze.language.typechecker.debug

import com.mezze.language.typechecker.tree.Resolution
import com.mezze.language.ast.MezzeType
import com.mezze.language.parsedast.Loc
import com.mezze.language.typedast.Hash
import com.mezze.language.typedast.TypedExpr
import com.mezze.language.typedast.TypedLambda
import com.mezze.language.typedast.TypedLetDecl
import com.mezze.language.typedast.TypedModule
import com.mezze.language.typedast.TypedPerform
import com.mezze.language.typedast.TypedPerformOp
import com.mezze.language.typedast.forEachChild

object InvariantChecker {

    /**
     * ON-BY-DEFAULT DECISION (S7.3/#371 capstone lock-in).
     *
     * The phase-boundary invariants default to OFF and are turned ON via
     * `-Dmezze.invariants=true`. That flag is set in BOTH test gates
     * (typechecker/build.gradle.kts and interpreter/build.gradle.kts), so CI runs
     * every invariant against the whole suite — including the entire stdlib the
     * interpreter suite type-checks — which is the broadest coverage available.
     *
     * They are deliberately NOT forced ON in the production compile path (the CLI
     * never sets `mezze.invariants`; `mez check/build/run` respect the default OFF
     * and honour an explicit opt-in). Rationale: the invariants add per-boundary
     * traversal overhead and THROW on violation. Forcing them on in a user's
     * `mez build` would trade a soft, recoverable situation for a hard crash and
     * regress compile perf for zero user-facing benefit — a violation is a
     * COMPILER bug, which CI already catches. The right lock-in is therefore:
     * ON in the gate (already the case) + honour any `mezze.invariants` opt-in,
     * OFF in prod. This is a documentation-only confirmation of the existing state;
     * no behaviour change.
     */
    internal val enabled: Boolean
        get() = System.getProperty("mezze.invariants", "false") == "true"

    class InvariantViolation(message: String) : RuntimeException(message)

    /**
     * S4.2 (#362) — EFFECT-CONSERVATION invariant.
     *
     * "A decl's emitted function-type effect set ⊇ the set of effects actually
     * PERFORMED in its body." The emitted/declared effect row must NOT be
     * narrower than what the body performs — a narrower row is exactly the
     * effect-laundering hole (#331/#215/#256). This is additive: it only reads
     * the emitted TypedModule and throws under `mezze.invariants=true`; it never
     * changes typechecking.
     *
     * The ⊇ rule, precisely:
     *  - PERFORMED effects = the effect names of every [TypedPerformOp] reachable
     *    in the decl's function body WITHOUT crossing a nested lambda boundary
     *    (a nested lambda's performs belong to ITS row, surfacing at the outer
     *    decl only through the call's type) AND that are NOT discharged by an
     *    enclosing [TypedPerform] handler in the same body. Handler discharge is
     *    what makes "performed" mean performed-AND-NOT-discharged: an effect
     *    caught by an ancestor handler is absorbed and is sound to omit from the
     *    outward row (project_effect_absorption_sound: caughtByAncestor is SOUND).
     *  - EMITTED effects = the union of the effect rows on every arrow of the
     *    decl's (curried) function type. An OPEN row (rowVar != null, i.e. a
     *    polymorphic effect tail) is ⊇ any set, so if ANY arrow's row is open the
     *    decl trivially satisfies the invariant — an open row is never a
     *    violation. Only a CONCRETE emitted set missing a CONCRETE performed
     *    effect is a laundering violation.
     *
     * A performed effectHash we cannot resolve to a name (no entry in the
     * module's effectDecls nor in any emitted row's effectHashes) is skipped
     * rather than flagged — the invariant reports only effects it can prove are
     * both performed and absent from a concrete emitted row.
     */
    /**
     * One decl whose emitted row does not cover what its body performs.
     *
     * Returned as DATA so the same analysis can serve two readers: the
     * invariant below (throws, CI only) and `TypeChecker`, which reports it to
     * the author as a T0210. Before that split a real soundness rule fired only
     * under `-Dmezze.invariants=true`.
     */
    data class EffectConservationViolation(
        val declName: String,
        val missing: List<String>,
        val performed: List<String>,
        val emitted: List<String>,
        val loc: com.mezze.language.parsedast.Loc?,
    )

    /** [checkEffectConservation]'s analysis, without the gate or the throw. */
    fun findEffectConservationViolations(module: TypedModule): List<EffectConservationViolation> {
        val out = mutableListOf<EffectConservationViolation>()
        val hashToName = HashMap<Hash, String>()
        for (ed in module.effectDecls) hashToName[ed.hash] = ed.name
        collectRowHashNames(module, hashToName)

        for (decl in module.decls) {
            if (decl !is TypedLetDecl) continue
            val lambda = decl.value as? TypedLambda ?: continue

            val emittedNames = mutableSetOf<String>()
            var anyOpen = false
            var innermostBody: TypedExpr = lambda.body
            var cursor: TypedExpr? = lambda
            while (cursor is TypedLambda) {
                val fnType = cursor.type as? MezzeType.FunctionType
                val row = fnType?.effects
                if (row != null) {
                    if (row.isOpen) anyOpen = true
                    emittedNames += row.allEffectNames
                }
                innermostBody = cursor.body
                cursor = cursor.body as? TypedLambda
            }
            // An open tail really is ⊇ anything for the effects it NAMES, and
            // measured: `<Tick, ...>` over a body performing Beep prints
            // `<Beep, Tick>` — the tail absorbs it and the signature stays
            // honest. The bare-`<...>` case does not reach here as open at all;
            // its row erases to nothing, so `isOpen` is false.
            if (anyOpen) continue

            val performed = collectPerformedNotDischarged(innermostBody, hashToName)
            val missing = performed - emittedNames
            if (missing.isNotEmpty()) {
                out.add(
                    EffectConservationViolation(
                        declName = decl.name,
                        missing = missing.sorted(),
                        performed = performed.sorted(),
                        emitted = emittedNames.sorted(),
                        loc = decl.loc,
                    )
                )
            }
        }
        return out
    }

    /**
     * CENSUS: every ability constraint on an emitted type whose argument count
     * does not equal its ability's declared parameter count.
     *
     * An ability's parameters are positional, so a constraint that does not fill
     * them is a tuple nobody can read reliably — and the whole class-param family
     * (BUGS 38-41) is consumers reconstructing that tuple and disagreeing. The
     * point of counting them HERE is that the stdlib and both suites become the
     * oracle: "which constraints are malformed, everywhere" is a question the
     * compiler can answer in one run, where reading the code answers it one wrong
     * guess at a time (see known-bugs BUG 41 for the tally of those).
     *
     * PRINTS rather than throws, and is gated on its own flag
     * (`mezze.constraint.census`) rather than `mezze.invariants`, because its
     * first job is to produce a complete list — a throw would stop at the first
     * one and the gates would go red before the list existed.
     */
    fun censusConstraintArity(module: TypedModule, arityOf: (String, Hash?) -> Int?) {
        // An ENV VAR, not a system property: the census has to reach whatever JVM
        // actually emits the module (gradle forks, the launcher spawns), and a
        // `-D` on the outer process does not. Measured — a property-gated version
        // reported ZERO on a stdlib that had twelve known violations.
        if (System.getenv("MEZZE_CONSTRAINT_CENSUS") == null) return

        fun walk(where: String, type: MezzeType?) {
            val fn = type as? MezzeType.FunctionType ?: return
            for (c in fn.abilityConstraints) {
                val want = arityOf(c.abilityName, c.abilityHash) ?: continue
                if (c.typeArgs.size != want) {
                    System.err.println(
                        "[census] ${module.path}::$where  with ${c.abilityName} " +
                            "has ${c.typeArgs.size} args, ability declares $want  " +
                            "args=${c.typeArgs}"
                    )
                }
            }
            walk(where, fn.paramType)
            walk(where, fn.returnType)
        }

        for (decl in module.decls) {
            if (decl is TypedLetDecl) walk(decl.name, decl.value.type)
        }
        for (impl in module.abilityImpls) {
            for (entry in impl.operations) walk("impl::" + entry.key, entry.value.type)
        }
    }

    fun checkEffectConservation(module: TypedModule) {
        if (!enabled) return

        // hash → effect name, from the module's own effect decls plus every
        // effectHashes map carried on emitted rows (covers imported effects).
        val hashToName = HashMap<Hash, String>()
        for (ed in module.effectDecls) hashToName[ed.hash] = ed.name
        collectRowHashNames(module, hashToName)

        for (decl in module.decls) {
            if (decl !is TypedLetDecl) continue
            val lambda = decl.value as? TypedLambda ?: continue

            // Union of every arrow's row down the curried chain. If any arrow is
            // open (polymorphic effect tail), the decl is ⊇ anything → satisfied.
            //
            // MEASURED 2026-11-13, because dropping this escape looked like the
            // bare-`<...>` fix and is not: `pub f: {} -> Int <Tick, ...>` with a
            // body performing BEEP prints `{} -> Int <Beep, Tick>` — the open
            // tail ABSORBS the effect and the signature stays honest, so there is
            // nothing to catch. The bare-`<...>` case never reaches this escape
            // anyway: its row erases to nothing (`pub g : {} -> Int`), so
            // `row.isOpen` is false and the invariant already runs. Removing the
            // escape caught no new program.
            val emittedNames = mutableSetOf<String>()
            var anyOpen = false
            var innermostBody: TypedExpr = lambda.body
            var cursor: TypedExpr? = lambda
            while (cursor is TypedLambda) {
                val fnType = cursor.type as? MezzeType.FunctionType
                val row = fnType?.effects
                if (row != null) {
                    if (row.isOpen) anyOpen = true
                    emittedNames += row.allEffectNames
                }
                innermostBody = cursor.body
                cursor = cursor.body as? TypedLambda
            }
            if (anyOpen) continue

            val performed = collectPerformedNotDischarged(innermostBody, hashToName)
            val missing = performed - emittedNames
            if (missing.isNotEmpty()) {
                throw InvariantViolation(
                    "[effect-conservation] Decl '${decl.name}' launders effect(s) " +
                    "${missing.sorted()}: its body performs ${performed.sorted()} but the " +
                    "emitted function-type effect row only promises " +
                    "${emittedNames.sorted().ifEmpty { listOf("(pure)") }}. Emitted row must be ⊇ " +
                    "body-performed (open rows are ⊇ anything; handler-discharged effects are excluded)."
                )
            }
        }
    }

    /** Fold every emitted EffectRow's effectHashes (name→hash) into [into] as hash→name. */
    private fun collectRowHashNames(module: TypedModule, into: MutableMap<Hash, String>) {
        fun scanType(t: MezzeType?) {
            when (t) {
                is MezzeType.FunctionType -> {
                    t.effects?.effectHashes?.forEach { (name, h) -> into.putIfAbsent(h, name) }
                    scanType(t.paramType)
                    scanType(t.returnType)
                }
                else -> { /* only function types carry effect rows */ }
            }
        }
        for (decl in module.decls) {
            if (decl is TypedLetDecl) scanType(decl.scheme.type)
        }
    }

    /**
     * Effect names performed in [body] and not discharged by an enclosing
     * [TypedPerform] handler. Does NOT descend into nested lambdas (their
     * performs are their own row). [discharged] carries the effectHashes handled
     * by ancestors along the current path.
     */
    private fun collectPerformedNotDischarged(
        body: TypedExpr,
        hashToName: Map<Hash, String>,
    ): Set<String> {
        val out = mutableSetOf<String>()

        fun walk(expr: TypedExpr, discharged: Set<Hash>) {
            when (expr) {
                is TypedLambda -> { /* nested lambda: its performs belong to ITS row */ }
                is TypedPerform -> {
                    // Handlers discharge their effectHash within this perform's body.
                    val nowDischarged = discharged + expr.handlers.map { it.effectHash }
                    // Handler param bodies are evaluated in the OUTER scope.
                    for (h in expr.handlers) h.params?.let { walk(it, discharged) }
                    walk(expr.body, nowDischarged)
                }
                is TypedPerformOp -> {
                    if (expr.effectHash !in discharged) {
                        hashToName[expr.effectHash]?.let { out.add(it) }
                    }
                    expr.forEachChild { walk(it, discharged) }
                }
                else -> expr.forEachChild { walk(it, discharged) }
            }
        }
        walk(body, emptySet())
        return out
    }

}
