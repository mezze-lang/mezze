package com.mezze.language.typechecker.core

import com.mezze.language.ast.BindingKey
import com.mezze.language.ast.MezzeType
import com.mezze.language.ast.MezzeType.*
import com.mezze.language.ast.RowVar
import com.mezze.language.ast.ScopedEffectConstants
import com.mezze.language.ast.TypeVar
import com.mezze.language.ast.collectTypeVariables
import com.mezze.language.ast.prettyPrintType
import com.mezze.language.typechecker.printing.Faults
import com.mezze.language.parsedast.*
import com.mezze.language.typechecker.types.EffectHandlerBindings
import com.mezze.language.typechecker.context.TypingContext
import com.mezze.language.typechecker.types.substituteTypeVars
import com.mezze.language.typechecker.util.TypeAnnotationConverter

/** [t] with each variable named as a key of [by] (with or without its tick) replaced by that key's type. */
private fun byName(t: MezzeType, by: Map<String, MezzeType>): MezzeType {
    if (by.isEmpty()) return t
    val vars = HashSet<TypeVar>()
    collectTypeVariables(t, vars)
    val map = HashMap<TypeVar, MezzeType>()
    for (v in vars) (by[v.name.removePrefix("'")] ?: by[v.name])?.let { map[v] = it }
    return if (map.isEmpty()) t else substituteTypeVars(t, map)
}

private fun untick(m: Map<String, MezzeType>): Map<String, MezzeType> = m.mapKeys { it.key.removePrefix("'") }

/**
 * [fn], an operation's arrow for one use, with each callback slot's open row its own. An operation writes one `<...>` on
 * several callbacks (`join: { l: {} -> 'a <...>, r: {} -> 'b <...> }`) to say each may perform anything, and the call
 * performs what every one of them does: nothing of the operation carries the row — not its own closed row, not its
 * result — so no callback's effects are another's. A row the operation's result or own row also writes stays one row.
 */
private fun Checker.eachCallbackItsRow(fn: FunctionType): FunctionType {
    val params = s.prune(fn.paramType) as? RecordType ?: return fn
    val elsewhere = LinkedHashSet<RowVar>().also { effectRows(fn.returnType, it); fn.effects?.rowVar?.let(it::add) }
    val met = HashSet<RowVar>()
    var fields: LinkedHashMap<String, MezzeType>? = null
    for ((k, t) in params.fields) {
        if (s.prune(t) !is FunctionType) continue
        val rows = LinkedHashSet<RowVar>().also { effectRows(t, it) }
        var slot = t
        for (r in rows) if (r !in elsewhere && !met.add(r)) slot = withRow(slot, r, s.freshRow(Store.EFFECT))
        if (slot !== t) (fields ?: LinkedHashMap(params.fields).also { fields = it })[k] = slot
    }
    return fields?.let { fn.copy(paramType = params.copy(fields = it)) } ?: fn
}

