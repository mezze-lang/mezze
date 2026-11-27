package com.mezze.language.typechecker.constraints

import com.mezze.language.ast.*
import com.mezze.language.parsedast.*
import com.mezze.language.typechecker.context.TypingContext
import com.mezze.language.typechecker.TypeCheckError
import com.mezze.language.typechecker.ErrorType
import com.mezze.language.typechecker.debug.DebugLogger
import com.mezze.language.typechecker.debug.DebugLogger.Category
import com.mezze.language.parsedast.diagnostics.ErrorCode
import com.mezze.language.parsedast.diagnostics.FixHint
import com.mezze.language.typechecker.printing.ErrorMessageBuilder
import com.mezze.language.typechecker.types.bodyContainsNativeCall

internal fun ExpressionConstraintGenerator.generatePerform(expr: ParsedPerform, context: ConstraintContext): ConstraintResult {
    val contextWithPerform = context.copy(performContext = expr)
    val exprResult = generate(expr.body, contextWithPerform)

    val handlerEffects = mutableListOf<Pair<String, String>>()
    for (handler in expr.handlers) {
        val handlerName = handler.performer.localName
        val effectName = context.performerToEffect[handlerName]
        if (effectName != null) {
            handlerEffects.add(handlerName to effectName)
        } else {
            val handlerLookup = context.typingContext.lookup(handlerName)
            val performerInfos = context.typingContext.getPerformerTypeInfosByName(handlerName)

            if (handlerLookup is TypingContext.LookupResult.Found || performerInfos.isNotEmpty()) {
            } else {
                throw TypeCheckError(
                    message = "Unknown performer '${handlerName}'. Performer has not been defined with 'impl Effect for ${handlerName}'.",
                    loc = expr.loc,
                    errorType = ErrorType.UNDEFINED_VARIABLE,
                    code = ErrorCode.V0702_UNDEFINED_VARIABLE,
                    hints = listOf(
                        "declare a performer: `impl SomeEffect for $handlerName { ... }`",
                        "or import it from the module that defines it",
                    ),
                )
            }
        }
    }
    val handledEffects = handlerEffects.map { it.second }.toSet()

    val effectCounts = handlerEffects.groupBy { it.second }
    for ((effect, handlers) in effectCounts) {
        if (handlers.size > 1) {
            val handlerNames = handlers.map { it.first }.joinToString(", ")
            throw TypeCheckError(
                message = "Multiple handlers for the same effect '$effect': $handlerNames. Each effect can only be handled by one performer.",
                loc = expr.loc,
                errorType = ErrorType.CONSTRAINT_VIOLATION,
                code = ErrorCode.V0507_HANDLER_DUPLICATE,
                hints = listOf("keep only one handler for `$effect` in this `perform` block"),
            )
        }
    }

    // A handler the body's OWN `perform` already takes, with nothing in between.
    // `perform A in perform A in e` installs A twice back to back: the inner one
    // takes every operation `e` performs, so the outer can never fire. Written as
    // one list — `perform A, A in e` — that is already a hard error, so this is the
    // same mistake spelled the other way.
    //
    // NOT the same as SHADOWING, which is a feature: `Reader`'s `local` IS a nested
    // `WithReader`, and `perform SystemTime in perform LoomAsync in …` is ordinary
    // composition. Both keep the outer handler live for whatever sits between the
    // two, so this asks only the structural question — is the body *exactly* the
    // inner `perform`? — and never consults an inferred effect row, which for a
    // nested body is not reliable enough to carry a hard error.
    //
    // The inner handler's own impl is the exception: if it performs the effect,
    // the outer is what handles THAT, and it is live.
    (expr.body as? ParsedPerform)?.let { inner ->
        for ((handlerName, effectName) in handlerEffects) {
            val innerTakesIt = inner.handlers.any {
                context.performerToEffect[it.performer.localName] == effectName
            }
            val innerImplPerformsIt = inner.handlers.any {
                effectName in (context.performerAddedEffects[it.performer.localName] ?: emptySet())
            }
            if (innerTakesIt && !innerImplPerformsIt) {
                val innerName = inner.handlers.first {
                    context.performerToEffect[it.performer.localName] == effectName
                }.performer.localName
                throw TypeCheckError(
                    message = "Handler '$handlerName' handles '$effectName', but the `perform` it " +
                        "wraps installs '$innerName' for the same effect with nothing in between — " +
                        "the inner one takes every operation, so '$handlerName' can never fire.",
                    loc = expr.loc,
                    errorType = ErrorType.CONSTRAINT_VIOLATION,
                    code = ErrorCode.V0507_HANDLER_DUPLICATE,
                    hints = listOf(
                        "keep whichever of '$handlerName' / '$innerName' you meant, and delete the other.",
                        "to let both matter, put the code they each handle between them: " +
                            "`perform $handlerName in do … perform $innerName in …`.",
                    ),
                )
            }
        }
    }

    val isNestedPerform = expr.body is ParsedPerform
    val extractedEffects = extractEffectsFromType(exprResult.type)
    // The row carried by the body's own TYPE counts, alongside what the body
    // actually performs. `perform H in <an uncalled function>` is a real form:
    // it discharges `<E>` from the function's type, and 19 tests pin that
    // (ComprehensiveEffectHandlingTest "perform on uncalled function … removes
    // effect from function type"). Narrowing this to `exprResult.effects` alone
    // fails all of them.
    //
    // But the RUNTIME does not implement it. `HandleIR` lowers to
    // PushHandlerChain / body / PopHandlerChain — strictly dynamic — so when the
    // body only RETURNS a closure, the handler is popped before the closure is
    // ever called:
    //
    //     let handled = perform Console in my_func   -- type says Log discharged
    //     handled {}                                 -- prints nothing, exit 0
    //
    // Verified against a CLEAN build end to end: `mez check` accepts it, `mez
    // build` succeeds, the program runs and silently does nothing, while
    // `perform Console in my_func {}` prints correctly. (An earlier note here
    // claimed V0510 refused the form and that the gates disagreed — both were
    // artefacts of a stale incremental build. They do not.)
    //
    // The fix belongs at lowering, not here: when the body performs NONE of the
    // handled effects and its result is a function whose row carries them,
    // eta-expand `perform H in f` into `{ x } -> perform H in f x`, which gets
    // handler capture out of the dynamic scoping that already exists. Only valid
    // under that condition — if the body performs some of them itself (`perform
    // C in do …; someFn`), moving the perform inward would drop those. See S-20.
    val allEffects = exprResult.effects + extractedEffects.effects
    val hasPolymorphicEffects = extractedEffects.isPolymorphic
    val hasPerformedMarker = exprResult.performed || hasPerformedMarkerInType(exprResult.type)
    val isPureWithPerformed = allEffects.isEmpty() && hasPerformedMarker
    val canValidateNestedPerform = isNestedPerform && (extractedEffects.effects.isNotEmpty() || isPureWithPerformed)

    val hasUndefinedVariables = exprResult.undefinedVariables.isNotEmpty()
    val bodyHasNativeCall = bodyContainsNativeCall(expr.body)
    // #331 BUG C, reaching a second consumer. A pending closure harvest is the
    // compiler's own note that THIS body's effect row is incomplete: a callback
    // reached an effectful `<...>` slot through a position that was still a
    // VarType when `collectClosureArgEffects` ran, so its effects are not in the
    // row yet and are recovered later, at declaration finalization. This check
    // runs at generation time and cannot wait for that.
    //
    // So a pending harvest belongs beside the other three conditions above: each
    // of them says "the row in hand is not the whole story", and concluding
    // "the body performs no effect" from a row known to be incomplete rejects
    // working programs. It did — `perform TestLogger in do { apply_eff { f = id
    // { g = leaky } } }` with `leaky` performing MyLog is well-typed, the handler
    // does fire, and it was refused.
    val bodyHasUnharvestedCallbackEffects = exprResult.pendingClosureArgEffects.isNotEmpty()
    val shouldValidate = (!isNestedPerform || canValidateNestedPerform) && !hasPolymorphicEffects &&
        !hasUndefinedVariables && !bodyHasNativeCall && !bodyHasUnharvestedCallbackEffects

    // V0510: installing a handler for an effect the body doesn't perform
    // is a bug. Spawn is now effect-transparent (`<...>` on both sides), so
    // effects from spawned children DO surface in the parent's row —
    // meaning we can honestly check "is this handler's effect actually in
    // the body's row?" without false positives around spawn.
    //
    // Skip when:
    //   - body's effect row is polymorphic (a row var could pick anything)
    //   - body has native call (opaque)
    //   - body has undefined vars (constraint gen incomplete)
    //   - a nested perform whose inner body isn't yet analyzed
    // V0510: installing a handler for an effect the body doesn't perform
    // is a bug. Fire only when we can be CONFIDENT the handler is dead:
    // the body's inferred row is empty (no effects at all) AND no
    // performerAddedEffects tell us the handler chain would transitively
    // require it. This rejects `perform Console in 1 + 2` cleanly while
    // staying permissive around code that calls other functions or
    // handlers whose transitive effect chain we can't fully see.
    // BUG 3: the same question, asked per-handler instead of all-or-nothing. When
    // the body performs SOME effects, the check above is skipped entirely and a
    // dead handler sitting next to a live one is never noticed. Ask it for each
    // handler under the same confidence conditions, and report the dead ones as a
    // W0401 warning — an inferred row is not solid enough ground for a hard error
    // once other effects are in play, but it is plenty to tell the reader that
    // `GraalJs` in their `perform` list does nothing.
    val deadHandlers = mutableListOf<ConstraintResult.UnusedHandler>()
    if (shouldValidate && !isNestedPerform && allEffects.isNotEmpty()) {
        val transitivelyNeeded = expr.handlers
            .flatMap { context.performerAddedEffects[it.performer.localName] ?: emptySet() }
            .toSet()
        val effectivelyPerformed = allEffects + transitivelyNeeded
        for ((handlerName, effectName) in handlerEffects) {
            if (effectName !in effectivelyPerformed) {
                deadHandlers.add(ConstraintResult.UnusedHandler(handlerName, effectName, expr.loc))
            }
        }
    }

    if (shouldValidate && !isNestedPerform && allEffects.isEmpty()) {
        val transitivelyNeeded = expr.handlers
            .flatMap { context.performerAddedEffects[it.performer.localName] ?: emptySet() }
            .toSet()
        val effectivelyPerformed = allEffects + transitivelyNeeded

        for ((handlerName, effectName) in handlerEffects) {
            if (effectName !in effectivelyPerformed) {
                throw TypeCheckError(
                    message = "Handler '$handlerName' handles '$effectName', but the `perform` " +
                        "body performs no effect — so the handler can never fire.",
                    loc = expr.loc,
                    errorType = ErrorType.CONSTRAINT_VIOLATION,
                    code = ErrorCode.V0510_HANDLER_UNNECESSARY,
                    // Three hints, not four. The rule comes first because every
                    // other line is an instance of it; then the ONE shape that
                    // surprises people (a call bound to a variable has already
                    // left the body); then the deferral idiom for when the call
                    // genuinely cannot move.
                    //
                    // A fourth used to say "if you meant to handle a different
                    // effect, change the handler". It cannot help here: this
                    // branch fires only when the body performs NO effect at all,
                    // so no handler would fire, whichever effect it named.
                    hints = listOf(
                        "`perform` handles effects performed INSIDE its body, and nothing else — " +
                            "put the call that performs '$effectName' in it: " +
                            "`perform $handlerName in <that call>`.",
                        "a call bound to a variable has already left the body: after " +
                            "`let x = <call>`, the effect rose to the enclosing function and the " +
                            "`perform` never sees it. Move the call in, or widen the body: " +
                            "`perform $handlerName in do …`.",
                        "if the call cannot move, defer it — `let x = {} -> <call>`, then " +
                            "`perform $handlerName in x {}` performs it inside the body.",
                    ),
                )
            }
        }
    }

    DebugLogger.debugSection(Category.ExpressionConstraints, "generatePerform") {
        listOf(
            "handlers: ${expr.handlers.map { it.performer.localName }}",
            "performerToEffect map: ${context.performerToEffect}",
            "performerAddedEffects map: ${context.performerAddedEffects}",
            "handledEffects: $handledEffects",
            "exprResult.type: ${exprResult.type}",
            "exprResult.effects: ${exprResult.effects}"
        )
    }

    val continuationConstraints = mutableListOf<Constraint>()
    // Kept apart from `continuationConstraints` on purpose — see BUG 35 below:
    // `baseType` switches on that list being non-empty, so a check must not add
    // to it. These are pure assertions; they never steer the perform's type.
    val bindingConstraints = mutableListOf<Constraint>()
    // Constraints and ability obligations from the HANDLER ARGUMENTS themselves
    // (`perform MockHttpClient { rules = [ … ] } in`). Generating the param
    // record produced these, but only its TYPE was being consumed — its
    // constraints and ability constraints were dropped on the floor. An
    // expression inside a handler argument that needs a derived impl — e.g.
    // `{ code = "abc" }.encode { … }` or `.to_json {}` inside a mock rule —
    // therefore never triggered the derivation, and failed at runtime with
    // `Field not found: encode`. Same expression anywhere else worked, which is
    // what made this look like an interaction with `from_json`.
    val handlerParamConstraints = mutableListOf<Constraint>()
    // The whole result per handler-parameter record, not a hand-picked field or
    // two. `{ rules = rules }` references `rules`, and that reference lives in
    // `usedVariables` — which this site dropped, so the #84 linter reported a
    // variable used by the very next line as unused. `referencedBindings` and
    // `undefinedVariables` went the same way. See the merge contract in
    // ExpressionConstraints and `mergeOf`, which covers all 26 fields.
    val handlerParamResults = mutableListOf<ConstraintResult>()
    var performResultType: MezzeType = exprResult.type

    for (handler in expr.handlers) {
        val performerInfos = context.typingContext.getPerformerTypeInfosByName(handler.performer.localName)
        val performerInfo = performerInfos.firstOrNull() ?: continue

        val handlerParams = handler.params
        if (handlerParams != null) {
            val performerFields = performerInfo.performerFields
            if (performerFields is MezzeType.RecordType) {
                val actualParamsResult = generate(handlerParams, context)
                val actualParamsType = actualParamsResult.type
                handlerParamConstraints.addAll(actualParamsResult.constraints)
                // operandOf strips tailCalls: a call inside a performer argument
                // is never in tail position, and keeping it would let emit compile
                // a self-tail-loop for it.
                handlerParamResults.add(ConstraintResult.operandOf(actualParamsResult))

                continuationConstraints.add(
                    Constraint.Equality(
                        left = actualParamsType,
                        right = performerFields,
                        context = "Handler parameters must match performer field types",
                        loc = handlerParams.loc
                    )
                )
            }
        } else {
            // OMITTING the record entirely skipped this whole block, so a
            // performer with required parameters got no check at all — while a
            // WRONG type and an EXTRA field were both caught. The gate asks
            // whether the author wrote parameters, not whether the performer needs
            // them.
            //
            // It is not a type confusion: the handler's identity includes its
            // parameters, so nothing is installed and the program dies with
            // `Handler not found for: <128 hex characters>` — measured. That is a
            // program that cannot run, accepted, failing with a message naming
            // nothing the author wrote.
            //
            // `performerFields` is null for a parameter-less performer (see
            // ContextBuilder), so this fires only where parameters were declared.
            val required = performerInfo.performerFields
            if (required is MezzeType.RecordType && required.fields.isNotEmpty()) {
                throw TypeCheckError(
                    "Performer '${handler.performer.localName}' needs " +
                        required.fields.keys.sorted().joinToString(", ") { "'$it'" } +
                        ", but this `perform` supplies none.\n" +
                        "Give them at the handler: `perform ${handler.performer.localName} " +
                        "{ ${required.fields.keys.sorted().joinToString(", ") { "$it = …" }} } in …`",
                    expr.loc,
                    code = ErrorCode.T0201_TYPE_MISMATCH,
                )
            }
        }

        // BUG 35: the performer's `having` binding must agree with what the BODY
        // requires — in the RETURN direction, not only the parameter one.
        //
        // `PerformValidator` already compares them, but it works on the PARSED
        // AST: it reads the operation's param-type annotation and rebuilds a type
        // from the literal argument expression. That reaches a value flowing INTO
        // an op (`throw { error = … }`) and has no route at all to one flowing
        // out, so `get: {} -> 'val` was never checked. Measured before this:
        //
        //     impl Store for StrStore having 'val = Str where { get = {} -> "A STRING" }
        //     pub as_int : {} -> Int <Store having 'val = Int>
        //     pub bad: {} -> Int <*> = {} -> perform StrStore in as_int {}
        //     -> check passes, then `bad (declared Int) = A STRING`
        //
        // Here both sides are already in hand and solved: `effectInstances`
        // carries the body's requirement (`<Store having 'val = Int>` — it is
        // what the printer shows) and `associatedTypes` carries the performer's
        // binding. Twenty lines below, the suspension path builds a substitution
        // from exactly this pair; it just never asks whether they agree. Asking
        // is one equality constraint, which also gets the solver's unification
        // rather than a hand-written comparison.
        //
        // ONLY A CONCRETE BINDING IS CHECKED. Every performer in `std/effects/`
        // binds to a VARIABLE — `ExceptionTo*` and friends take `having 'error =
        // 'e`, `EarlyReturn` `'result = 'r`, the `Condition` three `'ctx = 'c`,
        // `WithReader { val: 'a }` `'a = 'a` — and a variable must stay free to
        // take the body's type, which is the whole point of the binding. It is
        // also the safe half: `performerInfo` comes from the typing context and a
        // variable in it may be shared between perform sites, so pinning one
        // could constrain another. A concrete binding cannot be shared that way.
        //
        // Its own list, NOT `continuationConstraints`: `baseType` below switches
        // on `continuationConstraints.isNotEmpty()`, so adding to that list would
        // change the perform's result type as a side effect of adding a check.
        val performerAssocForCheck = performerInfo.associatedTypes as? MezzeType.RecordType
        if (performerAssocForCheck != null && performerAssocForCheck.fields.isNotEmpty()) {
            val checkEffectPath = ModulePath.parse(performerInfo.effectName)
            val bodyInstance = exprResult.effectInstances.find { instance ->
                val instancePath = ModulePath.parse(instance.name)
                instancePath == checkEffectPath || instancePath.endsWith(checkEffectPath)
            }
            if (bodyInstance != null) {
                for ((assocTypeName, bodyRequired) in bodyInstance.associatedTypes) {
                    // Either side may carry the leading `'` — see the note on
                    // `performerBinding` below, which learned this the hard way.
                    val binding = performerAssocForCheck.fields[assocTypeName]
                        ?: performerAssocForCheck.fields[assocTypeName.removePrefix("'")]
                        ?: continue
                    if (binding is MezzeType.VarType) continue
                    bindingConstraints.add(
                        Constraint.Equality(
                            left = binding,
                            right = bodyRequired,
                            // The marker ErrorMessageBuilder reads to name the
                            // performer, the binding and both types. A bare
                            // equality renders as "Type mismatch: expected Int,
                            // but got Str", which names none of them.
                            context = ErrorMessageBuilder.HANDLER_BINDING_CONTEXT +
                                "${handler.performer.localName} $assocTypeName",
                            loc = expr.loc,
                        )
                    )
                }
            }
        }

        val suspensionType = performerInfo.suspensionType
        if (suspensionType != null) {
            val effectName = performerInfo.effectName
            val effectNamePath = ModulePath.parse(effectName)
            val effectInstance = exprResult.effectInstances.find { instance ->
                val instancePath = ModulePath.parse(instance.name)
                instancePath == effectNamePath || instancePath.endsWith(effectNamePath)
            }

            val performerAssocTypes = performerInfo.associatedTypes as? MezzeType.RecordType
            val concreteBindings: Map<String, MezzeType> = if (effectInstance != null && effectInstance.associatedTypes.isNotEmpty() && performerAssocTypes != null) {
                val result = mutableMapOf<String, MezzeType>()
                for ((assocTypeName, concreteType) in effectInstance.associatedTypes) {
                    // Either side may carry the leading `'`: an effect instance's
                    // associated-type keys do (`'error`) and a performer's field
                    // keys do not (`error`). The lookup missed, so the `else`
                    // below keyed the result by `'error` — a name
                    // `substituteAssociatedTypesInType` then could not match
                    // against the performer's own variable, which stayed in the
                    // suspension type.
                    //
                    // The effect: `perform ExceptionToResult in …` produced
                    // `Result _ 'z47` (the performer's fresh variable) instead of
                    // `Result _ 'e` (the type the handled effect declares), so an
                    // `Err` arm bound a variable unrelated to the signature's:
                    //
                    //     let adapt : { f: {} -> 'r <Exception having 'error = 'e, ...> }
                    //       with Into 'e -> Str <*>
                    //
                    //     "the annotation constrains `with Into 'e`, but the body
                    //      applies Into to a type the annotation does not name"
                    //
                    // A CONCRETE `having 'error = Denied` survived this because
                    // the thrown value unifies the slot from the call site; only a
                    // VARIABLE had nothing else to tie it.
                    val performerBinding = performerAssocTypes.fields[assocTypeName]
                        ?: performerAssocTypes.fields[assocTypeName.removePrefix("'")]
                    if (performerBinding is MezzeType.VarType) {
                        result[performerBinding.variable.name.removePrefix("'")] = concreteType
                    } else {
                        result[assocTypeName] = concreteType
                    }
                }
                result
            } else if (performerAssocTypes != null) {
                performerAssocTypes.fields
            } else {
                emptyMap()
            }

            val resolvedSuspensionType = if (concreteBindings.isNotEmpty()) {
                substituteAssociatedTypesInType(suspensionType, concreteBindings)
            } else {
                suspensionType
            }

            DebugLogger.debugSection(Category.ExpressionConstraints, "suspension type inference") {
                listOf(
                    "handler: ${handler.performer.localName}",
                    "effectName: $effectName",
                    "effectInstance: $effectInstance",
                    "suspensionType: $suspensionType",
                    "concreteBindings: $concreteBindings",
                    "resolvedSuspensionType: $resolvedSuspensionType",
                    "performResultType: $performResultType"
                )
            }

            continuationConstraints.add(
                Constraint.Equality(
                    left = performResultType,
                    right = resolvedSuspensionType,
                    context = "perform body must return the same type that handler '${handler.performer.localName}' produces (e.g., wrap with Ok/Some)",
                    loc = expr.loc
                )
            )

            performResultType = resolvedSuspensionType

            // A `perform` that discharges an effect into a Result/Option channel
            // (e.g. ExceptionToResult routes a thrown `'error` into `Err {error}`)
            // fixes the associated type of EVERY value in the body carrying that
            // effect — not just the tail. But it must only PIN the error channel,
            // never coerce a mid-block `let x = op {}` whose value is a plain `Int`.
            // So emit a best-effort DefaultAssociatedType per such binding: it fires
            // ONLY post-solve, and ONLY when the binding solved to the SAME
            // constructor as the handler's suspension shape (freshened so its own
            // vars are throwaways). A bare `Int` binding, or an already-concrete
            // error slot, is left untouched. This gives a mid-block
            // `let bad = safe_div{...}.ok{}` the `Result Int Str` its returned
            // sibling `good` already gets, closing the "associated type inferred but
            // not USED at the binding" leak.
            if (concreteBindings.isNotEmpty()) {
                for (bindingEffect in exprResult.doBindingEffects) {
                    if (effectName in bindingEffect.effectNames) {
                        continuationConstraints.add(
                            Constraint.DefaultAssociatedType(
                                bindingType = bindingEffect.bindingType,
                                shape = instantiateTypeWithFreshVars(resolvedSuspensionType),
                                context = "value performing '$effectName' takes the associated " +
                                    "type that handler '${handler.performer.localName}' fixes",
                                loc = expr.loc
                            )
                        )
                    }
                }
            }
        }
    }

    val rawConstraints =
        exprResult.constraints + handlerParamConstraints + continuationConstraints + bindingConstraints
    // #376: record handledEffects on every body Equality (accumulating onto any
    // effects already stamped by an enclosing perform, for the nested case).
    // This discharge-tracking is retained on the constraint; its former reader,
    // the value-carried effect-row leak guard, was removed with the effect-model
    // migration.
    val allConstraints = if (handledEffects.isEmpty()) {
        rawConstraints
    } else {
        rawConstraints.map { c ->
            if (c is Constraint.Equality) {
                c.copy(activeDischargedEffects = c.activeDischargedEffects + handledEffects)
            } else {
                c
            }
        }
    }

    val baseType = if (continuationConstraints.isNotEmpty()) {
        performResultType
    } else {
        exprResult.type
    }
    // Recorded BEFORE the strip below: `removeEffectsFromType` rewrites the row,
    // and for a bare lambda the body's own type variable ends up unified with the
    // result, so by emit time the row is gone. See ConstraintResult.performBodyFnRow.
    val bodyFnRow = (baseType as? MezzeType.FunctionType)?.effects?.allEffectNames

    val resultType = removeEffectsFromType(baseType, handledEffects)

    val addedEffects = handlerEffects.flatMap { (handlerName, _) ->
        context.performerAddedEffects[handlerName] ?: emptySet()
    }.toSet()
    val remainingEffects = (exprResult.effects - handledEffects) + (addedEffects - handledEffects)

    DebugLogger.debugSection(Category.ExpressionConstraints, "generatePerform result") {
        listOf(
            "resultType after removal: $resultType",
            "baseType: $baseType",
            "continuationConstraints count: ${continuationConstraints.size}",
            "addedEffects: $addedEffects",
            "remainingEffects: $remainingEffects"
        )
    }

    val remainingEffectInstances = exprResult.effectInstances.filter { it.name !in handledEffects }.toSet()
    // Effect-model migration: value types are bare — the result value never carries
    // a residual effect row of its own (effects ride the arrow), so a perform's
    // result is always fully discharged at this site. Threaded to emit so the
    // compiler no longer inspects any value-carried effect row.
    val fullyDischargedHere = true

    // Copied from the body: the comments below used to say each side table "must
    // be threaded through this return or it is lost" — and the list still lost
    // seven of them. `copy` carries every table by construction, leaving only the
    // fields a perform genuinely CHANGES to be spelled out.
    // Base for the return: the body's result with every handler-parameter result
    // merged in. A performer argument is an ordinary expression -- it can
    // reference names, resolve methods, carry ability constraints -- and this
    // site used to typecheck it and then keep only `constraints` and
    // `abilityConstraints`, discarding the other 24 tables. `mergeOf` covers all
    // of them, so nothing is picked by hand.
    //
    // Constraints are passed empty and overridden below with `allConstraints`,
    // which already folds in handlerParamConstraints.
    val base = if (handlerParamResults.isEmpty()) {
        exprResult
    } else {
        ConstraintResult.mergeOf(
            exprResult.type, emptyList(), exprResult, *handlerParamResults.toTypedArray(),
        )
    }

    return base.copy(
        type = resultType,
        constraints = allConstraints,
        effects = remainingEffects,
        effectInstances = remainingEffectInstances,
        // #256: a handler for specific NAMED effects does not discharge a
        // polymorphic tail `<r>` (it could be instantiated with effects the
        // handler doesn't cover), so carry the row var through unchanged. Sound
        // over-approximation: may keep an open tail that's actually closed, never
        // the reverse.
        effectRowVars = exprResult.effectRowVars,
        performed = true,
        // Same block-scoping contract as at the lambda: these belong to the
        // handled body's own do-block and must not escape past it.
        doBindingEffects = emptyList(),
        // A pending harvest records "effects this op does NOT catch", to be
        // re-folded into the enclosing declaration's row once the substitution is
        // known. A `perform` is a DISCHARGE boundary, so a harvest crossing it is
        // now caught — by the handler rather than by the op. Widening `caughtByOp`
        // is the whole correction: dropping the list would discharge effects no
        // handler covers (what the old hand-written field list did by omission),
        // and passing it through raw re-adds effects this handler just discharged
        // (Time reappearing in the row after `handle SystemTime`).
        pendingClosureArgEffects = exprResult.pendingClosureArgEffects.map {
            it.copy(caughtByOp = it.caughtByOp + handledEffects)
        },
        // `methodCallResolutions` and `callReturnTypes` are a matched PAIR, and
        // mixing their sources is what the obvious version of this gets wrong.
        // The resolutions are what make emit treat a position as a method call
        // at all (CallEmit); having done so it reads `callReturnTypes[loc]` for
        // the solver's pinned return at that same position. Taking the
        // resolutions from the merge while rebuilding callReturnTypes from
        // `exprResult` alone leaves a resolution with no return, and emit dies
        // with "method call with no solved return, no method arrow and no
        // context". MEASURED: that is exactly how std::property failed, on
        // `perform RecordingAt { seed = seed, key = key, size = n } in call {}`
        // where the field values are themselves resolved calls.
        //
        // So read it off `base` (merged, so it includes the arguments') and put
        // the perform's own entry LAST, to win at its own loc.
        callReturnTypes = base.callReturnTypes + (expr.loc to resultType),
        performFullyDischarged = exprResult.performFullyDischarged + (expr.loc to fullyDischargedHere),
        performBodyFnRow = exprResult.performBodyFnRow +
            (if (bodyFnRow != null) mapOf(expr.loc to bodyFnRow) else emptyMap()),
        // The site end of the computed-abort-payload check: which performers are
        // handled here, and what this perform EXPRESSION produces. Compared
        // post-solve against each performer's solved `abort` payload, because
        // the payload's real type is only known after the op-body solve and a
        // site may precede the impl in the file.
        performSiteExpectation = exprResult.performSiteExpectation +
            mapOf(expr.loc to expr.handlers.map { h ->
                PerformSiteHandler(
                    performerName = h.performer.localName,
                    blockType = resultType,
                    performerIsScoped = h.performer.localName in context.scopedPerformers,
                )
            }),
        // BUG 3: a nested perform's dead handlers must be unioned, not replaced.
        unusedHandlers = exprResult.unusedHandlers + deadHandlers,
    )
}

