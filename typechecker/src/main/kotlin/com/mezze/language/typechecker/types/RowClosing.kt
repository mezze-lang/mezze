package com.mezze.language.typechecker.types

import com.mezze.language.ast.MezzeType
import com.mezze.language.ast.RowVar

// Auto-generated row vars (RowVar.fresh()) are closed to null; user-specified (RowVar.userOpen())
// and mustBeOpenRowVars remain open.
//
// The close DECISION is the ONE labeled-row rule that records and variants
// genuinely share (effects do NOT participate here — their rows ride on
// `type.effects` and are closed by their own set-row machinery, not
// drop-and-close). Routed through this single helper so the "close a
// generated, non-user tail unless it must stay open" policy is stated once.
// This is NOT tail BINDING (that is the #268-Stage-2 dead end: binding record
// /variant tails corrupts field-type resolution during solving); it is the
// existing drop-and-close, deduped.
//
// THE SEAM: this is the ONE place record/variant open tails close. Every
// finalization boundary that produces a STORED or DISPLAYED type routes through
// closeGeneratedRowVars — binding types + identifier/member types (TypedAstBuilder)
// and ability-constraint args (ConstraintGenerator.addAbilityConstraintsToFunctionType).
// So signatures, hover, and error messages all show closed records `{ a: T }`,
// never `{ a: T, … }`, without per-site patching. Add a new display path? Call
// this — do NOT special-case a close at the call site.
//
// EXCEPTION, by necessity: an inferred codec target (`from_json`/`.decode`
// result) is NOT closed on the VALUE type the interpreter dispatches on. It must
// stay a bare var there — a concrete record makes the FromJson ability check
// reject it (no `impl FromJson for {…}`) and makes codegen read a record where
// the input is a string (`Expected record for field 'from_json'`). The record
// shape is display-only: it prints on the constraint arg (closed here), never on
// the value the runtime decodes. See project_hover_inferred_open_record_reconstruction.
private fun closeLabeledRowVar(existingRowVar: RowVar?, mustBeOpenRowVars: Set<RowVar>): RowVar? =
    if (existingRowVar != null
        && !existingRowVar.isUserSpecified()
        && existingRowVar !in mustBeOpenRowVars) {
        null
    } else {
        existingRowVar
    }

fun closeGeneratedRowVars(type: MezzeType, mustBeOpenRowVars: Set<RowVar> = emptySet()): MezzeType =
    closeGeneratedRowVars(type, mustBeOpenRowVars, com.mezze.language.ast.SharedWalk())

/**
 * [type] with its generated VARIANT tails closed and every record left as it is: what a diagnostic shows. An open
 * record is printed open wherever it is printed (USER, 2026-12-12) — a record whose fields were learned from use is
 * any record with at least those fields, and a message that dropped its `...` would say it was exactly them.
 */
fun closeGeneratedVariantRowVars(type: MezzeType): MezzeType =
    closeGeneratedRowVars(type, emptySet(), com.mezze.language.ast.SharedWalk(), records = false)

/** Each part closed once, however often the type holds it: see [com.mezze.language.ast.SharedWalk]. */
private fun closeGeneratedRowVars(type: MezzeType, mustBeOpenRowVars: Set<RowVar>, walk: com.mezze.language.ast.SharedWalk<MezzeType>, records: Boolean = true): MezzeType =
    walk.get(type) ?: walk.put(type, closeGeneratedRowVarsOnce(type, mustBeOpenRowVars, walk, records))