/** `Effect.op { args }`: the operation's declared arrow for this use, and its effect among what the function performs. */
internal fun Checker.effectOp(e: ParsedFunctionCall, ma: ParsedMemberAccess, written: String, env: Checker.Env): D {
    // Named in a diagnostic as the call was written (`Logger.log`)…
    origins.operation(e, written, ma.member, Origin.Through.EFFECT)
    val decl = registry.lookupEffect(written) ?: input.imports?.importedEffects?.get(written)
        ?: throw Faults.effectNotDefined(written, written, e.loc)
    // …and performed under the name the effect is declared with, which a renamed import (`{ Log as Logger }`)
    // or a qualified one (`l::Log`) only spells differently: an effect row names it by that.
    val effect = com.mezze.language.typechecker.util.EffectNames.declared(written, null, e.loc) { n, h ->
        registry.lookupEffect(n, h) ?: input.imports?.importedEffects?.get(n)?.takeIf { h == null }
    }
    val ops = context.getEffectOperationType(effect) as? RecordType ?: throw Faults.effectNotDefined(effect, effect, e.loc)
    val written = ops.fields[ma.member] as? FunctionType ?: throw TypeError("no-method", "no operation '${ma.member}' in effect '$effect'").worded { Faults.operationNotFound(ma, "Operation", "effect '$effect'", "operations", ops.fields.keys) }
    // Under a handler whose performer binds the effect's associated types, the operation is typed with those bindings;
    // a variable the performer binds one to is one variable for every such use in the declaration being typed.
    val handler = performing?.handlers?.firstOrNull { input.build.performerToEffect[it.performer.localName] == effect }
    val bound = handler?.let { context.getPerformerTypeInfosByName(it.performer.localName).firstOrNull() }
        ?.let { (it.associatedTypes as? RecordType)?.fields }?.let(::untick)
    var under: FunctionType = written
    if (bound != null && bound.isNotEmpty()) {
        under = byName(written, bound) as FunctionType
        val kept = bound.values.mapNotNullTo(HashSet()) { (it as? VarType)?.variable?.name?.removePrefix("'") }
        if (kept.isNotEmpty()) under = substituteTypeVars(under, sharedBy(handler.performer.localName, under, kept)) as FunctionType
    }
    // Called with some of its arguments, an operation is the function of the rest, as a function in a record is: nothing
    // is performed until that function is called.
    (e.arguments as? ParsedRecordLit)?.let { lit ->
        val declared = (written.paramType as? RecordType)?.fields?.keys ?: return@let
        val fields = lit.entries.filterIsInstance<ParsedRecordEntry.Field>()
        if (fields.size == lit.entries.size && fields.all { it.name in declared } && declared.any { k -> fields.none { it.name == k } }) {
            diag?.partial(e, declared.filter { k -> fields.none { it.name == k } }, written.returnType)
            operationValue(ma, effect, fields, env)?.let { return it }
        }
    }
    val map = HashMap<Any, Any>()
    val fn = eachCallbackItsRow(s.instantiate(under, true, map) as FunctionType)
    val arg = infer(e.arguments, env, fn.paramType)
    // An operation is performed with every argument it declares: there is no performing it in part.
    var met = true
    ((s.prune(fn.paramType) as? RecordType)?.let(s::record))?.let { p ->
        val given = (s.prune(arg.ty) as? RecordType)?.let(s::record)
        // An argument the operation does not declare: named, with the one it declares where that is what was meant.
        if (given != null && p.rowVar == null && given.fields.keys.any { it !in p.fields }) {
            throw TypeError("extra-field", "an argument the operation does not take").worded {
                Faults.extraCallFields(e, origins.name(e), given.fields.keys.filter { it !in p.fields }, p.fields.keys, given.fields.keys)
            }
        }
        if (given != null && given.rowVar == null && p.fields.keys.any { it !in given.fields }) {
            val missing = p.fields.keys.filter { it !in given.fields }
            // `comptime` applied in part is `comptime` used as a value: its own rule says so.
            if (com.mezze.language.typechecker.comptime.ComptimeRules.isComptime(registry.resolveEffectHash(effect), ma.member)) com.mezze.language.typechecker.comptime.ComptimeRules.rejectNonCallReference(e.loc)
            throw TypeError("record-fields", "an effect operation called without all its arguments").worded { Faults.operationMissingArguments(effect, ma.member, missing, e.loc) }
        }
        // Each argument against what the operation declares for it, worded as a function's argument is.
        if (given != null) met = argumentsMet(e, p, given)
    }
    // The arguments are passed to the operation as to a function: a callback slot's `<*>` asks a callback that performs.
    if (met) s.into(fn.paramType, arg.ty)
    took(map.values, arg)
    val own = decl.operations.firstOrNull { it.name == ma.member }
    // What the operation asks of its own variables (`comptime: … with Embeddable 'a -> 'a`), this use asks at its types.
    if (own != null && own.abilityConstraints.isNotEmpty()) {
        check(fn.abilityConstraints.size == own.abilityConstraints.size) { "an effect operation's type carries each constraint its declaration writes" }
        for (c in fn.abilityConstraints) abilities.require(c)
    }
    val names = own?.effects?.toSet()?.takeIf { effect in it } ?: setOf(effect)
    val a = ambient ?: outsideAnyFunction()
    for (n in names) { a.names += n; a.log += n; registry.resolveEffectHash(n)?.let { a.hashes[n] = it } }
    if (decl.associatedTypes.isNotEmpty()) {
        val vars = HashSet<TypeVar>()
        collectTypeVariables(written, vars)
        val assoc = HashMap<String, MezzeType>()
        for (name in decl.associatedTypes) {
            val k = name.removePrefix("'")
            val fixed = bound?.get(k)
            if (fixed != null) {
                val kept = (fixed as? VarType)?.variable?.name?.removePrefix("'")
                assoc[k] = if (kept == null) fixed else sharedBy(handler!!.performer.localName, fixed, setOf(kept)).getValue(fixed.variable)
                continue
            }
            val v = vars.firstOrNull { it.name == k || it.name == "'$k" } ?: continue
            assoc[k] = map[v.id] as? MezzeType ?: VarType(v)
        }
        instance(a, EffectInstance(effect, assoc))
    }
    // What a callback handed to the operation performs, the call performs.
    charge(fn.paramType)
    s.drain()
    return DEffectOp(effect, ma.member, arg, own?.returnType, e.loc, fn.returnType)
}

/** Each variable of [t] named in [kept], with the one variable that stands for it under [performer] in the declaration being typed. */
private fun Checker.sharedBy(performer: String, t: MezzeType, kept: Set<String>): Map<TypeVar, MezzeType> {
    val vars = HashSet<TypeVar>()
    collectTypeVariables(t, vars)
    val out = HashMap<TypeVar, MezzeType>()
    for (v in vars) {
        val name = v.name.removePrefix("'")
        // A variable the performer binds a foreign handle to stands for a handle wherever it goes.
        if (name in kept) out[v] = performerVars.getOrPut(performer to name) { s.freshAt(performerVarsLevel).also { if (v.isForeignKinded) s.foreignHandle(it) } }
    }
    return out
}

/** Whether a performer declares `initialize_scope`: its scope is torn down when its `perform` block exits. */
private fun Checker.scoped(performer: String): Boolean {
    val decl = input.module.decls.firstOrNull { it is ParsedPerformerDecl && it.performerName == performer } as? ParsedPerformerDecl
        ?: input.imports?.importedImpls?.get(performer)
    return decl?.operations?.any { it.name == ScopedEffectConstants.INITIALIZE_SCOPE }
        ?: (context.getPerformerTypeInfosByName(performer).firstOrNull()?.isScoped == true)
}

/** A scope hook written with parameters, a result annotation on its function, or a row: it is called with nothing and its effects are read off its body. */
private fun scopeHookShape(op: ParsedPerformerOp): com.mezze.language.typechecker.TypeCheckError = com.mezze.language.typechecker.TypeCheckError(
    "${op.name} takes no parameters and writes no effect row: it runs when a `perform` block is entered or left, with nothing passed to it, " +
        "and what it performs is read off its body.",
    op.loc, code = com.mezze.language.parsedast.diagnostics.ErrorCode.V0506_SCOPED_EFFECT_INIT_FINALIZE_REQUIRED,
    hints = listOf("write it as `${op.name} = {} -> …`; what it needs comes from the performer's own parameters, `impl Effect for Performer { param: Type } where { … }`"),
)

