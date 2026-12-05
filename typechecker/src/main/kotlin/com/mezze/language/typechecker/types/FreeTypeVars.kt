package com.mezze.language.typechecker.types

import com.mezze.language.ast.MezzeType
import com.mezze.language.ast.TypeVar

private fun collectFreeTypeVarsInEffectRow(effectRow: MezzeType.EffectRow, walk: com.mezze.language.ast.SharedWalk<Set<TypeVar>>): Set<TypeVar> =
    effectRow.effectInstances
        .flatMap { instance -> instance.associatedTypes.values.flatMap { collectFreeTypeVars(it, walk) } }
        .toSet()

/**
 * The type variables generalization may quantify.
 *
 * MUST see a variable wherever [occursCheck] can see one THAT A CALLER CAN
 * OBSERVE: a var occurring in the type but left unquantified is not freshened by
 * `TypeScheme.instantiate`, so every call site shares that ONE variable and the
 * first caller to pin it pins it for the rest. The qualifier matters — see the
 * FunctionType arm, where the one position this walk skips is skipped precisely
 * because nothing there is observable.
 *
 * [MezzeType.anyChild] is the structural reference for which positions exist.
 */
fun collectFreeTypeVars(type: MezzeType): Set<TypeVar> = collectFreeTypeVars(type, com.mezze.language.ast.SharedWalk())

/** Each part's variables worked out once, however often a type built as a graph holds it. */
private fun collectFreeTypeVars(type: MezzeType, walk: com.mezze.language.ast.SharedWalk<Set<TypeVar>>): Set<TypeVar> {
    if (type.isGround) return emptySet()
    if (type is MezzeType.VarType) return setOf(type.variable)
    walk.get(type)?.let { return it }
    return walk.put(type, when (type) {
        is MezzeType.VarType -> setOf(type.variable)

        is MezzeType.FunctionType -> {
            val paramVars = collectFreeTypeVars(type.paramType, walk)
            val returnVars = collectFreeTypeVars(type.returnType, walk)
            val constraintVars = type.abilityConstraints.flatMap { constraint ->
                constraint.typeArgs.flatMap { collectFreeTypeVars(it, walk) }
            }.toSet()
            // Effects ride on ARROWS, so this row — not the standalone EffectRow
            // arm below — is where an `<Exception having 'error = 'e>` var lives.
            // #264 collected the standalone row and missed the arrow-embedded one,
            // which is the ordinary case.
            val effectVars = type.effects?.let { collectFreeTypeVarsInEffectRow(it, walk) } ?: emptySet()
            // NOT COLLECTED, and this is a KNOWN GAP rather than a decision:
            // the ability constraints' own `associatedTypeBindings`
            // (`having 'out = 'r`). [occursCheck] and [MezzeType.anyChild] both
            // see those vars, so this walker is narrower than its two siblings —
            // which is exactly the hole this doc's first line warns about.
            //
            // An earlier version of this comment argued the omission was CORRECT,
            // on an exhaustiveness argument: either `out` occurs elsewhere in the
            // type and is already collected, or it occurs nowhere else and no
            // call site can observe it. The second half is FALSE. The obligation
            // still has to be discharged, and two call sites discharging it at
            // different types collide on the one shared variable:
            //
            //     let ignore = { x } -> 0
            //     let f = { a, b } -> ignore { x = a + b }
            //     let i = f { a = 1, b = 2 }        -- pins the shared `out` to Int
            //     let g = f { a = 1.5, b = 2.5 }    -- REJECTED
            //     -- Type mismatch for associated type 'out': expected Float but got Int
            //
            // `f` is ordinary polymorphic code. Swap the two call sites and the
            // error swaps with them ("expected Int but got Float"), which is the
            // signature of a shared variable and of nothing else. It is a false
            // REJECTION, not a wrong answer — but a well-typed program is refused
            // and no annotation can fix it.
            //
            // Collecting them is a ONE-LINE change that makes that program
            // compile, and it is not the fix. MEASURED: inference output is
            // byte-identical either way (same shapes, different fresh ids) and
            // `LazyEffectsTest.test suspended value in recursive function` turns
            // red — it returns a raw value where it must return an `Err`. The
            // cause is downstream of here. In
            //
            //     sum_to : { n: Int, acc: 'a } with NumAdd Int 'a -> 'a
            //
            // whose constraint carries an internal associated-type binding
            // `'out = 'o`. That binding has NO source spelling — `having`
            // appears only on an `ability`/`impl`/`effect` declaration, never
            // in a `with` clause — it lives in the constraint's
            // `associatedTypeBindings` map. And `'o` there is a DIFFERENT
            // variable from `'a`, so quantifying it makes the call site
            // freshen and pin a COPY while the declaration's own stored
            // constraint keeps the original, unpinned — one written variable,
            // two TypeVars, and evidence selection reads the stale one. Closing
            // this needs call-site re-resolution in the evidence layer, not a
            // wider walk here.
            //
            // Stated as a property, with the repro, in
            // `FreeTypeVarAgreementTest`; `HavingBindingInstantiationTest` covers
            // the half that does work.
            paramVars + returnVars + constraintVars + effectVars
        }

        is MezzeType.RecordType ->
            type.fields.values.flatMap { collectFreeTypeVars(it, walk) }.toSet()

        is MezzeType.VariantType ->
            (type.constructors.values.flatMap { dataType ->
                dataType?.let { collectFreeTypeVars(it, walk) } ?: emptySet()
            } + type.typeArgs.flatMap { collectFreeTypeVars(it, walk) }).toSet()

        is MezzeType.TypeApplication ->
            type.args.flatMap { collectFreeTypeVars(it, walk) }.toSet()

        is MezzeType.NewtypeType -> collectFreeTypeVars(type.wrappedType, walk)

        is MezzeType.EffectRow -> collectFreeTypeVarsInEffectRow(type, walk)

        is MezzeType.IntType,
        is MezzeType.FloatType,
        is MezzeType.StringType,
        is MezzeType.FracType,
        is MezzeType.BytesType,
        is MezzeType.CharType -> emptySet()
    })
}