internal data class ExtractedEffects(
    val effects: Set<String>,
    val isPolymorphic: Boolean  // true if there's a row variable (<...>)
)

internal fun ExpressionConstraintGenerator.extractEffectsFromType(type: MezzeType): ExtractedEffects {
    return when (type) {
        is MezzeType.FunctionType -> {
            val effectRow = type.effects
            if (effectRow != null) {
                // #404: an effect carried purely as an INSTANCE (e.g. `Exception
                // having 'error = Str` when the simple-name slot has been normalized
                // away by `withEffectInstance`) lives in `effectInstances`, not
                // `effects`. Reading only `effects` would launder such an effect out
                // of the perform-body check. `allEffectNames` unions simple + instance
                // names so an instanced effect is never invisible.
                ExtractedEffects(effectRow.allEffectNames, effectRow.rowVar != null)
            } else {
                ExtractedEffects(emptySet(), false)
            }
        }
        is MezzeType.VarType,
        is MezzeType.RecordType,
        is MezzeType.VariantType,
        is MezzeType.TypeApplication,
        is MezzeType.EffectRow,
        is MezzeType.IntType,
        is MezzeType.FloatType,
        is MezzeType.StringType,
        is MezzeType.FracType,
        is MezzeType.CharType,
        is MezzeType.BytesType,
        is MezzeType.NewtypeType -> ExtractedEffects(emptySet(), false)
    }
}