/** A hook the scheduler calls, calling a function whose row is written open: nothing where it runs handles what that function performs. */
private fun hookRowOpen(d: ParsedPerformerDecl, op: ParsedPerformerOp): com.mezze.language.typechecker.TypeCheckError = com.mezze.language.typechecker.TypeCheckError(
    "Hook '${op.name}' of performer '${d.performerName}' calls a function whose effects are left open (`<...>`). The scheduler calls this hook, outside the code " +
        "that installed '${d.performerName}', where nothing handles what that function performs.",
    op.loc, code = com.mezze.language.parsedast.diagnostics.ErrorCode.V0714_OPEN_ROW_NOT_CARRIED,
    hints = listOf("give the function the hook calls a closed row that performs nothing — `{} -> T`"),
)

/** The metadata key an unknown performer's error names it under. */
const val UNKNOWN_PERFORMER = "unknownPerformer"

/** `perform H { params }, … in body`: the body's effects less those the handlers take, plus what the handlers themselves perform. */
internal fun Checker.perform(e: ParsedPerform, env: Checker.Env, expected: MezzeType?): D {
    val toEffect = input.build.performerToEffect
    val handled = LinkedHashSet<String>()
    for (h in e.handlers) {
        val name = h.performer.localName
        val effect = toEffect[name] ?: run {
            // At the name, not the whole block; a performer in scope spelled nearly so is the one meant as like as not.
            val meant = com.mezze.language.typechecker.util.StringDistance.findSimilar(name, toEffect.keys.filter { it != name }.sorted(), 2, maxResults = 1).firstOrNull()
            throw com.mezze.language.typechecker.TypeCheckError(
                message = "Unknown performer '$name'" + (meant?.let { " — did you mean '$it'?" } ?: ": nothing in scope declares it with `impl SomeEffect for $name where { … }`"),
                loc = h.performer.loc, errorType = com.mezze.language.typechecker.ErrorType.UNDEFINED_VARIABLE,
                code = com.mezze.language.parsedast.diagnostics.ErrorCode.V0702_UNDEFINED_VARIABLE,
                // Named, so that a performer a failed `use` would have brought is left to that `use`'s error.
                metadata = mapOf(UNKNOWN_PERFORMER to name),
                hints = if (meant != null) listOf("`$meant` handles `${toEffect[meant]}`; write `perform $meant in …`")
                    else listOf("declare a performer: `impl SomeEffect for $name where { … }`", "or import it from the module that defines it"),
            )
        }
        if (!handled.add(effect)) throw TypeError("handler", "two handlers for effect '$effect'").worded {
            val names = e.handlers.map { it.performer.localName }.filter { toEffect[it] == effect }.joinToString(", ")
            com.mezze.language.typechecker.TypeCheckError(
                message = "Multiple handlers for the same effect '$effect': $names. Each effect can only be handled by one performer.",
                loc = e.loc, errorType = com.mezze.language.typechecker.ErrorType.CONSTRAINT_VIOLATION,
                code = com.mezze.language.parsedast.diagnostics.ErrorCode.V0507_HANDLER_DUPLICATE,
                hints = listOf("keep only one handler for `$effect` in this `perform` block"),
            )
        }
    }
    (e.body as? ParsedPerform)?.let { inner ->
        for (effect in handled) {
            val takes = inner.handlers.any { toEffect[it.performer.localName] == effect }
            val performs = inner.handlers.any { effect in performerAdded[it.performer.localName].orEmpty() }
            if (takes && !performs) throw TypeError("handler", "a handler for '$effect' directly inside another").worded {
                val outerName = e.handlers.first { toEffect[it.performer.localName] == effect }.performer.localName
                val innerName = inner.handlers.first { toEffect[it.performer.localName] == effect }.performer.localName
                Faults.handlerBackToBack(outerName, innerName, effect, e.loc)
            }
        }
    }
    val outer = ambient
    val inner = Checker.Ambient()
    inner.handles = handled; inner.around = outer
    val wasTail = tail
    val around = performing
    ambient = inner; performing = e; tail = false
    val body = try { infer(e.body, env, null) } finally { ambient = outer; performing = around; tail = wasTail }
    s.drain()
    inner.closed = true
    var open = inner.tail
    if (open != null) {
        val rest = s.effects(EffectRow(emptySet(), rowVar = open))
        inner.names += rest.effects; inner.hashes += rest.effectHashes
        for (i in rest.effectInstances) instance(inner, i)
        open = rest.rowVar
    }
    leftBy(inner, handled, outer)
    // A body that evaluates to a function: the handlers travel with it, and what they take its arrow no longer performs.
    val bodyFn = s.prune(body.ty) as? FunctionType
    var captures = false
    var bound: MezzeType? = null
    if (bodyFn != null) {
        for (h in e.handlers) if (scoped(h.performer.localName)) {
            throw TypeError("scoped-escape", "a scoped perform that yields a function")
                .worded { com.mezze.language.typechecker.printing.Faults.scopedHandlerEscapes(h.performer.localName, e.loc) }
        }
        for (h in e.handlers) if (context.getPerformerTypeInfosByName(h.performer.localName).firstOrNull()?.suspensionType != null) {
            refuse(
                "This `perform` yields a function, and '${h.performer.localName}' ends its block with a result of its own when an operation aborts: " +
                    "the function would be called after the `perform` is over, with no '${h.performer.localName}' left to take what it performs.",
                com.mezze.language.parsedast.diagnostics.ErrorCode.V0511_SCOPED_HANDLER_ESCAPES,
                "call the function inside the `perform` block, or return it unhandled and install '${h.performer.localName}' where it is called",
                e.loc,
            )
        }
        val row = bodyFn.effects?.let(s::effects)
        if (row != null && row.allEffectNames.any { it in handled }) {
            captures = true
            // A discharged arrow is written as performed, with its remaining effects by name and the value's own type (no scheme's constraints).
            bound = bodyFn.copy(effects = EffectRow(row.effects - handled, row.effectInstances.filterTo(LinkedHashSet()) { it.name !in handled },
                emptyMap(), row.rowVar, true), abilityConstraints = emptyList())
        }
    }
    val added = LinkedHashSet<String>()
    for (h in e.handlers) added += performerAdded[h.performer.localName].orEmpty()
    // A handler for an effect nothing in the body performs never fires: when the body performs nothing at all that is
    // a fault, beside handlers that do fire a warning. Asked only of a body whose row no call left open while it was
    // typed: what a callback performs is not known there until the call is. A nested `perform` is no exception: what it
    // leaves is known. Nor asked of a body using a declaration found at fault: that fault is the one to report.
    if (bodyFn == null && inner.tail == null && !inner.polymorphic && !com.mezze.language.typechecker.types.bodyContainsNativeCall(e.body) && !usesFaulted(e.body)) {
        val performs = inner.names + inner.instances.keys
        for (h in e.handlers) {
            val effect = toEffect.getValue(h.performer.localName)
            if (effect in performs || effect in added) continue
            if (performs.isEmpty()) throw TypeError("handler", "a handler for '$effect' over a body that performs nothing")
                .worded { com.mezze.language.typechecker.printing.Faults.handlerUnnecessary(h.performer.localName, effect, e.loc) }
            deadHandlers += DeadHandler(h.performer.localName, effect, e.loc)
        }
    }
    val result: MezzeType = bound ?: body.ty
    val params = e.handlers.map { h ->
        val info = context.getPerformerTypeInfosByName(h.performer.localName).firstOrNull()
        val given = h.params
        if (info == null) {
            // A performer that declares no fields takes none.
            if (given != null) { unexpectedParams(h, given); return@map infer(given, env, null) }
            return@map null
        }
        val map = HashMap<Any, Any>()
        val fields = info.performerFields as? RecordType
        val d = if (given != null) {
            if (fields == null) { unexpectedParams(h, given); return@map infer(given, env, null) }
            val want = s.instantiate(fields, true, map)
            // What a callback given for an open slot performs, the performer's operations and hooks perform where they run: here.
            infer(given, env, want).also { s.into(want, it.ty); charge(want) }
        } else {
            if (fields != null && fields.fields.isNotEmpty()) throw TypeError("handler", "performer '${h.performer.localName}' needs its params")
                .worded { Faults.performerNeedsParams(h.performer.localName, fields.fields.keys, e.loc) }
            null
        }
        val assoc = (info.associatedTypes as? RecordType)?.fields
        val bodyInstance = inner.instances.values.firstOrNull { it.name == info.effectName || it.name.endsWith("::" + info.effectName) }
        if (assoc != null && assoc.isNotEmpty() && bodyInstance != null) {
            for ((k, required) in bodyInstance.associatedTypes) {
                val binding = assoc[k] ?: assoc[k.removePrefix("'")] ?: assoc["'$k"] ?: continue
                if (binding is VarType) continue
                meet(s.instantiate(binding, true, map), required) { Site(e.loc, com.mezze.language.typechecker.printing.ErrorMessageBuilder.HANDLER_BINDING_CONTEXT + "${h.performer.localName} $k") }
            }
        }
        val suspension = info.suspensionType
        if (suspension != null) {
            val concrete: Map<String, MezzeType> = when {
                bodyInstance != null && bodyInstance.associatedTypes.isNotEmpty() && assoc != null -> {
                    val m = HashMap<String, MezzeType>()
                    for ((k, t) in bodyInstance.associatedTypes) {
                        val binding = assoc[k] ?: assoc[k.removePrefix("'")] ?: assoc["'$k"]
                        if (binding is VarType) m[binding.variable.name.removePrefix("'")] = t else m[k] = t
                    }
                    m
                }
                assoc != null -> assoc
                else -> emptyMap()
            }
            // What the handler fixes is put in; a variable the declaration writes stays that variable, the rest are this use's.
            val by = untick(concrete)
            val written = annotationVars.values.mapTo(HashSet()) { it.id }
            for (g in abilities.givens) for (a in g.typeArgs) (a as? VarType)?.let { written += it.variable.id }
            val kept = by.filterValues { it is VarType && it.variable.id in written }
            val shape = byName(suspension, by - kept.keys)
            fun shaped(into: HashMap<Any, Any>): MezzeType {
                val vars = HashSet<TypeVar>()
                collectTypeVariables(shape, vars)
                for (v in vars) (kept[v.name.removePrefix("'")] ?: kept[v.name])?.let { fixed ->
                    val had = into[v.id] as? MezzeType
                    if (had == null) into[v.id] = fixed else s.unify(had, fixed)
                }
                return s.instantiate(shape, true, into)
            }
            val resolved = shaped(map)
            s.unify(result, resolved)
            // A value bound in the body that performed the effect takes the associated types the handler fixes.
            if (concrete.isNotEmpty()) for ((type, effects) in inner.bindings) {
                if (info.effectName !in effects) continue
                val like = shaped(HashMap())
                if (s.compatible(type, like)) s.unify(type, like)
            }
        }
        d
    }
    s.drain()
    val left = LinkedHashSet<String>()
    for (n in inner.names) if (n !in handled) left += n
    for (n in added) if (n !in handled) left += n
    val instances = inner.instances.values.filter { it.name !in handled }
    if (outer == null) {
        // No function is around to take what is left: only the module's own expression may perform, and only what its handlers take.
        if (!inExpression || left.isNotEmpty() || instances.isNotEmpty() || open != null) outsideAnyFunction()
    } else {
        for (n in left) { outer.names += n; outer.log += n; (inner.hashes[n] ?: registry.resolveEffectHash(n))?.let { outer.hashes[n] = it } }
        for (i in instances) instance(outer, i)
        outer.performed = true
        if (open != null) include(EffectRow(emptySet(), rowVar = open))
    }
    for (h in e.handlers) performSites += Triple(h.performer.localName, result, e.loc)
    return DPerform(e, params, body, captures, e.loc, result)
}