private fun closeGeneratedRowVarsOnce(type: MezzeType, mustBeOpenRowVars: Set<RowVar>, walk: com.mezze.language.ast.SharedWalk<MezzeType>, records: Boolean): MezzeType = when (type) {
    is MezzeType.RecordType -> {
        val closedRowVar = if (records) closeLabeledRowVar(type.rowVar, mustBeOpenRowVars) else type.rowVar
        MezzeType.RecordType(
            fields = type.fields.mapValues { (_, fieldType) -> closeGeneratedRowVars(fieldType, mustBeOpenRowVars, walk, records) },
            rowVar = closedRowVar,
            identity = type.identity,
            typeArgs = type.typeArgs.map { closeGeneratedRowVars(it, mustBeOpenRowVars, walk, records) },
            outgrown = type.outgrown,
        )
    }
    is MezzeType.VariantType -> {
        val closedRowVar = closeLabeledRowVar(type.rowVar, mustBeOpenRowVars)
        MezzeType.VariantType(
            constructors = type.constructors.mapValues { (_, payloadType) ->
                payloadType?.let { closeGeneratedRowVars(it, mustBeOpenRowVars, walk, records) }
            },
            rowVar = closedRowVar,
            typeArgs = type.typeArgs.map { closeGeneratedRowVars(it, mustBeOpenRowVars, walk, records) },
            identity = type.identity,
            ascriptionWall = type.ascriptionWall
        )
    }
    is MezzeType.FunctionType -> MezzeType.FunctionType(
        paramType = closeGeneratedRowVars(type.paramType, mustBeOpenRowVars, walk, records),
        returnType = closeGeneratedRowVars(type.returnType, mustBeOpenRowVars, walk, records),
        effects = type.effects,
        abilityConstraints = type.abilityConstraints
    )
    is MezzeType.TypeApplication -> MezzeType.TypeApplication(
        constructor = type.constructor,
        args = type.args.map { closeGeneratedRowVars(it, mustBeOpenRowVars, walk, records) },
        identity = type.identity
    )
    is MezzeType.NewtypeType -> type.copy(
        wrappedType = closeGeneratedRowVars(type.wrappedType, mustBeOpenRowVars, walk, records)
    )
    is MezzeType.VarType, is MezzeType.IntType, is MezzeType.FloatType,
    is MezzeType.StringType,
    is MezzeType.FracType, is MezzeType.BytesType,
    is MezzeType.CharType, is MezzeType.EffectRow -> type
}

/**
 * Drop a RESULT row variable that carries no effects and occurs nowhere else in
 * the signature (BUG 34).
 *
 * `run_async = {} -> perform Console, SystemTime, LoomAsync in do …` inferred
 * `{} -> {} <..., *>`: `effects=[]`, `instances=[]`, `performed=true`, and a
 * surviving row variable. A written `...` mints one —
 * `TypeAnnotationConverter` does `if (parsedRow.isPolymorphic)
 * sharedRowVar.getOrCreate()` — and the stdlib's tails are full of them
 * (`park: { predicate: {} -> Bool <...> } -> {} <Async, ...>`). It reached the
 * caller and nothing closed it: [closeGeneratedRowVars] is the labeled-row pass
 * for records and variants and says effects do not participate.
 *
 * TWO DELIBERATE NARROWINGS, both from a failed first attempt that broke
 * `:cli:compileStdlib` with `Field 'xs' expects ['a] but got [Int] in call to
 * 'map'` in `std::effects::sample`:
 *
 *  1. OCCURS EXACTLY ONCE IN THE WHOLE TYPE. The converter mints ONE SHARED row
 *     variable per signature, so a variable absent from the fragment you are
 *     looking at can still be live in a sibling row. The first attempt checked
 *     "absent from this function's param and return", which is a fragment
 *     question, and closed variables that were still load-bearing — changing
 *     generalization. Counting over the ENTIRE type is the global question, and
 *     one occurrence means nothing can relate the variable to anything, so
 *     nothing can instantiate it.
 *  2. THE OUTERMOST ROW ONLY. A row variable on a nested arrow has call-site
 *     meaning: `{ g: {} -> Int <v> } -> Int` says "g may perform anything", and
 *     pruning `v` there would make the parameter PURE and start rejecting
 *     effectful callbacks — a stricter language, not a tidier type. Whether that
 *     absorption should be an error is its own question (#215); it is not this
 *     one.
 *
 * Applied where a BINDING's finished type is formed, never on a fragment.
 */
fun pruneVacuousResultRow(type: MezzeType, mustBeOpenRowVars: Set<RowVar> = emptySet()): MezzeType {
    val fn = type as? MezzeType.FunctionType ?: return type
    val row = fn.effects ?: return type
    val v = row.rowVar ?: return type
    if (v in mustBeOpenRowVars) return type
    // A named effect makes the tail a lower bound on a real row, not a leftover.
    if (row.effects.isNotEmpty() || row.effectInstances.isNotEmpty()) return type
    if (countEffectRowVar(type, v) != 1) return type
    return MezzeType.FunctionType(
        paramType = fn.paramType,
        returnType = fn.returnType,
        effects = row.copy(rowVar = null),
        abilityConstraints = fn.abilityConstraints,
    )
}