internal fun ExpressionConstraintGenerator.hasPerformedMarkerInType(type: MezzeType): Boolean {
    return when (type) {
        is MezzeType.FunctionType -> type.effects?.performed == true
        is MezzeType.VarType,
        is MezzeType.RecordType,
        is MezzeType.VariantType,
        is MezzeType.TypeApplication,
        is MezzeType.EffectRow,
        is MezzeType.IntType,
        is MezzeType.FloatType,
        is MezzeType.StringType,
        is MezzeType.FracType,
        is MezzeType.CharType,
        is MezzeType.BytesType,
        is MezzeType.NewtypeType -> false
    }
}

internal fun ExpressionConstraintGenerator.generateEffectCall(expr: ParsedEffectCall, context: ConstraintContext): ConstraintResult {
    val effectName = expr.operation.qualifier?.segments?.joinToString("::") ?: ""
    val operationName = expr.operation.localName

    val effectType = context.typingContext.getEffectOperationType(effectName)
    if (effectType == null) {
        return ConstraintResult(
            type = MezzeType.VarType(TypeVar.fresh()),
            constraints = emptyList(),
            effects = setOf(effectName),
            undefinedVariables = listOf(com.mezze.language.typechecker.types.UndefinedVariable(effectName, expr.loc))
        )
    }

    if (effectType !is MezzeType.RecordType) {
        throw IllegalStateException("Effect '$effectName' is not properly registered as RecordType")
    }

    val operationType = effectType.fields[operationName]
    if (operationType == null) {
        val availableOps = effectType.fields.keys
        val suggestion = findClosestMatch(operationName, availableOps)
        val didYouMean = if (suggestion != null) " Did you mean '$suggestion'?" else ""
        throw TypeCheckError(
            message = "Operation '$operationName' not found in effect '$effectName'.$didYouMean Available operations: ${availableOps.joinToString(", ")}",
            loc = expr.loc,
            errorType = ErrorType.MISSING_FIELD,
            code = ErrorCode.T0206_METHOD_NOT_FOUND,
            // The candidate existed only inside the prose. Exposing it as a fix is
            // what lets an editor offer the rename and `--json` consumers act on it
            // without parsing English out of `message`.
            fixHints = suggestion?.let { listOf(FixHint.Rename(expr.loc, listOf(it))) }.orEmpty(),
        )
    }

    var instantiatedOperationType = operationType
    val performContext = context.performContext
    DebugLogger.debug(Category.Effects) { "generateEffectCall: effectName=$effectName, operationName=$operationName, performContext=${performContext != null}, isFunctionType=${instantiatedOperationType is MezzeType.FunctionType}" }
    if (performContext != null && instantiatedOperationType is MezzeType.FunctionType) {
        DebugLogger.debug(Category.Effects) { "generateEffectCall: handlers=${performContext.handlers.map { it.performer.localName }}, performerToEffect=${context.performerToEffect}" }
        var performerName: String? = null
        for (handler in performContext.handlers) {
            val handlerEffectName = context.performerToEffect[handler.performer.localName]
            DebugLogger.debug(Category.Effects) { "generateEffectCall: handler=${handler.performer.localName}, handlerEffectName=$handlerEffectName" }
            if (handlerEffectName == effectName) {
                performerName = handler.performer.localName
                break
            }
        }

        if (performerName != null) {
            val performerInfos = context.typingContext.getPerformerTypeInfosByName(performerName)
            DebugLogger.debug(Category.Effects) { "generateEffectCall: performerName=$performerName, performerInfos.size=${performerInfos.size}, effectName=$effectName" }
            if (performerInfos.isNotEmpty()) {
                val performerInfo = performerInfos.first()
                val performerType = performerInfo.associatedTypes
                DebugLogger.debug(Category.Effects) { "generateEffectCall: performerType=$performerType" }
                if (performerType is MezzeType.RecordType) {
                    DebugLogger.debug(Category.Effects) { "generateEffectCall: fields=${performerType.fields}" }
                    instantiatedOperationType = substituteAssociatedTypesInType(
                        instantiatedOperationType,
                        performerType.fields
                    )
                    DebugLogger.debug(Category.Effects) { "generateEffectCall: after substitution=$instantiatedOperationType" }

                    val performerTypeVarNames = performerType.fields.values
                        .filterIsInstance<MezzeType.VarType>()
                        .map { it.variable.name }
                    instantiatedOperationType = instantiateTypeWithFreshVarsPreservingPerformerBindings(
                        instantiatedOperationType,
                        performerTypeVarNames
                    )
                }
            }
        }
    }

    if (performContext == null || performContext.handlers.none { context.performerToEffect[it.performer.localName] == effectName }) {
        instantiatedOperationType = instantiateTypeWithFreshVars(instantiatedOperationType)
    }

    val argResult = generate(expr.arguments, context)

    val (resultType, additionalConstraints) = if (instantiatedOperationType is MezzeType.FunctionType) {
        val paramConstraint = Constraint.Equality(
            left = argResult.type,
            right = instantiatedOperationType.paramType,
            context = "Effect operation argument type",
            loc = expr.loc
        )
        instantiatedOperationType.returnType to listOf(paramConstraint)
    } else {
        instantiatedOperationType to emptyList()
    }

    val effectDecl = context.effectDeclarations[effectName]
    DebugLogger.debug(Category.Effects) { "generateEffectCall: creating effectInstance, effectDecl=$effectDecl, assocTypes=${effectDecl?.associatedTypes}, opType=$instantiatedOperationType" }
    val effectInstance = if (effectDecl != null && effectDecl.associatedTypes.isNotEmpty() && instantiatedOperationType is MezzeType.FunctionType) {
        val paramType = instantiatedOperationType.paramType
        val associatedTypeBindings = mutableMapOf<String, MezzeType>()

        DebugLogger.debug(Category.Effects) { "generateEffectCall: paramType=$paramType, argResult.type=${argResult.type}" }
        if (paramType is MezzeType.RecordType && argResult.type is MezzeType.RecordType) {
            val argRecordType = argResult.type as MezzeType.RecordType
            for (assocTypeName in effectDecl.associatedTypes) {
                val normalizedName = assocTypeName.removePrefix("'")
                val fieldType = argRecordType.fields[normalizedName]
                DebugLogger.debug(Category.Effects) { "generateEffectCall: assocTypeName=$assocTypeName, normalizedName=$normalizedName, fieldType=$fieldType" }
                if (fieldType != null) {
                    associatedTypeBindings[normalizedName] = fieldType
                }
            }
        }

        if (associatedTypeBindings.isNotEmpty()) {
            DebugLogger.debug(Category.Effects) { "generateEffectCall: creating EffectInstance($effectName, $associatedTypeBindings)" }
            MezzeType.EffectInstance(effectName, associatedTypeBindings)
        } else {
            DebugLogger.debug(Category.Effects) { "generateEffectCall: no associatedTypeBindings, effectInstance=null" }
            null
        }
    } else {
        DebugLogger.debug(Category.Effects) { "generateEffectCall: skipping effectInstance creation" }
        null
    }

    val collector = ConstraintCollector()
    collector.merge(argResult)
    collector.constraints.addAll(additionalConstraints)
    // L-28 (#312): the effect set an op call performs must be the SAME regardless of
    // spelling — `Effect::op {}` (this path) vs `receiver.op {}` (the member-access
    // path in ExprEffectOpConstraints). That path already computes the op's own
    // declared effect row and uses it (falling back to just the parent effect when
    // the op declares no own row — preserving EffectAssociatedTypesInterpreterTest).
    // This path previously added ONLY the parent effectName, so `Database::query {}`
    // yielded {Database} while `db.query {}` yielded {Database, Log}. Mirror the exact
    // #312 rule here so both spellings agree.
    val opOwnEffects = effectDecl?.operations
        ?.firstOrNull { it.name == operationName }
        ?.effects?.toSet().orEmpty()
    val operationEffects = if (effectName in opOwnEffects) opOwnEffects else setOf(effectName)
    collector.effects.addAll(operationEffects)
    if (effectInstance != null) collector.effectInstances.add(effectInstance)

    return collector.toResult(resultType)
}

