package com.mezze.language.typechecker.core

import com.mezze.language.ast.BuiltinTypes
import com.mezze.language.ast.MagicParams
import com.mezze.language.ast.MezzeType
import com.mezze.language.ast.MezzeType.*
import com.mezze.language.ast.PrimitiveTypes
import com.mezze.language.ast.TypeVar
import com.mezze.language.ast.adoptRecordAlias
import com.mezze.language.ast.collectTypeVariables
import com.mezze.language.ast.collectTypeVarsInOrder
import com.mezze.language.ast.holdsTypeVar
import com.mezze.language.ast.holdsUnknownPlaceholder
import com.mezze.language.typechecker.types.closeGeneratedRowVars
import com.mezze.language.parsedast.*
import com.mezze.language.parsedast.Visibility
import com.mezze.language.typechecker.tree.TypedAstBuilder
import com.mezze.language.typechecker.tree.buildPattern
import com.mezze.language.typechecker.tree.buildPerformBodyThunk
import com.mezze.language.typechecker.tree.declaredShape
import com.mezze.language.typechecker.tree.patternBindingTypes
import com.mezze.language.typechecker.tree.refsName
import com.mezze.language.typechecker.tree.SolvedModule
import com.mezze.language.typechecker.types.substituteTypeVars
import com.mezze.language.typedast.*

/**
 * The typed module from a module's drafts, once inference is done.
 *
 * Each node's type is composed the way the tree's readers expect it: an
 * identifier carries its binder's type, a call its solved result, a lambda the
 * parameters its context gave it, a record the types of its entries. Scopes,
 * binding references, captures and local identities are the tree builder's
 * own ([TypedAstBuilder]), which also builds everything that is not a `let`.
 */
