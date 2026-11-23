package com.mezze.language.typechecker.core

import com.mezze.language.ast.Keywords
import com.mezze.language.ast.MezzeType
import com.mezze.language.ast.MezzeType.*
import com.mezze.language.ast.TypeVar
import com.mezze.language.parsedast.*
import com.mezze.language.typechecker.WellKnownHashConstants
import com.mezze.language.typechecker.solving.substituteTypeVars
import com.mezze.language.typedast.Hash

/** An impl's operations: an ability's against that ability's declaration of each, an inherent one's against its own parameters. */
internal fun Checker.impl(d: ParsedImplAbilityDecl) {
    enclosingFn = null
    unused = ArrayList()
    ambient = null
    when (val target = d.target) {
        is ParsedImplTarget.Inherent -> inherentImpl(d)
        is ParsedImplTarget.Named -> abilityImpl(d, target)
    }
    abilities.givens = emptyList()
    abilities.strict = false
}

/**
 * Whether the current core leaves part of an inherent operation's type undecided: it does not carry what a
 * constructor or a branch says into the operation's type, so a constructed variant stays a variable there —
 * and so does a parameter nothing annotates, unless the operation hands it as it is to a function whose
 * type the current core has by then.
 */
private fun Checker.loose(op: ParsedImplOp, lam: ParsedLambda): Boolean {
    val untyped = when (val p = lam.params) {
        is ParsedLambdaParams.Untyped -> if (op.paramType != null) emptyList() else p.names.filter { it != Keywords.IT }
        is ParsedLambdaParams.Typed -> p.fields.filter { (it.type as? ParsedNamedType)?.name == "'" + it.name }.map { it.name }
    }
    fun constructs(e: ParsedExpr): Boolean =
        e is ParsedVariantConstruct || (if (e is ParsedMacroCall) constructs(e.compiled()) else e.children().any { constructs(it) })
    if (constructs(lam.body)) return true
    if (untyped.isEmpty()) return false
    val params = when (val p = lam.params) {
        is ParsedLambdaParams.Untyped -> p.names
        is ParsedLambdaParams.Typed -> p.fields.map { it.name }
    }
    val handed = HashSet<String>()
    fun walk(e: ParsedExpr) {
        if (e is ParsedFunctionCall) {
            val f = e.function
            val args = e.arguments
            if (f is ParsedIdentifier && args is ParsedRecordLit && f.localName !in params && typedByThen(f)) for (en in args.entries) if (en is ParsedRecordEntry.Field) {
                val v = en.value
                if (v == null) handed += en.name else if (v is ParsedIdentifier && v.qualifier == null) handed += v.localName
            }
        }
        if (e is ParsedMacroCall) walk(e.compiled()) else for (c in e.children()) walk(c)
    }
    walk(lam.body)
    return untyped.any { it !in handed }
}

/** Whether the current core has [f]'s type when it types an operation at [Checker.currentAt]: an import, a native, or a declaration annotated or written before it. */
private fun Checker.typedByThen(f: ParsedIdentifier): Boolean {
    if (f.qualifier != null) return true
    val name = f.localName
    tops[name]?.let { t -> return t.decl.typeAnnotation != null || (declAt[t.decl] ?: Int.MAX_VALUE) < currentAt }
    if (name.startsWith(com.mezze.language.ast.MagicParams.NATIVE_PREFIX)) return true
    return context.lookup(com.mezze.language.ast.BindingKey.unqualified(name)) is com.mezze.language.typechecker.context.TypingContext.LookupResult.Found
}

/** The constraints an operation writes after `with`, over the impl's variables. */
private fun Checker.written(op: ParsedImplOp): List<FunctionAbilityConstraint> {
    if (op.abilityConstraints.isEmpty()) return emptyList()
    val unit = ParsedRecordType(emptyList(), false, op.loc)
    val fn = convert(ParsedFunctionType(unit, unit, null, op.abilityConstraints, op.loc)) as FunctionType
    for (c in fn.abilityConstraints) {
        if (WellKnownHashConstants.isCodecAbility(c.abilityHash)) throw Unsupported("an impl operation with a codec constraint")
    }
    return fn.abilityConstraints
}

