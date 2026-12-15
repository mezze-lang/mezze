package com.mezze.language.typechecker.core

import com.mezze.language.typechecker.printing.Faults
import com.mezze.language.ast.Keywords
import com.mezze.language.ast.MezzeType
import com.mezze.language.ast.MezzeType.*
import com.mezze.language.ast.TypeVar
import com.mezze.language.ast.holdsTypeVar
import com.mezze.language.parsedast.*
import com.mezze.language.typechecker.WellKnownHashConstants
import com.mezze.language.typechecker.types.substituteTypeVars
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
    abilities.implVars = emptySet()
}

/** The constraints an operation writes after `with`, over the impl's variables. */
private fun Checker.written(op: ParsedImplOp): List<FunctionAbilityConstraint> {
    if (op.abilityConstraints.isEmpty()) return emptyList()
    val unit = ParsedRecordType(emptyList(), false, op.loc)
    val fn = convert(ParsedFunctionType(unit, unit, null, op.abilityConstraints, op.loc)) as FunctionType
    return fn.abilityConstraints
}

private fun Checker.abilityImpl(d: ParsedImplAbilityDecl, target: ParsedImplTarget.Named) {
    val name = target.ability.localName
    val decl = registry.lookupAbility(name) ?: input.imports?.importedAbilities?.get(name)
        // A generated impl is of an ability every module has, imported by name or not.
        ?: (if (d.derived) com.mezze.language.typechecker.abilities.BuiltInAbilities.getRawAbilityDeclarations()[name] else null)
        ?: throw Faults.abilityNotDefined(target.ability.qualifier?.let { "${it.segments.joinToString("::")}::$name" } ?: name, d.loc)
    val a = abilities.of(decl)
    annotationVars = HashMap()
    val args = d.allTypeArgs.map { convert(it) }
    if (!d.derived) coherent(d, decl, args.lastOrNull(), name)
    if (args.size != a.params.size) throw TypeError("impl-arity", "an impl whose arguments do not fill its ability's parameters")
    val map = HashMap<TypeVar, MezzeType>()
    for (i in args.indices) map[a.params[i]] = args[i]
    val bound = d.associatedTypeBindings.entries.associate { (k, t) -> k.removePrefix("'") to convert(t) }
    for ((n, v) in a.assoc) map[v] = bound[n] ?: throw TypeError("impl-assoc", "an impl that does not bind '$n'")
    for (t in bound.values) com.mezze.language.ast.collectTypeVariables(t, boundToAssociated)
    for (op in d.operations) {
        val declared = decl.operations.firstOrNull { it.name == op.name } ?: continue
        diag?.operation(d, op, name)
        if (op.paramType != null || op.returnType != null) checkSignature(op)
        val sig = a.ops[op.name] ?: unreadableOperation(a, op.name, op.loc)
        val lam = op.implementation as? ParsedLambda ?: throw TypeError("impl-op", "an impl operation that is not a function")
        val expected = substituteTypeVars(sig, map) as FunctionType
        expected.abilityConstraints.firstOrNull { c -> abilities.named(c.abilityName, c.abilityHash) == null }?.let { c ->
            refuse(
                "Operation '${op.name}' of ability '$name' requires '${c.abilityName}' of its types, and '${c.abilityName}' is not in scope in this module.",
                com.mezze.language.parsedast.diagnostics.ErrorCode.V0401_ABILITY_NOT_DEFINED,
                "import '${c.abilityName}' beside '$name': an impl's body is given what its operation requires",
                op.loc,
            )
        }
        // What the operation's declaration asks of its types is given to its body, with what the impl writes.
        // One over types the impl names outright is an impl's to answer, as any use of those types is.
        abilities.givens = written(op) + expected.abilityConstraints.filter { c -> c.typeArgs.any { !it.isGround } }
        abilities.strict = true
        abilities.implVars = d.forallVars.mapTo(HashSet()) { it.removePrefix("'") }
        abilities.used.clear()
        abilities.unwritten = false
        val opened = abilities.open.size
        val names = when (val p = lam.params) {
            is ParsedLambdaParams.Untyped -> p.names
            is ParsedLambdaParams.Typed -> p.fields.map { it.name }
        }
        // An ability's operation takes a record: its declaration is refused otherwise (V0416).
        val fields = (expected.paramType as RecordType).fields
        for (n in names) if (n !in fields) {
            // An operation its ability declares with no `it` takes no receiver: there is none for the impl to bind.
            // Worded where it is found: the operation's own fault.
            if (n == Keywords.IT) throw com.mezze.language.typechecker.printing.Faults.implBindsUndeclaredReceiver(name, op.name, lam.loc)
            throw TypeError("impl-op", "an impl operation binds '$n', which its ability does not declare")
        }
        // The operation may leave parameters it does not use unbound.
        val taken = RecordType(names.associateWith { fields.getValue(it) })
        declaration()
        s.level++
        val draft = try { lambda(lam, empty, FunctionType(taken, expected.returnType)) } finally { s.level-- }
        val fn = s.prune(draft.ty) as FunctionType
        s.recording = false
        try { s.unify(fn.paramType, taken); meet(fn.returnType, expected.returnType) {
            Site(resultOf(lam.body).loc, null, com.mezze.language.typechecker.types.ErrorContext.ImplOperationResult(op.name, name))
        } } finally { s.recording = true }
        s.drain()
        val row = fn.effects?.let(s::effects)
        val performs = row?.allEffectNames ?: emptySet()
        val says = declared.effects
        val carried = "whatever a callback it calls performs (`...`)"
        when {
            says == null -> if (performs.isNotEmpty() || row?.rowVar != null) throw Faults.implOpEffects(op.name, name, null, false, performs + listOfNotNull(carried.takeIf { row?.rowVar != null }), op.loc)
            // `<...>` alone: whatever the implementation performs.
            says.isPolymorphic && says.allEffectNames.isEmpty() -> Unit
            // `<E, ...>`: at least what is named.
            says.isPolymorphic -> if (!performs.containsAll(says.allEffectNames)) throw Faults.implOpEffects(op.name, name, says.allEffectNames, true, says.allEffectNames - performs, op.loc)
            else -> {
                if (!says.allEffectNames.containsAll(performs)) throw Faults.implOpEffects(op.name, name, says.allEffectNames, false, performs - says.allEffectNames, op.loc)
                if (row?.rowVar != null) throw Faults.implOpEffects(op.name, name, says.allEffectNames, false, setOf(carried), op.loc)
            }
        }
        abilities.settle(); s.drain()
        leftOpen(opened)
        val hash = d.contentHash
        if (abilities.used.isNotEmpty() && d.forallVars.isNotEmpty() && hash != null) {
            // Recorded on the impl's variables as the operation's own parameters mention them.
            val mentioned = HashSet<TypeVar>()
            com.mezze.language.ast.collectTypeVariables(expected.paramType, mentioned)
            val forall = d.forallVars.mapTo(HashSet()) { it.removePrefix("'") }
            forall.retainAll(mentioned.mapTo(HashSet()) { it.name.removePrefix("'") })
            val again = abilities.used.filter { it.second.removePrefix("'") in forall }.map { (ability, v, at) ->
                val loc = at ?: op.loc
                ParsedFnAbilityConstraint(ability, listOf(ParsedNamedType("'${v.removePrefix("'")}", loc)), loc = loc)
            }
            if (again.isNotEmpty()) usedRequirements.getOrPut(hash) { HashMap() }[op.name] = again
        }
        // A use of this impl in its own module is asked for what its bodies turned out to need ([Checker.needy]).
        if (abilities.unwritten) {
            abilities.used.firstOrNull { it.second.removePrefix("'") !in mentionedBy(expected.paramType) }?.let { (ability, v, at) ->
                refuse(
                    "Operation '${op.name}' of this impl needs '$ability' of the impl's type variable '${v.removePrefix("'")}, which the impl does not declare " +
                        "and none of the operation's parameters has the type of: no value passed to it brings that impl.",
                    com.mezze.language.parsedast.diagnostics.ErrorCode.V0402_ABILITY_NOT_SATISFIED,
                    "declare the requirement where the operation is written: `${op.name}: { … } with $ability '${v.removePrefix("'")} -> … = …`",
                    at ?: op.loc,
                )
            }
            checkNotNull(hash) { "an impl is stamped with its identity before it is typed" }
            needy += hash
            val mine = needs.getOrPut(hash) { LinkedHashSet() }
            for ((ability, v, _) in abilities.used) mine += ability to v.removePrefix("'")
        }
        declared()
        opDrafts[op.implementation] = draft
        opKinds[op.implementation] = OpKind.ABILITY
    }
}

private fun mentionedBy(t: MezzeType): Set<String> {
    val vars = HashSet<TypeVar>()
    com.mezze.language.ast.collectTypeVariables(t, vars)
    return vars.mapTo(HashSet()) { it.name.removePrefix("'") }
}

/** An operation's own written signature is checked by the validator that follows inference; a variable in it is the impl's. */
private fun Checker.checkSignature(op: ParsedImplOp) {
    op.paramType?.let { convert(it) }
    op.returnType?.let { convert(it) }
}

private fun Checker.inherentImpl(d: ParsedImplAbilityDecl) {
    val hash = checkNotNull(d.contentHash) { "an impl is stamped with its identity before it is typed" }
    val own = localMethods.getOrPut(hash) { HashMap() }
    val rings = rings(d.operations)
    // The impl's variables as its target writes them: one variable for every operation of a ring.
    annotationVars = HashMap()
    d.targetTypes.firstOrNull()?.let { convert(it) }
    val targetVars = HashMap(annotationVars)
    var ring: Ring? = null
    for (op in calleesFirst(d.operations)) {
        val lam = op.implementation as? ParsedLambda ?: continue
        diag?.inherent(op, abilities.implVars)
        // Operations that call each other in a ring are typed as one group: each call among them takes the one type its
        // operation's body is typed against, and what any of them needs of the impl's variables, all of them ask of their callers.
        if (ring == null) rings[op.name]?.let { names ->
            // An operation something outside the impl called before now keeps the type that use gave it.
            if (names.all { own[it] == null && Hash.computeOpHash(hash, it) !in earlyMethods }) {
                val infos = names.map { context.findMethodOfImpl(hash, it) }
                if (infos.all { it != null }) {
                    s.level++
                    try { for (mi in infos) own[mi!!.methodName] = s.instantiate(mi.methodType, true) } finally { s.level-- }
                    ring = Ring(hash, names)
                    activeRing = ring
                }
            }
        }
        val inRing = ring?.takeIf { op.name in it.names }
        val opened = abilities.open.size
        annotationVars = if (inRing != null) HashMap(targetVars) else HashMap()
        val forward = ArrayList<Pair<TypeVar, MezzeType>>()
        earlyUses = forward
        // The target and the operation's own parameters are one signature: an alias's `<...>` in both is one row.
        val rows = com.mezze.language.typechecker.util.TypeAnnotationConverter.SharedRowVar()
        val target = d.targetTypes.firstOrNull()?.let { convert(it, rows) } ?: s.fresh()
        abilities.implVars = annotationVars.keys.mapTo(HashSet()) { it.removePrefix("'") }
        val needs = ArrayList<FunctionAbilityConstraint>()
        val order = abilities.needOrder
        order.clear()
        abilities.inherentNeeds = needs
        // What the operation writes after `with`: given to its body, and asked of each caller.
        val givens = written(op)
        abilities.givens = givens
        abilities.strict = true
        // A written `'it` is the receiver: the impl's target, whatever the operation's signature writes it as.
        // The written signature converted as ONE type: each `<...>` in it is one row, the parameters' and the result's alike.
        val whole = op.paramType?.let { pt -> op.returnType?.let { rt -> convert(ParsedFunctionType(pt, rt, null, emptyList(), op.loc)) as? FunctionType } }
        val declared = ((whole?.paramType ?: op.paramType?.let { convert(it) }) as? RecordType)?.fields?.let { fs ->
            val it = annotationVars["'" + Keywords.IT] ?: return@let fs
            fs.mapValues { (_, t) -> com.mezze.language.typechecker.types.substituteTypeVars(t, mapOf(it to target)) }
        }
        val names = when (val p = lam.params) {
            is ParsedLambdaParams.Untyped -> p.names
            is ParsedLambdaParams.Typed -> p.fields.map { it.name }
        }
        if (op.paramType != null && declared == null) refuse(
            "Operation '${op.name}' of an inherent impl takes a record of named parameters, the receiver among them as `it`, but its signature writes something else.",
            com.mezze.language.parsedast.diagnostics.ErrorCode.V0416_ABILITY_OP_RECORD_PARAM_REQUIRED,
            "write the parameters as a record: `${op.name}: { it: … } -> … = { it } -> …`",
            op.paramType?.loc ?: op.loc,
        )
        declaration()
        // An impl's variable is the user's to choose: an operation that works for one type only belongs in an impl for that type (T0210).
        s.rigid = "an inherent operation that works only when its impl's variable is one type"
        s.level++
        val draft = try {
            val fields = LinkedHashMap<String, MezzeType>()
            if (lam.params is ParsedLambdaParams.Untyped) for (n in names) {
                fields[n] = declared?.get(n) ?: if (declared == null && n == Keywords.IT) target else s.fresh()
            }
            // A receiver left untyped among typed parameters is the impl's target too.
            val p = lam.params
            if (declared == null && p is ParsedLambdaParams.Typed && p.fields.any { it.name == Keywords.IT && (it.type as? ParsedNamedType)?.name == "'" + Keywords.IT }) {
                fields[Keywords.IT] = target
            }
            paramRows = rows
            lambda(lam, empty, if (fields.isEmpty()) null else FunctionType(RecordType(fields), s.fresh()))
        } finally { s.level--; earlyUses = null; paramRows = null }
        if (forward.isNotEmpty()) earlyUsesOf[op.implementation] = forward
        val fn = s.prune(draft.ty) as FunctionType
        op.returnType?.let { s.unify(fn.returnType, whole?.returnType ?: convert(it)) }
        s.drain()
        s.rigid = null
        abilities.inherentNeeds = null
        val row = fn.effects?.let(s::effects)
        // What the body needs of a variable of the operation's own is asked of whoever uses the operation, too.
        while (abilities.open.size > opened) {
            val o = abilities.open[abilities.open.size - 1]
            // Each argument a variable of the operation's or a type nothing is left to learn of, each associated type still to say.
            val args = o.args.map { s.prune(it) }
            if (o.unmatched || args.none { s.isUnbound(it) } || args.any { !s.isUnbound(it) && s.mentionsMeta(it) } || o.assoc.values.any { !s.isUnbound(s.prune(it)) }) {
                if (diag?.faulted() != true) throw staticUndetermined(asked(o))
            }
            if (needs.none { it.abilityName == o.ability.name && it.abilityHash == o.ability.hash && it.typeArgs.map(s::prune) == args }) {
                needs += FunctionAbilityConstraint(o.ability.name, args, o.assoc, o.ability.hash).also { abilities.needOrder[it] = o.seq }
                o.assoc.values.forEach(s::generalize)
            }
            o.resolved = true
            abilities.open.removeAt(abilities.open.size - 1)
        }
        // An inherent operation's row is written by names only, and closed — what a callback adds is the call's.
        // What the body needs of the impl's variables, the operation's type asks of whoever uses it.
        needs.sortBy { c -> order[c] ?: Int.MAX_VALUE }
        // The written constraints come first, as written; a need the body found that one of them already says is that one.
        if (givens.isNotEmpty()) {
            val same = { a: FunctionAbilityConstraint, b: FunctionAbilityConstraint ->
                a.abilityName == b.abilityName && a.abilityHash == b.abilityHash &&
                    a.typeArgs.map { (s.prune(it) as? VarType)?.variable?.id } == b.typeArgs.map { (s.prune(it) as? VarType)?.variable?.id }
            }
            val rest = needs.filter { n -> givens.none { same(it, n) } }
            needs.clear(); needs += givens; needs += rest
        }
        val type = (if (row == null) fn else if (row.rowVar != null && row.allEffectNames.isEmpty()) fn.copy(effects = null)
            else fn.copy(effects = row.copy(performed = false, effectHashes = emptyMap(), rowVar = null))).let { if (needs.isEmpty()) it else it.copy(abilityConstraints = needs) }
        // A use met before this body gave the method a type of its own: the body's is that type.
        (own[op.name] as? FunctionType)?.let { early ->
            if (needs.isNotEmpty() && inRing == null) usedBeforeChecked(op.name, needs, op.loc)
            s.unify(early.paramType, type.paramType); s.unify(early.returnType, type.returnType); s.drain()
        }
        val opHash = Hash.computeOpHash(hash, op.name)
        // Not called before now, its type is finished: what its own level made is generic, and each use takes a copy.
        if (inRing == null && opHash !in earlyMethods) { s.generalize(type); finishedMethods += opHash }
        own[op.name] = type
        inherentTypes["_inherent_${d.loc}_${op.name}"] = op.implementation to type
        declared()
        opDrafts[op.implementation] = draft
        opKinds[op.implementation] = OpKind.INHERENT
        if (inRing != null) {
            inRing.typed += Triple(op, type, needs.toList())
            if (inRing.typed.size == inRing.names.size) { finish(inRing, own, d); ring = null; activeRing = null }
        }
    }
    activeRing = null
}

/** Operations of one inherent impl that call each other in a ring, while they are typed. */
internal class Ring(val impl: Hash, val names: Set<String>) {
    val typed = ArrayList<Triple<ParsedImplOp, FunctionType, List<FunctionAbilityConstraint>>>()

    /** Each call of one of them written in another's body — or its own. */
    val uses = ArrayList<Pair<String, MethodInfo>>()
}

/**
 * A ring's operations, all typed: what any of them needs of the impl's variables, or of a variable they share, each of them
 * asks of its callers — every one of them reaches the body that needs it. Their types are then finished, and each later use takes a copy.
 */
private fun Checker.finish(ring: Ring, own: HashMap<String, MezzeType>, d: ParsedImplAbilityDecl) {
    fun key(c: FunctionAbilityConstraint) = c.abilityName + "/" + c.abilityHash + c.typeArgs.joinToString("") { a ->
        " " + ((s.prune(a) as? VarType)?.variable?.id?.toString() ?: TypeText.of(s.resolve(a)))
    }
    val all = LinkedHashMap<String, FunctionAbilityConstraint>()
    for ((_, _, needs) in ring.typed) for (n in needs) all.putIfAbsent(key(n), n)
    for ((op, type, needs) in ring.typed) {
        val mine = needs.mapTo(HashSet()) { key(it) }
        val reach = HashSet<Int>().also { s.metas(type.paramType, it); s.metas(type.returnType, it) }
        val more = all.filter { (k, n) ->
            if (k in mine) return@filter false
            val over = HashSet<Int>()
            for (a in n.typeArgs) s.metas(a, over)
            // One over types that are known is answered where it arose; one over a variable this operation's type does not reach, no caller of it can answer.
            if (over.isEmpty() && n.typeArgs.none { s.resolve(it).holdsTypeVar() }) return@filter false
            if (!over.all { it in reach }) usedBeforeChecked(op.name, listOf(n), op.loc)
            true
        }.values
        val whole = if (more.isEmpty()) type else type.copy(abilityConstraints = type.abilityConstraints + more)
        own[op.name] = whole
        inherentTypes["_inherent_${d.loc}_${op.name}"] = op.implementation to whole
    }
    // Each call among them is a call of the finished operation: what it asks, the call is given by the operation it is written in.
    for ((callee, info) in ring.uses) info.fnType = own[callee]
    for ((op, _, _) in ring.typed) { s.generalize(own.getValue(op.name)); finishedMethods += Hash.computeOpHash(ring.impl, op.name) }
}

/** Each operation of [ops] that calls itself, straight or through others of them, with the operations of its ring. */
private fun Checker.rings(ops: List<ParsedImplOp>): Map<String, Set<String>> {
    val byName = ops.associateBy { it.name }
    val calls = HashMap<String, Set<String>>()
    for (op in ops) calls[op.name] = HashSet<String>().also { into -> members(op.implementation) { m -> if (m in byName) into += m } }
    if (calls.values.all { it.isEmpty() }) return emptyMap()
    val reach = HashMap<String, Set<String>>()
    for (op in ops) {
        val seen = HashSet<String>()
        val todo = ArrayDeque(calls.getValue(op.name))
        while (todo.isNotEmpty()) { val m = todo.removeFirst(); if (seen.add(m)) todo += calls.getValue(m) }
        reach[op.name] = seen
    }
    val out = HashMap<String, Set<String>>()
    for (op in ops) if (op.name in reach.getValue(op.name)) out[op.name] = reach.getValue(op.name).filterTo(LinkedHashSet()) { op.name in reach.getValue(it) }
    return out
}

/** [ops] with each after those of them it calls as methods, where they do not call each other in a ring: a method is typed before its uses. */
private fun Checker.calleesFirst(ops: List<ParsedImplOp>): List<ParsedImplOp> {
    if (ops.size < 2) return ops
    val byName = ops.associateBy { it.name }
    val out = LinkedHashSet<ParsedImplOp>()
    val entered = HashSet<ParsedImplOp>()
    fun visit(op: ParsedImplOp) {
        if (!entered.add(op)) return
        members(op.implementation) { m -> byName[m]?.let(::visit) }
        out += op
    }
    ops.forEach(::visit)
    return out.toList()
}

private fun declaredName(t: MezzeType): String? = com.mezze.language.ast.PrimitiveTypes.toName(t)
    ?: (((t as? RecordType)?.identity ?: (t as? VariantType)?.identity ?: (t as? TypeApplication)?.identity)
        as? com.mezze.language.ast.TypeIdentity.Declared)?.displayName

/** A written impl of an ability the compiler derives for its receiver is a second instance: the program is at fault. */
private fun Checker.coherent(d: ParsedImplAbilityDecl, ability: ParsedAbilityDecl, receiver: MezzeType?, abilityName: String) {
    if (receiver == null || d.targetTypes.isEmpty()) return
    val hash = ability.identity
    val generated = WellKnownHashConstants.isEq(hash) || WellKnownHashConstants.isHash(hash)
    if (com.mezze.language.ast.PrimitiveTypes.isPrimitiveType(receiver) && !generated) return
    val shown = declaredName(receiver) ?: return
    // A written Hash stands or falls with the Eq it pairs with.
    val asked = if (WellKnownHashConstants.isHash(hash)) registry.lookupAbility("Eq") ?: input.imports?.importedAbilities?.get("Eq") else ability
    asked ?: return
    if (abilities.derivable(abilities.of(asked), receiver)) {
        throw Faults.implOfDerived(abilityName, shown, asked === ability, d.loc)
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
    val eq = LinkedHashMap<List<MezzeType>, ParsedImplAbilityDecl>()
    val hashed = HashSet<List<MezzeType>>()
    for (d in decls) {
        if (d !is ParsedImplAbilityDecl || d.isInherent || d.derived) continue
        val h = registry.resolveAbilityHash((d.target as ParsedImplTarget.Named).ability.localName)
        if (WellKnownHashConstants.isEq(h)) eq.putIfAbsent(key(d), d) else if (WellKnownHashConstants.isHash(h)) hashed += key(d)
    }
    val alone = eq.filterKeys { it !in hashed }.map { (k, d) -> Faults.eqWithoutHash(k.joinToString(" ") { t -> declaredName(t) ?: com.mezze.language.ast.prettyPrintType(t) }, d.loc) }
    if (alone.isNotEmpty()) throw alone.first().let { f -> com.mezze.language.typechecker.TypeCheckError(f.message, f.loc, code = f.code, additional = alone.drop(1)) }
}