class Resolve(
    private val input: CoreInput, private val s: Store, private val tops: Map<String, Top>,
    private val unused: List<Unused>, private val expressions: Map<ParsedTopLevelExpr, D>,
    private val ops: Map<ParsedExpr, D>, private val kinds: Map<ParsedExpr, OpKind>, inherent: Map<String, Pair<ParsedExpr, MezzeType>>,
    private val again: Map<Hash, Map<String, List<ParsedFnAbilityConstraint>>>,
    private val impls: Map<Hash, com.mezze.language.typechecker.context.TypingContext.AbilityImplInfo>,
    private val early: Map<ParsedExpr, List<Pair<TypeVar, MezzeType>>> = emptyMap(),
    private val boundToAssociated: Set<TypeVar> = emptySet(),
    private val abilities: Abilities? = null,
    private val shapes: Map<Hash, ParsedImplAbilityDecl> = emptyMap(),
) {
    /** Inside an impl's or performer's operation: each variable's copy for that operation, which is typed on its own. */
    private var renames: HashMap<TypeVar, MezzeType>? = null
    private val opRenames = java.util.IdentityHashMap<ParsedExpr, HashMap<TypeVar, MezzeType>>()
    private val shared = HashMap<TypeVar, MezzeType>()

    /** Inside a top-level binding: each variable its annotation writes that the tree writes as another, with that other. */
    private var taken: Map<TypeVar, MezzeType>? = null

    /** The last scrutinee type written out, and what it was written from: a name matched again and again is written out once. */
    private var sourceOf: MezzeType? = null
    private var sourceUnder: Any? = null
    private var sourceTaken: Any? = null
    private var sourceWritten: MezzeType? = null
    private var sourceRefreshes = false

    /**
     * A match's scrutinee type as the tree writes it. A generated equality matches its second argument once per
     * constructor: written out anew each time, a declaration of n constructors cost n squared.
     */
    private fun scrutineeSource(scrutinee: D): MezzeType {
        val ty = scrutinee.ty
        val written = if (sourceOf === ty && sourceUnder === renames && sourceTaken === taken) sourceWritten!! else z(ty).also {
            sourceOf = ty; sourceUnder = renames; sourceTaken = taken; sourceWritten = it
            // A name's type at a use has rows of its own: only a type that has rows is copied for them.
            sourceRefreshes = com.mezze.language.typechecker.types.refreshRowVars(it, mutableMapOf(), includeEffects = false) != it
        }
        return if (scrutinee is DVar && sourceRefreshes) com.mezze.language.typechecker.types.refreshRowVars(written, mutableMapOf(), includeEffects = false) else written
    }

    private fun z(t: MezzeType): MezzeType {
        val r = s.zonk(t).let { x -> taken?.let { renamed(x, it) } ?: x }
        val m = renames ?: return r
        if (r.isGround) return r
        val vars = HashSet<TypeVar>()
        collectTypeVariables(r, vars)
        for (v in vars) m.getOrPut(v) {
            // A written variable something was unified with is one variable for the whole declaration.
            // …under a name of its own, unless it is the variable an impl binds an associated type to: that one keeps its name.
            if (s.absorbed(v)) shared.getOrPut(v) { VarType(if (v in boundToAssociated) TypeVar.freshWithName(v.name) else TypeVar.fresh()) }
            else VarType(if (s.named(v)) TypeVar.fresh() else TypeVar.freshWithName(v.name))
        }
        return renamed(r, m)
    }

    /** [t] with each variable replaced as [m] says, a declared type's arguments included. */
    private fun renamed(t: MezzeType, m: Map<TypeVar, MezzeType>): MezzeType = when (t) {
        IntType, FloatType, StringType, FracType, CharType, BytesType -> t
        is VarType -> m[t.variable] ?: t
        is RecordType -> if (t.isGround) t else RecordType(t.fields.mapValues { renamed(it.value, m) }, t.rowVar, t.identity, t.typeArgs.map { renamed(it, m) }, t.outgrown)
        is VariantType -> if (t.isGround) t else VariantType(t.constructors.mapValues { it.value?.let { x -> renamed(x, m) } }, t.rowVar, t.typeArgs.map { renamed(it, m) }, t.identity, t.ascriptionWall)
        is NewtypeType -> if (t.isGround) t else t.copy(wrappedType = renamed(t.wrappedType, m))
        is TypeApplication -> if (t.isGround) t else TypeApplication(t.constructor, t.args.map { renamed(it, m) }, t.identity)
        is FunctionType -> FunctionType(renamed(t.paramType, m), renamed(t.returnType, m), t.effects?.let { renamed(it, m) as EffectRow },
            t.abilityConstraints.map { c -> c.copy(typeArgs = c.typeArgs.map { renamed(it, m) }, associatedTypeBindings = c.associatedTypeBindings.mapValues { renamed(it.value, m) }) })
        is EffectRow -> if (t.effectInstances.isEmpty()) t
            else t.copy(effectInstances = t.effectInstances.mapTo(LinkedHashSet()) { i -> i.copy(associatedTypes = i.associatedTypes.mapValues { renamed(it.value, m) }) })
    }

    /** An operation's variables as its tree writes them: what a use of a declaration written after it was unified with is that declaration's variable. */
    private fun renamesOf(impl: ParsedExpr): HashMap<TypeVar, MezzeType> = opRenames.getOrPut(impl) {
        HashMap<TypeVar, MezzeType>().also { m ->
            early[impl]?.let { uses -> for ((theirs, copy) in uses) (s.zonk(copy) as? VarType)?.let { m[it.variable] = VarType(theirs) } }
        }
    }

    private fun inOp(impl: ParsedExpr, body: () -> MezzeType): MezzeType {
        renames = renamesOf(impl)
        try { return body() } finally { renames = null }
    }

    private val registry = input.registry
    private val imports = input.imports
    private val file = input.module.path
    private val b = TypedAstBuilder(
        solved = SolvedModule.EMPTY,
        constraintTypes = inherent.mapValues { (_, t) -> inOp(t.first) { closeGeneratedRowVars(z(t.second), s.kept) } },
        abilityImpls = impls,
        registry = registry,
        performerToEffect = input.build.performerToEffect,
        importContext = imports,
        identifierContentHashes = ContextHashes(input.context),
        implDeclarations = input.build.implDeclarations,
        identityNames = input.identityNames,
    )
    private val names = b.identifierContext
    private val types = LinkedHashMap<String, MezzeType>()
    private val arrows = HashMap<Loc, MezzeType>()
    private val topTypes = HashMap<String, MezzeType>()
    private val takenBy = HashMap<String, Map<TypeVar, MezzeType>>()

    fun module(): CoreOutput {
        b.letBuilder = ::let
        // An expression a fault kept from being typed is left to the tree builder.
        b.expressionBuilder = if (expressions.isEmpty()) null else { decl, n -> expressions[decl]?.let { expression(it, decl, n) } }
        b.opBuilder = { impl, ctx, seeded ->
            ops[impl]?.let { d ->
                val kind = kinds.getValue(impl)
                if (kind != OpKind.INHERENT) bare = d as? DLambda
                renames = renamesOf(impl)
                seed = seeded
                try { expr(d, ctx) } finally { renames = null; seed = null; bare = null }
            }
        }
        val typed = b.build(repeated(input.module))
        val made = generatedImpls()
        return CoreOutput(if (made.isEmpty()) typed else typed.copy(abilityImpls = typed.abilityImpls + made), types, arrows, unused)
    }

    /** The impls generated for this module's uses: a format's `Encode` or `Decode` of a shape, the `Eq` of a record shape that holds a newtype. */
    private fun generatedImpls(): List<TypedAbilityImpl> {
        val asked = abilities?.generated().orEmpty()
        if (asked.isEmpty()) return emptyList()
        val generator = com.mezze.language.typechecker.codec.CodecGenerator(registry, implementsAbility = { ability, config -> abilities!!.formatHas(ability, config) })
        val out = ArrayList<TypedAbilityImpl>()
        for (g in asked) {
            val hash = registry.resolveAbilityHash(g.abilityName)
            val t = g.targetTypes
            val decl = when {
                com.mezze.language.typechecker.WellKnownHashConstants.isEncodeFlavoredCodec(hash) -> if (t.size != 2) null else generator.generateEncodeImpl(t[0], t[1])
                com.mezze.language.typechecker.WellKnownHashConstants.isDecodeFlavoredCodec(hash) -> if (t.size != 3) null else generator.generateDecodeImpl(t[0], t[1], t[2])
                else -> com.mezze.language.typechecker.derive.DerivedImplGenerator.shapeImpl(g)
            } ?: continue
            val before = out.size
            // A shape's equality was typed with the module: built from that, as a written impl is.
            b.buildCodecImpl(shapes[g.contentHash] ?: DeclIdentity.stampSynthetic(decl, registry.identityScope(), input.path ?: ""), out)
            // A shape's equality is for the shape as the use has it: a declared type among its fields stands as the use writes it,
            // not as the generated impl's written target reads back.
            // A declared type's generated `Arbitrary` is its declaration's, over its parameters, and keeps that target.
            if (shapes.containsKey(g.contentHash) && g.decl == null && out.size == before + 1) out[before] = out[before].copy(targetTypes = t)
        }
        return out
    }

    /** [m] with each requirement an operation's body used written on the operation once more, as the tree builder takes it. */
    private fun repeated(m: ParsedModule): ParsedModule {
        if (again.isEmpty()) return m
        return m.copy(decls = m.decls.map { decl ->
            val perOp = (decl as? ParsedImplAbilityDecl)?.contentHash?.let { again[it] } ?: return@map decl
            decl.copy(operations = decl.operations.map { op ->
                val extra = perOp[op.name].orEmpty().filter { c -> op.abilityConstraints.none { it.abilityName == c.abilityName && it.typeArgs == c.typeArgs } }.distinct()
                if (extra.isEmpty()) op else op.copy(abilityConstraints = op.abilityConstraints + extra)
            })
        })
    }

    /** A declaration's type as its own tree writes it, wherever it is asked from. */
    private fun topType(name: String): MezzeType? =
        topTypes[name] ?: tops[name]?.let { t ->
            val within = renames
            val took = taken
            renames = null; taken = null
            try {
                // A variable the annotation writes that an operation took as its own is written as another throughout the declaration.
                val own = t.taken.takeIf { it.isNotEmpty() }?.associateWith { VarType(TypeVar.fresh()) as MezzeType }
                if (own != null) takenBy[name] = own
                z(t.scheme).let { if (own == null) it else renamed(it, own) }.also { topTypes[name] = it }
            } finally { renames = within; taken = took }
        }

    private fun unknown(reason: String): MezzeType = VarType(TypeVar.unknown(reason))

    /** The record a destructuring `let` takes apart, as the declaration the tree builder hangs each bound name's own off. */
    private fun destructured(decl: ParsedLetDecl): TypedLetDecl {
        val top = tops.getValue(Top.key(decl))
        val type = closeGeneratedRowVars(z(top.type), s.kept)
        val value = expr(top.draft, type)
        types[top.name] = type
        return TypedLetDecl(decl.identity, top.name, emptyList(), value, TypeScheme(emptyList(), emptyList(), type), false, decl.loc)
    }

    private fun let(decl: ParsedLetDecl): TypedLetDecl {
        if (!decl.isSimpleBinding) return destructured(decl)
        val name = decl.variableName
        val top = tops.getValue(name)
        val closed = closeGeneratedRowVars(topType(name)!!, s.kept)
        val type = (closed as? RecordType)?.let { adoptRecordAlias(it, b.closedRecordAliases) } ?: closed
        taken = takenBy[name]
        val value = try { expr(top.draft, type) } finally { taken = null }
        names[name] = type
        types[name] = type
        val free = collectTypeVarsInOrder(type, sortFields = false).distinctBy { it.name }.map { TypeParam(it.name, TypeKind.Star) }
        // A value nothing in its module settled carries its constraints on its scheme: there is no function in its type.
        val written = (type as? FunctionType)?.abilityConstraints ?: top.constraints.map { c -> c.copy(typeArgs = c.typeArgs.map(::z), associatedTypeBindings = c.associatedTypeBindings.mapValues { z(it.value) }) }
        val constraints = written.mapNotNull { c -> c.abilityHash?.let { h -> TypedAbilityConstraint(h, c.typeArgs) } }
        return TypedLetDecl(decl.identity, name, free, value, TypeScheme(free, constraints, type), decl.visibility == Visibility.PUBLIC, decl.loc)
    }

    private fun expression(d: D, decl: ParsedTopLevelExpr, n: Int): TypedLetDecl {
        val type = z(d.ty)
        return TypedLetDecl(decl.identity, "__toplevel_expr_$n", emptyList(), expr(d, type), TypeScheme(emptyList(), emptyList(), type), false, decl.loc)
    }

    /** Whether [name] is a value whose type keeps a constraint, this module's or an import: each use is at the type it settled. */
    private fun constrainedValue(name: String, qualifier: ParsedModulePath?, binding: BindingRef): Boolean {
        if (qualifier == null) tops[name]?.let { return binding is BindingRef.ByHash && it.constraints.isNotEmpty() }
        if (qualifier == null && names.containsKey(name)) return false
        val all = imports?.importedBindings ?: return false
        val b = (if (qualifier != null) all["${qualifier.shortName}::$name"] ?: all[name] else all[name]) ?: return false
        return b.valueConstraints.isNotEmpty()
    }

    private fun identifierType(name: String, qualifier: ParsedModulePath?, expected: MezzeType?): MezzeType {
        fun giveUp(reason: String): MezzeType =
            if (expected != null && !expected.holdsUnknownPlaceholder()) expected else unknown(reason)
        if (qualifier != null) {
            imports?.importedBindings?.get("${qualifier.shortName}::$name")?.type?.let { return it }
            imports?.importedBindings?.get(name)?.type?.let { return it }
            return giveUp("qualified identifier not in imports")
        }
        names[name]?.let { return it }
        topType(name)?.let { return it }
        imports?.importedBindings?.get(name)?.type?.let { return it }
        if (MagicParams.isIntrinsicSymbol(name)) return giveUp("intrinsic symbol with no type from the native registry")
        return giveUp("identifier resolved nowhere and the position expects nothing")
    }

    /**
     * A name read. Where it is called, the node carries the name's own type and the call says what it is used at.
     * Where it is passed or kept — a value — nothing around it says so, and a function that asks an ability of its
     * argument is a different function at each type: the node carries the type this use settled, which is what
     * chooses the impls it runs with.
     */
    private fun variable(d: DVar, ctx: MezzeType?, callee: Boolean): TypedVar {
        val binding = b.sourceBinding(d.name, d.qualifier)
        val declared = if (constrainedValue(d.name, d.qualifier, binding)) null else identifierType(d.name, d.qualifier, ctx)
        val asked = declared is FunctionType && declared.abilityConstraints.any { c -> c.typeArgs.any { it.holdsTypeVar() } }
        // A function made by a call (`let h = compose { f = …, g = … }`) that keeps a constraint is a value, called or not.
        val made = asked && d.qualifier == null && binding is BindingRef.ByHash && tops[d.name]?.let { t -> !t.part && unparenthesised(t.decl.value) !is ParsedLambda } == true
        val type = if (declared == null || (asked && (!callee || made))) z(d.ty).takeUnless { it.holdsUnknownPlaceholder() } ?: declared ?: z(d.ty) else declared
        return TypedVar(d.name, binding, closeGeneratedRowVars(type, s.kept), d.loc)
    }

    private fun unparenthesised(e: ParsedExpr): ParsedExpr { var v = e; while (v is ParsedParens) v = v.expr; return v }

    /** [d] as a typed node; [ctx] is the type its position expects, already settled. */
    private fun expr(d: D, ctx: MezzeType?): TypedExpr = when (d) {
        is DLit -> d.node
        is DStr -> TypedStringLit(d.parts.map { p ->
            if (p is String) TypedStringPart.Literal(p) else TypedStringPart.Interpolation(expr(p as D, StringType))
        }, StringType, d.loc)
        is DVar -> variable(d, ctx, callee = false)
        is DLambda -> lambda(d, ctx)
        is DCall -> call(d, ctx)
        is DMethod -> method(d, ctx)
        is DStatic -> static(d)
        is DField -> {
            val receiver = expr(d.recv, null)
            val receiverType = closeGeneratedRowVars(receiver.type, s.kept)
            val type = when {
                ctx != null && ctx !is VarType -> ctx
                else -> (b.declaredShape(receiverType) as? RecordType)?.fields?.get(d.member) ?: ctx
                    ?: unknown("field read with no solved type and no declared shape")
            }
            TypedFieldAccess(receiver, d.member, -1, closeGeneratedRowVars(type, s.kept), d.loc)
        }
        is DRecord -> {
            val expected = (ctx as? RecordType)?.fields
            val entries = d.entries.map { en ->
                when (en) {
                    is DFieldEntry -> TypedRecordEntry.Field(en.name,
                        if (en.shorthand) TypedVar(en.name, b.sourceBinding(en.name, null), identifierType(en.name, null, null), en.loc)
                        else expr(en.value, expected?.get(en.name)), en.loc)
                    is DSpread -> TypedRecordEntry.Spread(expr(en.expr, null), en.loc)
                }
            }
            val fields = LinkedHashMap<String, MezzeType>()
            for (en in entries) when (en) {
                is TypedRecordEntry.Spread -> (en.expr.type as? RecordType)?.let { fields.putAll(it.fields) }
                is TypedRecordEntry.Field -> fields[en.name] = en.value.type
            }
            TypedRecord(entries, adoptRecordAlias(RecordType(fields), b.closedRecordAliases), d.loc)
        }
        is DIf -> {
            val cond = expr(d.cond, PrimitiveTypes.BOOL_TYPE)
            val then = expr(d.then, ctx)
            TypedIf(cond, then, expr(d.otherwise, then.type), then.type, d.loc)
        }
        is DMatch -> match(d, ctx)
        is DBlock -> block(d, ctx)
        is DSeq -> {
            val elem = (ctx as? TypeApplication)?.takeIf { it.constructor == BuiltinTypes.SEQ && it.args.size == 1 }?.args?.get(0)
                // With no elements and nothing around to say what they would be: what inference settled the literal's own type as.
                ?: (if (d.elements.isEmpty()) (z(d.ty) as? TypeApplication)?.takeIf { it.constructor == BuiltinTypes.SEQ && it.args.size == 1 }?.args?.get(0)?.takeIf { it !is VarType } else null)
                ?: VarType(TypeVar.freshInternal("elem"))
            val elements = d.elements.map { (spread, e) ->
                if (spread) TypedSeqElement.Spread(expr(e, BuiltinTypes.seqApp(elem))) else TypedSeqElement.Regular(expr(e, elem))
            }
            val first = (elements.firstOrNull() as? TypedSeqElement.Regular)?.expr?.type ?: elem
            TypedSeq(elements, BuiltinTypes.seqApp(first), d.loc)
        }
        is DNewtype -> expr(d.value, ctx).withType(z(d.ty))
        is DEffectOp -> {
            val arg = expr(d.arg, null)
            val solved = z(d.ty)
            val type = when {
                solved !is VarType -> solved
                ctx is VarType && d.declared != null -> b.convertParsedTypeAnnotation(d.declared)
                else -> ctx ?: b.noContextType("perform op with no solved return, no resolved return and no context")
            }
            TypedPerformOp(b.resolveEffectHash(d.effect), d.op, arg, type, d.loc)
        }
        is DPerform -> {
            val handlers = d.parsed.handlers.mapIndexed { i, h -> b.buildHandlerRef(h, d.loc) { expr(d.params[i]!!, null) } }
            val thunk = if (handlers.any { it.contCapable || it.hasRunHook }) b.buildPerformBodyThunk(d.loc) { expr(d.body, ctx) } else null
            val body = thunk?.body ?: expr(d.body, ctx)
            TypedPerform(handlers, thunk ?: body, z(d.ty), d.loc, true, d.captures, bodyIsThunk = thunk != null)
        }
        is DVariant -> {
            val payload = d.payload?.let { expr(it, null) }
            val solved = z(d.ty)
            val type = when {
                solved !is VarType -> solved
                ctx !is VarType -> ctx
                else -> solved
            }
            TypedVariantConstruct(d.tag, payload,
                b.payloadTypedVariant(type ?: unknown("variant construct with no solved or context type"), d.tag, payload), d.loc)
        }
    }

    /** A performer operation's lambda: its untyped parameters are written as variables of their own. */
    private var bare: DLambda? = null

    /** The parameter types an ability impl's operation is given from its ability's declaration. */
    private var seed: Map<String, MezzeType>? = null

    private fun lambda(d: DLambda, ctx: MezzeType?): TypedExpr {
        val ctxFn = ctx as? FunctionType
        val pushed = (ctxFn?.paramType as? RecordType)?.fields
        val unsolved = d === bare
        val seeded = if (unsolved) seed else null
        val params = d.params.map { p ->
            val type = seeded?.get(p.name) ?: pushed?.get(p.name) ?: if (d.typed) z(p.annotated!!) else if (unsolved) VarType(TypeVar.freshWithName(p.name)) else
                z(p.solved).takeIf { !it.holdsUnknownPlaceholder() } ?: VarType(TypeVar.freshWithName(p.name))
            TypedParam(p.name, type, p.loc)
        }
        val saved = HashMap<String, MezzeType?>()
        for (p in params) { saved[p.name] = names[p.name]; names[p.name] = p.type }
        b.pushScope(params.mapTo(ArrayList()) { it.name }, isLambdaBoundary = true)
        val body = expr(d.body, ctxFn?.returnType ?: VarType(TypeVar.freshInternal("ret")))
        b.popScope()
        for ((n, prev) in saved) if (prev != null) names[n] = prev else names.remove(n)
        val paramType = if (pushed != null) {
            RecordType(params.associate { p ->
                val given = pushed[p.name]
                val own = p.type
                p.name to (if (own !is VarType && (given == null || given is VarType)) own else (given ?: own))
            } + pushed.filterKeys { k -> params.none { it.name == k } })
        } else ctxFn?.paramType ?: RecordType(params.associate { it.name to if (seeded != null) VarType(TypeVar.freshWithName(it.name)) else it.type })
        val type = FunctionType(paramType, body.type, ctxFn?.effects, ctxFn?.abilityConstraints ?: emptyList())
        return TypedLambda(params, body, b.collectCaptures(body, params.mapTo(HashSet()) { it.name }), type, d.loc)
    }

    /** What each variable [pattern]'s functions' effects name as an associated type stands for in [value], where that is a type with no variable. */
    private fun associatedBindings(pattern: MezzeType, value: MezzeType, out: MutableMap<TypeVar, MezzeType>) {
        when {
            pattern is RecordType && value is RecordType -> for ((k, p) in pattern.fields) value.fields[k]?.let { associatedBindings(p, it, out) }
            pattern is FunctionType && value is FunctionType -> {
                associatedBindings(pattern.paramType, value.paramType, out)
                associatedBindings(pattern.returnType, value.returnType, out)
                val theirs = value.effects?.effectInstances ?: return
                for (i in pattern.effects?.effectInstances ?: return) {
                    val j = theirs.firstOrNull { it.name == i.name } ?: continue
                    for ((k, p) in i.associatedTypes) {
                        val v = j.associatedTypes[k] ?: j.associatedTypes[k.removePrefix("'")] ?: j.associatedTypes["'" + k.removePrefix("'")] ?: continue
                        if (p is VarType && !v.holdsTypeVar()) out.putIfAbsent(p.variable, v)
                    }
                }
            }
        }
    }

    private fun call(d: DCall, ctx: MezzeType?): TypedExpr {
        val fn = (d.fn as? DVar)?.let { variable(it, null, callee = true) } ?: expr(d.fn, null)
        val fnParam = (fn.type as? FunctionType)?.paramType
        val refined = run {
            val pattern = fnParam as? RecordType ?: return@run fnParam
            if (!pattern.holdsTypeVar()) return@run fnParam
            val args = d.arg as? DRecord ?: return@run fnParam
            val bindings = mutableMapOf<TypeVar, MezzeType>()
            val taken = ((z(d.arrow) as? FunctionType)?.paramType as? RecordType)?.fields
            for (en in args.entries) {
                if (en !is DFieldEntry || en.shorthand) continue
                val declared = pattern.fields[en.name] ?: continue
                if (!declared.holdsTypeVar()) continue
                if (en.value is DLambda) {
                    // A callback's effects' associated types are the ones this use gives them.
                    val actual = taken?.get(en.name) ?: continue
                    if (!actual.holdsUnknownPlaceholder()) associatedBindings(declared, actual, bindings)
                    continue
                }
                val actual = expr(en.value, null).type
                if (actual.holdsUnknownPlaceholder()) continue
                b.harvestVarBindings(declared, actual, bindings)
            }
            if (bindings.isEmpty()) fnParam else substituteTypeVars(pattern, bindings)
        }
        val arg = expr(d.arg, refined)
        val callType = z(d.ty)
        (z(d.arrow) as? FunctionType)?.let { arrows[d.loc] = it }
        val calleeType = when (fn) {
            is TypedVar -> fn.type
            is TypedFieldAccess -> fn.type
            else -> null
        }
        fun retyped(to: MezzeType): TypedExpr = when (fn) {
            is TypedVar -> fn.copy(type = to)
            is TypedFieldAccess -> fn.copy(type = to)
            else -> fn
        }
        val typedFn = when {
            calleeType == null -> fn
            calleeType.holdsUnknownPlaceholder() && !callType.holdsUnknownPlaceholder() && !arg.type.holdsUnknownPlaceholder() ->
                retyped(FunctionType(arg.type, callType))
            else -> {
                val declared = calleeType as? FunctionType
                if (declared == null || !declared.holdsTypeVar()) fn else {
                    val bindings = mutableMapOf<TypeVar, MezzeType>()
                    if (!arg.type.holdsUnknownPlaceholder()) b.harvestVarBindings(declared.paramType, arg.type, bindings)
                    val dictKeyed = HashSet<TypeVar>()
                    if ((fn as? TypedVar)?.binding is BindingRef.AbilityOp) collectTypeVariables(declared.returnType, dictKeyed)
                    for (c in declared.abilityConstraints) for (a in c.typeArgs) collectTypeVariables(a, dictKeyed)
                    val paramVars = HashSet<TypeVar>()
                    collectTypeVariables(declared.paramType, paramVars)
                    if (!callType.holdsUnknownPlaceholder()) {
                        val fromReturn = mutableMapOf<TypeVar, MezzeType>()
                        b.harvestVarBindings(declared.returnType, callType, fromReturn)
                        for ((tv, to) in fromReturn) if (tv !in dictKeyed || tv in paramVars) bindings.putIfAbsent(tv, to)
                    }
                    bindings.keys.retainAll { it !in dictKeyed || it in paramVars }
                    // A variable only the constraints write (`NumMul 'b 'a having 'out = 'd, NumDiv Int 'd`): neither the argument
                    // nor the result says what it is here — what this call's own constraints were solved to does.
                    constraintOnly(declared, (d.fn as? DVar)?.let { z(it.ty) } as? FunctionType, bindings)
                    val instantiation = bindings.filterNot { (tv, to) -> to.holdsUnknownPlaceholder() || (to as? VarType)?.variable == tv }
                    if (instantiation.isEmpty()) fn else retyped(substituteTypeVars(declared, instantiation))
                }
            }
        }
        return TypedCall(typedFn, arg, null, d.tail, callType, d.loc)
    }

    /**
     * Into [bindings]: each variable of [declared] that only its constraints write, as [used] — the same function's type as
     * this use instantiated and solved it, its constraints in the same order — says it is.
     */
    private fun constraintOnly(declared: FunctionType, used: FunctionType?, bindings: MutableMap<TypeVar, MezzeType>) {
        if (used == null || used.abilityConstraints.size != declared.abilityConstraints.size) return
        val elsewhere = HashSet<TypeVar>()
        collectTypeVariables(declared.paramType, elsewhere)
        collectTypeVariables(declared.returnType, elsewhere)
        for ((c, u) in declared.abilityConstraints.zip(used.abilityConstraints)) {
            if (c.abilityHash != u.abilityHash || c.typeArgs.size != u.typeArgs.size) return
            val pairs = c.typeArgs.zip(u.typeArgs) + c.associatedTypeBindings.mapNotNull { (k, v) -> u.associatedTypeBindings[k]?.let { v to it } }
            for ((written, solved) in pairs) {
                val tv = (written as? VarType)?.variable ?: continue
                if (tv in elsewhere || tv in bindings || solved.holdsTypeVar() || solved.holdsUnknownPlaceholder()) continue
                bindings[tv] = solved
            }
        }
    }

    /** The first impl of each ability for each target it is written for, by the ability's identity and the target's name. */
    private val implFor: Map<Pair<Hash, String>, com.mezze.language.typechecker.context.TypingContext.AbilityImplInfo> by lazy {
        HashMap<Pair<Hash, String>, com.mezze.language.typechecker.context.TypingContext.AbilityImplInfo>().also { m ->
            for (info in impls.values) info.abilityDeclHash?.let { h -> for (t in info.targetTypes) m.putIfAbsent(h to t, info) }
        }
    }

    /** An operation with no receiver: the impl for the type its ability's parameter was solved to, or the enclosing function's own dictionary. */
    private fun static(d: DStatic): TypedExpr {
        val fnType = z(d.fnType)
        val arg = expr(d.arg, (fnType as? FunctionType)?.paramType)
        val produced = z(d.ty)
        val chooses = z(d.chooses)
        val ability = d.ability.decl.identity
        val impl = com.mezze.language.typechecker.util.receiverTypeName(chooses)?.let { implFor[ability to it] }
        val binding = when {
            impl != null -> BindingRef.ByHash(Hash.computeOpHash(impl.contentHash, d.op))
            chooses is VarType -> BindingRef.AbilityOp(abilityHash = ability, opName = d.op, typeVarName = chooses.variable.name)
            else -> madeHere(ability, chooses)?.let { BindingRef.ByHash(Hash.computeOpHash(it, d.op)) }
                ?: throw TypeError("no-impl", "no impl of '${d.ability.name}' for the type its operation produces")
        }
        return TypedCall(TypedVar(d.op, binding, fnType, d.opLoc), arg, null, false, produced, d.loc)
    }

    /** The identity of the impl of [ability] this module made for [type] itself, where its uses needed one none wrote. */
    private fun madeHere(ability: Hash, type: MezzeType): Hash? {
        if (!com.mezze.language.typechecker.WellKnownHashConstants.isArbitrary(ability)) return null
        val key = com.mezze.language.typechecker.derive.UseSiteArbitrary.subject(type, registry)?.key ?: return null
        return shapes[key]?.identity
    }

    /** Whether more than one ability in scope declares an operation of a name. */
    private val severalDeclare = HashMap<String, Boolean>()

    private fun method(d: DMethod, ctx: MezzeType?): TypedExpr {
        val info = d.info
        // Nothing chose the receiver's type: the call reads a field of it.
        info.field?.let { f -> return expr(DCall(DField(d.recv, d.member, d.accessLoc, f), d.arg, false, f, d.loc, d.ty), ctx) }
        val inherent = info.ability == null
        val receiver = expr(d.recv, null)
        val solvedFn = info.fnType?.let(::z)
        val methodParam = (solvedFn as? FunctionType)?.paramType
        val arg = expr(d.arg, methodParam)
        val implHash = if (inherent) info.implHash ?: throw com.mezze.language.typechecker.printing.Faults.undeterminedReceiver(d.member, d.loc) else null
        val staticReceiver = (arg as? TypedRecord)?.entries?.filterIsInstance<TypedRecordEntry.Field>()?.firstOrNull { it.name == "it" }?.value
        val ambiguous: Hash? = info.ability?.let { a ->
            if (severalDeclare.getOrPut(d.member) {
                    registry.abilityDeclarations.values.filter { ad -> ad.operations.any { it.name == d.member } }.map { it.identity }.distinct().size >= 2
                }) a.decl.identity else null
        }
        val fn: TypedExpr = when {
            inherent -> TypedVar(d.member, BindingRef.ByHash(Hash.computeOpHash(implHash!!, d.member)), solvedFn!!, d.memberLoc)
            // `Weigh.rank { it = x }` names its ability: with another ability declaring `rank` too, the name is what says
            // which one, exactly as the receiver form's chosen ability does.
            staticReceiver != null -> TypedFieldAccess(staticReceiver, d.member, -1,
                solvedFn ?: ctx ?: unknown("static ability op field access with no solved signature"), d.memberLoc,
                abilityHash = ambiguous, dispatchedAbility = info.ability!!.decl.identity)
            else -> {
                val arrow = solvedFn ?: FunctionType(arg.type, z(d.ty))
                TypedFieldAccess(receiver, d.member, -1, closeGeneratedRowVars(arrow, s.kept), d.accessLoc,
                    abilityHash = ambiguous, dispatchedAbility = info.ability!!.decl.identity)
            }
        }
        val rides = fn is TypedFieldAccess && fn.record === receiver
        val hasReceiver = arg is TypedRecord && arg.entries.any { it is TypedRecordEntry.Field && it.name == "it" }
        val wrapped: TypedRecord = when {
            hasReceiver -> arg as TypedRecord
            arg is TypedRecord -> {
                val fields = LinkedHashMap<String, MezzeType>()
                fields["it"] = receiver.type
                val at = arg.type
                if (at is RecordType) { for ((n, t) in at.fields) if (n != "it") fields[n] = t }
                else for (en in arg.entries) if (en is TypedRecordEntry.Field) fields[en.name] = en.value.type
                TypedRecord(listOf(TypedRecordEntry.Field("it", receiver, d.recvLoc)) + arg.entries, RecordType(fields), arg.loc)
            }
            else -> TypedRecord(listOf(TypedRecordEntry.Field("it", receiver, d.recvLoc)), RecordType(mapOf("it" to receiver.type)), d.loc)
        }
        val site = z(d.ty)
        val ret = if (site !is VarType) site else (fn.type as? FunctionType)?.returnType ?: site
        fun corrected(prior: MezzeType) = FunctionType(wrapped.type, ret, (prior as? FunctionType)?.effects, (prior as? FunctionType)?.abilityConstraints ?: emptyList())
        val fixed = when {
            fn is TypedVar && fn.name == d.member -> fn.copy(type = corrected(fn.type))
            fn is TypedFieldAccess && fn.field == d.member && fn.type.holdsUnknownPlaceholder() -> fn.copy(type = corrected(fn.type))
            else -> fn
        }
        val typeArgs = info.typeArgs.map(::z)
        return TypedCall(fixed, if (rides && arg is TypedRecord) arg else wrapped,
            if (typeArgs.isEmpty()) null else TypeInstantiation(typeArgs), d.tail, ret, d.loc)
    }

    private fun match(d: DMatch, ctx: MezzeType?): TypedExpr {
        val scrutinee = expr(d.scrutinee, null)
        if (d.bool) {
            fun branch(tag: String) = d.cases.first { c -> c.parsed.patterns.any { it is ParsedConstructorPattern && it.constructor == tag } }
            val then = expr(branch(BuiltinTypes.TRUE).body, ctx)
            return TypedIf(scrutinee, then, expr(branch(BuiltinTypes.FALSE).body, then.type), then.type, d.loc)
        }
        val shape = scrutinee.type
        // A guard per alternative: one case per alternative, each with its own guard and the case's body.
        val cases = d.cases.flatMap { c ->
            if (c.altGuards.isEmpty()) listOf(case(c, ctx, shape))
            else c.parsed.patterns.mapIndexed { i, p ->
                case(DCase(c.parsed.copy(patterns = listOf(p), guard = c.parsed.altGuards.getOrNull(i), altGuards = emptyList()), c.bindings, c.altGuards.getOrNull(i), c.ifLets, c.body), ctx, shape)
            }
        }
        val result = cases.firstOrNull()?.body?.type ?: ctx ?: b.unreachedPosition("match with no cases and no context")
        // A name's type at a use has rows of its own.
        val source = scrutineeSource(d.scrutinee)
        return TypedMatch(scrutinee, cases, result, d.loc, source)
    }

    private fun case(c: DCase, ctx: MezzeType?, scrutinee: MezzeType): TypedCase {
        val parsed = c.parsed
        val bindingNames = parsed.patterns.flatMapTo(ArrayList()) { it.extractBindings() }
        val ifLetExprs = c.ifLets.map { g ->
            val own = g.pattern.extractBindings()
            bindingNames.addAll(own)
            own to expr(g.expr, null)
        }
        val structural = parsed.patterns.fold(emptyMap<String, MezzeType>()) { acc, p -> acc + b.patternBindingTypes(p, scrutinee) }
        val determined = if (scrutinee.holdsTypeVar()) emptyMap() else structural
        val resolved = bindingNames.associateWith { name ->
            val solved = c.bindings[name]?.let(::z)
            if (solved != null) {
                when {
                    !solved.holdsTypeVar() -> solved
                    solved is VarType && scrutinee is TypeApplication -> determined[name] ?: structural[name] ?: solved
                    else -> determined[name] ?: solved
                }
            } else structural[name] ?: VarType(TypeVar.freshWithName(name))
        }
        val bindings = bindingNames.map { PatternBinding(it, resolved.getValue(it), parsed.loc) }
        // Each pattern node at the type it was matched at, solved: a name at its binding's type.
        val typeOf: (ParsedPattern) -> MezzeType? = { p ->
            if (p is ParsedVariablePattern) resolved[p.name] else c.patternTypes[p]?.let(::patternType)
        }
        val patterns = parsed.patterns.map { b.buildPattern(it, file, typeOf) }
        val ifLets = c.ifLets.mapIndexed { i, g ->
            val (own, value) = ifLetExprs[i]
            TypedIfLetBinding(b.buildPattern(g.pattern, file, typeOf), value, own, g.loc)
        }
        b.pushScope(bindingNames.toMutableList(), isLambdaBoundary = false)
        val saved = HashMap<String, MezzeType?>()
        for (n in bindingNames) { saved[n] = names[n]; names[n] = resolved.getValue(n) }
        val guard = c.guard?.let { expr(it, PrimitiveTypes.BOOL_TYPE) }
            ?: if (c.ifLets.isNotEmpty()) TypedBoolLit(true, PrimitiveTypes.BOOL_TYPE, parsed.loc) else null
        val body = expr(c.body, ctx)
        for ((n, prev) in saved) if (prev != null) names[n] = prev else names.remove(n)
        b.popScope()
        return TypedCase(patterns, bindings, guard, body, parsed.loc, ifLets)
    }

    /** A pattern's types as the tree writes them, each written out once: a case's top pattern is matched at the scrutinee's own type, case after case. */
    private val patternTypesWritten = java.util.IdentityHashMap<MezzeType, MezzeType>()
    private var patternTypesUnder: Any? = null
    private var patternTypesTaken: Any? = null

    private fun patternType(t: MezzeType): MezzeType {
        if (patternTypesUnder !== renames || patternTypesTaken !== taken) {
            patternTypesWritten.clear(); patternTypesUnder = renames; patternTypesTaken = taken
        }
        return patternTypesWritten.getOrPut(t) { closeGeneratedRowVars(z(t), s.kept) }
    }

    private fun block(d: DBlock, ctx: MezzeType?): TypedExpr {
        val block = b.doBlocksInDecl++
        val pushedScope = b.lambdaParamScopes.isEmpty()
        if (pushedScope) b.pushScope(mutableListOf(), isLambdaBoundary = false)
        // A name a block binds hides an outer one only to the block's end.
        val hidden = HashMap<String, MezzeType?>()
        fun declare(name: String) { b.lambdaParamScopes.lastOrNull()?.let { if (name !in it) it.add(name) } }
        fun hide(name: String) { if (name !in hidden) hidden[name] = names[name] }
        val statements = ArrayList<TypedStatement>(d.statements.size)
        for ((i, st) in d.statements.withIndex()) when (st) {
            is DLet -> {
                val valueType = st.annotated?.let(::z) ?: VarType(TypeVar.freshInternal("let_${st.name}"))
                hide(st.name)
                if (st.lambda) { names[st.name] = valueType; declare(st.name) }
                val value = expr(st.value, valueType)
                val type = z(st.solved)
                val recursive = st.lambda && value is TypedLambda && refsName(value.body, st.name)
                names[st.name] = type
                declare(st.name)
                statements += TypedStatement.Let(st.name, b.localIdentity(st.name, block, i), type, value, st.loc, recursive)
            }
            is DDestructure -> {
                val name = "${MagicParams.DESTRUCTURE_PREFIX}$i"
                val hash = b.localIdentity(name, block, i)
                val value = expr(st.value, st.annotated?.let(::z) ?: VarType(TypeVar.freshInternal("let_destr")))
                val type = value.type
                hide(name)
                names[name] = type
                declare(name)
                statements += TypedStatement.Let(name, hash, type, value, st.loc)
                b.emitRecordDestructureFields(st.pattern.entries, name, type, st.loc, statements)
            }
            is DExprStmt -> statements += TypedStatement.Expr(expr(st.expr, null), st.loc)
        }
        val result = expr(d.result, ctx)
        for ((n, prev) in hidden) if (prev != null) names[n] = prev else names.remove(n)
        if (pushedScope) b.popScope()
        return TypedBlock(statements, result, result.type, d.loc)
    }
}

/** Each binding's content hash, asked of the context one name at a time: the whole map is built only if something walks it. */
private class ContextHashes(private val context: com.mezze.language.typechecker.context.TypingContext) : AbstractMap<com.mezze.language.ast.BindingKey, Hash>() {
    override val entries: Set<Map.Entry<com.mezze.language.ast.BindingKey, Hash>> by lazy { context.getContentHashes().entries }
    override fun get(key: com.mezze.language.ast.BindingKey): Hash? =
        when (val b = (context.lookup(key) as? com.mezze.language.typechecker.context.TypingContext.LookupResult.Found)?.binding) {
            is com.mezze.language.typechecker.context.TypingContext.Binding.Monomorphic -> b.contentHash
            is com.mezze.language.typechecker.context.TypingContext.Binding.Polymorphic -> b.contentHash
            null -> null
        }
    override fun containsKey(key: com.mezze.language.ast.BindingKey): Boolean = get(key) != null
}