private fun Checker.abilityImpl(d: ParsedImplAbilityDecl, target: ParsedImplTarget.Named) {
    val name = target.ability.localName
    val decl = registry.lookupAbility(name) ?: input.imports?.importedAbilities?.get(name)
        ?: throw TypeError("ability", "ability '$name' is not defined")
    if (WellKnownHashConstants.isCodecAbility(decl.identity)) throw Unsupported("an impl of a codec ability")
    val a = abilities.of(decl)
    annotationVars = HashMap()
    val args = d.allTypeArgs.map { convert(it) }
    if (!d.derived) coherent(d, decl, args.lastOrNull())
    if (args.size != a.params.size) throw TypeError("impl-arity", "an impl whose arguments do not fill its ability's parameters")
    val map = HashMap<TypeVar, MezzeType>()
    for (i in args.indices) map[a.params[i]] = args[i]
    val bound = d.associatedTypeBindings.entries.associate { (k, t) -> k.removePrefix("'") to convert(t) }
    for ((n, v) in a.assoc) map[v] = bound[n] ?: throw TypeError("impl-assoc", "an impl that does not bind '$n'")
    for (op in d.operations) {
        val declared = decl.operations.firstOrNull { it.name == op.name } ?: continue
        if (op.paramType != null || op.returnType != null) checkSignature(op)
        val sig = a.ops[op.name] ?: throw Unsupported("an impl of an operation with effects or constraints of its own")
        val lam = op.implementation as? ParsedLambda ?: throw TypeError("impl-op", "an impl operation that is not a function")
        val expected = substituteTypeVars(sig, map) as FunctionType
        abilities.givens = written(op)
        abilities.strict = true
        abilities.used.clear()
        val opened = abilities.open.size
        val names = when (val p = lam.params) {
            is ParsedLambdaParams.Untyped -> p.names
            is ParsedLambdaParams.Typed -> p.fields.map { it.name }
        }
        val fields = (expected.paramType as? RecordType)?.fields ?: throw Unsupported("an operation whose parameters are not a record")
        for (n in names) if (n !in fields) {
            // The current core lets an operation name the receiver its ability leaves unsaid, and types it loosely.
            if (n == Keywords.IT) throw Unsupported("an impl operation that names a receiver its ability leaves unsaid")
            throw TypeError("impl-op", "an impl operation binds '$n', which its ability does not declare")
        }
        // The operation may leave parameters it does not use unbound.
        val taken = RecordType(names.associateWith { fields.getValue(it) })
        s.level++
        val draft = try { lambda(lam, empty, FunctionType(taken, expected.returnType)) } finally { s.level-- }
        val fn = s.prune(draft.ty) as FunctionType
        s.recording = false
        try { s.unify(fn.paramType, taken); s.unify(fn.returnType, expected.returnType) } finally { s.recording = true }
        s.drain()
        val row = fn.effects?.let(s::effects)
        if (row != null && (row.allEffectNames.isNotEmpty() || row.rowVar != null) && declared.effects == null) {
            throw TypeError("impl-effects", "an impl operation performs effects its ability does not declare")
        }
        if (abilities.open.size > opened) throw Unsupported("an impl operation with an ability use its body leaves open")
        val hash = d.contentHash
        if (abilities.used.isNotEmpty() && d.forallVars.isNotEmpty() && hash != null) {
            val forall = d.forallVars.mapTo(HashSet()) { it.removePrefix("'") }
            val again = abilities.used.filter { it.second.removePrefix("'") in forall }.map { (ability, v, at) ->
                val loc = at ?: op.loc
                ParsedFnAbilityConstraint(ability, listOf(ParsedNamedType("'${v.removePrefix("'")}", loc)), loc = loc)
            }
            if (again.isNotEmpty()) usedRequirements.getOrPut(hash) { HashMap() }[op.name] = again
        }
        opDrafts[op.implementation] = draft
        opKinds[op.implementation] = OpKind.ABILITY
    }
}

/** An operation's own written signature is checked by the validator that follows inference; a variable in it is the impl's. */
private fun Checker.checkSignature(op: ParsedImplOp) {
    op.paramType?.let { convert(it) }
    op.returnType?.let { convert(it) }
}

private fun Checker.inherentImpl(d: ParsedImplAbilityDecl) {
    val hash = d.contentHash ?: throw Unsupported("an inherent impl with no identity")
    val own = localMethods.getOrPut(hash) { HashMap() }
    for (op in d.operations) {
        val lam = op.implementation as? ParsedLambda ?: continue
        if (op.abilityConstraints.isNotEmpty()) throw Unsupported("an inherent operation with constraints")
        if (loose(op, lam)) throw Unsupported("an inherent operation the current core leaves partly untyped")
        val opened = abilities.open.size
        annotationVars = HashMap()
        val forward = ArrayList<Pair<TypeVar, MezzeType>>()
        earlyUses = forward
        val target = d.targetTypes.firstOrNull()?.let { convert(it) } ?: s.fresh()
        abilities.givens = written(op)
        abilities.strict = true
        val declared = (op.paramType?.let { convert(it) } as? RecordType)?.fields
        val names = when (val p = lam.params) {
            is ParsedLambdaParams.Untyped -> p.names
            is ParsedLambdaParams.Typed -> p.fields.map { it.name }
        }
        if (op.paramType != null && declared == null) throw Unsupported("an inherent operation whose written parameters are not a record")
        s.level++
        val draft = try {
            val fields = LinkedHashMap<String, MezzeType>()
            if (lam.params is ParsedLambdaParams.Untyped) for (n in names) {
                fields[n] = declared?.get(n) ?: if (declared == null && n == Keywords.IT) target else s.fresh()
            }
            lambda(lam, empty, if (fields.isEmpty() && lam.params is ParsedLambdaParams.Typed) null else FunctionType(RecordType(fields), s.fresh()))
        } finally { s.level--; earlyUses = null }
        if (forward.isNotEmpty()) earlyUsesOf[op.implementation] = forward
        val fn = s.prune(draft.ty) as FunctionType
        op.returnType?.let { s.unify(fn.returnType, convert(it)) }
        s.drain()
        val row = fn.effects?.let(s::effects)
                if (abilities.open.size > opened) throw Unsupported("an inherent operation with an ability use its body leaves open")
        // The row as the current core writes an inherent operation's: names only, and closed — what a callback adds is the call's.
        val type = if (row == null) fn else if (row.rowVar != null && row.allEffectNames.isEmpty()) fn.copy(effects = null)
            else fn.copy(effects = row.copy(performed = false, effectHashes = emptyMap(), rowVar = null))
        // A use met before this body gave the method a type of its own: the body's is that type.
        (own[op.name] as? FunctionType)?.let { early -> s.unify(early.paramType, type.paramType); s.unify(early.returnType, type.returnType); s.drain() }
        typedMethods += Hash.computeOpHash(hash, op.name)
        own[op.name] = type
        inherentTypes["_inherent_${d.loc}_${op.name}"] = op.implementation to type
        opDrafts[op.implementation] = draft
        opKinds[op.implementation] = OpKind.INHERENT
    }
}

private fun declaredName(t: MezzeType): String? = com.mezze.language.ast.PrimitiveTypes.toName(t)
    ?: (((t as? RecordType)?.identity ?: (t as? VariantType)?.identity ?: (t as? TypeApplication)?.identity)
        as? com.mezze.language.ast.TypeIdentity.Declared)?.displayName

/** A written impl of an ability the compiler derives for its receiver is a second instance: the program is at fault. */
private fun Checker.coherent(d: ParsedImplAbilityDecl, ability: ParsedAbilityDecl, receiver: MezzeType?) {
    if (receiver == null || d.targetTypes.isEmpty()) return
    val hash = ability.identity
    val generated = WellKnownHashConstants.isEq(hash) || WellKnownHashConstants.isHash(hash)
    if (com.mezze.language.ast.PrimitiveTypes.isPrimitiveType(receiver) && !generated) return
    declaredName(receiver) ?: return
    // A written Hash stands or falls with the Eq it pairs with.
    val asked = if (WellKnownHashConstants.isHash(hash)) registry.lookupAbility("Eq") ?: input.imports?.importedAbilities?.get("Eq") else ability
    asked ?: return
    if (com.mezze.language.typechecker.solving.AbilityChecker(context, registry).canDeriveAbility(asked.name, receiver, asked.identity)) {
        throw TypeError("overlap", "a written impl of an ability the compiler derives for its receiver")
    }
}

/** A written Eq with no written Hash for the same target: the program is at fault. */
internal fun Checker.eqHashPaired(decls: List<ParsedDecl>) {
    val one = VarType(TypeVar.freshWithName("'t"))
    fun key(d: ParsedImplAbilityDecl): List<MezzeType> = d.targetTypes.map { ann ->
        val t = com.mezze.language.typechecker.util.TypeAnnotationConverter.convertWith(ann, config)
        val vars = HashSet<TypeVar>()
        com.mezze.language.ast.collectTypeVariables(t, vars)
        if (vars.isEmpty()) t else substituteTypeVars(t, vars.associateWith { one })
    }
    val eq = ArrayList<List<MezzeType>>()
    val hashed = HashSet<List<MezzeType>>()
    for (d in decls) {
        if (d !is ParsedImplAbilityDecl || d.isInherent || d.derived) continue
        val h = registry.resolveAbilityHash((d.target as ParsedImplTarget.Named).ability.localName)
        if (WellKnownHashConstants.isEq(h)) eq += key(d) else if (WellKnownHashConstants.isHash(h)) hashed += key(d)
    }
    if (eq.any { it !in hashed }) throw TypeError("eq-hash", "a written Eq with no written Hash for the same type")
}