/** A performer's operations, each typed against the effect's declaration of it under the performer's `having` bindings. */
internal fun Checker.performer(d: ParsedPerformerDecl) {
    val q = d.effect.qualifier
    val effect = (q?.let { registry.effectDeclarations["${it.segments.last()}::${d.effect.localName}"] })
        ?: registry.effectDeclarations[d.effect.localName]
        ?: throw Faults.effectNotDefined(q?.let { "${it.segments.last()}::${d.effect.localName}" } ?: d.effect.localName, d.effect.localName, d.loc)
    // Every associated type the effect declares is bound by the performer, and no other: asked before any operation is typed against them.
    com.mezze.language.typechecker.validation.EffectValidator(context).validateEffectImpl(d, effect)
        .filter { it.code == com.mezze.language.parsedast.diagnostics.ErrorCode.V0413_MISSING_ASSOCIATED_TYPE_BINDING || it.code == com.mezze.language.parsedast.diagnostics.ErrorCode.V0414_EXTRA_ASSOCIATED_TYPE_BINDING }
        .let { faults ->
            if (faults.isNotEmpty()) throw faults.map { com.mezze.language.typechecker.TypeCheckError(it.message(), it.location() ?: d.loc, code = it.code, hints = it.hints, fixHints = it.fixHints, labels = it.labels) }
                .let { all -> com.mezze.language.typechecker.TypeCheckError(all[0].message, all[0].loc, code = all[0].code, hints = all[0].hints, fixHints = all[0].fixHints, additional = all.drop(1), labels = all[0].labels) }
        }
    var initialize: ParsedPerformerOp? = null
    var finalize: ParsedPerformerOp? = null
    for (op in d.operations) {
        when {
            op.name == ScopedEffectConstants.INITIALIZE_SCOPE -> initialize = op
            op.name == ScopedEffectConstants.FINALIZE_SCOPE -> finalize = op
            ScopedEffectConstants.isScopeHook(op.name) -> Unit
        }
    }
    if ((initialize == null) != (finalize == null)) throw Faults.scopeHookAlone(initialize, finalize)
    // A hook's written result is looked at for its shape alone: a record, and for `finalize_scope` the empty one.
    initialize?.returnType?.let { r ->
        if (r !is ParsedRecordType) throw com.mezze.language.typechecker.TypeCheckError(
            "initialize_scope must return a record type like { field1 = value1, ... }. " +
                "The returned record becomes the 'scope' variable available in operations.",
            initialize.loc, code = com.mezze.language.parsedast.diagnostics.ErrorCode.T0201_TYPE_MISMATCH,
        )
    }
    if (initialize != null) finalize?.returnType?.let { r ->
        if (r !is ParsedRecordType || r.entries.isNotEmpty()) throw com.mezze.language.typechecker.TypeCheckError(
            "finalize_scope must return {} (unit). " +
                "It's for cleanup side effects only, not for returning values.",
            finalize.loc, code = com.mezze.language.parsedast.diagnostics.ErrorCode.T0201_TYPE_MISMATCH,
        )
    }
    for (hook in listOfNotNull(initialize, finalize)) {
        val p = hook.paramType
        if ((p != null && !(p is ParsedRecordType && p.entries.isEmpty() && !p.isOpen)) || hook.effects != null) throw scopeHookShape(hook)
    }
    annotationVars = HashMap()
    enclosingFn = null
    abilities.givens = emptyList()
    unused = ArrayList()
    ambient = null
    val assoc = d.associatedTypeBindings.entries.associate { (k, a) -> k.removePrefix("'") to convert(a) }
    val scope = LinkedHashMap<String, Checker.Local>()
    for (p in d.params) scope[p.name] = Checker.Local(convert(p.type), false)
    val payload = s.fresh()
    abortPayloads[d.performerName] = payload
    val added = LinkedHashSet(performerAdded[d.performerName].orEmpty())
    // A scope hook's body is typed for what it makes and performs; `initialize_scope`'s value is `scope` to every operation and to `finalize_scope`.
    fun hook(op: ParsedPerformerOp, names: Map<String, Checker.Local>): MezzeType? {
        val lam = op.implementation as? ParsedLambda ?: return null
        val none = when (val p = lam.params) {
            is ParsedLambdaParams.Untyped -> p.names.isEmpty() && !p.isOpen
            is ParsedLambdaParams.Typed -> p.fields.isEmpty()
        }
        if (!none || lam.returnType != null || lam.abilityConstraints.isNotEmpty()) throw scopeHookShape(op)
        diag?.operation(d, op)
        com.mezze.language.typechecker.validation.HandlerTailPositionValidator.validateHook(lam.body, op.name, "impl '${d.performerName}'")
        declaration()
        val mine = Checker.Ambient()
        val kept = unused
        ambient = mine; tail = false; unused = ArrayList()
        val body = try { infer(lam.body, empty.with(names), null) } finally { ambient = null; unused = kept }
        s.drain()
        mine.closed = true
        // A row the hook leaves open is that of a callback the performer is given: each `perform` that installs it performs what its callback does.
        for (n in mine.names + mine.instances.keys) if (n != d.effect.localName) added += n
        mine.tail?.let { t -> for (n in s.effects(EffectRow(emptySet(), rowVar = t)).allEffectNames) if (n != d.effect.localName) added += n }
        // What the hook writes of its result is what its body gives: worded here, the hook's own fault.
        op.returnType?.let { written ->
            val want = convert(written)
            try { s.unify(body.ty, want) } catch (x: TypeError) {
                throw com.mezze.language.typechecker.TypeCheckError(
                    "`${op.name}` in impl '${d.performerName}' is written to return ${com.mezze.language.ast.prettyPrintType(want)}, " +
                        "but its body returns ${com.mezze.language.ast.prettyPrintType(s.resolve(body.ty))}.",
                    op.loc, code = com.mezze.language.parsedast.diagnostics.ErrorCode.T0201_TYPE_MISMATCH,
                )
            }
        }
        return body.ty
    }
    val scopeType = initialize?.let { hook(it, scope) }
    if (scopeType != null) scope[ScopedEffectConstants.SCOPE] = Checker.Local(scopeType, false)
    finalize?.let { hook(it, scope) }
    for (op in d.operations) when (op.name) {
        // The scheduler's selector: one of the runnable tasks, chosen while the perform body is parked.
        ScopedEffectConstants.DRIVE -> {
            val lam = op.implementation as? ParsedLambda ?: throw com.mezze.language.typechecker.TypeCheckError(
                "`drive` in impl '${d.performerName}' must be a function `{ runnable } -> …` that " +
                    "returns one of the runnable tasks (`runnable.first {}`, `.last {}`, `.at { i }`).",
                op.loc, code = com.mezze.language.parsedast.diagnostics.ErrorCode.T0201_TYPE_MISMATCH,
            )
            val runQueue = EffectHandlerBindings.stdlibType("RunQueue")
            val task = EffectHandlerBindings.stdlibType("Task")
            if (runQueue == null || task == null) throw com.mezze.language.typechecker.TypeCheckError(
                "`drive` needs the task machine's handle types `RunQueue` and `Task` from " +
                    "`std::effects::async`, which this build did not load.",
                op.loc, code = com.mezze.language.parsedast.diagnostics.ErrorCode.T0213_UNKNOWN_TYPE,
            )
            schedulerHook(d, op, lam, RecordType(mapOf(ScopedEffectConstants.DRIVE_RUNNABLE to runQueue)), task, scope, null)
        }
        // How the perform body runs: `run_body = { body } -> …` is handed the body as `{} -> 'a` and gives back what it
        // returns. The body's effects pass through the hook's row; anything else the hook performs, the perform site handles.
        ScopedEffectConstants.RUN -> {
            val lam = op.implementation as? ParsedLambda ?: throw com.mezze.language.typechecker.TypeCheckError(
                "`run_body` in impl '${d.performerName}' must be a function `{ body } -> …` that runs the perform's body " +
                    "(`body {}`, or a native that calls it) and returns what it returns.",
                op.loc, code = com.mezze.language.parsedast.diagnostics.ErrorCode.T0201_TYPE_MISMATCH,
            )
            // RIGID: the hook knows nothing of the body's value, so the only way to give one back is to run the body.
            val result = VarType(TypeVar("'body_result", 0, 0))
            val body = FunctionType(RecordType(emptyMap()), result, EffectRow(emptySet(), rowVar = s.freshRow(Store.EFFECT)))
            schedulerHook(d, op, lam, RecordType(mapOf(ScopedEffectConstants.RUN_BODY to body)), result, scope, added)
        }
        // The stall report: after how long, and what to do with the tasks still waiting. What the report performs the perform site handles.
        ScopedEffectConstants.STALL_AFTER_HOOK -> {
            val lam = op.implementation as? ParsedLambda ?: throw com.mezze.language.typechecker.TypeCheckError(
                "`stall_after` in impl '${d.performerName}' must be a function `{} -> Duration`.",
                op.loc, code = com.mezze.language.parsedast.diagnostics.ErrorCode.T0201_TYPE_MISMATCH,
            )
            val duration = EffectHandlerBindings.stdlibType("Duration") ?: throw com.mezze.language.typechecker.TypeCheckError(
                "`stall_after` needs `Duration` from `std::datetime`, which this module cannot see — import it.",
                op.loc, code = com.mezze.language.parsedast.diagnostics.ErrorCode.T0213_UNKNOWN_TYPE,
            )
            schedulerHook(d, op, lam, RecordType(emptyMap()), duration, scope, null)
        }
        ScopedEffectConstants.ON_STALL -> {
            val lam = op.implementation as? ParsedLambda ?: throw com.mezze.language.typechecker.TypeCheckError(
                "`on_stall` in impl '${d.performerName}' must be a function `{ waiting } -> {}`.",
                op.loc, code = com.mezze.language.parsedast.diagnostics.ErrorCode.T0201_TYPE_MISMATCH,
            )
            val entry = RecordType(mapOf(ScopedEffectConstants.STALL_TASK_ID to IntType as MezzeType, ScopedEffectConstants.STALL_TASK_ON to StringType))
            val waiting = com.mezze.language.typechecker.util.WellKnownTypeApp.of("Seq", listOf(entry))
            schedulerHook(d, op, lam, RecordType(mapOf(ScopedEffectConstants.STALL_WAITING to waiting)), RecordType(emptyMap()), scope, added)
        }
    }
    for (op in d.operations) {
        if (ScopedEffectConstants.isScopeHook(op.name)) continue
        // A scope nothing has said the type of is each operation's own to decide: each operation is typed alone.
        if (scopeType != null && s.isUnbound(s.prune(scopeType))) scope[ScopedEffectConstants.SCOPE] = Checker.Local(s.fresh(), false)
        val declared = effect.operations.firstOrNull { it.name == op.name } ?: continue
        val lam = op.implementation as? ParsedLambda ?: refuse(
            "Operation '${op.name}' of performer '${d.performerName}' must be written as a function: it ends by resuming or aborting the code that performed it.",
            com.mezze.language.parsedast.diagnostics.ErrorCode.V0415_IMPL_OP_MUST_BE_LAMBDA,
            "write it as `${op.name} = { … } -> cont.resume { val = … }`, calling the function you have inside it",
            op.implementation.loc,
        )
        diag?.operation(d, op)
        com.mezze.language.typechecker.validation.HandlerTailPositionValidator.validate(lam.body, op.name, "impl '${d.performerName}'")
        val cache = HashMap<String, TypeVar>()
        val param0 = byName(TypeAnnotationConverter.convertWith(declared.paramType, config, cache), assoc)
        val ret0 = byName(TypeAnnotationConverter.convertWith(declared.returnType, config, cache), assoc)
        // A variable the operation's declaration writes for itself — no associated type of the effect — is whatever the implementation makes it.
        val free = HashMap<TypeVar, MezzeType>()
        for (v in cache.values) if (v.name.removePrefix("'") !in assoc && effect.associatedTypes.none { it.removePrefix("'") == v.name.removePrefix("'") }) free[v] = s.fresh()
        val param = if (free.isEmpty()) param0 else substituteTypeVars(param0, free)
        val ret = if (free.isEmpty()) ret0 else substituteTypeVars(ret0, free)
        val cont = (EffectHandlerBindings.extendWithCont(context, ret, payload)
            .lookup(BindingKey.unqualified(ScopedEffectConstants.CONT)) as TypingContext.LookupResult.Found).binding
        val handle = (cont as TypingContext.Binding.Monomorphic).type as RecordType
        // `abort` returns whatever its position needs: a variable of this operation's.
        val contType = RecordType(handle.fields.mapValues { (k, t) ->
            if (k == ScopedEffectConstants.CONT_ABORT && t is FunctionType) t.copy(returnType = s.fresh()) else t
        })
        val env = empty.with(scope + (ScopedEffectConstants.CONT to Checker.Local(contType, false)))
        // A written signature is the declaration's, said again; `{}` alone is a placeholder.
        fun placeholder(a: ParsedTypeAnnotation) = a is ParsedRecordType && a.entries.isEmpty() && !a.isOpen
        // The operation takes the parameters its declaration names, by those names.
        (s.prune(param) as? RecordType)?.fields?.keys?.let { names ->
            val bound = when (val ps = lam.params) {
                is ParsedLambdaParams.Untyped -> if (ps.isOpen) null else ps.names
                is ParsedLambdaParams.Typed -> ps.fields.map { it.name }
            }
            if (bound != null && bound.toSet() != names) throw Faults.performerOpParams(d.performerName, op.name, d.effect.localName, names, bound.toSet(), op.implementation.loc)
        }
        op.paramType?.takeIf { !placeholder(it) }?.let {
            val mine = convert(it)
            Faults.performerOpConstructors(d.performerName, op.name, d.effect.localName, s.resolve(mine), s.resolve(param), "parameter type", op.implementation.loc)?.let { e -> throw e }
            val (shownMine, shownTheirs) = prettyPrintType(diag?.shown(mine) ?: s.resolve(mine)) to prettyPrintType(diag?.shown(param) ?: s.resolve(param))
            try { s.unify(mine, param) } catch (x: TypeError) { throw Faults.performerOpSignature(d.performerName, op.name, d.effect.localName, shownTheirs, shownMine, false, op.implementation.loc) }
        }
        op.returnType?.takeIf { !placeholder(it) }?.let {
            val mine = convert(it)
            Faults.performerOpConstructors(d.performerName, op.name, d.effect.localName, s.resolve(mine), s.resolve(ret), "return type", op.implementation.loc)?.let { e -> throw e }
            val (shownMine, shownTheirs) = prettyPrintType(diag?.shown(mine) ?: s.resolve(mine)) to prettyPrintType(diag?.shown(ret) ?: s.resolve(ret))
            try { s.unify(mine, ret) } catch (x: TypeError) { throw Faults.performerOpSignature(d.performerName, op.name, d.effect.localName, shownTheirs, shownMine, true, op.implementation.loc) }
        }
        if (op.effects?.effects?.contains(d.effect.localName) == true) throw Faults.performerRequiresOwnEffect(d.performerName, op.name, d.effect.localName, op.implementation.loc)
        val opened = abilities.open.size
        declaration()
        val draft = lambda(lam, env, FunctionType(param, ret))
        val fn = s.prune(draft.ty) as FunctionType
        s.recording = false
        try { s.unify(fn.paramType, param); meet(fn.returnType, ret) { Site(op.loc, null) } } finally { s.recording = true }
        s.drain()
        val row = fn.effects?.let(s::effects)
        // The operation's own variable stays a variable. One its result writes is the site's to choose (`throw: … -> 'a`): a body
        // that resumes with a type of its own (`throw = { error } -> error`) hands that type back where every site expects
        // its own — refused. A type still open (`Some { val }`, a group still being made) works for every site.
        val returns = HashSet<TypeVar>().also { collectTypeVariables(ret0, it) }
        // What the body asks of a variable each site chooses, and of nothing else, is asked of no type here: the value a site passes answers it.
        val sites = free.values.mapNotNullTo(HashSet()) { (s.prune(it) as? VarType)?.takeIf(s::isUnbound)?.variable?.id }
        if (sites.isNotEmpty() && abilities.open.size > opened) {
            for (o in abilities.open.subList(opened, abilities.open.size).toList()) {
                if (!o.resolved && o.assoc.isEmpty() && o.args.all { val p = s.prune(it); p is VarType && p.variable.id in sites }) abilities.done(o)
            }
        }
        for ((v, copy) in free) {
            val made = s.prune(copy)
            if (made is VarType) {
                if (s.isUnbound(made)) { s.recording = false; try { s.unify(made, VarType(v)) } finally { s.recording = true } }
                continue
            }
            val pinned = s.resolve(made)
            if (v in returns && pinned.isGround) {
                val shown = com.mezze.language.ast.prettyPrintType(pinned)
                val label = "impl '${d.performerName}'"
                // Worded where it is found: the operation's own fault.
                throw com.mezze.language.typechecker.TypeCheckError(
                    "Operation '${op.name}' in $label is declared to return ${v.name}, but the body resumes with $shown. " +
                        "That type is the call site's to choose, so the body has to work for every site.\n" +
                        "To make $shown the result of the `perform` block instead of a value handed back where the effect was " +
                        "performed, return `cont.abort { val = … }`.",
                    op.loc,
                    code = com.mezze.language.parsedast.diagnostics.ErrorCode.T0210_ANNOTATION_VS_BODY_MISMATCH,
                    hints = listOf("return `cont.abort { val = … }` to end the `perform` block with that value, or declare the op as returning $shown if it always does"),
                )
            }
        }
        abilities.settle(); s.drain()
        // In a ring with the functions that install it, what the body leaves open those functions' bodies may settle: asked once they are typed.
        if (inRing) { for (i in opened until abilities.open.size) abilities.open[i].inRing = true } else leftOpen(opened)
        if (row != null) for (n in row.allEffectNames) if (n != d.effect.localName) added += n
        declared()
        opDrafts[op.implementation] = draft
        opKinds[op.implementation] = OpKind.PERFORMER
    }
    performerAdded[d.performerName] = added
}