/**
 * Close the BARE `<...>` tail of a callback parameter that nothing can carry
 * (BUG 66).
 *
 *     let apply: { f: {} -> Int <...> } -> Int = { f } -> f {}
 *
 * The result row is closed and `Int` holds no function field, so whatever `f`'s
 * tail bound had nowhere to go: `apply { f = {} -> Tick.tick {} }` compiled
 * with no `Tick` handler anywhere — the effect was laundered. The user's rule:
 * such a `...` can only ever mean `<>`, so the declaration is legal (its body
 * must treat `f` as pure) and the only error is an effectful callback passed to
 * it, which the ordinary argument check now reports because the parameter IS
 * pure. `{ f: {} -> Int <...> } -> Int <...>` is the spelling that carries.
 *
 * Three conditions, each load-bearing:
 *  - the OUTER row is closed (absent, `<>`, or `<*>`): an open outer row shares
 *    the tail and carries it (`spawn`, `thru`);
 *  - the variable occurs exactly ONCE in the whole type (the converter mints one
 *    shared variable per signature, so a second occurrence means it is related to
 *    something — see [pruneVacuousResultRow], narrowing 1);
 *  - the RESULT TYPE does not carry an open callback row: `route: { handler: … <...>
 *    } -> Routes` STORES the handler and `Routes.run`'s own row tracks it, so the
 *    tail is carried by the data ([resultCarriesRow] is the registry-aware walk).
 * A row that NAMES an effect (`<Tick, ...>`) is untouched: it is a declared
 * callback row, reconciled at each call site (CallbackTailEscapesClosedRowTest).
 *
 * Applied to a WRITTEN annotation, once, where it is converted; inferred types
 * are row-polymorphic by construction and never reach here.
 */
fun closeUncarriedCallbackTails(type: MezzeType, resultCarriesRow: (MezzeType) -> Boolean): MezzeType {
    val fn = type as? MezzeType.FunctionType ?: return type
    if (fn.effects?.rowVar != null) return type
    val params = fn.paramType as? MezzeType.RecordType ?: return type
    var changed = false
    var resultCarries: Boolean? = null
    val fields = params.fields.mapValues { (_, t) ->
        val cb = t as? MezzeType.FunctionType ?: return@mapValues t
        val row = cb.effects ?: return@mapValues t
        val v = row.rowVar ?: return@mapValues t
        if (row.effects.isNotEmpty() || row.effectInstances.isNotEmpty()) return@mapValues t
        if (countEffectRowVar(type, v) != 1) return@mapValues t
        if (resultCarries ?: resultCarriesRow(fn.returnType).also { resultCarries = it }) return@mapValues t
        changed = true
        cb.copy(effects = row.copy(rowVar = null))
    }
    return if (changed) fn.copy(paramType = params.copy(fields = fields)) else type
}

/** How many effect rows in [type] carry [v] as their row variable. */
private fun countEffectRowVar(type: MezzeType, v: RowVar): Int = when (type) {
    is MezzeType.EffectRow ->
        (if (type.rowVar == v) 1 else 0) +
            type.effectInstances.sumOf { inst ->
                inst.associatedTypes.values.sumOf { countEffectRowVar(it, v) }
            }
    is MezzeType.FunctionType ->
        (type.effects?.let { countEffectRowVar(it, v) } ?: 0) +
            countEffectRowVar(type.paramType, v) +
            countEffectRowVar(type.returnType, v) +
            type.abilityConstraints.sumOf { c ->
                c.typeArgs.sumOf { countEffectRowVar(it, v) } +
                    c.associatedTypeBindings.values.sumOf { countEffectRowVar(it, v) }
            }
    is MezzeType.RecordType -> type.fields.values.sumOf { countEffectRowVar(it, v) }
    is MezzeType.VariantType ->
        type.constructors.values.sumOf { if (it == null) 0 else countEffectRowVar(it, v) } +
            type.typeArgs.sumOf { countEffectRowVar(it, v) }
    is MezzeType.TypeApplication -> type.args.sumOf { countEffectRowVar(it, v) }
    is MezzeType.NewtypeType -> countEffectRowVar(type.wrappedType, v)
    is MezzeType.VarType, is MezzeType.IntType, is MezzeType.FloatType,
    is MezzeType.StringType, is MezzeType.FracType, is MezzeType.BytesType,
    is MezzeType.CharType -> 0
}