/**
 * One of a performer's scheduler hooks — `drive`, `stall_after`, `on_stall` — typed as a function from [param] to [ret].
 * No operation of the effect: the task machine calls it. What it performs goes to [added], where the perform site handles it.
 */
private fun Checker.schedulerHook(
    d: ParsedPerformerDecl, op: ParsedPerformerOp, lam: ParsedLambda, param: RecordType, ret: MezzeType,
    scope: Map<String, Checker.Local>, added: MutableSet<String>?,
) {
    diag?.operation(d, op)
    val names = when (val p = lam.params) {
        is ParsedLambdaParams.Untyped -> p.names
        is ParsedLambdaParams.Typed -> p.fields.map { it.name }
    }
    // The hook may leave what it is passed unnamed; a name it is not passed is a value of its own.
    val taken = RecordType(names.associateWith { param.fields[it] ?: s.fresh() })
    val opened = abilities.open.size
    declaration()
    val draft = lambda(lam, empty.with(scope), FunctionType(taken, ret))
    val fn = s.prune(draft.ty) as FunctionType
    s.recording = false
    try { s.unify(fn.paramType, taken); meet(fn.returnType, ret) { Site(op.loc, null) } } finally { s.recording = true }
    s.drain()
    val row = fn.effects?.let(s::effects)
    if (row != null) {
        if (row.rowVar != null && added == null) throw hookRowOpen(d, op)
        val performs = row.allEffectNames.filter { it != d.effect.localName }
        if (performs.isNotEmpty() && added == null) refuse(
            "Hook '${op.name}' of performer '${d.performerName}' performs ${performs.sorted().joinToString(", ")}: it is called by the scheduler, outside the code " +
                "that installed the performer, where nothing handles ${if (performs.size == 1) "that effect" else "those effects"}.",
            com.mezze.language.parsedast.diagnostics.ErrorCode.V0501_EFFECT_NOT_HANDLED,
            "handle ${if (performs.size == 1) "it" else "them"} inside the hook with `perform … in`",
            op.loc,
        )
        added?.addAll(performs)
    }
    abilities.settle(); s.drain()
    leftOpen(opened)
    declared()
    opDrafts[op.implementation] = draft
    opKinds[op.implementation] = OpKind.PERFORMER
}

/** [given] handed to the performer of [h], which declares no fields: each field written is one it does not take. */
private fun unexpectedParams(h: ParsedPerformHandler, given: ParsedExpr) {
    val names = (given as? ParsedRecordLit)?.entries?.mapNotNull { (it as? ParsedRecordEntry.Field)?.name }
    if (given is ParsedRecordLit && given.entries.isEmpty()) return
    val what = if (names.isNullOrEmpty()) "parameters" else names.joinToString(", ") { "`$it`" }
    throw com.mezze.language.typechecker.TypeCheckError(
        "Performer '${h.performer.localName}' declares no parameters, but this `perform` passes $what. " +
            "Write `perform ${h.performer.localName} in …`, or declare the fields on the impl.",
        given.loc, code = com.mezze.language.parsedast.diagnostics.ErrorCode.T0201_TYPE_MISMATCH,
    )
}
