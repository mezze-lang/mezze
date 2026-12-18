package com.mezze.language.typechecker.core

import com.mezze.language.ast.BindingKey
import com.mezze.language.ast.BuiltinTypes
import com.mezze.language.typechecker.printing.MismatchStep
import com.mezze.language.ast.Keywords
import com.mezze.language.ast.MagicParams
import com.mezze.language.ast.MezzeType
import com.mezze.language.ast.MezzeType.*
import com.mezze.language.ast.PrimitiveTypes
import com.mezze.language.ast.RowVar
import com.mezze.language.ast.TypeVar
import com.mezze.language.ast.holdsTypeVar
import com.mezze.language.parsedast.*
import com.mezze.language.typechecker.types.constraintConversionConfigFor
import com.mezze.language.typechecker.printing.Faults
import com.mezze.language.ast.prettyPrintType
import com.mezze.language.typechecker.context.TypingContext
import com.mezze.language.typechecker.util.TypeAnnotationConverter
import com.mezze.language.typechecker.util.pickByReceiverHash
import com.mezze.language.typechecker.util.receiverTypeNames
import com.mezze.language.typedast.*

/**
 * A top-level `let` while its module is inferred. A `let` that takes a record apart is one [Top] for the record
 * — under [key], named by the first name it binds — and one for each name bound.
 */
class Top(val decl: ParsedLetDecl, val name: String = decl.variableName) {
    /** One of the names a destructuring `let` binds: its type is that field's, once the record is typed. */
    var part = false

    companion object {
        /** What the record a destructuring `let` takes apart is kept under: no name a program can write. */
        fun key(decl: ParsedLetDecl): String = "_{}@${decl.loc.startLine}:${decl.loc.startCol}"
    }
    lateinit var type: MezzeType
    var self: Self? = null
    var annotated = false
    var done = false

    /** [type] with the constraints generalisation left on it: what a use instantiates. */
    lateinit var scheme: MezzeType
    lateinit var draft: D
    val unused = ArrayList<Unused>()

    /** What its value performs where it stands, outside any function. */
    var loads: Loads? = null

    /** How many times the module names it after it is typed. */
    var uses = 0

    /** The top-level declarations that name it after it is typed; "" for the module's own expression, "<decl>" for any other declaration. */
    val usedBy = HashSet<String>()

    /**
     * A value whose ability use nothing in its module settled keeps it: `'a with Convert 'a Int`, [scheme] its type,
     * these its constraints. Each use settles them; lowering alone builds it as a function taking the dictionaries.
     */
    var constraints: List<FunctionAbilityConstraint> = emptyList()

    /** Each variable its annotation writes that an effect's or ability's operation took as its own: the tree writes the operation's there. */
    val taken = HashSet<TypeVar>()
    val typed: Boolean get() = ::type.isInitialized
    val drafted: Boolean get() = ::draft.isInitialized
}

/** A binding as its own value sees it while that value is typed: what a recursive use gets. */
class Self(val type: MezzeType, val row: RowVar?) {
    var used = false
    /** Where the function names itself in its own body, in the order met. */
    val uses = ArrayList<com.mezze.language.parsedast.Loc>(1)
}

/**
 * Inference for one module: one walk per declaration group, each expression's
 * type unified into place as it is met. A fault in the program throws
 * [TypeError], or the diagnostic itself where the raise site words it.
 */
class Checker(internal val input: CoreInput) {
    internal val registry = input.registry
    internal val context = input.context
    internal val s = Store(registry)
    internal val config = constraintConversionConfigFor(registry)
    internal val abilities = Abilities(s, context, registry, config, input.imports?.abilityDeclHashByImpl.orEmpty(), input.imports?.let { it.moduleAbilitiesByHash + it.abilitiesByHash }.orEmpty())
        .also { a ->
            // A use at a type nothing determines is worded only when it is reported: the misspelling behind it, if one is.
            a.realCause = { t, ability -> Blame(this).cause(s.resolve(t), ability) }
            a.realWithin = { at -> Blame(this).within(at) }
        }

    /** Set for the walk that reports a rejected module: it notes each fault and carries on. Null for the walk that checks. */
    internal var diag: Diagnosis? = null

    /**
     * While a rejected module is diagnosed: a type an annotation writes for what a value gives, by identity, with how a branch
     * set against it names it (`` `f` is declared as ``) — so that the arm reported is the one that differs from the
     * annotation. [writtenReturns]: an annotated function type, with how what its lambda's body gives is named.
     */
    private val writtenFor = java.util.IdentityHashMap<MezzeType, String>()
    private val writtenReturns = java.util.IdentityHashMap<MezzeType, String>()

    /** While diagnosing: [t], the annotation the binding [name] writes, is what its value is set against. */
    private fun written(t: MezzeType?, name: String) {
        if (diag == null || t == null) return
        writtenFor[t] = "`$name` is declared as"
        if (t is FunctionType) writtenReturns[t] = "`$name` is declared to return"
    }

    /** What each call the checker made or resolved stands for as written: what its diagnostics word it as. */
    internal val origins = Origins()

    /**
     * The program refused for a rule the raise site words itself: reported at [at], else at the expression being typed,
     * else at the declaration being typed.
     */
    internal fun refuse(message: String, code: com.mezze.language.parsedast.diagnostics.ErrorCode, hint: String, at: Loc? = null): Nothing =
        throw com.mezze.language.typechecker.TypeCheckError(
            message, at ?: diag?.current?.loc ?: declAt.entries.firstOrNull { it.value == currentAt }?.key?.loc, code = code, hints = listOf(hint),
        )

    internal class Local(val type: MezzeType, val poly: Boolean, val self: Self? = null) {
        /** The open effect rows a local function's own annotation wrote: each use of the function has its own. */
        var rows: Set<RowVar> = emptySet()
        /** The record rows its own signature has its callers supply (`{ r: { x: Int, ... } }`): each use has its own, as at the top level. */
        var recordRows: Set<RowVar> = emptySet()
        /** While diagnosing: the expression an unannotated `let` bound it to — where a fault in a value it is passed as was made. */
        var value: ParsedExpr? = null
    }

    /** While diagnosing: where each name is read that an unannotated local `let` bound, with the expression it was bound to. */
    internal val boundTo = HashMap<Loc, ParsedExpr>()

    internal class Env(private val names: Map<String, Local>, private val parent: Env?) {
        fun lookup(name: String): Local? = names[name] ?: parent?.lookup(name)
        fun with(more: Map<String, Local>): Env = if (more.isEmpty()) this else Env(more, this)
    }

    /** What the function being typed performs. */
    internal class Ambient {
        val names = LinkedHashSet<String>()
        val hashes = HashMap<String, Hash>()

        /** Each effect's associated types, one set per effect. */
        val instances = LinkedHashMap<String, EffectInstance>()

        /** A `perform` in the function discharged something. */
        var performed = false

        /** The function's row is written even when empty. */
        var marked = false

        /** A call met here had a row its callee leaves open, whatever it came to: what it performs was not known at the call. */
        var polymorphic = false

        /** Each `let` of the function's blocks whose value performed something: its type and those effects. */
        val bindings = ArrayList<Pair<MezzeType, Set<String>>>()

        /** Every effect named as it was performed, in order, repeats included. */
        val log = ArrayList<String>()

        /** The row variable standing for what the function's callbacks perform; every open callee row shares it. */
        var tail: RowVar? = null

        /** Its function, block or value is typed to its end: what it performs has been read off it. */
        var closed = false

        /** Written open rows (`<...>` of an annotation) the function performs besides [tail], itself a written one: no one row is both. */
        val written = LinkedHashSet<RowVar>()

        /** A `perform` block's: the effects its handlers take, and what the block is written in. */
        var handles: Set<String>? = null
        var around: Ambient? = null

        /** The rows it performs that wait on a receiver: what each comes to, it performs. */
        val awaits = ArrayList<Later>()

        /** Typed to its end, the rows it awaited then are carried by a row of its own. */
        var carried = false
    }

    internal val tops = LinkedHashMap<String, Top>()

    /** Every impl in scope by its hash: the context's layers merged, once. */
    private val allImpls by lazy { context.getAllAbilityImpls() }

    /** Each performer's typed operations, by the operation's implementation. */
    internal val opDrafts = java.util.IdentityHashMap<ParsedExpr, D>()

    internal val opKinds = java.util.IdentityHashMap<ParsedExpr, OpKind>()

    /** Each inherent impl of this module, by its hash: its operations' types once their bodies are typed. */
    internal val localMethods = HashMap<Hash, HashMap<String, MezzeType>>()

    /** The operations of [localMethods], by operation hash: those called before their bodies were typed, and those whose finished type each later use copies. */
    internal val earlyMethods = HashSet<Hash>()

    /** The operations of an inherent impl that call each other in a ring, while they are typed as one group. */
    internal var activeRing: Ring? = null

    /** Whether [member] of the impl [impl] is one of the ring being typed. */
    private fun ofRing(impl: Hash, member: String): Boolean = activeRing?.let { it.impl == impl && member in it.names } == true

    internal val finishedMethods = HashSet<Hash>()

    /** Where each inherent impl and the declaration being typed stand in the module, in written order. */
    internal val implAt = HashMap<Hash, Int>()
    internal var currentAt = 0
    internal val declAt = java.util.IdentityHashMap<ParsedDecl, Int>()

    /** The same types under the key the tree builder reads an inherent operation's arrow by. */
    internal val inherentTypes = HashMap<String, Pair<ParsedExpr, MezzeType>>()

    /** Each use of a native whose declared type has variables: each variable's copy for that use. */
    private val nativeUses = HashMap<String, ArrayList<HashMap<Any, Any>>>()

    /** While an inherent operation is typed: each variable of an annotated declaration written after it, with its copy for a use there. */
    internal var earlyUses: ArrayList<Pair<TypeVar, MezzeType>>? = null
    internal val earlyUsesOf = java.util.IdentityHashMap<ParsedExpr, List<Pair<TypeVar, MezzeType>>>()

    /** Per impl and operation: the requirements its body used, which the tree writes on the operation again. */
    internal val usedRequirements = HashMap<Hash, HashMap<String, List<ParsedFnAbilityConstraint>>>()

    /** Each variable an impl writes in what it binds an associated type to: the tree has a variable of its own, of the same name, for it there. */
    internal val boundToAssociated = HashSet<TypeVar>()

    /** Each impl of this module whose operations' bodies need an ability its signatures do not write. */
    /** Where among the module's ability uses those of the declarations being typed begin. */
    private var groupFrom = 0

    internal val needy = HashSet<Hash>()

    /** How many of each needy impl's answered uses have been asked what its bodies need. */
    private val needyAsked = HashMap<Hash, Int>()

    /** What each of [needy]'s bodies needs: an ability, of the impl's variable so named. */
    internal val needs = HashMap<Hash, LinkedHashSet<Pair<String, String>>>()

    /** What each performer's operations perform beyond the effect it handles. */
    internal val performerAdded = HashMap<String, Set<String>>(input.performerAdded)

    /** What each performer of this module hands `cont.abort`, and each `perform` that installs one with its block's type. */
    internal val abortPayloads = HashMap<String, MezzeType>()
    internal val performSites = ArrayList<Triple<String, MezzeType, Loc>>()

    /** Under each performer in the declaration being typed: the one variable that stands for each variable it binds an associated type to. */
    internal val performerVars = HashMap<Pair<String, String>, MezzeType>()
    internal var performerVarsLevel = 0

    /** A new declaration is typed: what the last one shared under its handlers is its own. */
    internal fun declaration() { performerVars.clear(); performerVarsLevel = s.level; nativeCalls.clear(); consumed.clear(); functions.clear() }

    /** The declaration just typed is settled. */
    internal fun declared() {
        for (t in viewed) s.keepOpen(t)
        viewed.clear()
        // A native's type is what a declaration says: one its use alone made up is unchecked against what the host returns.
        // What declared types say reaches it through any call; what reading its result says does not.
        for ((name, call, ty) in nativeCalls) {
            val r = s.resolve(ty)
            // A row a declared type's own parts leave open is the declaration's; one only the use made up is not.
            val made = natives[name] == null && com.mezze.language.typechecker.types.closeGeneratedRowVars(r) != r
            if (s.mentionsMeta(r) || made || readOff(name, ty)) {
                throw TypeError("untyped-native", "the native '$name' has no declared type").worded {
                    Faults.untypedNative(name, com.mezze.language.ast.prettyPrintType(com.mezze.language.typechecker.types.closeGeneratedRowVars(r)), call.loc)
                }
            }
        }
        nativeCalls.clear()
        consumed.clear()
    }

    /** Whether a native no declaration types has a result some part of which only taking it apart said. */
    private fun readOff(name: String, ty: MezzeType): Boolean {
        if (consumed.isEmpty() || natives[name] != null) return false
        val ret = (s.prune(ty) as? FunctionType)?.returnType ?: return false
        val along = HashSet<Int>()
        s.metasAlong(ret, along)
        return along.any { it in consumed }
    }

    /** Variables of the declaration being typed that a field read, a method call, an operator or a match met before anything else said what they are. */
    private val consumed = HashSet<Int>()

    /** [t] is taken apart here: if nothing has said what it is yet, this says it. */
    private fun consume(t: MezzeType) {
        val p = s.prune(t)
        if (p is VarType && p.variable.id < 0) consumed += p.variable.id
    }

    /** While a top-level binding is typed: its [Top.taken]. */
    internal var taken: HashSet<TypeVar>? = null

    /** Each of [copies] that is now a variable the declaration wrote: the operation's argument brought it there. */
    internal fun took(copies: Collection<Any>, arg: D) {
        val into = taken ?: return
        var written: HashSet<TypeVar>? = null
        for (c in copies) {
            val v = ((c as? MezzeType)?.let { s.prune(it) } as? VarType)?.takeIf { it.variable.id >= 0 } ?: continue
            // Only through an argument whose type was known when the call was typed: one that was still a variable then is not counted.
            val seen = written ?: HashSet<TypeVar>().also { set ->
                written = set
                if (arg is DRecord) for (en in arg.entries) if (en is DFieldEntry && !en.value.open) com.mezze.language.ast.collectTypeVariables(s.resolve(en.value.ty), set)
            }
            if (v.variable in seen) into += v.variable
        }
    }

    /** Each function type met in the declaration being typed — a lambda's, a callee's: a variable in its parameters or result is one somebody else chooses. */
    internal val functions = ArrayList<MezzeType>()

    /**
     * Uses whose result is known before their operands, in the binding just typed: the operands are what the one
     * impl that could have produced that result takes. A variable some function's parameters or result mention is a
     * caller's to choose and is left alone unless only one impl fits at all.
     */
    private fun improve() {
        if (abilities.open.isEmpty()) return
        var elsewhere: HashSet<Int>? = null
        fun chosenElsewhere(v: VarType): Boolean {
            val known = elsewhere ?: HashSet<Int>().also { into ->
                for (f in functions) (s.prune(f) as? FunctionType)?.let { s.metas(it.paramType, into); s.metas(it.returnType, into) }
                elsewhere = into
            }
            return v.variable.id in known
        }
        var again = true
        while (again) {
            again = false
            for (o in abilities.open.toList()) {
                if (o.resolved) continue
                val (tuple, outs) = abilities.determined(o, ::chosenElsewhere) ?: continue
                for (i in tuple.indices) tuple[i]?.let { s.unify(o.args[i], it) }
                for ((k, t) in outs) s.unify(o.assoc.getValue(k), t)
                s.drain()
                again = true
                elsewhere = null
            }
        }
    }

    /** Each value a pattern views part of, in the declaration being typed: its unnamed fields stay unsaid. */
    private val viewed = ArrayList<MezzeType>()


    /** Each native called in the declaration being typed, with its type there. */
    private val nativeCalls = ArrayList<Triple<String, ParsedFunctionCall, MezzeType>>()

    /** Each handler met whose effect nothing in its `perform` body performs. */
    internal val deadHandlers = ArrayList<DeadHandler>()

    /** What the module's patterns warn of. */
    private val patternWarnings = ArrayList<String>()

    /** Operators of a two-type ability written with a Str literal on the right ([Blame.lints]). */
    private val strRight = ArrayList<Pair<ParsedBinaryOp, String>>()

    /** The innermost `perform` around the expression being typed. */
    internal var performing: ParsedPerform? = null

    /** The module's top-level expression is being typed, not a binding. */
    internal var inExpression = false

    /** The top-level declaration being typed, as [Top.usedBy] names it. */
    private var typingTop = ""

    /** Each name's most recent use, as a count of uses: a binder is unused when none came after it opened. */
    private val lastUse = HashMap<String, Int>()
    private var useCount = 0
    internal var unused = ArrayList<Unused>()

    private fun used(name: String) { lastUse[name] = ++useCount }

    /** [name], bound as [kind] since [since], is reported when nothing used it after. No name is exempt: `_` binds nothing, and `_x` is a name. */
    /** `let name = ` of [st], up to its value, when the value starts on the `let`'s line. */
    private fun bindingSpan(st: ParsedStatement.Let): Loc? {
        val v = st.value.loc
        if (v.startLine != st.loc.startLine || v.startCol <= st.loc.startCol + 1) return null
        return Loc(st.loc.file, st.loc.startLine, st.loc.startCol, v.startLine, v.startCol - 1)
    }

    private fun reportUnused(name: String, since: Int, loc: Loc, kind: Unused.Kind, patterns: List<ParsedPattern> = emptyList(), binding: Loc? = null) {
        if ((lastUse[name] ?: 0) <= since) unused += Unused(name, loc, kind, patterns, binding)
    }

    /** The module's own expressions, in written order. */
    private val expressions = ArrayList<ParsedTopLevelExpr>()
    private val expressionUnused = ArrayList<Unused>()
    internal var ambient: Ambient? = null
    internal var tail = false
    internal var enclosingFn: String? = null

    /** The lambda that is [enclosingFn]'s value: a call inside a lambda nested in it is not that function calling itself in tail position. */
    private var enclosingValue: ParsedExpr? = null

    /** Whether the expression being typed lies in its function's result rather than in a statement before it. */
    private var inResult = true
    internal var annotationVars = HashMap<String, TypeVar>()
    internal val empty = Env(emptyMap(), null)

    /** Where the expression being typed is. */
    private var at: Loc? = null

    fun check(): CoreOutput {
        val module = input.module
        // A `with` that names no ability in scope is the module's first fault, before anything is typed.
        for (decl in module.decls) {
            val written = ((decl as? ParsedLetDecl)?.typeAnnotation as? ParsedFunctionType)?.abilityConstraints ?: continue
            for (k in written) {
                if (registry.abilityDeclarations.containsKey(k.abilityName) || k.abilityName in com.mezze.language.typechecker.abilities.BuiltInAbilities.getAllAbilityNames()) continue
                throw com.mezze.language.typechecker.module.ImportHints.abilityNotDefined(
                    k.abilityName, k.loc,
                    registry.abilityDeclarations.keys + com.mezze.language.typechecker.abilities.BuiltInAbilities.getAllAbilityNames(),
                )
            }
        }
        val lets = ArrayList<ParsedDecl>()
        for (decl in module.decls) when (decl) {
            is ParsedLetDecl -> {
                if (decl.isSimpleBinding) {
                    if (tops.put(decl.variableName, Top(decl)) != null) throw TypeError("duplicate", "a top-level name bound twice")
                } else {
                    val bound = decl.pattern.extractBindings()
                    for (n in bound) if (tops.put(n, Top(decl, n).also { it.part = true }) != null) throw TypeError("duplicate", "a top-level name bound twice")
                    tops[Top.key(decl)] = Top(decl, bound.firstOrNull() ?: "_pattern")
                }
                lets += decl
            }
            is ParsedTypeDecl, is ParsedUseDecl, is ParsedPubUseDecl, is ParsedAbilityDecl -> Unit
            is ParsedImplAbilityDecl -> lets += decl
            is ParsedEffectDecl -> Unit
            is ParsedPerformerDecl -> lets += decl
            is ParsedTopLevelExpr -> expressions += decl
        }
        eqHashPaired(module.decls)
        val order = com.mezze.language.typechecker.PhaseTiming.phase(input.path, "core/groups") { groups(lets) }
        com.mezze.language.typechecker.PhaseTiming.phase(input.path, "core/infer") { for (group in order) { val d = diag; if (d == null) inferGroup(group) else d.group(group) { inferGroup(group) } } }
        val top = java.util.IdentityHashMap<ParsedTopLevelExpr, D>()
        typingTop = ""
        for (e in expressions) {
            annotationVars = HashMap()
            enclosingFn = null; tail = false
            declaration()
            // What the module's own expression performs is the caller's to handle: nothing here asks what it is.
            val outside = Ambient()
            ambient = outside
            unused = expressionUnused
            inExpression = true
            currentAt = Int.MAX_VALUE
            top[e] = infer(e.expression, empty, null)
            ambient = null
            outside.closed = true
            loaded(outside, expression = true)
            s.drain()
            declared()
        }

        s.drain()
        diag?.let { d ->
            // A module whose only fault is found once every declaration is typed: its expression a value nothing determines.
            if (d.clean()) try {
                abilities.settle(); s.drain()
                abilities.regrown(); s.drain()
                abilities.close(unsettled = unheld(top)); s.drain()
                if (d.clean()) requireOfNeedy(last = true)
                if (abilities.open.isNotEmpty() && d.clean()) constrainedValues(top)
            } catch (x: TypeError) { if (x.kind == "undetermined") d.outside(x) }
            d.partial = partial(top); throw Diagnosed
        }
        abilities.settle(); s.drain()
        abilities.regrown(); s.drain()
        abilities.close(unsettled = unheld(top)); s.drain()
        // A use over types nothing ever said anything of is asked of no value: none of those types has one to give it.
        // Unless one of the ability's operations makes a value of such a type out of nothing (`pick: {} -> 'a`): the use
        // is then the value's maker, and a value of a type nothing chose needs an impl nothing can choose (T0215).
        abilities.open.removeAll { o ->
            ((o.args + o.assoc.values).all { val p = s.prune(it); p is VarType && s.isUnbound(p) && p.variable.id < 0 } &&
                o.args.indices.none { abilities.producedBySomeOp(o.ability, it) }).also { if (it) o.resolved = true }
        }
        // Nor is one whose every operation takes a value of a type nothing determines: no such value is ever made to pass it.
        if (abilities.open.isNotEmpty()) neverGiven(abilities.open) { s.isUnbound(it) && !s.isGeneric(it) }.let { gone ->
            if (gone.isNotEmpty()) { abilities.open.removeAll(gone); for (o in gone) o.resolved = true }
        }
        if (abilities.open.isNotEmpty()) constrainedValues(top)
        abilities.open.firstOrNull()?.let { throw staticUndetermined(asked(it)) }
        requireOfNeedy(last = true)
        abilities.open.firstOrNull()?.let { throw staticUndetermined(asked(it)) }
        for ((performer, block, at) in performSites) {
            val payload = abortPayloads[performer]?.let(s::resolve) ?: continue
            val used = s.resolve(block)
            if (s.mentionsMeta(payload) || s.mentionsMeta(used) || payload.holdsTypeVar() || used.holdsTypeVar()) continue
            if (payload != used) throw Faults.abortPayload(performer, payload, used, at)
        }
        shapeEquality()
        val resolve = com.mezze.language.typechecker.PhaseTiming.phase(input.path, "core/build-init") {
            Resolve(input, s, tops, tops.values.flatMap { it.unused } + expressionUnused, top, opDrafts, opKinds, inherentTypes, usedRequirements, allImpls, earlyUsesOf, boundToAssociated, abilities, shapeImpls)
        }
        return com.mezze.language.typechecker.PhaseTiming.phase(input.path, "core/build") {
            try { resolve.module() } catch (x: com.mezze.language.typechecker.TypeCheckError) {
                // A use at a type nothing determines, over an expression that holds a misspelling: the misspelling is the fault.
                if (x.code == com.mezze.language.parsedast.diagnostics.ErrorCode.T0215_AMBIGUOUS_ABILITY_TYPE) Blame(this).within(x.loc)?.let { throw it }
                throw x
            }
        }.also { out ->
            CoreSteps.counted(s.steps)
            val loads = HashMap<String, Loads>()
            for (t in tops.values) t.loads?.let { loads[t.name] = it }
            out.loads = loads
            out.deadHandlers = deadHandlers.distinct()
            out.patternWarnings = patternWarnings
            out.lints = Blame(this).lints(strRight)
        }
    }

    /**
     * Once every declaration is typed: whether nothing can settle a variable any more. One a declaration's type or the module's
     * expression still holds is for a later use to settle — an importer's, or whoever runs the module.
     */
    private fun unheld(top: Map<ParsedTopLevelExpr, D>): (Int) -> Boolean {
        val held = HashSet<Int>()
        for (t in tops.values) if (t.typed) s.metas(t.type, held)
        for (d in top.values) s.metas(d.ty, held)
        return { it !in held }
    }


    private fun loaded(a: Ambient, expression: Boolean = false): Loads? {
        a.tail?.let { t ->
            var rest = s.effects(EffectRow(emptySet(), rowVar = t))
            // Outside any function nothing can add to a row left open: it performs only what it names.
            rest.rowVar?.takeIf { s.isMeta(it) }?.let { r -> s.unify(EffectRow(emptySet(), rowVar = r), EffectRow(emptySet())); rest = s.effects(EffectRow(emptySet(), rowVar = t)) }
            // The module's own expression performs what whoever runs the module handles: a row still open there is theirs to close.
            if (rest.rowVar != null && !expression) refuse(
                "This top-level value performs effects at module-load time: what it calls may perform anything its caller's row carries. " +
                    "The top level is for definitions. Effectful code must run inside a function.",
                com.mezze.language.parsedast.diagnostics.ErrorCode.V0502_TOP_LEVEL_PERFORM, "move it into a function: `let name = {} -> …`",
            )
            a.names += rest.effects
            for (i in rest.effectInstances) instance(a, i)
        }
        if (a.names.isEmpty() && a.instances.isEmpty() && !a.performed) return null
        return Loads(a.names, a.instances.values.toSet(), a.performed)
    }

    // ---- declarations ----------------------------------------------------------

    private fun inferGroup(group: List<ParsedDecl>) {
        // Performers in a ring with the functions that install them: typed with those functions, as one group.
        val ring = if (group.size > 1) group.filterIsInstance<ParsedPerformerDecl>() else emptyList()
        if (ring.isEmpty() && group.any { it !is ParsedLetDecl }) {
            val one = group.single()
            currentAt = declAt[one] ?: 0
            typingTop = "<decl>"
            when (one) {
                is ParsedPerformerDecl -> performer(one)
                is ParsedImplAbilityDecl -> impl(one)
                else -> error("only a let, a performer and an impl are inferred")
            }
            return
        }
        check(group.all { it is ParsedLetDecl || it is ParsedPerformerDecl }) { "only functions and the performers they install are typed as one group" }
        val members = group.filterIsInstance<ParsedLetDecl>().map { d -> tops.getValue(if (d.isSimpleBinding) d.variableName else Top.key(d)) }
        if (members.size > 1) members.firstOrNull { !it.decl.isSimpleBinding }?.let { m ->
            val names = m.decl.pattern.extractBindings()
            val others = members.filter { it !== m }.map { it.name }
            refuse(
                "The destructuring `let` of ${names.joinToString(", ") { "'$it'" }} uses ${others.joinToString(", ") { "'$it'" }}, which in turn " +
                    "${if (others.size == 1) "uses" else "use"} what it binds: its value would be read before it is made.",
                com.mezze.language.parsedast.diagnostics.ErrorCode.V0702_UNDEFINED_VARIABLE,
                "bind the record under one name first (`let r = …`) and read its fields where they are used (`r.${names.firstOrNull() ?: "field"}`)",
                m.decl.loc,
            )
        }
        s.level++
        for (t in members) {
            annotationVars = HashMap()
            val ann = t.decl.typeAnnotation
            t.annotated = ann != null
            // A callback's bare `<...>` that the result cannot carry means it performs nothing.
            if (ann != null) t.type = com.mezze.language.typechecker.types.closeUncarriedCallbackTails(havingNamed(havingImplied(convert(ann)))) { carriesRow(it, HashSet()) } else { t.self = selfOf(t.decl.value); t.type = t.self!!.type }
        }
        groupFrom = abilities.useCount
        // The ring's performers first: an operation that calls one of the functions takes it as that function takes itself, its
        // type still to be said by its body and what it performs its own to say. The functions are then typed knowing what
        // each performer's operations perform besides. What an operation's body leaves undetermined, the functions' bodies may settle.
        val ringOpened = abilities.open.size
        for (p in ring) {
            for (t in members) if (!t.annotated && t.self?.row == null) ringOfValue(p, t)
            currentAt = declAt[p] ?: 0
            typingTop = "<decl>"
            inRing = true
            try { performer(p) } finally { inRing = false }
        }
        // A use in a performer's operation is not the function calling itself.
        if (ring.isNotEmpty()) for (t in members) t.self?.used = false
        for (t in members) {
            annotationVars = HashMap()
            enclosingFn = if (t.decl.value is ParsedLambda) t.name else null
            enclosingValue = t.decl.value
            typingTop = t.name
            diag?.top = t
            currentAt = declAt[t.decl] ?: 0
            abilities.givens = emptyList()
            // A written constraint with no variable in it is asked at once: an impl answers it or the program is at fault.
            if (t.annotated) for (c in (t.type as? FunctionType)?.abilityConstraints.orEmpty()) {
                if (c.typeArgs.all { it.isGround }) { abilities.site = t.decl.loc; abilities.require(c, written = true) }
            }
            abilities.annotated = if (t.annotated) HashSet<TypeVar>().also { com.mezze.language.ast.collectTypeVariables(t.type, it) } else null
            // A variable the declaration's annotation writes is that variable wherever its body writes the name again.
            abilities.annotated?.let { written -> for (v in written) if (v.name.startsWith("'") && !v.name.startsWith("'_")) annotationVars.putIfAbsent(v.name, v) }
            if (t.annotated) t.type = unwrittenAssociated(t.type)
            abilities.givens = if (t.annotated) (t.type as? FunctionType)?.abilityConstraints.orEmpty() else emptyList()
            abilities.writtenHere = if (t.annotated) null else { v -> annotationVars.containsValue(v) }
            if (t.annotated) requireFirstOrder(t.type)
            tail = false
            declaration()
            val outside = Ambient()
            ambient = outside
            unused = t.unused
            taken = t.taken
            if (t.annotated) s.suppliedByCaller(t.type)
            if (t.annotated) written(t.type, t.name)
            val draft = infer(t.decl.value, empty, if (t.annotated) t.type else null)
            taken = null
            ambient = null
            outside.closed = true
            t.loads = loaded(outside)
            if (t.annotated) diag?.annotation(t.decl, t.type, draft.ty)
            if (t.annotated) {
                val written = t.type
                val native = com.mezze.language.typechecker.types.bodyContainsNativeCall(t.decl.value)
                if (!native) overpromised(t.decl.value.loc, t.name, draft.ty, t.type)
                trying(draft.ty, t.type, { annotated(t.decl, draft.ty, t.type) }) { t.type = checkAgainst(draft.ty, t.type, native) }
                // A bare `<...>` with nothing to carry from would drop what the body performs.
                if (!native) com.mezze.language.typechecker.validation.AnnotationAsWritten(registry)
                    .nothingToCarryFrom(written, s.resolve(draft.ty), t.name, t.decl.value.loc)
                    ?.let { e -> throw TypeError("nothing-to-carry", e.message ?: "").worded { e } }
            }
            else {
                // A bound value's group is fixed where it is bound, at the top level as in a block.
                if (t.decl.value !is ParsedLambda) s.closeBuilt(draft.ty, built)
                t.type = settle(t.self!!, draft.ty, t.name, t.decl.value)
            }
            if (!t.decl.isSimpleBinding) {
                // The record taken apart: each name its pattern binds is that field of it.
                val bound = LinkedHashMap<String, MezzeType>()
                pattern(t.decl.pattern, t.type, bound)
                for ((n, ty) in bound) tops.getValue(n).let { it.type = ty; it.scheme = ty }
            }
            s.drain()
            if (t.annotated) t.type = writtenAssociated(t.type)
            if (members.size == 1) { functions += t.type; improve() }
            declared()
            t.draft = draft
        }
        for (t in members) t.self?.row?.let { selfRows.remove(it) }
        if (ring.isNotEmpty()) {
            abilities.settle(); s.drain()
            // What a performer's operation asked of its types is answered by now or never: no caller of an operation says more.
            abilities.open.subList(ringOpened.coerceAtMost(abilities.open.size), abilities.open.size).firstOrNull { it.inRing && !it.resolved }?.let { throw staticUndetermined(asked(it)) }
        }
        // What an impl typed above turned out to need of its variables is asked of this group's uses of it while their types are still theirs to say.
        requireOfNeedy()
        abilities.givens = emptyList()
        abilities.annotated = null
        abilities.writtenHere = null
        s.level--
        unpinnedReceivers()
        val shared = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Obligation, Boolean>())
        for (t in members) {
            if (!t.decl.isSimpleBinding) {
                // Neither the record nor a name bound out of it is generalised.
                t.scheme = t.type
                for (n in t.decl.pattern.extractBindings()) tops.getValue(n).done = true
            } else if (t.annotated) {
                t.scheme = t.type
                // An operation with no receiver, used at a type the body never settles: the annotation holds no variable a caller could settle it by.
                for (o in abilities.open) if (o.static != null && o.seq >= groupFrom && !o.resolved && s.prune(o.args[0]).let { it is VarType && s.isUnbound(it) && s.mentionsDeeper(it) }) throw staticUndetermined(o)
                // Nor has it one for a type an operation produces that the body never settles: the body would choose an impl by it, and nothing can.
                for (o in abilities.open) if (o.seq >= groupFrom && !o.resolved && producedUnsettled(o)) {
                    throw TypeError("unmentioned", "an ability use at a type its function does not mention").worded { Faults.abilityAtUnmentionedType(asked(o).ability.name, t.name, t.decl.loc) }
                }
            } else if (generalizes(t.decl.value, t.type)) {
                s.generalize(t.type)
                t.type = s.shared(t.type)
                t.scheme = withConstraints(t.type, members.size, shared.takeIf { members.size > 1 }, t)
            } else if (!constrainedValue(t)) {
                // A value is not generalised: what its type leaves open is the module's, and no later function takes it as its own.
                t.scheme = t.type
                s.lower(t.type)
            }
            t.done = true
        }
        // A function that asks an ability of its types is given it by each caller; a performer's operation has none to be given by.
        if (ring.isNotEmpty()) members.firstOrNull { (it.scheme as? FunctionType)?.abilityConstraints?.isNotEmpty() == true }?.let { t ->
            val c = (t.scheme as FunctionType).abilityConstraints.first()
            refuse(
                "Performer '${ring[0].performerName}' and '${t.name}' are defined in terms of each other, and '${t.name}' asks `${c.abilityName}` of a type its caller chooses: " +
                    "an operation of the performer calls it before that type is known to be one, so the two cannot be checked together.",
                com.mezze.language.parsedast.diagnostics.ErrorCode.V0709_CIRCULAR_TYPE_DEPENDENCY,
                "give '${t.name}' the types it works on (`{ n: Int } -> …`), or install the performer in its caller",
                ring[0].loc,
            )
        }
        // Mutually recursive functions share their constraints: each takes those over the variables its own type mentions,
        if (members.size > 1) {
            // One that reaches none of their types, or a receiver-less operation at a type none of them settles, has no caller to choose its impl.
            val mine = abilities.open.filter { o -> o.asked || (o.args + o.assoc.values).any { s.mentionsGeneric(it) || s.genericRecordRows(it).isNotEmpty() } }
            mine.firstOrNull { it !in shared }?.let { throw staticUndetermined(asked(it)) }
            abilities.open.firstOrNull { o -> o.static != null && o.seq >= groupFrom && !o.resolved && o !in shared && s.prune(o.args[0]).let { it is VarType && s.isUnbound(it) && s.mentionsDeeper(it) } }
                ?.let { throw staticUndetermined(it) }
            abilities.open.removeAll(shared)
            for (o in shared) o.resolved = true
        }
    }

    /** A group whose typing a fault ended: what it left half-done is dropped, and each of its bindings stands for a value of any type. */
    internal fun abandon(group: List<ParsedDecl>) {
        ambient = null; tail = false; inResult = true; performing = null
        unpinned.clear(); laters.clear()
        abilities.givens = emptyList(); abilities.strict = false; abilities.annotated = null; abilities.writtenHere = null
        for (d in group) if (d is ParsedLetDecl) for (n in if (d.isSimpleBinding) listOf(d.variableName) else d.pattern.extractBindings() + Top.key(d)) tops[n]?.let { t ->
            if (!t.done) { if (!t.annotated || !t.typed) t.type = s.fresh(); t.scheme = t.type; t.done = true }
        }
    }

    /** A rejected module's tree as far as it has one: each declaration typed to its end as it is, the others a reference to themselves. */
    internal fun partial(top: Map<ParsedTopLevelExpr, D>): CoreOutput? = try {
        for (t in tops.values) if (!t.drafted) t.draft = DVar(t.name, null, t.decl.value.loc, t.type)
        Resolve(input, s, tops, emptyList(), top, opDrafts, opKinds, inherentTypes, usedRequirements, allImpls, earlyUsesOf).module()
    } catch (e: Exception) {
        null
    }

    private val selfRows = HashSet<RowVar>()

    /** The equality generated for each record shape that holds a newtype, by the hash of the use's generated impl. */
    private val shapeImpls = LinkedHashMap<Hash, ParsedImplAbilityDecl>()

    /**
     * The equality generated for a record shape that holds a newtype is typed as a written impl is: each field's comparison
     * is that field's type's own — its impl, with what that impl asks — and not whatever the values turn out to be when run.
     * A shape inside a shape is generated by the comparison that needs it, and typed in its turn.
     */
    private fun shapeEquality() {
        var done = 0
        while (true) {
            val asked = abilities.generated().toList()
            if (asked.size == done) return
            for (g in asked.subList(done, asked.size)) {
                val made = com.mezze.language.typechecker.derive.DerivedImplGenerator.shapeImpl(g) ?: continue
                val decl = DeclIdentity.stampSynthetic(made, registry.identityScope(), input.path ?: "")
                shapeImpls[g.contentHash] = decl
                currentAt = Int.MAX_VALUE
                typingTop = "<decl>"
                impl(decl)
                abilities.settle(); s.drain()
            }
            done = asked.size
            abilities.close(); s.drain()
            abilities.open.firstOrNull()?.let { throw staticUndetermined(asked(it)) }
        }
    }

    /** A performer is being typed in a ring with the functions that install it: those functions' bodies are typed after it. */
    internal var inRing = false

    /** A performer and a top-level value that is no function, each defined by the other: the value would be read before it is made. */
    private fun ringOfValue(p: ParsedPerformerDecl, t: Top): Nothing = refuse(
        "Performer '${p.performerName}' and '${t.name}' are defined in terms of each other, and '${t.name}' is a value, not a function: " +
            "it would be made by installing the performer, whose operation reads it.",
        com.mezze.language.parsedast.diagnostics.ErrorCode.V0709_CIRCULAR_TYPE_DEPENDENCY,
        "make '${t.name}' a function (`let ${t.name} = {} -> …`), or install the performer where the value is used",
        p.loc,
    )

    /** What [value] is to itself: a function of a row of its own when it is a lambda, else nothing known. */
    private fun selfOf(value: ParsedExpr): Self {
        var v = value
        while (v is ParsedParens) v = v.expr
        if (v !is ParsedLambda) return Self(s.fresh(), null)
        val row = s.freshRow(Store.EFFECT)
        selfRows += row
        return Self(FunctionType(s.fresh(), s.fresh(), EffectRow(emptySet(), rowVar = row)), row)
    }

    /**
     * The binding's type once its value is typed: the value's own. A function
     * that calls itself and performs nothing carries the empty row.
     */
    private fun settle(self: Self, own: MezzeType, name: String, value: ParsedExpr): MezzeType {
        if (diag == null) s.unify(self.type, own) else {
            val mark = s.mark()
            val woken = s.wokenCount
            try { s.unify(self.type, own) } catch (x: TypeError) {
                if (x.kind != "infinite" || x.code != null) throw x
                s.rollback(mark, woken)
                throw recursiveInfinite(self, own, name, value) ?: x
            }
        }
        val fn = s.prune(own) as? FunctionType ?: return own
        if (!self.used) return own
        val row = fn.effects?.let(s::effects)
        return if (row == null || (row.effects.isEmpty() && row.rowVar == null)) fn.copy(effects = EffectRow(emptySet())) else own
    }

    /**
     * A function [name], unannotated, whose type as it calls itself would have to contain its type as it is defined: it
     * passes itself a part of what it was given (`insert { tree = left, … }`, `left` taken out of `tree`), and a type
     * written out in place, with no name, cannot hold itself. Reported where it calls itself, with the declared type
     * that can. Null where that is not what happened: no one parameter is the one, or its type is one a `type` declares.
     */
    private fun recursiveInfinite(self: Self, own: MezzeType, name: String, value: ParsedExpr): com.mezze.language.typechecker.TypeCheckError? {
        fun params(t: MezzeType) = ((s.prune(t) as? FunctionType)?.paramType?.let(s::prune) as? RecordType)?.let(s::record)
        val mine = params(own)
        val called = params(self.type)
        // The parameter that would contain itself: the one whose two types alone do not meet for that reason.
        val param = (if (mine == null || called == null) null else mine.fields.entries.firstOrNull { (k, t) ->
            val u = called.fields[k] ?: return@firstOrNull false
            val mark = s.mark()
            val woken = s.wokenCount
            try { s.unify(u, t); false } catch (x: TypeError) { x.kind == "infinite" } finally { s.rollback(mark, woken) }
        }?.key) ?: return null
        if ((s.resolve(mine!!.fields.getValue(param)) as? VariantType)?.identity is com.mezze.language.ast.TypeIdentity.Declared) return null
        // The call that passes it: the first where the function names itself.
        val call = self.uses.firstOrNull()?.let { at -> callOf(value, at) }
        val arg = (call?.arguments as? ParsedRecordLit)?.entries?.firstOrNull { it is ParsedRecordEntry.Field && it.name == param } as? ParsedRecordEntry.Field
        val given = arg?.let { a -> (a.value ?: ParsedIdentifier(a.name, null, a.loc)) as? ParsedIdentifier }?.takeIf { it.qualifier == null }?.localName
        val message = when {
            given != null ->
                "Infinite type: `$name` calls itself with `$param = $given`, and the type of `$given` is part of the type of `$param`, " +
                    "so `$param`'s type would have to contain itself"
            else -> "Infinite type: `$name` calls itself with a `$param` whose type is part of the type of its own `$param`, so `$param`'s type would have to contain itself"
        }
        val variant = param?.let { mine?.fields?.get(it) }?.let(s::resolve) as? VariantType
        val recursive = param?.let { called?.fields?.get(it) }?.let(s::prune) as? VarType
        val declared = variant?.takeIf { it.identity !is com.mezze.language.ast.TypeIdentity.Declared }?.let { v ->
            v.constructors.entries.joinToString(", ", "| ", " |") { (ctor, payload) ->
                val record = payload?.let(s::prune) as? RecordType
                when {
                    payload == null -> ctor
                    record != null -> {
                        val field = s.record(record).fields.entries.firstOrNull { (k, f) ->
                            // The field the call takes its argument from: of the variable passed, or, where the type has moved on, of its name (`Node { left, … }` binds `left`).
                            (recursive != null && (s.prune(f) as? VarType)?.variable?.id == recursive.variable.id) || k == given
                        }?.key
                        if (field != null) "$ctor { $field: Tree 'a, … }" else "$ctor { … }"
                    }
                    else -> "$ctor …"
                }
            }
        } ?: "| Leaf, Node { left: Tree 'a, … } |"
        return com.mezze.language.typechecker.TypeCheckError(
            message,
            arg?.loc ?: call?.loc ?: self.uses.firstOrNull() ?: value.loc,
            code = com.mezze.language.parsedast.diagnostics.ErrorCode.T0207_INFINITE_TYPE,
            hints = listOf(
                "a type written out in place cannot contain itself, but a declared one can: `type Tree 'a = $declared`, " +
                    "then write it on the parameter: `{ ${param ?: "tree"}: Tree 'a, … } -> …`",
            ),
        )
    }

    /** The call in [e] whose function is the name read at [at]. */
    private fun callOf(e: ParsedExpr, at: com.mezze.language.parsedast.Loc): ParsedFunctionCall? {
        if (e is ParsedFunctionCall && e.function.loc == at) return e
        var found: ParsedFunctionCall? = null
        e.forEachChild { c -> if (found == null) found = callOf(c, at) }
        return found
    }

    /** An annotation whose closed row names an effect the body never performs, all it does perform named: refused. */
    private fun overpromised(at: Loc, name: String, inferred0: MezzeType, annotated: MezzeType, under: Boolean = false) {
        if (diag?.faulted() == true) return
        val inferred = s.resolve(inferred0) as? FunctionType ?: return
        val ann = annotated as? FunctionType ?: return
        val declared = ann.effects
        if (declared?.rowVar != null) return
        val says = declared?.allEffectNames ?: emptySet()
        val has = inferred.effects?.let(s::effects)?.allEffectNames ?: emptySet()
        // A local annotation is held to what its value performs both ways, where the binding is written.
        // A body that performed effects and handled them itself, under a closed row without `*`, is refused too.
        val hidden = inferred.effects?.let(s::effects)?.performed == true && declared?.performed != true && says.containsAll(has)
        if (!hidden && (says == has || !(says.containsAll(has) || under))) return
        try {
            com.mezze.language.typechecker.validation.AnnotationEffects(registry).validateEffectsNotOverpromised(ann, inferred, name, at)
        } catch (e: com.mezze.language.typechecker.TypeCheckError) {
            throw TypeError("effects", e.message).worded { e }
        }
    }

    /** The last annotation [checkAgainst] met wrote an open row that turned out to be an enclosing function's: its type is what [checkAgainst] gave back. */
    private var enclosingRow = false

    /** The annotated function just typed, with the written open rows its body performs besides its row's own tail. */
    private var writtenRows: Pair<MezzeType, Set<RowVar>>? = null

    /** The open effect rows each free-standing function's typed parameters wrote. */
    private val paramWritten = java.util.IdentityHashMap<ParsedExpr, Set<RowVar>>()

    /** Each open effect row [t] writes. */
    internal fun effectRows(t: MezzeType, into: MutableSet<RowVar>) {
        when (t) {
            is FunctionType -> { t.effects?.rowVar?.let { into += it }; effectRows(t.paramType, into); effectRows(t.returnType, into) }
            is RecordType -> { t.fields.values.forEach { effectRows(it, into) }; t.typeArgs.forEach { effectRows(it, into) } }
            is VariantType -> { t.constructors.values.forEach { p -> p?.let { effectRows(it, into) } }; t.typeArgs.forEach { effectRows(it, into) } }
            is NewtypeType -> effectRows(t.wrappedType, into)
            is TypeApplication -> t.args.forEach { effectRows(it, into) }
            IntType, FloatType, StringType, FracType, CharType, BytesType, is VarType, is EffectRow -> Unit
        }
    }

    /** The rows of [ann], a local function's annotation, that its type [ty] still writes: the function's own, one for each use. */
    private fun ownRows(ann: MezzeType?, ty: MezzeType, lambda: Boolean, value: ParsedExpr): Set<RowVar> {
        if (!lambda) return emptySet()
        // With no annotation, the rows its own typed parameters write.
        val written = LinkedHashSet<RowVar>()
        if (ann != null) effectRows(ann, written) else written += paramWritten[value] ?: return emptySet()
        if (written.isEmpty()) return written
        val kept = HashSet<RowVar>().also { effectRows(s.resolve(ty), it) }
        written.retainAll { it in kept && !s.isMeta(it) }
        return written
    }

    /** [t] with the effect row [from] written as [to] wherever it stands. */
    internal fun withRow(t: MezzeType, from: RowVar, to: RowVar): MezzeType = when (t) {
        is FunctionType -> t.copy(paramType = withRow(t.paramType, from, to), returnType = withRow(t.returnType, from, to),
            effects = t.effects?.let { if (it.rowVar == from) it.copy(rowVar = to) else it })
        is RecordType -> t.copy(fields = t.fields.mapValues { withRow(it.value, from, to) }, typeArgs = t.typeArgs.map { withRow(it, from, to) })
        is VariantType -> t.copy(constructors = t.constructors.mapValues { it.value?.let { p -> withRow(p, from, to) } }, typeArgs = t.typeArgs.map { withRow(it, from, to) })
        is NewtypeType -> t.copy(wrappedType = withRow(t.wrappedType, from, to))
        is TypeApplication -> t.copy(args = t.args.map { withRow(it, from, to) })
        IntType, FloatType, StringType, FracType, CharType, BytesType, is VarType, is EffectRow -> t
    }

    /** A value checked against its annotation: a function's parameters and result are the annotation's, and its row the declared one. */
    private fun checkAgainst(inferred0: MezzeType, annotated0: MezzeType, native: Boolean = false, at: Loc? = null): MezzeType {
        val inferred = s.prune(inferred0)
        if (inferred !is FunctionType || annotated0 !is FunctionType) {
            // A value's annotation that writes `<...>` on a function it holds (a record of handlers) has no caller to be open to:
            // the value is what fills it. Left as the annotation wrote it, the row is rigid, the value's effects bounce off it, and
            // whatever later calls the field sees none.
            if (annotated0 is FunctionType) { fits(inferred, annotated0); return annotated0 }
            return s.filledBy(annotated0) { fits(inferred, it); s.returned(it, inferred) }
        }
        var annotated: FunctionType = annotated0
        try { takes(inferred.paramType, annotated.paramType) } catch (e: TypeError) { if (s.explaining) e.path.add(0, MismatchStep(MismatchStep.Kind.PARAM)); throw e }
        s.suppliedByCaller(annotated0)
        try { s.unify(inferred.returnType, annotated.returnType); s.returned(annotated.returnType, inferred.returnType) } catch (e: TypeError) { if (s.explaining) e.path.add(0, MismatchStep(MismatchStep.Kind.RETURN)); throw e }
        var declared = annotated.effects
        val has = inferred.effects?.let(s::effects)
        val open = declared?.rowVar
        val besides = writtenRows?.takeIf { it.first === inferred }?.second.orEmpty()
        writtenRows = null
        // A row written closed says all the function performs: a body that calls a callback of an enclosing function performs
        // what that callback does, whatever its caller chose, and the closed row would hide it from each caller of this function.
        // A row the annotation itself writes on a callback is its own: reconciled with the closed row at each call.
        val theirs = if (open != null || native) emptyList() else (listOfNotNull(has?.rowVar) + besides).filter { !s.isMeta(it) }.let { rows ->
            if (rows.isEmpty()) rows else LinkedHashSet<RowVar>().also { effectRows(annotated, it) }.let { own -> rows.filter { it !in own } }
        }
        if (theirs.isNotEmpty()) refuse(
            "This function's annotation closes its effects (it writes ${declared?.allEffectNames?.takeIf { it.isNotEmpty() }?.let { "`<" + it.sorted().joinToString(", ") + ">`" } ?: "no effect row"}), " +
                "but its body performs the effects of a callback of an enclosing function, which are left open (`<...>`): what the function performs is not all in its annotation.",
            com.mezze.language.parsedast.diagnostics.ErrorCode.T0210_ANNOTATION_VS_BODY_MISMATCH,
            "write `<...>` after the annotation's result type so its row carries them, or leave the function unannotated so its effects are inferred",
            at,
        )
        if (open != null) {
            // An effect the body performs that a written open row does not name is in its `...`: the function performs it,
            // and its type says so. A bare `<...>` that nothing carries from is refused after ([AnnotationAsWritten]).
            if (has != null && !declared.allEffectNames.containsAll(has.allEffectNames)) {
                val extra = has.allEffectNames - declared.allEffectNames
                declared = declared.copy(
                    effects = declared.effects + has.effects.filter { it in extra && has.effectInstances.none { i -> i.name == it } },
                    effectInstances = declared.effectInstances + has.effectInstances.filter { it.name in extra },
                    effectHashes = declared.effectHashes + has.effectHashes.filterKeys { it in extra },
                )
                annotated = annotated.copy(effects = declared)
            }
            // The rows the body performs that are not the annotation's own: one at most, an enclosing function's.
            val others = (listOfNotNull(has?.rowVar) + besides).filter { it != open }.distinct()
            if (others.size > 1) s.joinTails(others[0], others[1])
            val tail = others.singleOrNull()
            if (tail != null) {
                if (!s.rowIsUnbound(tail) && !s.isMeta(open)) {
                    // The body performs what an enclosing function's written row stands for: this function's `<...>` is that row.
                    // One row carries both — what its own callbacks perform and what the enclosing function's do.
                    annotated = withRow(annotated, open, tail) as FunctionType
                    enclosingRow = true
                } else s.joinTails(tail, open)
            }
        } else if ((has?.allEffectNames ?: emptySet<String>()) != (declared?.allEffectNames ?: emptySet<String>())) {
            // A function over a native says what the native performs: its row may name more than its body shows.
            val over = native && (declared?.allEffectNames ?: emptySet<String>()).containsAll(has?.allEffectNames ?: emptySet<String>())
            if (!over) throw TypeError("effects", "the body performs other effects than its annotation's closed row says").also {
                it.left = has ?: EffectRow(emptySet()); it.right = declared ?: EffectRow(emptySet())
                if (s.explaining) it.path.add(MismatchStep(MismatchStep.Kind.EFFECTS))
            }
        }
        if (declared == null || has == null || declared.effectInstances.isEmpty() || has.effectInstances.isEmpty()) return annotated
        // An effect the annotation names without its associated types has the ones the body gives it.
        val written = annotationVars.values.toHashSet()
        val instances = declared.effectInstances.mapTo(LinkedHashSet()) { d ->
            val h = has.effectInstances.firstOrNull { it.name == d.name } ?: return@mapTo d
            // Keyed as the body keys it: a written `'error` is the associated type `error`.
            d.copy(associatedTypes = d.associatedTypes.entries.associate { (k, v) ->
                val key = if (k in h.associatedTypes) k else if (k.startsWith("'")) k.substring(1) else "'$k"
                val body = h.associatedTypes[key] ?: return@associate k to v
                key to (if (v is VarType && v.variable !in written) body else { s.unify(body, v); v })
            })
        }
        return annotated.copy(effects = declared.copy(effectInstances = instances))
    }

    /** A function's own parameters against those its annotation writes: where the annotation leaves the record open, the function may name fewer. */
    private fun takes(own: MezzeType, written: MezzeType) {
        val have = s.prune(own) as? RecordType
        val row = (written as? RecordType)?.rowVar
        if (have == null || row == null || s.isMeta(row)) { s.unify(own, written); return }
        val h = s.record(have)
        val w = written as RecordType
        if (h.rowVar != null || h.fields.keys.any { it !in w.fields }) { s.unify(own, written); return }
        for ((k, t) in h.fields) s.unify(t, w.fields.getValue(k))
    }

    /**
     * A value against the annotation it is bound under. A closed record meets an annotation
     * that leaves its row open (`{ x: Int, ... }`) by having the fields it names.
     */
    private fun fits(inferred: MezzeType, annotated: MezzeType) {
        val was = s.annotating
        s.annotating = true
        try { fitsRecord(inferred, annotated) } finally { s.annotating = was }
    }

    private fun fitsRecord(inferred: MezzeType, annotated: MezzeType) {
        val have = s.prune(inferred) as? RecordType
        val want = annotated as? RecordType
        val row = want?.rowVar
        if (have == null || want == null || row == null || s.isMeta(row)) { s.unify(inferred, annotated); return }
        val h = s.record(have)
        if (h.rowVar != null || (h.identity != want.identity && h.identity != com.mezze.language.ast.TypeIdentity.Anonymous)) { s.unify(inferred, annotated); return }
        for ((k, t) in want.fields) s.unify(h.fields[k] ?: throw TypeError("record-fields", "a record without field '$k' its annotation names"), t)
    }

    /** [ty], generalised, with the open obligations over its generic variables as its constraints. */
    private fun withConstraints(ty: MezzeType, groupSize: Int, group: MutableSet<Obligation>? = null, top: Top? = null): MezzeType {
        if (abilities.open.isEmpty()) return ty
        abilities.regrown(); s.drain()
        abilities.localGroupsClosed(ty); s.drain()
        if (abilities.open.isEmpty()) return ty
        // A use an impl for any type waits on, over this binding's variables a function's type does not mention, or under a value, is that
        // impl's: no caller chooses it.
        if (abilities.open.any { it.blanket }) {
            val seen = HashSet<Int>()
            s.metas(ty, seen)
            val value = s.prune(ty) !is FunctionType
            abilities.settle { o -> o.args.any { s.mentionsDeeper(it) } && (value || o.args.none { a -> HashSet<Int>().also { s.metas(a, it) }.any { it in seen } }) }
            s.drain()
            if (abilities.open.isEmpty()) return ty
        }
        // An obligation over a variable this binding made is the binding's, whether or
        // not the variable reaches its type.
        // A record whose fields beyond those read are still to be found — a parameter's `{ name: Str, ... }` — is the binding's
        // as a variable is: the caller's record chooses the impl, as for `'a` (USER 2026-12-13).
        fun ours(o: Obligation) = o.asked || o.args.any { s.mentionsDeeper(it) || s.mentionsDeeperRow(it) }
        var mine = abilities.open.filter(::ours)
        if (mine.isEmpty()) return ty
        // A use at a type the binding's own type does not reach is settled here or never: no caller can say more of it. With
        // something known of each argument and one impl it can still be for, the value's structure chose that impl.
        run {
            val reachable = HashSet<Int>().also { s.metas(ty, it) }
            val rows = HashSet<Int>().also { s.recordRows(ty, it) }
            val stuck = mine.filter { o ->
                !o.asked && o.static == null && (o.args + o.assoc.values).none { a ->
                    HashSet<Int>().also { s.metas(a, it) }.any { it in reachable } || HashSet<Int>().also { s.recordRows(a, it) }.any { it in rows }
                }
            }
            if (stuck.isNotEmpty()) {
                abilities.close(stuck) { s.deeper(it) && it !in reachable }; s.drain()
                mine = abilities.open.filter(::ours)
                if (mine.isEmpty()) return ty
            }
        }
        // A use no impl in scope meets, over a variable a caller chooses, stays a constraint: another module may write the impl,
        // and a call with types none is for is refused where it is made. A format's impl is generated for the types it is asked of.
        // An associated type already known that no single impl answers stays what the constraint says of it: each use asks for it.
        // One no impl could give is the program's fault.
        // Over operands nothing determines, the constraint stays: an impl another module writes can give that result, and a call with
        // operands none fits is refused where it is made.
        for (o in mine) if (o.assoc.values.any { !s.isUnbound(s.prune(it)) } && !o.args.all { s.isUnbound(s.prune(it)) } && !abilities.couldGive(o)) {
            if (abilities.unmet?.invoke(o) != true) throw TypeError("no-impl", "no impl of ${o.ability.name} gives what this use's result must be").worded {
                val result = o.assoc.values.firstOrNull { !s.isUnbound(s.prune(it)) }?.let { prettyPrintType(diag?.shown(it) ?: s.resolve(it)) }
                val f = Faults.noImplProduces(o.ability.name, result ?: "?", o.site, o.args.map { prettyPrintType(diag?.shown(it) ?: s.resolve(it)) })
                // What made the result that type: the other arm, the other branch, the annotation.
                val why = o.assoc.values.firstOrNull { !s.isUnbound(s.prune(it)) }?.let { diag?.resultLabels(it, f.loc) }.orEmpty()
                if (why.isEmpty()) f else com.mezze.language.typechecker.TypeCheckError(f.message, f.loc, errorType = f.errorType, code = f.code,
                    hints = f.hints, fixHints = f.fixHints, labels = f.labels + why)
            }
        }
        for (o in mine) { o.args.forEach(s::generalize); o.assoc.values.forEach(s::generalize) }
        val fn = s.prune(ty) as FunctionType
        for (o in mine) if (o.unmatched && com.mezze.language.typechecker.WellKnownHashConstants.isCodecAbility(o.ability.hash)) {
            // What a format's use decodes into, said nowhere in the function's type: no caller can say it either.
            if (top != null && o.seq >= groupFrom && producedUnreached(o, fn)) {
                throw TypeError("unmentioned", "an ability use at a type its function does not mention").worded { Faults.abilityAtUnmentionedType(asked(o).ability.name, top.name, top.decl.loc) }
            }
        }
        // One over types its function does not mention reaches them through another constraint, or not at all: a use answers it
        // when it can. One reaching none of them has no caller to settle it.
        // In a group of mutually recursive functions it may be another member's: each takes those its own type reaches.
        var reached = mine.filter { o -> (o.args + o.assoc.values).any { a -> ((o.asked || s.mentionsGeneric(a)) && sharesGeneric(a, fn)) || sharesGenericRow(a, fn) } || linked(o, mine, fn) }
        if (reached.size < mine.size) {
            // One that takes a value of a type the function neither is given nor makes has none to take: no value of it reaches the use.
            val gone = neverGiven(abilities.open) { v -> s.isGeneric(v) && mine.none { o -> o in reached && (o.args + o.assoc.values).any { a -> HashSet<Int>().also { s.metas(a, it) }.contains(v.variable.id) } } && !sharesGeneric(v, fn) }
                .filter { it in mine && it !in reached }.toSet()
            if (gone.isNotEmpty()) {
                abilities.open.removeAll(gone); for (o in gone) o.resolved = true
                mine = mine.filter { it !in gone }
                if (mine.isEmpty()) return ty
                reached = reached.filter { it !in gone }
            }
        }
        if (group == null && reached.size < mine.size) {
            // A type an operation produces, that neither the function's parameters nor its result mention: the body chooses an
            // impl by it and no caller can. One only taken has no value ever made to take: nothing determines that one either.
            // A use an earlier declaration's annotation left open is not this function's.
            if (top != null) for (o in mine) if (o !in reached && o.seq >= groupFrom) {
                // An operation with no receiver is chosen by the type it is used at alone.
                if (o.static != null) throw staticUndetermined(o)
                if (producedUnreached(o, fn)) {
                    throw TypeError("unmentioned", "an ability use at a type its function does not mention").worded { Faults.abilityAtUnmentionedType(o.ability.name, top.name, top.decl.loc) }
                }
            }
            throw staticUndetermined(asked(mine.first { it !in reached }))
        }
        if (group != null) { group += reached; return if (reached.isEmpty()) ty else fn.copy(abilityConstraints = keyed(reached)) }
        val constraints = keyed(mine)
        abilities.open.removeAll(mine.toSet())
        for (o in mine) o.resolved = true
        return fn.copy(abilityConstraints = constraints)
    }

    /**
     * What the bodies of an impl in this module turned out to need of its variables, asked of each use the impl answered,
     * at that use's types. Asked while the use's function is still being typed ([last] false), the use's own variables take it;
     * a use in a function finished before the impl's bodies were typed can no longer be asked, and is refused.
     */
    private fun requireOfNeedy(last: Boolean = false) {
        // Inside an impl's own operation, what a body needs is the operation's to say: asked once the module is typed.
        if (needy.isEmpty() || (!last && abilities.strict)) return
        val asked = needyAsked
        while (true) {
            var more = false
            for (h in needy) {
                val uses = abilities.answers[h] ?: continue
                val from = asked[h] ?: 0
                if (from >= uses.size) continue
                asked[h] = uses.size
                for (i in from until uses.size) {
                    val (map, o) = uses[i]
                    for ((ability, v) in needs[h].orEmpty()) {
                        val arg = map.entries.firstOrNull { it.key.name.removePrefix("'") == v }?.value?.let(s::resolve) ?: continue
                        // The use's function was finished before the impl's bodies were typed: its type can no longer be made to ask.
                        if (s.mentionsGeneric(arg)) refuse(
                            "This use of '${o.ability.name}' is answered by an impl whose operations turn out to need '$ability' of its type variable '$v, though the impl " +
                                "does not say so. The impl's own operations use the function this use is in, so that function was checked before that was known, and its type does not ask for it.",
                            com.mezze.language.parsedast.diagnostics.ErrorCode.V0402_ABILITY_NOT_SATISFIED,
                            "say what the impl's operation requires where it is written (`op: { … } with $ability '$v -> …`)",
                            o.site,
                        )
                        abilities.requireOf(ability, arg, o)
                        more = true
                    }
                }
            }
            if (!more) return
            if (last) abilities.settle()
            s.drain()
        }
    }

    /** The use the program wrote that [o] was brought by: an impl's requirement is reported as the use that chose the impl. */
    internal fun asked(o: Obligation): Obligation { var x = o; while (true) x = x.parent ?: return x }

    /**
     * The uses of abilities opened since [opened] that an operation's body left unsettled: no caller of the operation can
     * settle them, so the first is the program's fault — unless a fault already reported is what left them so.
     */
    internal fun leftOpen(opened: Int) {
        if (abilities.open.size <= opened) return
        if (diag?.faulted() != true) throw staticUndetermined(asked(abilities.open[opened]))
        while (abilities.open.size > opened) abilities.open.removeAt(abilities.open.size - 1).resolved = true
    }

    /** A receiver-less operation's use at a type nothing determines and no caller can supply: T0215. */
    internal fun staticUndetermined(o: Obligation): TypeError {
        val op = o.static
        val shown = com.mezze.language.ast.prettyPrintType(o.args.map { s.resolve(it) }.let { all -> all.firstOrNull { it.holdsTypeVar() || s.mentionsMeta(it) } ?: all[0] })
        return TypeError("unmentioned", "a receiver-less operation used at a type nothing determines").worded { Faults.ambiguousAbilityType(o.ability.name, op, shown, o.site) }
    }

    /** Whether [o] has an argument other than its receiver that some operation of its ability produces and nothing in the declaration just typed settled. */
    private fun producedUnsettled(o: Obligation): Boolean {
        val a = o.ability
        val receiver = a.decl.receiverTypeParam?.let { rp -> a.params.indexOfFirst { it.name.removePrefix("'") == rp.removePrefix("'") } } ?: 0
        return o.args.withIndex().any { (i, x) ->
            val p = s.prune(x)
            i != receiver && p is VarType && s.isUnbound(p) && s.mentionsDeeper(p) && abilities.producedBySomeOp(a, i)
        }
    }

    /** Whether [o] has an argument other than its receiver that some operation of its ability produces and [fn]'s type does not reach. */
    private fun producedUnreached(o: Obligation, fn: FunctionType): Boolean {
        val a = o.ability
        val receiver = a.decl.receiverTypeParam?.let { rp -> a.params.indexOfFirst { it.name.removePrefix("'") == rp.removePrefix("'") } } ?: 0
        return o.args.withIndex().any { (i, x) ->
            i != receiver && s.mentionsGeneric(x) && !sharesGeneric(x, fn) && abilities.producedBySomeOp(a, i)
        }
    }

    /**
     * Of [uses], those with an argument a variable [candidate] accepts that every operation of its ability takes a value of,
     * where no use makes a value of that variable or holds it inside another type: no value of it is ever made to pass.
     */
    private fun neverGiven(uses: List<Obligation>, candidate: (VarType) -> Boolean): Set<Obligation> {
        val made = HashSet<Int>()
        for (o in uses) {
            if (o.resolved) continue
            for ((i, a) in o.args.withIndex()) { val p = s.prune(a); if (p !is VarType || !abilities.takenByEveryOp(o.ability, i)) s.metas(p, made) }
            for (x in o.assoc.values) s.metas(x, made)
        }
        return uses.filterTo(java.util.Collections.newSetFromMap(java.util.IdentityHashMap())) { o ->
            !o.resolved && o.args.any { a -> val p = s.prune(a); p is VarType && p.variable.id < 0 && p.variable.id !in made && candidate(p) }
        }
    }

    /** One constraint per ability and arguments — the same use twice has the same associated types — those that decide an associated type first, each kind in the order it arose. */
    private fun keyed(mine: List<Obligation>): List<FunctionAbilityConstraint> {
        val byKey = LinkedHashMap<String, Obligation>()
        for (o in mine) {
            val key = if (mine.size == 1) "" else o.ability.name + o.args.joinToString { TypeText.of(s.resolve(it)) }
            val first = byKey.putIfAbsent(key, o)
            if (first != null) for ((k, v) in o.assoc) s.unify(first.assoc.getValue(k), v)
        }
        return byKey.values.sortedBy { if (it.assoc.isEmpty()) 1 else 0 }.map { o ->
            FunctionAbilityConstraint(o.ability.name, o.args, o.assoc, o.ability.hash)
        }
    }

    /** Whether a value of [t] can hold a function whose row is open: such a result carries what a callback performs. */
    private fun carriesRow(t: MezzeType, seen: MutableSet<String>): Boolean = when (t) {
        is FunctionType -> t.effects?.rowVar != null || carriesRow(t.paramType, seen) || carriesRow(t.returnType, seen)
        is RecordType -> t.fields.values.any { carriesRow(it, seen) }
        is VariantType -> t.constructors.values.any { it != null && carriesRow(it, seen) }
        is NewtypeType -> carriesRow(t.wrappedType, seen) || declaredCarriesRow(t.name, t.identity, seen)
        is TypeApplication -> t.args.any { carriesRow(it, seen) } || declaredCarriesRow(t.constructor, t.identity, seen)
        IntType, FloatType, StringType, FracType, CharType, BytesType, is VarType, is EffectRow -> false
    }

    private fun declaredCarriesRow(name: String, identity: com.mezze.language.ast.TypeIdentity, seen: MutableSet<String>): Boolean {
        if (!seen.add(name)) return false
        val hash = (identity as? com.mezze.language.ast.TypeIdentity.Declared)?.hash ?: registry.typeHashFor(name)
        val parts: List<ParsedTypeAnnotation> = when (val def = registry.lookupType(name, hash)?.definition) {
            is ParsedRecordDef -> def.fields.map { it.type }
            is ParsedVariantDef -> def.constructors.mapNotNull { it.dataType }
            is ParsedNewtypeDef -> listOf(def.wrappedType)
            else -> return false
        }
        return parts.any { carriesRow(TypeAnnotationConverter.convertWith(it, config), seen) }
    }

    /** Whether [o] shares a variable with a constraint of [all] that its function mentions, through any chain of them. */
    private fun linked(o: Obligation, all: List<Obligation>, fn: FunctionType): Boolean {
        // A record row's index is never negative, a variable's id always is: one set holds both.
        fun vars(x: Obligation): Set<Int> = HashSet<Int>().also { into -> (x.args + x.assoc.values).forEach { s.metas(it, into); s.recordRows(it, into) } }
        val reached = HashSet<Obligation>()
        val frontier = ArrayDeque<Obligation>()
        for (x in all) if ((x.args + x.assoc.values).any { a -> (s.mentionsGeneric(a) && sharesGeneric(a, fn)) || sharesGenericRow(a, fn) }) { reached += x; frontier += x }
        val seen = HashSet<Int>()
        while (frontier.isNotEmpty()) {
            val x = frontier.removeFirst()
            seen += vars(x)
            for (y in all) if (y !in reached && vars(y).any { it in seen }) { reached += y; frontier += y }
        }
        return o in reached
    }

    /** Whether a record row of [a] made generic occurs in [fn]'s parameters or result: the caller's record has the fields it stands for. */
    private fun sharesGenericRow(a: MezzeType, fn: FunctionType): Boolean {
        // A row its own parameters write (`{ r: { name: Str, ... } }`) is one each caller's record fills, as a generic one is.
        val written = HashSet<com.mezze.language.ast.RowVar>().also { s.callerWrittenRows(a, it) }
        if (written.isNotEmpty() && HashSet<com.mezze.language.ast.RowVar>().also { s.callerWrittenRows(fn.paramType, it) }.any { it in written }) return true
        val mine = s.genericRecordRows(a)
        if (mine.isEmpty()) return false
        val theirs = HashSet<Int>().also { s.recordRows(fn.paramType, it); s.recordRows(fn.returnType, it) }
        return mine.any { it in theirs }
    }

    /** Whether a generic variable of [a] occurs in [fn]'s parameters or result. */
    private fun sharesGeneric(a: MezzeType, fn: FunctionType): Boolean {
        val mine = HashSet<Int>()
        fun collect(t: MezzeType, into: MutableSet<Int>) {
            val x = s.prune(t)
            // A variable the function's own parameters write is one each use chooses, as a generic one is.
            if (x is VarType) { if (s.isGeneric(x) || x.variable.id >= 0) into += x.variable.id } else s.resolve(x).anyChild { collect(it, into); false }
        }
        collect(a, mine)
        val theirs = HashSet<Int>()
        collect(fn.paramType, theirs); collect(fn.returnType, theirs)
        // What handles an effect says what its associated types are: a caller chooses those too.
        fn.effects?.let(s::effects)?.effectInstances?.forEach { i -> i.associatedTypes.values.forEach { collect(it, theirs) } }
        return mine.any { it in theirs }
    }

    /**
     * Ability uses nothing in the module determined, once every declaration is typed. One over the type of a top-level
     * value — what only that value's type holds — is the value's: it keeps a constrained type, `'a with Convert 'a Int`,
     * and each use settles it. The module's own expression being such a value is refused: nothing would choose the impl
     * it runs with.
     */
    private fun constrainedValues(top: Map<ParsedTopLevelExpr, D>) {
        fun metasOf(t: MezzeType): Set<Int> = HashSet<Int>().also { s.metas(t, it) }
        val byValue = LinkedHashMap<Top, ArrayList<Obligation>>()
        val callers = ArrayList<Obligation>()
        var refused: TypeError? = null
        for (o in abilities.open.toList()) {
            val m = HashSet<Int>()
            for (a in o.args + o.assoc.values) s.metas(a, m)
            // One this cannot say whose it is stays open: the module is refused for it, as a use nothing determines.
            if (m.isEmpty()) return
            val exprs = top.entries.filter { (_, d) -> metasOf(d.ty).any { it in m } }
            val holders = tops.values.filter { it.typed && metasOf(it.type).any { v -> v in m } }
            if (exprs.isNotEmpty()) {
                // A value the expression reads, nothing else settling it, is that expression's to settle.
                if (holders.any { !it.decl.isSimpleBinding || it.annotated || it.part || s.prune(it.type) is FunctionType }) return
                val value = exprs.firstOrNull { (_, d) -> s.prune(d.ty) !is FunctionType }
                // A function the module's expression evaluates to: whoever calls it supplies the impl.
                if (value == null) { callers += o; continue }
                if (refused == null) refused = TypeError("undetermined", "a module expression whose type nothing determines").worded {
                    Faults.undeterminedValue(o.ability.name, com.mezze.language.ast.prettyPrintType(s.resolve(value.value.ty)), value.key.loc, asked(o).static)
                }
                continue
            }
            // The values holding it, and the functions over them: each takes it, and names only the others.
            if (holders.isEmpty() || holders.none { s.prune(it.type) !is FunctionType }) return
            val names = holders.mapTo(HashSet()) { it.name }
            for (h in holders) {
                if (!h.decl.isSimpleBinding || h.annotated || h.part) return
                if (s.prune(h.type) is FunctionType && s.prune(h.scheme) !is FunctionType) return
                // A pub function over one: its importers' calls settle it as they would any constrained function's.
                if (!metasOf(h.type).containsAll(m) || !names.containsAll(h.usedBy)) return
            }
            for (h in holders) byValue.getOrPut(h) { ArrayList() } += o
        }
        refused?.let { throw it }
        abilities.open.removeAll(callers.toSet())
        for (o in callers) o.resolved = true
        if (byValue.isEmpty()) return
        val at = s.level
        s.level = at - 1
        try {
            for ((v, mine) in byValue) {
                s.generalize(v.type)
                for (o in mine) { o.args.forEach(s::generalize); o.assoc.values.forEach(s::generalize) }
                v.type = s.shared(v.type)
                val fn = s.prune(v.scheme) as? FunctionType
                if (fn == null) { v.scheme = v.type; v.constraints = keyed(mine) }
                else { s.generalize(fn); v.scheme = s.shared(fn.copy(abilityConstraints = fn.abilityConstraints + keyed(mine))) }
            }
            for (mine in byValue.values) { abilities.open.removeAll(mine.toSet()); for (o in mine) o.resolved = true }
        } finally { s.level = at }
    }

    /**
     * A top-level value whose ability use nothing in its own definition settles keeps it: `'a with Convert 'a Int`. Each use
     * chooses its own type, as it does through an import — beside the definition as in any other module. Its uses are those
     * over the variables its own definition made and its type holds, one of them at a type an operation of its ability makes:
     * the type a use chooses is then what chooses the impl. A use over one of those variables and another is the module's.
     */
    private fun constrainedValue(t: Top): Boolean {
        if (!t.decl.isSimpleBinding || t.annotated || t.part || abilities.open.isEmpty() || s.prune(t.type) is FunctionType) return false
        val held = HashSet<Int>().also { s.metas(t.type, it) }
        held.retainAll { s.mentionsDeeper(VarType(TypeVar("t", 0, it))) }
        if (held.isEmpty()) return false
        val mine = ArrayList<Obligation>()
        for (o in abilities.open) {
            if (o.resolved) continue
            val m = HashSet<Int>().also { into -> (o.args + o.assoc.values).forEach { s.metas(it, into) } }
            if (m.none { it in held }) continue
            if (!held.containsAll(m)) return false
            mine += o
        }
        if (mine.none { o -> o.args.indices.any { i -> s.mentionsDeeper(o.args[i]) && abilities.producedBySomeOp(o.ability, i) } }) return false
        s.generalize(t.type)
        for (o in mine) { o.args.forEach(s::generalize); o.assoc.values.forEach(s::generalize) }
        t.type = s.shared(t.type)
        t.scheme = t.type
        t.constraints = keyed(mine)
        abilities.open.removeAll(mine.toSet())
        for (o in mine) o.resolved = true
        return true
    }

    /**
     * What a use since [from] decides of its associated types, its arguments all the enclosing function's, is that
     * function's too: a local function typed after it does not generalise it, whichever level it was made at.
     */
    private fun lowerDetermined(from: Int) {
        var changed = true
        while (changed) {
            changed = false
            for (i in from until abilities.open.size) {
                val o = abilities.open[i]
                if (o.resolved || o.assoc.isEmpty() || o.args.any { s.mentionsDeeper(it) }) continue
                for (x in o.assoc.values) if (s.mentionsDeeper(x)) { s.lower(x); changed = true }
            }
        }
    }

    /** The parameters of the lambda whose body is being typed: a `let` anywhere in that body may not rebind one. */
    private var lambdaParams: Set<String> = emptySet()

    /** A `let` of [name] where the block ([frame]) or its function's parameters already bind it: refused. Hiding an outer name is not. */
    private fun shadows(name: String, frame: Map<String, Local>, loc: Loc) {
        if (name in frame || name in lambdaParams) throw TypeError("shadow", "a let that rebinds a name of its own scope").worded { Faults.shadowedInScope(name, loc) }
    }

    private fun generalizes(value: ParsedExpr, ty: MezzeType): Boolean = when (value) {
        is ParsedLambda -> true
        is ParsedParens -> generalizes(value.expr, ty)
        else -> s.prune(ty) is FunctionType
    }

    /**
     * A signature with `with Container 'c` that writes `'item`, an associated type of that ability, means that
     * constraint's associated type, as if `having 'item` were written: a use's result is then what its impl says.
     * Only where one constraint alone has an associated type of that name.
     */
    private fun havingImplied(t: MezzeType): MezzeType {
        val fn = t as? FunctionType ?: return t
        if (fn.abilityConstraints.isEmpty()) return t
        val written = HashMap<String, VarType>()
        fun walk(x: MezzeType) { if (x is VarType) written.putIfAbsent(x.variable.name.removePrefix("'"), x); x.anyChild { walk(it); false } }
        walk(fn.paramType); walk(fn.returnType)
        if (written.isEmpty()) return t
        val assocOf = fn.abilityConstraints.map { c -> abilities.named(c.abilityName, c.abilityHash)?.assoc?.map { it.first }.orEmpty() }
        var changed = false
        val constraints = fn.abilityConstraints.mapIndexed { i, c ->
            val add = assocOf[i].filter { name ->
                c.associatedTypeBindings.keys.none { it.removePrefix("'") == name } && name in written &&
                    assocOf.withIndex().count { (j, names) -> j != i && name in names } == 0
            }
            if (add.isEmpty()) c else { changed = true; c.copy(associatedTypeBindings = c.associatedTypeBindings + add.associateWith { written.getValue(it) }) }
        }
        return if (changed) fn.copy(abilityConstraints = constraints) else t
    }

    /**
     * A signature that writes an associated type's name where `having` says what that type is: the name there is that type.
     * `{ x: 'a } with Producer 'a having 'out = Str -> 'out` returns a `Str`.
     */
    /**
     * A written constraint's associated type it does not name is one type for every use the body makes of it, the body's
     * to decide: what it decides is said of the constraint, as if written there ([writtenAssociated]).
     */
    private fun unwrittenAssociated(t: MezzeType): MezzeType {
        val fn = t as? FunctionType ?: return t
        var changed = false
        val constraints = fn.abilityConstraints.map { c ->
            val a = abilities.named(c.abilityName, c.abilityHash) ?: return@map c
            val missing = a.decl.associatedTypes.filter { n -> c.associatedTypeBindings.keys.none { it.removePrefix("'") == n.removePrefix("'") } }
            if (missing.isEmpty()) c else { changed = true; c.copy(associatedTypeBindings = c.associatedTypeBindings + missing.associateWith { s.fresh() }) }
        }
        return if (changed) fn.copy(abilityConstraints = constraints) else t
    }

    /** Each associated type [unwrittenAssociated] supplied that the body left undecided taken back off its constraint: it stays unwritten. */
    private fun writtenAssociated(t: MezzeType): MezzeType {
        val fn = t as? FunctionType ?: return t
        var changed = false
        val constraints = fn.abilityConstraints.map { c ->
            val left = c.associatedTypeBindings.filterValues { v -> val p = s.prune(v); p is VarType && s.isUnbound(p) }
            if (left.isEmpty()) c else { changed = true; c.copy(associatedTypeBindings = c.associatedTypeBindings - left.keys) }
        }
        return if (changed) fn.copy(abilityConstraints = constraints) else t
    }

    private fun havingNamed(t: MezzeType): MezzeType {
        val fn = t as? FunctionType ?: return t
        if (fn.abilityConstraints.none { it.associatedTypeBindings.isNotEmpty() }) return t
        val named = HashMap<String, MezzeType>()
        for (c in fn.abilityConstraints) for ((k, v) in c.associatedTypeBindings) {
            val name = k.removePrefix("'")
            if (v is VarType && v.variable.name.removePrefix("'") == name) continue
            named.putIfAbsent(name, v)
        }
        if (named.isEmpty()) return t
        return fn.copy(
            paramType = com.mezze.language.typechecker.types.substituteTypeParamsByName(fn.paramType, named),
            returnType = com.mezze.language.typechecker.types.substituteTypeParamsByName(fn.returnType, named),
        )
    }

    internal fun convert(a: ParsedTypeAnnotation, rows: TypeAnnotationConverter.SharedRowVar = TypeAnnotationConverter.SharedRowVar()): MezzeType =
        TypeAnnotationConverter.convertWith(a, config, annotationVars, rows).also { for (n in annotationVars.keys) s.reserve(n) }

    /** The one row the next typed parameter list's `<...>` is, when something written with it already has it: an impl's target. */
    internal var paramRows: TypeAnnotationConverter.SharedRowVar? = null

    /** Whether [v] is what [given] can be, for some choice of [given]'s variables: asked and taken back. */
    private fun meets(v: MezzeType, given: MezzeType): Boolean {
        val vars = HashSet<TypeVar>()
        com.mezze.language.ast.collectTypeVariables(given, vars)
        val u = if (vars.isEmpty()) given else com.mezze.language.typechecker.types.substituteTypeVars(given, vars.associateWith { s.fresh() })
        val mark = s.mark()
        val woken = s.wokenCount
        return try { s.unify(v, u); true } catch (e: TypeError) { false } finally { s.rollback(mark, woken) }
    }

    /** Constraints live on a scheme's outermost function; a callback demanding an ability is not handled yet. */
    private fun requireFirstOrder(t: MezzeType) {
        // A part met again was found fine the first time (a type built as a graph holds a part at many places).
        val walk = com.mezze.language.ast.SharedWalk<Unit>()
        fun go(x: MezzeType, top: Boolean) {
            if (!top && !walk.first(x)) return
            if (x is FunctionType) {
                if (!top && x.abilityConstraints.isNotEmpty()) refuse(
                    "A function taken or returned as a value cannot ask for abilities of its own with `with` " +
                        "(here `with ${x.abilityConstraints.joinToString(", ") { it.abilityName }}`): whoever calls it has no way to pass it an impl.",
                    com.mezze.language.parsedast.diagnostics.ErrorCode.V0901_STRUCTURAL_VALIDATION,
                    "write the constraint on the enclosing function's own signature, `{ … } with ${x.abilityConstraints.first().abilityName} 'a -> …`, so its caller supplies the impl",
                )
                for (c in x.abilityConstraints) {
                    val a = abilities.named(c.abilityName, c.abilityHash) ?: throw Faults.abilityNotDefined(c.abilityName, diag?.current?.loc)
                    check(c.typeArgs.size == a.params.size) { "a constraint fills its ability's parameters where it is written (V0705)" }
                    for ((k, v) in c.associatedTypeBindings) {
                        val name = k.removePrefix("'")
                        if (a.assoc.none { it.first == name }) {
                            val known = if (a.assoc.isEmpty()) "none" else a.assoc.map { it.first }.sorted().joinToString(", ") { "'$it" }
                            throw TypeError("assoc", "ability '${a.name}' has no associated type '${if (k.startsWith("'")) k else "'$k"}'. Declared associated types: $known.").coded(
                                com.mezze.language.parsedast.diagnostics.ErrorCode.T0210_ANNOTATION_VS_BODY_MISMATCH,
                                if (a.assoc.isEmpty()) "'${a.name}' declares no `having` types; drop the `having` clause" else "use one of the declared associated types: $known",
                            )
                        }
                        // A written value no impl gives the associated type is one no use can meet.
                        val declared = abilities.impls(a).mapNotNull { it.assoc[name] }.filter { it !is VarType }
                        if (v.isGround && declared.isNotEmpty() && declared.none { it == v || meets(v, it) }) {
                            val expected = declared.map { prettyPrintType(it) }.distinct().sorted().joinToString(" | ")
                            throw TypeError("assoc", "`having '$name = ${prettyPrintType(v)}` but no impl of ability '${a.name}' declares '$name = ${prettyPrintType(v)} (declared: $expected).").coded(
                                com.mezze.language.parsedast.diagnostics.ErrorCode.T0210_ANNOTATION_VS_BODY_MISMATCH,
                                "change the `having` binding to one of: $expected, or drop it to let it be inferred",
                            )
                        }
                    }
                }
                go(x.paramType, false); go(x.returnType, false)
            } else x.anyChild { go(it, false); false }
        }
        go(t, true)
    }

    // ---- groups ----------------------------------------------------------------

    /**
     * The declarations as groups of mutually recursive ones, every group after the groups it uses.
     * A method call is a use of each inherent impl of this module that has a method of that name —
     * a guess by name, so where it closes a cycle it is not counted: the method then has its
     * registered type until its body is typed.
     */
    private fun groups(decls: List<ParsedDecl>): List<List<ParsedDecl>> {
        val byName = HashMap<String, Int>()
        val performers = HashMap<String, Int>()
        val methods = HashMap<String, ArrayList<Int>>()
        for ((i, d) in decls.withIndex()) {
            declAt[d] = i
            when (d) {
                is ParsedLetDecl -> if (d.isSimpleBinding) byName[d.variableName] = i else for (n in d.pattern.extractBindings()) byName[n] = i
                is ParsedPerformerDecl -> performers[d.performerName] = i
                is ParsedImplAbilityDecl -> if (d.isInherent) {
                    d.contentHash?.let { implAt[it] = i; localMethods.getOrPut(it) { HashMap() } }
                    for (op in d.operations) methods.getOrPut(op.name) { ArrayList() }.add(i)
                }
                else -> Unit
            }
        }
        val hard = Array(decls.size) { IntArray(0) }
        val all = Array(decls.size) { i ->
            val out = LinkedHashSet<Int>()
            val soft = LinkedHashSet<Int>()
            fun body(e: ParsedExpr, bound: Set<String>) {
                references(e, bound) { name -> byName[name]?.let { out += it } }
                if (performers.isNotEmpty()) handlers(e) { name -> performers[name]?.let { out += it } }
                if (methods.isNotEmpty()) members(e) { name -> methods[name]?.let { soft += it } }
            }
            when (val d = decls[i]) {
                is ParsedLetDecl -> body(d.value, emptySet())
                is ParsedPerformerDecl -> for (op in d.operations) body(op.implementation, d.params.mapTo(HashSet()) { it.name })
                is ParsedImplAbilityDecl -> for (op in d.operations) body(op.implementation, emptySet())
                else -> Unit
            }
            out.remove(i); soft.remove(i)
            hard[i] = out.toIntArray()
            (out + soft).toIntArray()
        }
        val out = ArrayList<List<ParsedDecl>>()
        // An impl of an ability is typed before every declaration it does not itself use: what its bodies turn out to need of its
        // variables is then known to each function that uses it, wherever in the module the impl is written.
        val first = decls.indices.sortedBy { i -> if ((decls[i] as? ParsedImplAbilityDecl)?.isInherent == false) 0 else 1 }
        for (group in components(first, all)) {
            if (group.size == 1 || group.all { decls[it] is ParsedLetDecl }) { out += group.map { decls[it] }; continue }
            for (inner in components(group, hard)) out += inner.map { decls[it] }
        }
        return out
    }

    /** The strongly connected components of [nodes] under [edges] (edges leaving [nodes] ignored), each after those it reaches. */
    private fun components(nodes: List<Int>, edges: Array<IntArray>): List<List<Int>> {
        val n = edges.size
        val among = BooleanArray(n)
        for (v in nodes) among[v] = true
        val index = IntArray(n) { -1 }
        val low = IntArray(n)
        val onStack = BooleanArray(n)
        val stack = IntArray(n)
        var top = 0
        val out = ArrayList<List<Int>>(nodes.size)
        var next = 0
        fun strong(v: Int) {
            index[v] = next; low[v] = next; next++
            stack[top++] = v; onStack[v] = true
            for (w in edges[v]) {
                if (!among[w]) continue
                if (index[w] == -1) { strong(w); if (low[w] < low[v]) low[v] = low[w] }
                else if (onStack[w] && index[w] < low[v]) low[v] = index[w]
            }
            if (low[v] == index[v]) {
                if (stack[top - 1] == v) { top--; onStack[v] = false; out += listOf(v); return }
                val group = ArrayList<Int>()
                while (true) {
                    val w = stack[--top]
                    onStack[w] = false
                    group += w
                    if (w == v) break
                }
                group.sort()
                out += group
            }
        }
        for (v in nodes) if (index[v] == -1) strong(v)
        return out
    }

    /** Each performer a `perform` in [e] installs. */
    private fun handlers(e: ParsedExpr, use: (String) -> Unit) {
        if (e is ParsedPerform) for (h in e.handlers) use(h.performer.localName)
        if (e is ParsedMacroCall) handlers(e.compiled(), use) else e.forEachChild { handlers(it, use) }
    }

    /** Each member name [e] reads or calls. */
    internal fun members(e: ParsedExpr, use: (String) -> Unit) {
        if (e is ParsedMemberAccess) use(e.member)
        if (e is ParsedMacroCall) members(e.compiled(), use) else e.forEachChild { members(it, use) }
    }

    /** Whether [e] uses a top-level declaration a diagnosis found at fault. */
    internal fun usesFaulted(e: ParsedExpr): Boolean {
        val names = diag?.faulted?.takeIf { it.isNotEmpty() } ?: return false
        var hit = false
        references(e, emptySet()) { if (it in names) hit = true }
        return hit
    }

    // ---- expressions -----------------------------------------------------------

    internal fun infer(e: ParsedExpr, env: Env, expected: MezzeType?): D {
        at = e.loc
        return diag?.infer(e, env, expected) ?: inferNode(e, env, expected)
    }

    internal fun inferNode(e: ParsedExpr, env: Env, expected: MezzeType?): D = when (e) {
        is ParsedIntLit -> DLit(TypedIntLit(e.value, IntType, e.loc))
        is ParsedFloatLit -> DLit(TypedFloatLit(e.value, FloatType, e.loc))
        is ParsedFracLit -> DLit(TypedFracLit(e.numerator, e.denominator, FracType, e.loc))
        is ParsedCharLit -> DLit(TypedCharLit(e.value, CharType, e.loc))
        is ParsedNatLit -> DLit(TypedNatLit(e.value, nat, e.loc))
        is ParsedStringLit -> {
            val wasTail = tail
            tail = false
            val parts = e.parts.map { p ->
                when (p) {
                    is ParsedStringPart.Literal -> p.value
                    is ParsedStringPart.Interpolation -> infer(p.expr, env, StringType).also { d ->
                        // A diagnosis remembers that the interpolation made the expression's type Str, should an impl later say otherwise.
                        diag?.interpolating(d.ty, { interpolated(e, p) }) { meet(d.ty, StringType) { interpolated(e, p) } } ?: meet(d.ty, StringType) { interpolated(e, p) }
                        s.drain()
                    }
                }
            }
            tail = wasTail
            DStr(parts, e.loc, StringType)
        }
        is ParsedIdentifier -> identifier(e, env)
        is ParsedParens -> infer(e.expr, env, expected)
        is ParsedLambda -> lambda(e, env, expected)
        is ParsedFunctionCall -> call(e, env)
        is ParsedBinaryOp -> binary(e, env)
        is ParsedRecordLit -> record(e, env, expected)
        is ParsedMemberAccess -> member(e, env)
        is ParsedIf -> {
            val wasTail = tail
            tail = false
            val c = infer(e.condition, env, PrimitiveTypes.BOOL_TYPE)
            consume(c.ty)
            if (diag?.notABool(c.ty, e.condition.loc) != true) s.unify(c.ty, PrimitiveTypes.BOOL_TYPE)
            tail = wasTail
            val t = infer(e.thenBranch, env, expected)
            tail = wasTail
            val f = infer(e.elseBranch, env, expected)
            val out = handedOut(expected)
            val ty = if (out != null) { meetInto(out, t.ty) { branch(e.thenBranch, "then", true) }; meetInto(out, f.ty) { branch(e.elseBranch, "else", true) }; out }
                else if (diag != null) joinedBranches(listOf(e.thenBranch to t.ty, e.elseBranch to f.ty), expected) { body, i, others, _, first ->
                    branch(body, if (i == 0) "then" else "else", false, others)
                        .against(first?.takeIf { others == null }?.let { resultOf(it).loc }, if (i == 0) "the `else` branch is" else "the `then` branch is")
                }!!
                else join(t.ty, f.ty) { branch(e.elseBranch, "else", false) }
            s.drain()
            DIf(c, t, f, e.loc, ty).also { it.open = t.open }
        }
        is ParsedMatch -> match(e, env, expected)
        is ParsedDo -> block(e, env, expected)
        is ParsedSeqLit -> {
            val wasTail = tail
            tail = false
            val elem = s.fresh()
            val seq = BuiltinTypes.seqApp(elem)
            val outerJoined = joinedElement
            joinedElement = null
            val out = handedOut((expected?.let { s.prune(it) } as? TypeApplication)?.takeIf { it.constructor == BuiltinTypes.SEQ && it.args.size == 1 }?.args?.single())
            // While diagnosing, three or more plain elements meet as a `match`'s arms do: the ones most of them agree on are what the rest are set against.
            val majority = diag != null && out == null && e.elements.size >= 3 && e.elements.all { it is ParsedSeqElement.Regular }
            val elements = if (majority) {
                val typed = e.elements.map { el -> (el as ParsedSeqElement.Regular).expr to infer(el.expr, env, null) }
                joinedElement = joinedBranches(typed.map { it.first to it.second.ty }, null) { _, i, _, _, first ->
                    element(e, e.elements[i]).flipped().against(first?.loc, "this element is")
                }
                typed.map { false to it.second }
            } else e.elements.map { el ->
                when (el) {
                    // Elements meet as a branch's results do: functions that perform different effects make one that performs either's.
                    // Each element of a list a signature hands out as records it does not show (`[{ name: Str, ... }]`) goes into that type on its own.
                    is ParsedSeqElement.Regular -> if (out != null) (false to infer(el.expr, env, out)).also { d -> meetInto(out, d.second.ty) { element(e, el) }; joinedElement = out }
                    else (false to infer(el.expr, env, null)).also { d -> val had = joinedElement; joinedElement = if (had == null) d.second.ty else join(d.second.ty, had) {
                        element(e, el).against((e.elements.firstOrNull() as? ParsedSeqElement.Regular)?.expr?.loc, "the first element is")
                    }.let { j -> if (j === d.second.ty) keptOpen(had, j) else j } }
                    is ParsedSeqElement.Spread -> (true to infer(el.expr, env, null)).also { meet(it.second.ty, seq) { element(e, el) } }
                }
            }
            joinedElement?.let { s.unify(elem, it) }
            joinedElement = outerJoined
            s.drain()
            tail = wasTail
            DSeq(elements, e.loc, seq)
        }
        is ParsedVariantConstruct -> variant(e, env)
        is ParsedNewtypeConstruct -> {
            val def = registry.typeDeclarations[e.typeName]?.definition as? ParsedNewtypeDef
                ?: throw TypeError("not-a-newtype", "'${e.typeName}' is not a newtype").worded {
                    Faults.notANewtype(
                        e.typeName,
                        registry.lookupAbility(e.typeName) != null || input.imports?.importedAbilities?.containsKey(e.typeName) == true ||
                            com.mezze.language.typechecker.abilities.BuiltInAbilities.isBuiltInAbility(e.typeName),
                        registry.lookupEffect(e.typeName) != null || input.imports?.importedEffects?.containsKey(e.typeName) == true,
                        registry.typeDeclarations[e.typeName]?.definition, e.loc,
                    )
                }
            val found = context.lookup(BindingKey.unqualified(def.constructor)) as? TypingContext.LookupResult.Found
                ?: throw TypeError("not-exported", "the constructor of '${e.typeName}' is not in scope").worded { Faults.newtypeConstructorPrivate(e.typeName, e.loc) }
            val fn = use(importedType(found.binding)) as FunctionType
            val wasTail = tail
            tail = false
            val value = infer(e.value, env, fn.paramType)
            tail = wasTail
            meet(value.ty, fn.paramType) { Site(e.loc, "Newtype construction ${e.typeName}.(...)") }
            s.drain()
            DNewtype(value, e.loc, fn.returnType)
        }
        // A pipe is rewritten into the call it stands for before a module is typed: `@` left over is one written outside any pipe.
        is ParsedPipePlaceholder -> throw com.mezze.language.typechecker.TypeCheckError(
            "'@' can only be used inside a pipe expression (|>).\n\n" +
                "  hint: Use '@' to refer to the piped value:\n" +
                "        value |> func { arg = @ }",
            e.loc,
            code = com.mezze.language.parsedast.diagnostics.ErrorCode.T0402_PIPE_PLACEHOLDER_MISUSE,
            hints = listOf("`@` is only valid in pipe rhs: `x |> f { arg = @ }`"),
        )
        is ParsedPipe -> error("a pipe is rewritten into its call before a module is typed")
        is ParsedPerform -> perform(e, env, expected)
        is ParsedEffectCall -> {
            // `perform op { … }` with no effect named: there is none to look the operation up in.
            if (e.operation.qualifier == null) throw TypeError("effect", "an effect operation performed with no effect named")
            // `perform Effect::op { … }` is the operation `Effect.op { … }`.
            val effect = e.operation.qualifier!!.segments.last()
            val access = ParsedMemberAccess(ParsedIdentifier(qualifier = null, localName = effect, loc = e.loc), e.operation.localName, e.loc)
            effectOp(ParsedFunctionCall(access, e.arguments, e.loc), access, effect, env)
        }
        // A quote is typed as the value it builds; a macro call as the code it expanded to.
        is ParsedQuote -> infer(e.value, env, expected)
        is ParsedMacroCall -> infer(e.compiled(), env, expected)
    }

    /**
     * Two branches made one type, [a] then [b]: the type both have. Functions whose closed rows name different effects meet
     * in their parameters and results, and the one they make performs what either does — a call of the branch's result
     * may perform either's effects.
     */
    private inline fun join(a: MezzeType, b: MezzeType, site: () -> Site): MezzeType {
        val fa = s.prune(a) as? FunctionType
        val fb = s.prune(b) as? FunctionType
        if (fa != null && fb != null && fa.abilityConstraints.isEmpty() && fb.abilityConstraints.isEmpty()) {
            val ra = fa.effects?.let(s::effects) ?: EffectRow(emptySet())
            val rb = fb.effects?.let(s::effects) ?: EffectRow(emptySet())
            if (ra.rowVar == null && rb.rowVar == null && ra.allEffectNames != rb.allEffectNames) {
                meet(fa.paramType, fb.paramType, site)
                meet(fa.returnType, fb.returnType, site)
                val instances = LinkedHashMap<String, EffectInstance>()
                for (i in ra.effectInstances + rb.effectInstances) {
                    val had = instances[i.name]
                    if (had == null) { instances[i.name] = i; continue }
                    for ((k, v) in i.associatedTypes) had.associatedTypes[k]?.let { meet(it, v, site) }
                }
                val named = (ra.effects + rb.effects).filterTo(LinkedHashSet()) { it !in instances }
                return FunctionType(fa.paramType, fa.returnType,
                    EffectRow(named, instances.values.toSet(), ra.effectHashes + rb.effectHashes, null, ra.performed || rb.performed))
            }
        }
        // Such functions held in records' fields or types' arguments — a route table's handlers, `[router.table {}, route {…}]` —
        // join the same way, each where it is held: the value made holds functions that perform what either's do.
        if (holdsUnlikeRows(a, b, com.mezze.language.ast.SharedWalk())) {
            val made = heldRowsJoined(a, b)
            for ((x, y) in toMeet) meet(x, y, site)
            toMeet.clear()
            return made
        }
        // Two values of groups nothing declares, each fixed where it was bound: the branch gives either, so its group holds both —
        // the branch's own type, or an argument of it (`Result 'a | A |` beside `Result 'a | B |`).
        if (widens(a, b)) return widened(a, b, site)
        if (s.ofTwoCallerRows(a, b) != null) { meetBesideRows(a, b, site()); return keptOpen(a, b) }
        meet(a, b, site)
        return keptOpen(a, b)
    }

    /**
     * While a rejected module is diagnosed: the branches of an `if` or the arms of a `match`, each its body and its type, made one
     * type so that the one reported is the one that differs — from what an annotation says the whole gives, where one says it and
     * an arm agrees with it; else, where most of the arms agree, from those — never a right arm for following a wrong first one.
     * [site] is a branch's: its body, its index, what it is set against (null: the branches before it) and how it is named (null: as usual).
     * Only a rejected module is diagnosed, so what is accepted does not change.
     */
    private fun joinedBranches(items: List<Pair<ParsedExpr, MezzeType>>, expected: MezzeType?, site: (ParsedExpr, Int, String?, String?, ParsedExpr?) -> Site): MezzeType? {
        val d = diag!!
        if (items.isEmpty()) return null
        fun plain(t: MezzeType) = s.resolve(t).let { r -> r.isGround && !holdsFunction(r) }
        val said = expected?.let { writtenFor[it] }
        if (said != null && expected != null && plain(expected) && items.any { (_, t) -> plain(t) && d.fits(expected, t) }) {
            for ((i, x) in items.withIndex()) meetInto(expected, x.second) { site(x.first, i, said, null, null) }
            return expected
        }
        var order: List<Int> = items.indices.toList()
        var most: List<Int> = emptyList()
        // Where every arm's type is said in full, the arms most of them agree on are what the rest are set against.
        if (items.size >= 3 && items.all { (_, t) -> plain(t) }) {
            val types = items.map { it.second }
            val first = d.agreeing(types, 0, items.indices.toList())
            val rest = items.indices.filter { it !in first }
            if (rest.isNotEmpty()) {
                val other = d.agreeing(types, rest.first(), rest)
                if (other.size > first.size) { most = other; order = other + items.indices.filter { it !in other } }
            }
        }
        val against = if (most.isEmpty()) null else "arms ${numbered(most.map { it + 1 })} are"
        var joined: MezzeType? = null
        for (i in order) {
            val (body, t) = items[i]
            val minority = against != null && i !in most
            joined = joined?.let { j -> join(j, t) { site(body, i, if (minority) against else null, if (minority) "arm ${i + 1}" else null, items[order[0]].first) } } ?: t
        }
        return joined
    }

    /** `1`, `1 and 2`, `1, 2 and 3`. */
    private fun numbered(xs: List<Int>): String = if (xs.size == 1) "${xs[0]}" else xs.dropLast(1).joinToString(", ") + " and " + xs.last()

    /** Whether [t] is or holds a function: two of those meet by more than unifying them. */
    private fun holdsFunction(t: MezzeType): Boolean = when (val x = s.prune(t)) {
        is FunctionType -> true
        is RecordType -> x.fields.values.any(::holdsFunction)
        is VariantType -> x.constructors.values.any { it != null && holdsFunction(it) } || x.typeArgs.any(::holdsFunction)
        is TypeApplication -> x.args.any(::holdsFunction)
        is NewtypeType -> holdsFunction(x.wrappedType)
        else -> false
    }

    /**
     * Two branches' records whose rows are two a signature's callers supply ([Store.ofTwoCallerRows]): the two are never one type,
     * and a branch gives either — the fields both list, each one type, and a row of its own, hidden ([keptOpen]).
     */
    private fun meetBesideRows(a: MezzeType, b: MezzeType, at: Site) {
        val (x, y) = s.ofTwoCallerRows(a, b) ?: return meet(a, b) { at }
        for ((k, t) in x.fields) y.fields[k]?.let { u -> meetBesideRows(t, u, at) }
    }

    /**
     * [expected], where it is a record a signature writes open (`-> { name: Str, ... }`): any record with at least its fields
     * goes there, so each branch, or each element of a list, goes into it on its own rather than first meeting the others —
     * `if b then { name = "x", age = 1 } else { name = "y" }` is one.
     */
    private fun handedOut(expected: MezzeType?): RecordType? {
        val x = expected?.let { s.prune(it) } as? RecordType ?: return null
        val row = s.record(x).rowVar ?: return null
        return if (!s.isMeta(row) && row.isUserSpecified()) x else null
    }

    /**
     * [a] once it has met [b], a branch beside it: where the two are records of different rows, one written open (`{ name: Str, ... }`),
     * the branch gives either, so its type is the fields both list and the rest unseen. A closed record's further fields are not
     * ones every branch has, and a parameter's other fields are not ones a literal beside it has.
     */
    private fun keptOpen(a0: MezzeType, b0: MezzeType): MezzeType {
        val a = s.prune(a0)
        val b = s.prune(b0)
        if (a === b) return a0
        return when {
            a is RecordType && b is RecordType -> {
                val x = s.record(a)
                val y = s.record(b)
                val xr = x.rowVar
                val yr = y.rowVar
                fun written(r: com.mezze.language.ast.RowVar?) = r != null && !s.isMeta(r) && r.isUserSpecified()
                // Two records that met with different rows, one at least written open (`...`): a branch gives either, and
                // neither's other fields are the other's — a caller's row is not what a literal beside it has. What the branch
                // gives is the fields both list and fields no one sees: a row of its own, hidden.
                if (xr != yr && (written(xr) || written(yr)) && (xr == null || written(xr)) && (yr == null || written(yr))) {
                    val both = x.fields.keys.filterTo(LinkedHashSet()) { it in y.fields }
                    val fields = LinkedHashMap<String, MezzeType>()
                    for (k in both) fields[k] = keptOpen(x.fields.getValue(k), y.fields.getValue(k))
                    val one = x.identity == y.identity && x.typeArgs == y.typeArgs
                    return RecordType(fields, com.mezze.language.ast.RowVar.userOpen(), if (one) x.identity else com.mezze.language.ast.TypeIdentity.Anonymous,
                        if (one) x.typeArgs else emptyList())
                }
                if (x.fields.keys != y.fields.keys) return a0
                var same = true
                val fields = LinkedHashMap<String, MezzeType>()
                for ((k, t) in x.fields) { val z = keptOpen(t, y.fields.getValue(k)); if (z !== t) same = false; fields[k] = z }
                if (same) a0 else RecordType(fields, x.rowVar, x.identity, x.typeArgs, x.outgrown)
            }
            a is TypeApplication && b is TypeApplication && a.constructor == b.constructor && a.args.size == b.args.size -> {
                val args = a.args.indices.map { keptOpen(a.args[it], b.args[it]) }
                if (args.indices.all { args[it] === a.args[it] }) a0 else TypeApplication(a.constructor, args, a.identity)
            }
            else -> a0
        }
    }

    /** The rows of two functions [join] makes one that performs either's: closed, naming different effects, no ability asked of either. */
    private fun unlikeRows(fa: FunctionType, fb: FunctionType): Pair<EffectRow, EffectRow>? {
        if (fa.abilityConstraints.isNotEmpty() || fb.abilityConstraints.isNotEmpty()) return null
        val ra = fa.effects?.let(s::effects) ?: EffectRow(emptySet())
        val rb = fb.effects?.let(s::effects) ?: EffectRow(emptySet())
        return if (ra.rowVar == null && rb.rowVar == null && ra.allEffectNames != rb.allEffectNames) ra to rb else null
    }

    /** The same declaration, or two values of no declaration: what [heldRowsJoined] may walk into side by side. */
    private fun sameIdentity(x: com.mezze.language.ast.TypeIdentity, y: com.mezze.language.ast.TypeIdentity): Boolean =
        x == y || x is com.mezze.language.ast.TypeIdentity.Declared && y is com.mezze.language.ast.TypeIdentity.Declared && x.hash == y.hash

    /** Whether [a] and [b] hold, at one place in closed records' fields or in type arguments, two functions of [unlikeRows]. */
    private fun holdsUnlikeRows(a0: MezzeType, b0: MezzeType, walk: com.mezze.language.ast.SharedWalk<Unit>): Boolean {
        val a = s.prune(a0)
        val b = s.prune(b0)
        // A part met again was looked at the first time: a type is a graph.
        if (a === b || !walk.first(a)) return false
        return when {
            a is FunctionType && b is FunctionType -> unlikeRows(a, b) != null
            a is RecordType && b is RecordType -> {
                val x = s.record(a)
                val y = s.record(b)
                x.rowVar == null && y.rowVar == null && x.fields.keys == y.fields.keys && sameIdentity(x.identity, y.identity) &&
                    x.fields.any { (k, t) -> holdsUnlikeRows(t, y.fields.getValue(k), walk) }
            }
            a is TypeApplication && b is TypeApplication ->
                a.constructor == b.constructor && a.args.size == b.args.size && sameIdentity(a.identity, b.identity) &&
                    a.args.indices.any { holdsUnlikeRows(a.args[it], b.args[it], walk) }
            else -> false
        }
    }

    /**
     * [a] and [b] where [holdsUnlikeRows] says they hold functions of [unlikeRows]: the same parts, each such pair made one function
     * that performs what either does. What is to be made equal beside them is left in [toMeet].
     */
    private fun heldRowsJoined(a0: MezzeType, b0: MezzeType): MezzeType {
        val a = s.prune(a0)
        val b = s.prune(b0)
        if (a is FunctionType && b is FunctionType) unlikeRows(a, b)?.let { (ra, rb) ->
            toMeet += a.paramType to b.paramType
            toMeet += a.returnType to b.returnType
            val instances = LinkedHashMap<String, EffectInstance>()
            for (i in ra.effectInstances + rb.effectInstances) {
                val had = instances[i.name]
                if (had == null) { instances[i.name] = i; continue }
                for ((k, v) in i.associatedTypes) had.associatedTypes[k]?.let { toMeet += it to v }
            }
            val named = (ra.effects + rb.effects).filterTo(LinkedHashSet()) { it !in instances }
            return FunctionType(a.paramType, a.returnType,
                EffectRow(named, instances.values.toSet(), ra.effectHashes + rb.effectHashes, null, ra.performed || rb.performed))
        }
        if (a is RecordType && b is RecordType) {
            val x = s.record(a)
            val y = s.record(b)
            if (x.rowVar == null && y.rowVar == null && x.fields.keys == y.fields.keys && sameIdentity(x.identity, y.identity) && x.typeArgs.size == y.typeArgs.size) {
                for (i in x.typeArgs.indices) toMeet += x.typeArgs[i] to y.typeArgs[i]
                return x.copy(fields = x.fields.entries.associateTo(LinkedHashMap()) { (k, t) -> k to heldRowsJoined(t, y.fields.getValue(k)) })
            }
        }
        if (a is TypeApplication && b is TypeApplication && a.constructor == b.constructor && a.args.size == b.args.size && sameIdentity(a.identity, b.identity)) {
            return TypeApplication(a.constructor, a.args.indices.map { heldRowsJoined(a.args[it], b.args[it]) }, a.identity)
        }
        toMeet += a to b
        return a
    }

    /** The two groups of [a] and [b] where a branch that gives either holds both: neither declared nor walled, and one closed without a tag the other has. */
    private fun groups(a: MezzeType, b: MezzeType): Pair<VariantType, VariantType>? {
        val va = (s.prune(a) as? VariantType)?.let { s.variant(it) } ?: return null
        val vb = (s.prune(b) as? VariantType)?.let { s.variant(it) } ?: return null
        val anonymous = com.mezze.language.ast.TypeIdentity.Anonymous
        if (va.identity != anonymous || vb.identity != anonymous || va.ascriptionWall || vb.ascriptionWall || va.typeArgs.isNotEmpty() || vb.typeArgs.isNotEmpty()) return null
        if (!((va.rowVar == null && vb.constructors.keys.any { it !in va.constructors }) || (vb.rowVar == null && va.constructors.keys.any { it !in vb.constructors }))) return null
        if (!listOfNotNull(va.rowVar, vb.rowVar).all { s.isMeta(it) }) return null
        if (!va.constructors.all { (k, x) -> k !in vb.constructors || (x == null) == (vb.constructors[k] == null) }) return null
        return va to vb
    }

    private fun application(t: MezzeType): TypeApplication? = when (val p = s.prune(t)) {
        is TypeApplication -> p
        is VariantType -> (p.identity as? com.mezze.language.ast.TypeIdentity.Declared)?.takeIf { p.typeArgs.isNotEmpty() }?.let { TypeApplication(it.displayName, p.typeArgs, it) }
        else -> null
    }

    /** Whether joining [a] and [b] makes a group that holds both's tags, at the top or in an argument. */
    private fun widens(a: MezzeType, b: MezzeType): Boolean {
        if (groups(a, b) != null) return true
        val x = application(a) ?: return false
        val y = application(b) ?: return false
        if (x.constructor != y.constructor || x.identity != y.identity || x.args.size != y.args.size) return false
        return x.args.indices.any { widens(x.args[it], y.args[it]) }
    }

    private inline fun widened(a: MezzeType, b: MezzeType, site: () -> Site): MezzeType {
        val made = widenedAt(a, b)
        for ((x, y) in toMeet) meet(x, y, site)
        toMeet.clear()
        return made
    }

    private val toMeet = ArrayList<Pair<MezzeType, MezzeType>>()

    /** The join of [a] and [b] where [widens] says there is one; what is to be made equal beside it is left in [toMeet]. */
    private fun widenedAt(a: MezzeType, b: MezzeType): MezzeType {
        groups(a, b)?.let { (va, vb) ->
            val both = LinkedHashMap<String, MezzeType?>(va.constructors)
            for ((k, y) in vb.constructors) {
                val x = both[k]
                if (k !in both) both[k] = y else if (x != null && y != null) toMeet += x to y
            }
            return VariantType(both, if (va.rowVar == null && vb.rowVar == null) null else s.freshRow(Store.VARIANT))
        }
        val x = application(a)
        val y = application(b)
        if (x != null && y != null && widens(a, b)) {
            return TypeApplication(x.constructor, x.args.indices.map { i -> if (widens(x.args[i], y.args[i])) widenedAt(x.args[i], y.args[i]) else x.args[i].also { toMeet += it to y.args[i] } }, x.identity)
        }
        toMeet += a to b
        return a
    }

    /** What the elements of the list literal being typed have come to so far. */
    private var joinedElement: MezzeType? = null

    private fun identifier(e: ParsedIdentifier, env: Env): D {
        val name = e.localName
        val q = e.qualifier
        used(if (q == null) name else "${q.segments.joinToString("::")}::$name")
        if (q == null) {
            env.lookup(name)?.let { l ->
                l.self?.let { it.used = true; it.uses += e.loc }
                l.value?.let { v -> e.loc?.let { boundTo[it] = v } }
                var ty = if (l.poly) use(l.type, all = false) else l.type
                for (r in l.rows) ty = withRow(ty, r, s.writtenRowCopy(r))
                if (l.recordRows.isNotEmpty()) ty = s.copyingRows(ty, l.recordRows)
                return variable(name, null, e.loc, ty)
            }
            tops[name]?.let { t ->
                diag?.referenced(e)
                if (!t.done) {
                    // Only a function may be used while it is being defined.
                    var v = t.decl.value
                    while (v is ParsedParens) v = v.expr
                    if (v !is ParsedLambda) throw TypeError("unknown-name", "'$name' is used in its own definition")
                    t.self?.let { it.used = true; it.uses += e.loc }
                }
                if (t.done) {
                    t.uses++
                    t.usedBy += typingTop
                    // A value that keeps a constraint: its type and constraints instantiated together, each use settling them.
                    if (t.constraints.isNotEmpty()) return variable(name, null, e.loc, (use(FunctionType(RecordType(emptyMap()), t.scheme, null, t.constraints), ofValue = true) as FunctionType).returnType)
                    // An inherent operation written before an annotated declaration reads it as written: the declaration's own variables.
                    val early = earlyUses?.takeIf { t.annotated && (declAt[t.decl] ?: 0) > currentAt }
                    if (early == null) return variable(name, null, e.loc, use(t.scheme))
                    val map = HashMap<Any, Any>()
                    val ty = use(t.scheme, map = map)
                    val vars = HashSet<TypeVar>()
                    com.mezze.language.ast.collectTypeVariables(t.scheme, vars)
                    for (v in vars) (map[v.id] as? MezzeType)?.let { early += v to it }
                    return variable(name, null, e.loc, ty)
                }
                return variable(name, null, e.loc, t.type)
            }
        }
        // `m::Tag` names a constructor, and a constructor belongs to no module: it is the tag, exactly as
        // `m::Tag { … }` is (the parser writes that one as the tag). `m::Type` is a type, and a type is not a value.
        // Both used to be bound to a fresh variable — anything at all — and the program died at run time.
        if (q != null) imported(name, q)?.contentHash?.let { h -> registry.lookupType(name, h) }?.let { decl ->
            val def = decl.definition
            if (def is ParsedVariantDef && def.constructors.any { it.name == name }) return variant(ParsedVariantConstruct(name, null, e.loc), env)
            refuse(
                "'${q.segments.joinToString("::")}::$name' is a type, not a value.",
                com.mezze.language.parsedast.diagnostics.ErrorCode.T0201_TYPE_MISMATCH,
                if (def is ParsedNewtypeDef) "build a value of it with its constructor: `${def.constructor}.(…)`"
                else "build a value of the type, or name a function or constant from that module",
                e.loc,
            )
        }
        // A module is named by its last segment, however much of its path is written.
        val key = if (q == null) BindingKey.unqualified(name) else BindingKey(q.segments.lastOrNull(), name)
        val found = context.lookup(key) as? TypingContext.LookupResult.Found
        if (found == null) {
            // An impl the compiler generated is its own code wherever it is typed: it may name a native as the standard library does.
            if (q == null && (name == MagicParams.CRASH || (name.startsWith(MagicParams.NATIVE_PREFIX) && (nativeCapable || e.loc.file == com.mezze.language.typechecker.derive.DerivedImplGenerator.DERIVED_FILE)))) {
                val declared = natives[name]
                val ty = if (declared == null) s.fresh() else if (!declared.holdsTypeVar()) s.instantiate(declared, true) else {
                    val map = HashMap<Any, Any>()
                    s.instantiate(declared, true, map).also { nativeUses.getOrPut(name) { ArrayList() } += map }
                }
                return variable(name, null, e.loc, ty).also { (it as DVar).native = true }
            }
            // A native outside the standard library is a name nothing defines here (#109).
            throw TypeError("unknown-name", "'$name' is not defined")
        }
        imported(name, q)?.takeIf { it.valueConstraints.isNotEmpty() }?.let { b ->
            val constraints = b.valueConstraints.map { c ->
                val def = registry.lookupAbility("", c.abilityHash) ?: abilities.named("", c.abilityHash)?.decl ?: refuse(
                    "'$name' is a value whose type asks for an ability that is not in scope in this module, so its use here cannot be asked for it.",
                    com.mezze.language.parsedast.diagnostics.ErrorCode.V0401_ABILITY_NOT_DEFINED, "import the ability beside '$name' from the module that declares it", e.loc,
                )
                FunctionAbilityConstraint(def.name, c.typeArgs, abilityHash = c.abilityHash)
            }
            // Its type and constraints instantiated together: each use settles them.
            val at = use(FunctionType(RecordType(emptyMap()), b.type, null, constraints), ofValue = true) as FunctionType
            return variable(name, q, e.loc, at.returnType)
        }
        return variable(name, q, e.loc, use(importedType(found.binding)))
    }

    /** The import [name] (written under [q]) names. */
    private fun imported(name: String, q: ParsedModulePath?): com.mezze.language.typechecker.module.ImportedBinding? {
        val all = input.imports?.importedBindings ?: return null
        return if (q != null) all["${q.shortName}::$name"] ?: all[name] else all[name]
    }

    private fun variable(name: String, q: ParsedModulePath?, loc: Loc, ty: MezzeType): D =
        DVar(name, q, loc, ty).also { it.open = s.isUnbound(s.prune(ty)) }

    private val nativeCapable = com.mezze.language.ast.ModulePathConventions.isNativeCapable(input.path)

    /** Each native's type as the annotated wrapper that passes its own parameters straight to it declares it. */
    private val natives: Map<String, MezzeType> by lazy {
        val annotated = HashMap<ParsedLetDecl, MezzeType>()
        for (d in input.module.decls) if (d is ParsedLetDecl) d.typeAnnotation?.let { a ->
            annotated[d] = com.mezze.language.typechecker.types.closeUncarriedCallbackTails(TypeAnnotationConverter.convertWith(a, config)) { carriesRow(it, HashSet()) }
        }
        HashMap<String, MezzeType>().also { com.mezze.language.typechecker.types.collectNativeDeclaredTypes(input.module.decls, annotated, it) }
    }

    private val imported = java.util.IdentityHashMap<TypingContext.Binding, MezzeType>()

    private fun importedType(b: TypingContext.Binding): MezzeType = imported.getOrPut(b) {
        when (b) {
            is TypingContext.Binding.Monomorphic -> b.type
            is TypingContext.Binding.Polymorphic -> {
                val sc = b.scheme
                val fn = sc.type as? FunctionType
                if (sc.constraints.isEmpty() || (fn != null && fn.abilityConstraints.isNotEmpty())) sc.type
                else error("a constrained value is used through its constraints, a constrained function through its type's")
            }
        }.also(::requireFirstOrder).let(s::produced)
    }

    /** A finished binding's type for one use: fresh variables, and an obligation per constraint. */
    private fun use(scheme: MezzeType, all: Boolean = true, map: HashMap<Any, Any> = HashMap(), ofValue: Boolean = false): MezzeType {
        if (scheme.isGround && (scheme !is FunctionType || scheme.abilityConstraints.isEmpty())) return scheme
        val t = s.instantiate(scheme, all, map)
        if (t is FunctionType && t.abilityConstraints.isNotEmpty()) {
            // Every constraint with every associated type it binds, whichever module the binding is from: a use is typed
            // the same beside the definition and through an import.
            for (c in t.abilityConstraints) abilities.require(c, ofValue = ofValue)
        }
        return t
    }

    internal fun lambda(e: ParsedLambda, env: Env, expected: MezzeType?): D {
        val exp = expected?.let { s.prune(it) } as? FunctionType
        val expFields = (exp?.paramType?.let { s.prune(it) } as? RecordType)?.let { s.record(it).fields }
        // An open callback type (`{ a: Int, ... } -> R`): the callee passes at least the fields it names, maybe more. A callback
        // there may name only those, and a callback handed to a call says "maybe more" with `...` (T0211).
        // An annotated definition says it by its own open annotation.
        exp?.paramType?.let { s.prune(it) as? RecordType }?.let { s.record(it) }?.takeIf { s.userOpen(it.rowVar) }?.let { slot ->
            val names = when (val p = e.params) { is ParsedLambdaParams.Untyped -> p.names; is ParsedLambdaParams.Typed -> p.fields.map { it.name } }
            val extra = names.filter { it !in slot.fields }
            if (extra.isNotEmpty()) throw TypeError("callback-names", "a callback naming a field its open type does not guarantee").worded { Faults.callbackNeedsUnguaranteed(e, extra, slot.fields.keys) }
            val p = e.params
            // An annotated definition's own annotation already says "maybe more"; a callback handed to a call says it with `...`.
            if (e !== enclosingValue && !(p is ParsedLambdaParams.Untyped && p.isOpen)) {
                throw TypeError("callback-names", "a closed callback pattern against an open callback type").worded { Faults.callbackClosedAgainstOpen(e, names, slot.fields.keys) }
            }
        }
        val params = when (val p = e.params) {
            is ParsedLambdaParams.Untyped -> {
                p.names.mapIndexed { i, n -> DParam(n, p.nameLocs.getOrNull(i) ?: e.loc, null, expFields?.get(n) ?: s.fresh()) }
            }
            // One written parameter list is one signature: each `<...>` in it, a written alias's too, is one row.
            is ParsedLambdaParams.Typed -> { val rows = paramRows ?: TypeAnnotationConverter.SharedRowVar(); paramRows = null; p.fields.map { f ->
                // `{ n: Int, flag }` — a parameter left untyped among typed ones is written as a variable of its own name: nothing is said of it.
                // Unless another parameter writes that variable too: `{ a: 'a, b: 'a }` says both are one type.
                val own = (f.type as? ParsedNamedType)?.name == "'" + f.name &&
                    p.fields.none { g -> g !== f && g.type.anyDeep { (it as? ParsedNamedType)?.name == "'" + f.name } }
                val t = if (own) expFields?.get(f.name) ?: s.fresh() else convert(f.type, rows)
                DParam(f.name, f.loc, t, t)
            } }
        }
        // `{ v: 'a } with Show 'a -> Str = { v } -> …`: what the lambda writes of its result and its constraints, over its parameters' variables.
        val writtenRet = e.returnType?.let { convert(it) }
        val writtenConstraints = if (e.abilityConstraints.isEmpty()) emptyList()
            else (convert(com.mezze.language.parsedast.ParsedFunctionType(com.mezze.language.parsedast.ParsedRecordType(emptyList(), false, e.loc), com.mezze.language.parsedast.ParsedRecordType(emptyList(), false, e.loc), null, e.abilityConstraints, e.loc)) as FunctionType).abilityConstraints
        val scope = LinkedHashMap<String, Local>()
        val fields = LinkedHashMap<String, MezzeType>()
        for (p in params) {
            if (scope.put(p.name, Local(p.solved, false)) != null) throw TypeError("duplicate", "a parameter named twice").worded { Faults.duplicateParam(e, p.name) }
            fields[p.name] = p.solved
            // A diagnosis names each parameter's variable, and keeps a top-level function's: where the body made it a type is the why of a call's fault.
            diag?.let { d -> d.param(p.name, p.solved, if (e === d.top?.decl?.value) d.top?.name else null) }
        }
        // The rows its typed parameters write are its caller's, as a signature's are.
        if (e.params is ParsedLambdaParams.Typed) s.suppliedByCaller(FunctionType(RecordType(LinkedHashMap(fields)), RecordType(emptyMap())))
        val outer = ambient
        val wasTail = tail
        val outerFn = enclosingFn
        val wasInResult = inResult
        // A lambda inside a statement is not part of what its function returns: a call of that function in it is no tail call.
        if (e !== enclosingValue && !inResult) enclosingFn = null
        if (e === enclosingValue) inResult = true
        val mine = Ambient()
        ambient = mine
        tail = true
        val since = useCount
        // Rows written open on this function's own parameters, its binding unannotated: each is `<>` unless the function carries it.
        val ownOpen = if (exp == null && e.params is ParsedLambdaParams.Typed) LinkedHashSet<RowVar>().also { into -> for (t in fields.values) effectRows(t, into) }.filterTo(LinkedHashSet()) { !s.isMeta(it) } else emptySet()
        for (r in ownOpen) intoPure[r] = null
        val free = exp == null && e !in handed
        if (!free) shaped += mine
        val outerParams = lambdaParams
        lambdaParams = scope.keys
        val outerGivens = abilities.givens
        if (writtenConstraints.isNotEmpty()) abilities.givens = outerGivens + writtenConstraints
        if (diag != null) {
            if (exp != null) writtenReturns[exp]?.let { writtenFor[exp.returnType] = it }
            else if (writtenRet != null) writtenFor[writtenRet] = "the function's result is written as"
        }
        val body = try {
            infer(e.body, env.with(scope), exp?.returnType ?: writtenRet).also { b ->
                if (writtenRet != null) trying(b.ty, writtenRet, { Site(e.body.loc, "Lambda return type annotation") }) { s.unify(b.ty, writtenRet); s.returned(writtenRet, b.ty) }
                if (free) unpinnedParams(mine, scope.keys, fields.values)
            }
        } finally { ambient = outer; tail = wasTail; enclosingFn = outerFn; inResult = wasInResult; lambdaParams = outerParams; abilities.givens = outerGivens; mine.closed = true }
        // What a lambda performs is the enclosing function's to know only once the lambda is called, if it is.
        if (mine.tail != null || mine.names.isNotEmpty() || mine.instances.isNotEmpty() || mine.polymorphic) outer?.polymorphic = true
        // Only a free-standing lambda's: where its shape is given (a callback, an annotated binding) its names are the fields it is passed.
        if (exp == null) for (p in params) reportUnused(p.name, since, e.loc, Unused.Kind.PARAMETER)
        // Calls in it still wait on their receivers: what it performs is a row bound when they are settled.
        if (awaited(mine) != null) outer?.polymorphic = true
        var open = mine.tail
        if (open != null) {
            val rest = s.effects(EffectRow(emptySet(), rowVar = open))
            mine.names += rest.effects; mine.hashes += rest.effectHashes
            for (i in rest.effectInstances) instance(mine, i)
            open = rest.rowVar
        }
        var row = if (mine.names.isEmpty() && mine.instances.isEmpty() && open == null && !mine.performed) (if (mine.marked) EffectRow(emptySet()) else null)
            else EffectRow(mine.names, mine.instances.values.toCollection(LinkedHashSet()), mine.hashes, open, mine.performed)
        // Asked for a function whose closed row lists more than this one performs: it is such a function — a row is what it may perform.
        // Not a declaration's own value: what its annotation lists, it performs.
        val asked = if (e === enclosingValue) null else exp?.effects?.let(s::effects)
        if (asked != null && asked.rowVar == null && !asked.performed && open == null && !mine.performed && mine.instances.isEmpty() &&
            asked.allEffectNames.containsAll(mine.names) && asked.allEffectNames != mine.names.toSet()
        ) row = exp!!.effects
        // `{ a, ... }`: the parameter record takes more fields than it names.
        val tail = (e.params as? ParsedLambdaParams.Untyped)?.takeIf { it.isOpen }?.let { s.freshUserRow() }
        // An open row written on the function's own parameters, in a body that also performs an enclosing function's written row:
        // as with the same rows written in an annotation on the binding, they are one row — the enclosing function's.
        if (mine.written.isNotEmpty() && exp == null && e.params is ParsedLambdaParams.Typed && row != null) {
            val own = LinkedHashSet<RowVar>().also { into -> for (t in fields.values) effectRows(t, into) }
            val all = (listOfNotNull(open) + mine.written).distinct()
            val theirs = all.filter { it !in own }
            if (theirs.size == 1 && all.size > 1 && all.none { s.isMeta(it) }) {
                val to = theirs[0]
                fun moved(t: MezzeType): MezzeType { var x = t; for (r in all) if (r != to) x = withRow(x, r, to); return x }
                val shown = LinkedHashMap<String, MezzeType>()
                for ((k, t) in fields) shown[k] = moved(t)
                val ps = params.map { p -> DParam(p.name, p.loc, p.annotated?.let(::moved), moved(p.solved)) }
                carriedIntoPure(ownOpen, ownOpen)
                return DLambda(ps, true, body, e.loc, FunctionType(RecordType(shown, rowVar = tail), body.ty, row.copy(rowVar = to), writtenConstraints)).also { functions += it.ty }
            }
        }
        if (exp == null && e.params is ParsedLambdaParams.Typed) {
            val own = LinkedHashSet<RowVar>().also { into -> for (t in fields.values) effectRows(t, into) }
            if (own.isNotEmpty()) paramWritten[e] = own
        }
        var type = FunctionType(RecordType(fields, rowVar = tail), body.ty, row, writtenConstraints)
        // Written on its own parameters with no annotation on the binding, a callback's bare `<...>` that nothing of the function
        // carries — not its row, not its result — is `<>`, as in a declaration's annotation: an effectful callback is refused at the call.
        if (exp == null && e.params is ParsedLambdaParams.Typed && paramWritten[e] != null) {
            type = com.mezze.language.typechecker.types.closeUncarriedCallbackTails(type) { r -> carriesRow(r, HashSet()) || carriesRow(s.resolve(r), HashSet()) } as FunctionType
        }
        if (ownOpen.isNotEmpty()) carriedIntoPure(ownOpen, LinkedHashSet<RowVar>().also { effectRows(type, it) })
        return DLambda(params, e.params is ParsedLambdaParams.Typed, body, e.loc, type).also {
            functions += it.ty
            // A second written row is the function's own annotation's to settle; with none, no row carries both.
            if (mine.written.isNotEmpty()) {
                if (e === enclosingValue && exp != null) writtenRows = it.ty to mine.written
                else mine.written.first().let { other -> s.joinTails(other, open ?: other) }
            }
        }
    }

    /** What a call performs, added to the enclosing function's row. */
    /** An effect performed where no function's row can take it. */
    internal fun outsideAnyFunction(): Nothing = refuse(
        "An effect is performed here, outside any function: nothing can handle it. Effectful code must run inside a function.",
        com.mezze.language.parsedast.diagnostics.ErrorCode.V0502_TOP_LEVEL_PERFORM, "move it into a function: `{} -> …`",
    )

    internal fun include(row: EffectRow?) {
        if (row?.rowVar != null) ambient?.polymorphic = true
        val r = row?.let(s::effects) ?: return
        if (r.effects.isEmpty() && r.effectInstances.isEmpty() && r.rowVar == null) {
            if (r.performed) ambient?.performed = true
            return
        }
        val a = ambient ?: outsideAnyFunction()
        if (r.performed) a.performed = true
        a.names += r.effects; a.log += r.effects; a.hashes += r.effectHashes
        for (i in r.effectInstances) instance(a, i)
        val t = r.rowVar ?: return
        if (t in selfRows) return
        tailInto(a, t)
    }

    /** The open row [t] among what [a] performs. */
    private fun tailInto(a: Ambient, t: RowVar) {
        // A row that waits on a receiver is no callback's: what it comes to, [a] performs then.
        if (laters.isNotEmpty() && s.rowIsUnbound(t)) laters[t]?.let { a.awaits += it; it.sites += a; return }
        val had = a.tail?.let { s.effects(EffectRow(emptySet(), rowVar = it)) }
        if (had != null) { a.names += had.effects; a.hashes += had.effectHashes; for (i in had.effectInstances) instance(a, i) }
        val open = had?.rowVar
        // Two rows the program wrote: an annotation on the function may yet say they are one ([checkAgainst]).
        if (open != null && open != t && !s.isMeta(open) && !s.isMeta(t)) { a.written += t; return }
        if (open != null && open != t) s.joinTails(t, open)
        a.tail = open ?: t
    }

    /** [i] among what [a] performs: an effect met twice has the same associated types both times. */
    internal fun instance(a: Ambient, i: EffectInstance) {
        val had = a.instances.putIfAbsent(i.name, i)
        if (had != null && had !== i) s.unifyInstances(had, i)
    }

    private fun call(e: ParsedFunctionCall, env: Env): D {
        diag?.called(e)
        // A lambda handed straight to a call: what the call takes decides its parameters' types, if anything does.
        (e.arguments as? ParsedRecordLit)?.entries?.forEach { en ->
            var v = (en as? ParsedRecordEntry.Field)?.value
            while (v is ParsedParens) v = v.expr
            if (v is ParsedLambda) handed += v
        }
        val f = e.function
        val wasTail = tail
        tail = false
        try {
            if (f is ParsedMemberAccess) {
                val r = f.receiver
                val named = (r as? ParsedIdentifier)?.takeIf { it.qualifier == null }?.localName
                    ?: (r as? ParsedVariantConstruct)?.takeIf { it.value == null }?.constructor
                    ?: qualifiedOwner(r)
                if (named != null && env.lookup(named) == null && named !in tops) {
                    if (registry.lookupEffect(named) != null || input.imports?.importedEffects?.containsKey(named) == true) return effectOp(e, f, named, env)
                    registry.lookupAbility(named)?.let { return staticOp(e, f, abilities.of(it), env) }
                    // A performer is no value: its operations run when its effect is performed, never by calling it.
                    input.build.performerToEffect[named]?.let { effect ->
                        throw TypeError("performer-call", "an operation called through its performer").worded { Faults.operationThroughPerformer(f, named, effect, e.arguments) }
                    }
                    val typeDecl = registry.lookupType(named) ?: input.imports?.importedTypes?.get(named)
                    if (typeDecl != null) {
                        // `Type.op { it = v, … }`: the operation `v.op { … }` of the ability that produces a `Type` — the type named chooses the impl.
                        val args = e.arguments as? ParsedRecordLit
                        val given = args?.entries?.firstOrNull { it is ParsedRecordEntry.Field && it.name == Keywords.IT } as? ParsedRecordEntry.Field
                        if (args != null && given != null && context.findAbilitiesByMethodName(f.member).isNotEmpty()) {
                            val receiver = given.value ?: ParsedIdentifier(qualifier = null, localName = Keywords.IT, loc = given.loc)
                            val access = ParsedMemberAccess(receiver = receiver, member = f.member, loc = f.loc)
                            val rest = ParsedRecordLit(args.entries.filter { it !== given }, args.loc)
                            pinFirst = com.mezze.language.typechecker.util.WellKnownTypeApp.of(constructor = named, args = emptyList(), typeHash = typeDecl.identity)
                            val call = ParsedFunctionCall(function = access, arguments = rest, loc = e.loc)
                            origins.operation(call, named, f.member, Origin.Through.TYPE)
                            return methodCall(call, access, env)
                        }
                        throw TypeError("no-method", "an operation called through a type's name").at(e).worded { Faults.operationThroughType(f, named, e.loc) }
                    }
                    if (r is ParsedVariantConstruct && registry.variantConstructorIndex[named].isNullOrEmpty()) {
                        throw TypeError("unknown-name", "'$named' is not defined").worded {
                            Faults.undefinedReceiver(f, named, registry.abilityNames + input.imports?.importedAbilities?.keys.orEmpty(),
                                registry.effectNames + input.imports?.importedEffects?.keys.orEmpty())
                        }
                    }
                }
                return methodCall(e, f, env)
            }
            val selfTail = wasTail && enclosingFn != null && f is ParsedIdentifier && f.qualifier == null && f.localName == enclosingFn
            return apply(e, infer(f, env, null), env, selfTail)
        } finally { tail = wasTail }
    }

    private fun apply(e: ParsedFunctionCall, fn: D, env: Env, selfTail: Boolean): D {
        if ((fn as? DVar)?.native == true) nativeCalls += Triple(fn.name, e, fn.ty)
        val ft = s.prune(fn.ty)
        val param = (ft as? FunctionType)?.paramType?.let { s.prune(it) }
        val arg = infer(e.arguments, env, param)
        val at = s.prune(arg.ty)
        val ret: MezzeType
        val open = ft !is FunctionType || s.mentionsMeta(ft.returnType)
        if (ft is FunctionType && param is RecordType && at is RecordType) {
            val p = s.record(param)
            val a = s.record(at)
            if (p.rowVar == null && a.fields.keys.any { it !in p.fields }) throw TypeError("extra-field", "an argument the function does not take").worded { Faults.extraCallFields(e, origins.name(e), a.fields.keys.filter { it !in p.fields }, p.fields.keys, a.fields.keys) }
            if (a.rowVar == null && p.fields.keys.any { it !in a.fields }) {
                // A partial application: the fields given are met now; the result asks for the rest, and performs
                // what the function does when it is called with them — nothing is performed here.
                // A field beyond those named goes to the function's open rest (`{ x: Int, ... }`): it asks nothing of it.
                if (argumentsMet(e, p, a)) for ((k, t) in a.fields) p.fields[k]?.let { meetInto(it, t) { called(e, fn.ty, arg.ty) } }
                diag?.partial(e, p.fields.keys.filter { it !in a.fields }, ft.returnType)
                // A function that takes extra fields still takes them: the rest is open, for whoever uses the result too.
                val rest = RecordType(p.fields.filterKeys { it !in a.fields }, rowVar = if (p.rowVar != null) s.freshRow() else null)
                if (rest.rowVar != null) s.keepOpen(rest)
                ret = FunctionType(rest, ft.returnType, ft.effects)
            } else if (!argumentsMet(e, p, a)) {
                include(ft.effects)
                ret = ft.returnType
            } else {
                uncarried(e, ft, p, a)
                // Callbacks that share one open row are taken at what they perform between them; one that performs fewer effects than its slot lists fits the slot.
                meetInto(param, fitted(p, a) ?: at) { called(e, fn.ty, arg.ty) }
                include(ft.effects)
                beyondWritten(p, a)
                ret = ft.returnType
            }
        } else {
            if (ft is FunctionType) { meetInto(ft.paramType, at) { called(e, fn.ty, arg.ty) }; include(ft.effects); ret = ft.returnType }
            else {
                notCallable(e, ft)
                // A function not known yet performs what its row will say: a row of its own.
                ret = s.fresh()
                val row = if (ambient != null && (fn as? DVar)?.native != true) EffectRow(emptySet(), rowVar = s.freshRow(Store.EFFECT)) else null
                meet(ft, FunctionType(at, ret, row)) { called(e, fn.ty, arg.ty, whole = true) }
                include(row)
            }
        }
        s.drain()
        functions += fn.ty
        return DCall(fn, arg, selfTail, fn.ty, e.loc, ret).also { it.open = open }
    }

    /** A call of [callee], a value known to be no function: the value's fault, named as written, never the two types. */
    private fun notCallable(e: ParsedFunctionCall, callee: MezzeType) {
        val known = when (callee) {
            is VarType, is FunctionType, is EffectRow -> return
            is TypeApplication -> if (s.expand(callee).let { it == null || it is FunctionType || it is VarType }) return else callee
            else -> callee
        }
        throw TypeError("not-a-function", "a call of a value that is not a function").worded {
            val shown = prettyPrintType(diag?.shown(known) ?: s.resolve(known))
            val fault = Faults.notAFunction(e, origins.name(e), (e.function as? ParsedFunctionCall)?.let(origins::name), shown)
            // A name a `let` bound: where it was given the value — and, where that `let` hides a function of the same name, that it does.
            val f = e.function as? ParsedIdentifier
            val value = f?.takeIf { it.qualifier == null }?.let { boundTo[it.loc] }
            val at = value?.loc
            if (f == null || at == null) fault
            else {
                val hidden = tops[f.localName]?.let { "the function `${f.localName}` declared at line ${it.decl.loc.startLine}" }
                    ?: (context.lookup(BindingKey.unqualified(f.localName)) as? TypingContext.LookupResult.Found)?.let { "the imported function `${f.localName}`" }
                val label = com.mezze.language.parsedast.diagnostics.Label.secondary(at,
                    "`${f.localName}` is $shown here" + (hidden?.let { ": this `let` hides $it" } ?: ""))
                com.mezze.language.typechecker.TypeCheckError(fault.message, fault.loc, errorType = fault.errorType, code = fault.code,
                    hints = fault.hints + listOfNotNull(hidden?.let { "give the `let` another name to call $it" }), fixHints = fault.fixHints, labels = fault.labels + label)
            }
        }
    }

    /**
     * While a rejected declaration is diagnosed: [args] met with [params] one argument at a time, in the parameters'
     * order, so that what does not fit is reported at that argument, at the innermost place it differs — never as
     * the two whole function types. False where one did not fit (its fault noted). Functions are left to the call
     * as a whole: callbacks sharing a row are taken together there.
     */
    internal fun argumentsMet(e: ParsedFunctionCall, params: RecordType, args: RecordType): Boolean {
        val d = diag ?: return true
        val before = s.resolve(params)
        val mark = s.mark()
        val woken = s.wokenCount
        for ((k, demand) in params.fields) {
            val value = args.fields[k] ?: continue
            val dp = s.prune(demand)
            val vp = s.prune(value)
            // Functions are the call's to meet as a whole; a function where no function can go — or a plain value where one
            // must — is that argument's fault alone, with no row to share.
            if (dp is FunctionType || vp is FunctionType) {
                val other = if (dp is FunctionType) vp else dp
                if (other is FunctionType || other is VarType || other is TypeApplication) continue
            }
            if (d.argument(e, k, demand, value, before) == false) return false
        }
        // All of them fit: taken back, so the call as a whole is met — and worded, should a callback not fit — as it was.
        s.rollback(mark, woken)
        return true
    }

    /**
     * A callback handed to a slot whose row is one the program wrote open and somebody else chooses (an enclosing function's `<...>`):
     * the slot takes any callback, and what this one performs beyond the slot's names is performed by the call, where it is written.
     */
    private fun beyondWritten(params: RecordType, args: RecordType) {
        for ((k, t) in params.fields) {
            val slot = (s.prune(t) as? FunctionType)?.effects?.let(s::effects) ?: continue
            val tail = slot.rowVar ?: continue
            if (s.isMeta(tail)) continue
            val given = (s.prune(args.fields[k] ?: continue) as? FunctionType)?.effects?.let(s::effects) ?: continue
            if (slot.allEffectNames.containsAll(given.allEffectNames)) continue
            val a = ambient ?: outsideAnyFunction()
            for (n in given.effects) if (n !in slot.allEffectNames) { a.names += n; a.log += n; (given.effectHashes[n] ?: registry.resolveEffectHash(n))?.let { h -> a.hashes[n] = h } }
            for (i in given.effectInstances) if (i.name !in slot.allEffectNames) instance(a, i)
        }
    }

    /**
     * The functions [t] is, or holds: a handler stored in a record, a variant's payload or a list is as much a callback of
     * the call as one passed beside it. A call that consumes them — its result carries none on — performs what they do.
     */
    private fun heldCallbacks(t: MezzeType, into: MutableList<FunctionType>, walk: com.mezze.language.ast.SharedWalk<Unit>) {
        val x = s.prune(t)
        // A part met again was found the first time: a type is a graph, and this is what ends the walk over it.
        if (!walk.first(x)) return
        when (x) {
            is FunctionType -> into += x
            is RecordType -> for (f in s.record(x).fields.values) heldCallbacks(f, into, walk)
            is VariantType -> for (f in s.variant(x).constructors.values) if (f != null) heldCallbacks(f, into, walk)
            is TypeApplication -> for (a in x.args) heldCallbacks(a, into, walk)
            is NewtypeType -> heldCallbacks(x.wrappedType, into, walk)
            else -> Unit
        }
    }

    /** What the callbacks among [params] perform, performed by the call itself: the effects their open rows took, less those the callee catches. */
    internal fun charge(params: MezzeType) {
        val p = s.prune(params) as? RecordType ?: return
        val walk = com.mezze.language.ast.SharedWalk<Unit>()
        val callbacks = ArrayList<FunctionType>()
        for (t in s.record(p).fields.values) heldCallbacks(t, callbacks, walk)
        for (cb in callbacks) {
            val row = cb.effects ?: continue
            if (row.rowVar == null) continue
            ambient?.polymorphic = true
            val now = s.effects(row)
            val a = ambient ?: if (now.allEffectNames.isEmpty() && now.rowVar == null) continue else outsideAnyFunction()
            for (n in now.effects) if (n !in row.caughtByAncestor) { a.names += n; a.log += n; (now.effectHashes[n] ?: registry.resolveEffectHash(n))?.let { h -> a.hashes[n] = h } }
            for (i in now.effectInstances) if (i.name !in row.caughtByAncestor) instance(a, i)
            if (now.performed) a.performed = true
            // A callback not known yet — a parameter handed on — performs what its row will say: the function's own row carries that on.
            val t = now.rowVar
            if (t != null && s.rowIsUnbound(t) && t !in selfRows) {
                val open = a.tail?.let { s.effects(EffectRow(emptySet(), rowVar = it)) }?.rowVar
                if (open != null && open != t) s.joinTails(t, open)
                a.tail = open ?: t
            }
        }
    }

    /**
     * Each row written open on the parameters of a function being typed, with where a function of that row was first passed to a
     * position asking for one that performs nothing — null until one is.
     */
    private val intoPure = HashMap<RowVar, Pair<String, Loc?>?>().also { pending ->
        s.deferOpenIntoPure = { r, demand -> if (r in pending) { if (pending[r] == null) pending[r] = s.openIntoPureSays(demand) to diag?.current?.loc; true } else false }
    }

    /**
     * The function whose parameters wrote [own] is typed, and [carried] are the rows its type still has: one of [own] that
     * nothing carries is `<>`, and a callback of it went where a pure one is asked rightly. One the function carries is its
     * caller's to choose: passed to such a position, what the callback performs would be hidden there.
     */
    private fun carriedIntoPure(own: Set<RowVar>, carried: Set<RowVar>) {
        var fault: Pair<String, Loc?>? = null
        for (r in own) { val hit = intoPure.remove(r); if (hit != null && r in carried && fault == null) fault = hit }
        val (says, at) = fault ?: return
        if (diag == null) throw TypeError("open-into-pure", says).coded(com.mezze.language.parsedast.diagnostics.ErrorCode.T0201_TYPE_MISMATCH, Store.OPEN_INTO_PURE_HINT)
        refuse(says, com.mezze.language.parsedast.diagnostics.ErrorCode.T0201_TYPE_MISMATCH, Store.OPEN_INTO_PURE_HINT, at)
    }

    /** A callback's open row in a function whose own row is closed and whose result holds no function: nothing can carry what the callback adds. */
    private fun uncarried(e: ParsedFunctionCall, fn: FunctionType, params: RecordType, args: RecordType) {
        if (fn.effects?.rowVar != null || fn.effects?.performed == true) return
        var carries: Boolean? = null
        for ((k, t) in params.fields) {
            val cb = s.prune(t) as? FunctionType ?: continue
            val row = cb.effects?.let(s::effects) ?: continue
            if (row.rowVar == null) continue
            // A slot that names no effect says nothing of where its callback runs — the function may hand it on —
            // so what the callback performs is not held against the function's row: only a row that names one commits.
            if (row.allEffectNames.isEmpty()) continue
            val given = (s.prune(args.fields[k] ?: continue) as? FunctionType)?.effects?.let(s::effects) ?: continue
            // What the slot names, what the function catches, and what its own row names, a call of it performs already.
            val own = fn.effects?.let(s::effects)?.allEffectNames ?: emptySet()
            val escaping = given.allEffectNames - row.allEffectNames - row.caughtByAncestor - own
            if (escaping.isEmpty()) continue
            // As the function's type writes its result: a row there that this call's callback closed still carried it.
            if (carries ?: (carriesRow(fn.returnType, HashSet()) || carriesRow(s.resolve(fn.returnType), HashSet())).also { carries = it }) return
            throw TypeError("callback-effects", "a callback performs effects its caller's row does not carry").worded { Faults.callbackEscapes(e, escaping, own) }
        }
    }

    /**
     * The arguments as the parameters take their callbacks: a slot's row says what a callback MAY perform, so a callback
     * is taken at its slot's row whenever it performs no more than the slot allows. A closed slot takes a closed callback
     * performing a part of it at the slot's row; callbacks whose slots share one open row perform that row between them,
     * so each is taken at the row naming what any of them performs. The rest of each function type is still met.
     * Null when no argument is taken at another row than its own.
     */
    internal fun fitted(params: RecordType, args: RecordType): RecordType? {
        var out: LinkedHashMap<String, MezzeType>? = null
        // A closed slot: a callback that performs fewer effects than it lists fits it.
        for ((k, t) in params.fields) {
            val want = s.prune(t) as? FunctionType ?: continue
            val have = s.prune(args.fields[k] ?: continue) as? FunctionType ?: continue
            val slot = want.effects?.let(s::effects) ?: continue
            val row = have.effects?.let(s::effects)
            if (slot.rowVar != null || row?.rowVar != null) continue
            val performed = row?.allEffectNames ?: emptySet()
            if (performed == slot.allEffectNames || !slot.allEffectNames.containsAll(performed)) continue
            (out ?: LinkedHashMap(args.fields).also { out = it })[k] = have.copy(effects = want.effects)
        }
        var slots: HashMap<RowVar, ArrayList<String>>? = null
        for ((k, t) in params.fields) {
            val row = (s.prune(t) as? FunctionType)?.effects?.let(s::effects) ?: continue
            val tail = row.rowVar ?: continue
            if (row.effects.isNotEmpty() || row.effectInstances.isNotEmpty() || !s.rowIsUnbound(tail)) continue
            if (s.prune(args.fields[k] ?: continue) !is FunctionType) continue
            (slots ?: HashMap<RowVar, ArrayList<String>>().also { slots = it }).getOrPut(tail) { ArrayList() } += k
        }
        for (keys in slots?.values ?: emptyList()) {
            if (keys.size < 2) continue
            val fns = keys.map { s.prune(args.fields.getValue(it)) as FunctionType }
            val rows = fns.map { it.effects?.let(s::effects) }
            val first = rows[0]
            if (rows.all { (it?.allEffectNames ?: emptySet<String>()) == (first?.allEffectNames ?: emptySet<String>()) && it?.rowVar == first?.rowVar }) continue
            val names = LinkedHashSet<String>()
            val hashes = HashMap<String, Hash>()
            val instances = LinkedHashMap<String, EffectInstance>()
            var tail: RowVar? = null
            var performed = false
            for (r in rows) {
                if (r == null) continue
                names += r.effects; hashes += r.effectHashes
                for (i in r.effectInstances) { val had = instances.putIfAbsent(i.name, i); if (had != null && had !== i) s.unifyInstances(had, i) }
                if (r.performed) performed = true
                val t = r.rowVar ?: continue
                val had = tail
                if (had == null) tail = t else if (had != t) { s.joinTails(t, had); if (!s.isMeta(t)) tail = t }
            }
            val all = EffectRow(names, instances.values.toCollection(LinkedHashSet()), hashes, tail, performed)
            val into = out ?: LinkedHashMap(args.fields).also { out = it }
            for ((i, k) in keys.withIndex()) into[k] = fns[i].copy(effects = all)
        }
        // Callbacks deeper in an argument — the fields of a record in a list — that share one `<...>` there: each performs what any of them does.
        for ((k, t) in params.fields) {
            if (s.prune(t) is FunctionType) continue
            val given = (out ?: args.fields)[k] ?: continue
            val pairs = ArrayList<Pair<FunctionType, FunctionType>>()
            callbacks(t, given, pairs)
            if (pairs.size < 2) continue
            val byTail = LinkedHashMap<RowVar, ArrayList<FunctionType>>()
            for ((want, have) in pairs) {
                val row = want.effects?.let(s::effects) ?: continue
                val tail = row.rowVar ?: continue
                if (row.effects.isNotEmpty() || row.effectInstances.isNotEmpty() || !s.rowIsUnbound(tail)) continue
                byTail.getOrPut(tail) { ArrayList() } += have
            }
            val swap = java.util.IdentityHashMap<MezzeType, MezzeType>()
            for (fns in byTail.values) {
                if (fns.size < 2) continue
                val rows = fns.map { it.effects?.let(s::effects) }
                // Only rows that name what they perform and stop there: a row still open is left to unification.
                if (rows.any { it != null && (it.rowVar != null || it.performed || it.effectInstances.isNotEmpty()) }) continue
                val names = LinkedHashSet<String>()
                val hashes = HashMap<String, Hash>()
                for (r in rows) if (r != null) { names += r.effects; hashes += r.effectHashes }
                if (rows.all { (it?.effects ?: emptySet<String>()) == names }) continue
                val all = EffectRow(names, emptySet(), hashes)
                for (f in fns) swap[f] = f.copy(effects = all)
            }
            if (swap.isEmpty()) continue
            (out ?: LinkedHashMap(args.fields).also { out = it })[k] = swapped(given, swap)
        }
        // One `<...>` shared by a callback argument and callbacks inside another argument (`{ routes: Routes, fallback: … <...> }`):
        // each performs what any of them does, as callbacks sharing one row as arguments do.
        val across = LinkedHashMap<RowVar, ArrayList<Triple<String, FunctionType, Boolean>>>()
        for ((k, t) in params.fields) {
            val given = (out ?: args.fields)[k] ?: continue
            val pairs = ArrayList<Pair<FunctionType, FunctionType>>()
            callbacks(t, given, pairs)
            val direct = s.prune(t) is FunctionType
            for ((want, have) in pairs) {
                val row = want.effects?.let(s::effects) ?: continue
                val tail = row.rowVar ?: continue
                if (row.effects.isNotEmpty() || row.effectInstances.isNotEmpty() || !s.rowIsUnbound(tail)) continue
                across.getOrPut(tail) { ArrayList() } += Triple(k, have, direct)
            }
        }
        for (group in across.values) {
            if (group.mapTo(HashSet()) { it.first }.size < 2) continue
            val rows = group.map { it.second.effects?.let(s::effects) }
            val first = rows[0]
            if (rows.all { (it?.allEffectNames ?: emptySet<String>()) == (first?.allEffectNames ?: emptySet<String>()) && it?.rowVar == first?.rowVar }) continue
            // Only rows that name what they perform and stop there: a row still open is left to unification.
            if (rows.any { it != null && it.rowVar != null }) continue
            val names = LinkedHashSet<String>()
            val hashes = HashMap<String, Hash>()
            val instances = LinkedHashMap<String, EffectInstance>()
            var performed = false
            for (r in rows) if (r != null) {
                names += r.effects; hashes += r.effectHashes; if (r.performed) performed = true
                for (i in r.effectInstances) { val had = instances.putIfAbsent(i.name, i); if (had != null && had !== i) s.unifyInstances(had, i) }
            }
            val all = EffectRow(names, instances.values.toCollection(LinkedHashSet()), hashes, null, performed)
            val into = out ?: LinkedHashMap(args.fields).also { out = it }
            val swaps = HashMap<String, java.util.IdentityHashMap<MezzeType, MezzeType>>()
            for ((k, have, direct) in group) {
                if (direct) into[k] = have.copy(effects = all)
                else swaps.getOrPut(k) { java.util.IdentityHashMap() }[have] = have.copy(effects = all)
            }
            for ((k, swap) in swaps) into[k] = swapped(into.getValue(k), swap)
        }
        return out?.let { RecordType(it, args.rowVar, args.identity) }
    }

    /** The callbacks of [given] at the places [want] has functions: through records' fields and type arguments. */
    private fun callbacks(want0: MezzeType, given0: MezzeType, into: MutableList<Pair<FunctionType, FunctionType>>) {
        val want = s.prune(want0)
        val given = s.prune(given0)
        when {
            want is FunctionType && given is FunctionType -> into += want to given
            want is RecordType && given is RecordType -> for ((k, w) in want.fields) given.fields[k]?.let { callbacks(w, it, into) }
            want is TypeApplication && given is TypeApplication && want.constructor == given.constructor && want.args.size == given.args.size ->
                for (i in want.args.indices) callbacks(want.args[i], given.args[i], into)
            want is TypeApplication && given is RecordType ->
                com.mezze.language.typechecker.types.expandTypeApplicationToRecord(want, registry)?.let { callbacks(it, given, into) }
        }
    }

    /** [t] with each function in [swap] replaced. */
    private fun swapped(t0: MezzeType, swap: java.util.IdentityHashMap<MezzeType, MezzeType>): MezzeType {
        val t = s.prune(t0)
        swap[t]?.let { return it }
        return when (t) {
            is RecordType -> RecordType(t.fields.mapValues { swapped(it.value, swap) }, t.rowVar, t.identity, t.typeArgs, t.outgrown)
            is TypeApplication -> TypeApplication(t.constructor, t.args.map { swapped(it, swap) }, t.identity)
            else -> t
        }
    }

    private fun binary(e: ParsedBinaryOp, env: Env): D {
        val op = e.op.resolved ?: error("the parser resolves every operator it accepts")
        diag?.operator(e)
        val wasTail = tail
        tail = false
        try {
            // The operator means the standard ability, by identity: a declaration that only shares its name is not it.
            val a = abilities.named(op.ability.name)?.takeIf { com.mezze.language.typechecker.WellKnownHashConstants.isOperatorAbility(it.hash) } ?: refuse(
                "Operator '${e.op.symbol}' is the operation '${op.method}' of the standard ability '${op.ability.name}', which is not in scope here.",
                com.mezze.language.parsedast.diagnostics.ErrorCode.T0401_UNKNOWN_OPERATOR,
                "the prelude brings the operator abilities into every module; a declaration of the same name in this module hides the standard one — rename it",
                e.loc,
            )
            // `a op b` is `a.method { r = b }`: the right side is passed as the one parameter the operation declares beside its receiver.
            val declared = (a.ops[op.method]?.paramType as? RecordType ?: unreadableOperation(a, op.method, e.loc)).fields.keys
            val right = declared.singleOrNull { it != Keywords.IT } ?: error("the standard operation '${a.name}.${op.method}' takes its receiver and one operand")
            if (e.right is ParsedStringLit && a.params.size > 1) strRight += e to a.name
            val (call, access) = origins.operator(e, op.method, right)
            val recv = infer(e.left, env, null)
            consume(recv.ty)
            diag?.usedAt(e.loc, e.left.loc)
            return abilityCall(call, access, recv, a, env)
        } finally { tail = wasTail }
    }

    /** An operation whose declared signature could not be read in this module: its row names an effect that is not in scope here. */
    internal fun unreadableOperation(a: AbilityDef, op: String, at: Loc?): Nothing = refuse(
        "Operation '$op' of ability '${a.name}' cannot be used here: its signature names an effect that is not in scope in this module.",
        com.mezze.language.parsedast.diagnostics.ErrorCode.V0505_EFFECT_NOT_DEFINED,
        "import the effects the operation's row names from the module that declares '${a.name}'",
        at,
    )

    /** `Ability.op { args }`: an operation with no receiver, its impl chosen by what the ability's own parameter turns out to be. */
    private fun staticOp(e: ParsedFunctionCall, ma: ParsedMemberAccess, a: AbilityDef, env: Env): D {
        origins.operation(e, a.name, ma.member, Origin.Through.ABILITY)
        abilities.site = e.loc
        if (a.decl.operations.none { it.name == ma.member }) throw TypeError("no-method", "no operation '${ma.member}' in ability '${a.name}'")
            .worded { Faults.operationNotFound(ma, "Method", "ability '${a.name}'", "methods", a.decl.operations.map { it.name }) }
        // Called with some of its arguments, an operation is the function of the rest, as a function in a record is.
        (e.arguments as? ParsedRecordLit)?.let { lit ->
            val declared = (a.ops[ma.member]?.paramType as? RecordType)?.fields?.keys ?: return@let
            val fields = lit.entries.filterIsInstance<ParsedRecordEntry.Field>()
            if (fields.size == lit.entries.size && fields.all { it.name in declared } && declared.any { k -> fields.none { it.name == k } }) {
                a.ops[ma.member]?.let { op -> diag?.partial(e, declared.filter { k -> fields.none { it.name == k } }, op.returnType) }
                abilityOperationValue(ma, a, fields, env)?.let { return it }
            }
        }
        val (fn, ob) = abilities.operation(a, ma.member) ?: unreadableOperation(a, ma.member, e.loc)
        // An ability's operation takes a record: its declaration is refused otherwise (V0416).
        val params = s.prune(fn.paramType) as RecordType
        // Called so with its receiver given (`A.op { it = v, … }`), the receiver among the arguments chooses the impl.
        val arg = infer(e.arguments, env, params)
        // The arguments as a function's are: a name the operation does not take, one it needs and is not given, and each
        // argument against its parameter, worded at that argument — the receiver `it` among them, as the call writes it.
        val p = s.record(params)
        val given = (s.prune(arg.ty) as? RecordType)?.let(s::record)
        var met = true
        if (given != null && p.rowVar == null && given.fields.keys.any { it !in p.fields }) {
            throw TypeError("extra-field", "an argument the operation does not take").worded {
                Faults.staticOperationExtra(e, origins.name(e), given.fields.keys.filter { it !in p.fields }, p.fields.keys, given.fields.keys)
            }
        }
        if (given != null && given.rowVar == null && p.fields.keys.any { it !in given.fields }) {
            throw TypeError("record-fields", "an operation called without all its arguments").worded {
                Faults.staticOperationMissing(e, origins.name(e), ma.member, p.fields.keys.filter { it !in given.fields }, p.fields.keys)
            }
        }
        if (given != null) met = argumentsMet(e, p, given)
        if (met) s.unify((s.prune(arg.ty) as? RecordType)?.let { fitted(s.record(params), s.record(it)) } ?: arg.ty, params)
        took(ob.args + ob.assoc.values, arg)
        include(fn.effects)
        if (fn.effects?.rowVar == null && !carriesRow(fn.returnType, HashSet()) && !carriesRow(s.resolve(fn.returnType), HashSet())) charge(fn.paramType)
        s.drain()
        // The receiver given among the arguments: the call is the method call it stands for, the receiver's type its impl's.
        if (params.fields.containsKey(Keywords.IT)) {
            // With the receiver inside a spread (`A.op { ...args }`) the whole record is passed to the impl the receiver's type chooses.
            val given = ((arg as? DRecord)?.entries?.firstOrNull { it is DFieldEntry && it.name == Keywords.IT } as? DFieldEntry)?.value
            if (given != null) return DMethod(given, given.loc, arg, ma.member, ma.memberLoc, ma.loc, MethodInfo(a, null, null, listOf(ob.args.last()), null), false, e.loc, fn.returnType).also { it.open = true }
        }
        // With no receiver, the one type the ability is over chooses the impl: an ability over several has no one type to go by.
        if (a.params.size != 1) refuse(
            "'${a.name}.${ma.member}' is called with no receiver, and '${a.name}' is an ability over ${a.params.size} types: a receiver-less call chooses its impl by one type alone.",
            com.mezze.language.parsedast.diagnostics.ErrorCode.T0216_AMBIGUOUS_DISPATCH,
            "give the operation an `it` parameter and call it on a value (`v.${ma.member} { … }` or `${a.name}.${ma.member} { it = v, … }`), so the receiver chooses the impl",
            e.loc,
        )
        ob.static = ma.member
        return DStatic(a, ma.member, ma.memberLoc, arg, fn, ob.args[0], e.loc, fn.returnType).also { it.open = true }
    }

    /** Whether an impl for the declared type [target] is some other declaration's than the receiver [known]'s own. */
    private fun ownedElsewhere(known: MezzeType, target: com.mezze.language.typedast.Hash?): Boolean {
        val mine = com.mezze.language.typechecker.util.declaredHashOf(known) ?: return false
        return target != null && target != mine && target !in com.mezze.language.typechecker.util.receiverDispatchHashes(known)
    }

    /** The inherent methods and the abilities with an operation of each name asked for so far. */
    private val methodsNamed = HashMap<String, Pair<List<TypingContext.InherentMethodInfo>, List<AbilityDef>>>()

    /** `recv.m { args }`: the receiver's own field; else the inherent method of its type; else the one ability operation named so. */
    /** Set for the one method call `Type.op { it = v }` stands for: the type its ability's first parameter is. */
    private var pinFirst: MezzeType? = null

    private fun methodCall(e: ParsedFunctionCall, ma: ParsedMemberAccess, env: Env): D {
        val pin = pinFirst
        pinFirst = null
        val m = ma.member
        val recv = infer(ma.receiver, env, null)
        consume(recv.ty)
        val rt = s.prune(recv.ty)
        if (rt is RecordType && s.record(rt).fields.containsKey(m)) return fieldCall(e, ma, recv, env)
        val (inherent, able) = methodsNamed.getOrPut(m) {
            context.findAnonymousMethodsByName(m) to context.findAbilitiesByMethodName(m).mapNotNull { abilities.named(it.first) }.distinct()
        }
        if (inherent.isEmpty() && able.isEmpty()) return fieldCall(e, ma, recv, env)
        if (inherent.isNotEmpty()) {
            if (!s.isUnbound(rt)) {
                val known = s.resolve(rt)
                // A tag carrying a record is not that record: an impl for a record alias of the tag's name is for the shape.
                (known as? VariantType)?.takeIf { it.identity == com.mezze.language.ast.TypeIdentity.Anonymous && it.constructors.size == 1 }?.let { v ->
                    val tag = v.constructors.keys.single()
                    if (inherent.any { it.targetTypeName == tag }) throw TypeError("no-method", "an alias's method called on a tag of its name").worded {
                        Faults.aliasMethodOnTag(m, tag, com.mezze.language.ast.prettyPrintType(diag?.shown(rt) ?: known),
                            (registry.typeDeclarations[tag]?.definition as? ParsedRecordDef)?.fields?.map { it.name }.orEmpty(), e.loc)
                    }
                }
                // A receiver of a declared type is never given another declared type's method, by its name or its shape.
                val open = inherent.filterNot { ownedElsewhere(known, it.targetTypeHash) }
                val picked = pickByReceiverHash(known, inherent, { it.targetType }) { it.targetTypeHash }
                    ?: receiverTypeNames(known).firstNotNullOfOrNull { n -> open.filter { it.targetTypeName == n }.singleOrNull() }
                    // An impl for the constructor at particular arguments (`impl Seq (Seq 'a)`): the one whose target the receiver can be.
                    ?: com.mezze.language.typechecker.util.pickByStructure(known, open.filter { it.targetType != null }) { it.targetType }
                    ?: open.singleOrNull()?.takeIf { able.isEmpty() }
                if (picked != null) return inherentCall(e, ma, recv, picked, env)
                if (able.isEmpty()) {
                    // A record has no methods: what is called is a field, and one it does not have is the program's fault.
                    // A record a type declaration names is that type, and what is missing is its method, as for any other declared type.
                    if (known is RecordType && known.rowVar == null && known.identity.displayNameOrNull() == null) throw TypeError("record-fields", "no field '$m' in the receiver").worded { Faults.fieldNotFound(ma, known.fields.keys, false) }
                    // A variable the program wrote stands for any type its caller chooses: no method is for every type.
                    if (known is VarType) throw TypeError("no-method", "a method called on a value of a written type variable").worded {
                        com.mezze.language.typechecker.TypeCheckError(
                            "Method '$m' is called on a value of type `${prettyPrintType(diag?.shown(rt) ?: known)}`, a type variable: it stands for whatever type the caller chooses, " +
                                "and '$m' exists only for ${inherent.map { it.targetTypeName }.distinct().joinToString(", ")}.",
                            e.loc, code = com.mezze.language.parsedast.diagnostics.ErrorCode.T0206_METHOD_NOT_FOUND,
                            hints = listOf("take the type the method is for in place of the variable, or call an operation every type has (`to_dbg {}`)"),
                        )
                    }
                    throw TypeError("no-method", "no impl of '$m' for the receiver's type").worded {
                        val recv = com.mezze.language.typechecker.util.receiverTypeName(known) ?: com.mezze.language.ast.prettyPrintType(known)
                        // A type the method exists for that is called what the receiver is called is another declaration: each is named with its module.
                        val bare = recv.substringAfterLast("::")
                        val q = com.mezze.language.ast.TypeNameQualifier.current.get()
                        fun shown(name: String, h: com.mezze.language.typedast.Hash?): String =
                            if (q == null || h == null || name.substringAfterLast("::") != bare) name
                            else q(h)?.let { "$it::$bare" } ?: name
                        val clash = inherent.any { it.targetTypeName.substringAfterLast("::") == bare }
                        Faults.noInherentMethod(m, if (clash) shown(recv, com.mezze.language.typechecker.util.declaredHashOf(known)) else recv,
                            inherent.map { shown(it.targetTypeName, it.targetTypeHash) }, e.loc)
                    }
                }
            } else if (able.isEmpty()) {
                if (inherent.size == 1) return inherentCall(e, ma, recv, inherent[0], env)
                return deferredCall(e, ma, recv, inherent, env)
            }
        }
        // An operation name means one ability in a scope: a second declaring it is refused before anything is typed (V0701).
        return abilityCall(e, ma, recv, able.single(), env, pin)
    }

    /** Whether [t] is no record a member can be read off: the program's fault, reported where [e] reads it. */
    private fun notARecord(t: MezzeType, e: ParsedMemberAccess, called: Boolean = false): Boolean {
        class Reported : RuntimeException(null, null, false, false)
        fun fault(worded: () -> com.mezze.language.typechecker.TypeCheckError): Nothing {
            // The walk that reports faults goes on past this one.
            // A method no impl declares, called inside an impl's or a performer's operation: that operation's fault, worded here.
            diag?.let { if (called && !it.inLets) { val f = worded(); throw com.mezze.language.typechecker.TypeCheckError(f.message, e.loc, code = f.code, hints = f.hints, fixHints = f.fixHints) } }
            diag?.let { val f = worded(); it.fieldOff(f.message, e.loc, f.hints, f.fixHints, f.code); throw Reported() }
            throw TypeError("record-fields", "a member read off a value that is not a record")
        }
        try { readable(t, e, called, ::fault) } catch (r: Reported) { return true }
        return false
    }

    private fun readable(t: MezzeType, e: ParsedMemberAccess, called: Boolean, fault: (() -> com.mezze.language.typechecker.TypeCheckError) -> Nothing) {
        fun shown(x: MezzeType) = diag?.shown(x) ?: s.resolve(x)
        // What the value has, for a report naming the member meant: read only when a report is made.
        fun methods(x: MezzeType) = com.mezze.language.typechecker.printing.Methods.of(shown(x), context, registry)
        fun variant(v: VariantType, whole: MezzeType = v) {
            // A variant has no fields, however many constructors it has: a payload's are reached by matching it.
            fault { Faults.fieldOnVariant(e.member, com.mezze.language.ast.prettyPrintType(shown(whole)), shown(s.variant(v)) as? VariantType, called, methods(whole), e) }
        }
        when (val x = s.prune(t)) {
            is RecordType, is VarType -> Unit
            is TypeApplication -> {
                if (com.mezze.language.typechecker.types.expandTypeApplication(x, registry) is com.mezze.language.typechecker.types.TypeExpansionResult.Newtype) {
                    fault { Faults.fieldOnNewtype(e.member, x.constructor) }
                }
                when (val ex = s.expand(x)) {
                    is RecordType -> Unit
                    is VariantType -> variant(ex, x)
                    else -> fault { Faults.fieldOnNonRecord(e.member, shown(ex ?: x), !called && hasMethod(x, e.member), called, methods(x), e) }
                }
            }
            is VariantType -> variant(x)
            else -> {
                fault { Faults.fieldOnNonRecord(e.member, shown(x), !called && hasMethod(x, e.member), called, methods(x), e) }
            }
        }
    }

    /**
     * Whether a value of type [t] has a method [m] here: an inherent one for its type, or an operation of an ability with
     * an impl for it. What a field read off it names, when it names no field, may be that method left uncalled.
     */
    private fun hasMethod(t: MezzeType, m: String): Boolean {
        val known = s.resolve(t)
        if (known is VarType) return false
        val names = receiverTypeNames(known)
        val inherent = context.findAnonymousMethodsByName(m).filterNot { ownedElsewhere(known, it.targetTypeHash) }
        if (pickByReceiverHash(known, inherent, { it.targetType }) { it.targetTypeHash } != null) return true
        if (inherent.any { it.targetTypeName in names }) return true
        if (com.mezze.language.typechecker.util.pickByStructure(known, inherent.filter { it.targetType != null && it.targetType !is VarType }) { it.targetType } != null) return true
        return context.findAbilitiesByMethodName(m).any { (ability, _) ->
            com.mezze.language.typechecker.printing.abilityImplsFor(context, registry, ability).any { it.targetTypes.lastOrNull() in names }
        }
    }

    private fun fieldCall(e: ParsedFunctionCall, ma: ParsedMemberAccess, recv: D, env: Env): D {
        val field = s.fresh()
        // A record whose fields are all known has no other: one it lacks is named, with the ones it has.
        (s.prune(recv.ty) as? RecordType)?.let(s::record)?.let { r ->
            if (r.rowVar == null && ma.member !in r.fields) throw TypeError("record-fields", "no field '${ma.member}' in the receiver").at(e).worded { Faults.fieldNotFound(ma, r.fields.keys, false, receiver = r) }
        }
        if (!notARecord(recv.ty, ma, called = true)) s.unify(recv.ty, RecordType(mapOf(ma.member to field), s.readRow(recv.ty)))
        return apply(e, DField(recv, ma.member, ma.loc, field), env, false)
    }

    private fun arguments(e: ParsedFunctionCall, env: Env): Pair<D, RecordType> {
        val arg = infer(e.arguments, env, null)
        val given = s.prune(arg.ty)
        // Arguments spread from a record nothing has said the fields of: a record all the same, its fields still to be learned.
        val at = given as? RecordType ?: if (s.isUnbound(given)) RecordType(emptyMap(), s.freshRow()).also { s.unify(given, it) } else refuse(
            "A method is called with a record of named arguments, but this call passes `${prettyPrintType(diag?.shown(given) ?: s.resolve(given))}`.",
            com.mezze.language.parsedast.diagnostics.ErrorCode.T0201_TYPE_MISMATCH, "write the arguments as a record: `value.method { name = argument }`", e.arguments.loc,
        )
        return arg to s.record(at)
    }

    /** The method's parameters met by the call's arguments, the receiver as `it` where the method takes one. */
    private fun passReceiver(fn: FunctionType, recvType: MezzeType, given: RecordType, call: ParsedFunctionCall? = null, method: String? = null, inherent: Boolean = false) {
        // A method takes a record: an operation written otherwise is refused where it is declared.
        val p = s.prune(fn.paramType) as RecordType
        // An inherent method's receiver is one of its parameters like any other: the handlers it holds share a row with the
        // callbacks handed beside it, and the call takes that row at what they perform between them, as a function's call does.
        val withReceiver = if (inherent && s.record(p).fields.containsKey(Keywords.IT)) {
            RecordType(LinkedHashMap<String, MezzeType>().also { it[Keywords.IT] = recvType; it.putAll(given.fields) }, given.rowVar)
        } else null
        val joined = withReceiver?.let { fitted(s.record(p), it) }
        val at = if (joined != null) RecordType(LinkedHashMap(joined.fields - Keywords.IT), given.rowVar) else fitted(s.record(p), given) ?: given
        val receiver = joined?.fields?.get(Keywords.IT) ?: recvType
        // A diagnosis says which did not fit: the receiver, or the arguments.
        if (diag != null && call != null) s.record(p).let { r ->
            val it = r.fields[Keywords.IT] ?: return@let
            if (r.rowVar != null) return@let
            meet(receiver, it) { Site(call.loc, if (inherent) "Inherent method receiver for $method" else "Method call receiver binds it") }
            // An operator's right side is the operand it is passed as: met alone, and a fault there is the operator's, at the right side.
            val operator = origins[call] as? Origin.Operator
            if (operator != null) {
                val right = at.fields[operator.right]
                val asked = r.fields[operator.right]
                if (right != null && asked != null && at.fields.size == 1 && r.fields.size == 2) {
                    meet(right, asked) { Site(operator.op.right.loc, "Operator '${operator.op.op.symbol}' right side", operator = operator.op to receiver) }
                    return
                }
            }
            val params = RecordType(r.fields - Keywords.IT)
            // The arguments as a function's are: a name the method does not take, one it needs and is not given, and each
            // argument against its parameter, worded at that argument.
            // An operator's operand is no argument the program names: its call is worded as the operator's.
            val given = (s.prune(at) as? RecordType)?.let(s::record)?.takeIf { it.rowVar == null && operator == null }
            if (given != null) {
                val extra = given.fields.keys.filter { it !in params.fields }
                val missing = params.fields.keys.filter { it !in given.fields }
                if (extra.isNotEmpty()) { diag!!.noted(Faults.extraCallFields(call, origins.name(call), extra, params.fields.keys, given.fields.keys), "FunctionArgument"); return }
                if (missing.isNotEmpty()) { diag!!.noted(Faults.methodMissingArguments(call, origins.name(call), missing, params.fields.keys), "FunctionArgument"); return }
                if (!argumentsMet(call, params, given)) return
            }
            meet(at, params) { Site(call.loc, if (inherent) "Inherent method call arguments for $method" else "Method call arguments for $method") }
            return
        }
        val takesIt = s.record(p).let { it.fields.containsKey(Keywords.IT) || it.rowVar != null }
        val full = if (takesIt) RecordType(LinkedHashMap<String, MezzeType>().also { it[Keywords.IT] = receiver; it.putAll(at.fields) }, at.rowVar) else at
        s.unify(p, full)
    }

    private fun abilityCall(e: ParsedFunctionCall, ma: ParsedMemberAccess, recv: D, a: AbilityDef, env: Env, pin: MezzeType? = null): D {
        val (arg, at) = arguments(e, env)
        abilities.site = e.loc
        val declared = a.ops[ma.member]?.paramType as? RecordType
        if (declared != null && declared.rowVar == null && !declared.fields.containsKey(Keywords.IT)) {
            throw TypeError("receiverless", "operation '${ma.member}' takes no receiver").worded { Faults.receiverlessAsMethod(ma.member, a.name, e.loc) }
        }
        val (fn, ob) = abilities.operation(a, ma.member) ?: unreadableOperation(a, ma.member, e.loc)
        val receiver = ob.args.last()
        if (pin != null) s.unify(ob.args[0], pin)
        s.unify(receiver, recv.ty)
        passReceiver(fn, recv.ty, at, e, ma.member)
        include(fn.effects)
        if (fn.effects?.rowVar == null && !carriesRow(fn.returnType, HashSet()) && !carriesRow(s.resolve(fn.returnType), HashSet())) charge(fn.paramType)
        s.drain()
        return DMethod(recv, ma.receiver.loc, arg, ma.member, ma.memberLoc, ma.loc, MethodInfo(a, null, null, listOf(receiver), null), false, e.loc, fn.returnType).also { it.open = true }
    }

    /** The type a method of this module has before its body is typed: its registered one, each written variable one variable for every use. */
    private fun early(mi: TypingContext.InherentMethodInfo): FunctionType {
        val at = s.level
        s.level = 0
        try { return s.instantiate(mi.methodType, true) as FunctionType }
        finally { s.level = at }
    }

    /** A method of this module that asks abilities of its types, called where its body is not checked yet: in a ring of calls with its caller. */
    internal fun usedBeforeChecked(method: String, needs: List<FunctionAbilityConstraint>, at: Loc?): Nothing = refuse(
        "Method '$method' is called here before its own body is checked — the two are defined in terms of each other — and it requires " +
            "${needs.joinToString(", ") { c -> "`${c.abilityName}${c.typeArgs.joinToString("") { " " + prettyPrintType(diag?.shown(it) ?: s.resolve(it)) }}`" }}, " +
            "which a call made before the method is checked cannot be asked for.",
        com.mezze.language.parsedast.diagnostics.ErrorCode.V0402_ABILITY_NOT_SATISFIED,
        "break the ring: have '$method' not call back into its caller, or move the part that needs the ability into a function of its own",
        at,
    )

    /** The type of the method [member] of [mi]'s impl for one use of it at [at], what it asks of its types asked of the use. */
    private fun methodType(mi: TypingContext.InherentMethodInfo, member: String, at: Loc?): FunctionType {
        val local = localMethods[mi.implContentHash]
        // This module's own method: once its body is typed and nothing called it before, each use has a copy of its type;
        // called before that, every use shares the one type its body is then typed against.
        val fn = if (local != null) {
            val known = local[member] as? FunctionType ?: early(mi).also { local[member] = it; earlyMethods += Hash.computeOpHash(mi.implContentHash, member) }
            if (Hash.computeOpHash(mi.implContentHash, member) in finishedMethods) s.instantiate(known, true) as FunctionType else known
        } else {
            requireFirstOrder(mi.methodType)
            s.instantiate(mi.methodType, true) as FunctionType
        }
        // A use of this module's own method asks what its type asks — once its body has said what that is.
        // A call among the operations of a ring: what the called one needs, the calling one asks of its own callers once all are typed.
        if (ofRing(mi.implContentHash, member)) return fn
        if (local != null && fn.abilityConstraints.isNotEmpty() && Hash.computeOpHash(mi.implContentHash, member) !in finishedMethods) usedBeforeChecked(member, fn.abilityConstraints, at)
        // What the operation's body needed of its impl's variables, this use is asked for.
        for (c in fn.abilityConstraints) abilities.require(c)
        return fn
    }

    private fun inherentCall(e: ParsedFunctionCall, ma: ParsedMemberAccess, recv: D, mi: TypingContext.InherentMethodInfo, env: Env): D {
        val (arg, at) = arguments(e, env)
        val fn = methodType(mi, ma.member, e.loc)
        val open = s.mentionsMeta(fn.returnType)
        functions += fn
        passReceiver(fn, recv.ty, at, e, ma.member, true)
        include(fn.effects)
        if (fn.effects?.rowVar == null && !carriesRow(fn.returnType, HashSet()) && !carriesRow(s.resolve(fn.returnType), HashSet())) charge(fn.paramType)
        s.drain()
        val it = (s.prune(fn.paramType) as? RecordType)?.fields?.get(Keywords.IT)
        val info = MethodInfo(null, mi.implContentHash, fn, listOfNotNull(it), null)
        if (ofRing(mi.implContentHash, ma.member)) activeRing!!.uses += ma.member to info
        return DMethod(recv, ma.receiver.loc, arg, ma.member, ma.memberLoc, ma.loc, info, false, e.loc, fn.returnType).also { d -> d.open = open }
    }

    /** A method that performs, called on a receiver whose type became known only after the function the call is written in was typed: that function's row is already read off. */
    private fun performsUnknownYet(method: String, target: String, at: Loc?): Nothing = refuse(
        "Method '$method' is called on a value whose type is not known yet at this call, and '$method' of '$target' performs effects: " +
            "the receiver's type became known only after the function this call is written in was checked, and that function's row does not carry them.",
        com.mezze.language.parsedast.diagnostics.ErrorCode.T0206_METHOD_NOT_FOUND,
        "make the receiver's type known before the call: build or pass it as a '$target' first, or give the parameter it comes from that type",
        at,
    )

    /** An inherent method whose impl the receiver's type will choose, once something says what that is. */
    private fun deferredCall(e: ParsedFunctionCall, ma: ParsedMemberAccess, recv: D, candidates: List<TypingContext.InherentMethodInfo>, env: Env): D {
        val (arg, at) = arguments(e, env)
        // The receiver's type, once known, chooses the method, and with it what the call performs: the function the call is
        // written in performs that, added to its row when the receiver is settled — while the function is still being typed.
        val site = ambient
        // What the call performs is not known while its receiver is not: a handler around it may yet have something to take.
        site?.polymorphic = true
        val ret = s.fresh()
        val info = MethodInfo(null, null, FunctionType(arg.ty, ret, EffectRow(emptySet())), emptyList(), candidates)
        val receiver = s.prune(recv.ty) as VarType
        var pin: Unpinned? = null
        s.watch(receiver, object : Waiter {
            override fun retry() {
                if (info.field != null) return
                val known = s.resolve(s.prune(receiver))
                val picked = pickByReceiverHash(known, candidates, { it.targetType }) { it.targetTypeHash }
                    ?: receiverTypeNames(known).firstNotNullOfOrNull { n -> candidates.filter { it.targetTypeName == n && !ownedElsewhere(known, it.targetTypeHash) }.singleOrNull() }
                    // Worded as the eager call's: the receiver's type, and the types the method is for, at the call.
                    ?: throw TypeError("no-method", "no '${ma.member}' for the receiver's type").at(e).worded {
                        val fault = Faults.noInherentMethod(ma.member,
                            com.mezze.language.typechecker.util.receiverTypeName(known) ?: prettyPrintType(diag?.shown(known) ?: known),
                            candidates.map { it.targetTypeName }, e.loc)
                        // A record only its uses made (`items.append { … }` read as a field before): the value's type was never said.
                        val name = (ma.receiver as? ParsedIdentifier)?.localName
                        if (known is RecordType && known.rowVar != null && name != null) com.mezze.language.typechecker.TypeCheckError(
                            fault.message, fault.loc, code = fault.code,
                            hints = listOf("nothing says what `$name` is, so its uses made it a record with ${known.fields.keys.joinToString(", ") { "`$it`" }}: " +
                                "give `$name` a type where it is bound (e.g. `$name: [Int]`) to call the methods of that type"),
                        ) else fault
                    }
                // What the chosen method asks of its impl's variables (`with Ord 'v`), this use is asked for, at its types.
                abilities.site = e.loc
                val fn = methodType(picked, ma.member, e.loc)
                // What the chosen method performs, its call performs: the function the call is written in, if its row is not read off yet.
                fn.effects?.let(s::effects)?.takeIf { it.allEffectNames.isNotEmpty() || it.rowVar != null || it.performed }?.let { row ->
                    if (row.rowVar != null) performsUnknownYet(ma.member, picked.targetTypeName, e.loc)
                    // A `perform` block already typed took what its handlers take; the rest is performed by what the block is written in.
                    var into = site
                    var left: Set<String> = row.allEffectNames
                    while (into != null && into.closed && into.handles != null) { left = left - into.handles!!; into = into.around }
                    if (left.isNotEmpty() || into === site) {
                        // A function written inside, typed to its end before now: its row waits on this receiver, and takes them.
                        val later = pin?.later
                        if (into != null && !into.closed) {
                            for (n in row.effects) if (n in left) { into.names += n; into.log += n; row.effectHashes[n]?.let { h -> into.hashes[n] = h } }
                            for (i in row.effectInstances) if (i.name in left) instance(into, i)
                            if (row.performed) into.performed = true
                        } else if (later != null) {
                            for (n in row.effects) if (n in left) { later.names += n; row.effectHashes[n]?.let { h -> later.hashes[n] = h } }
                            for (i in row.effectInstances) if (i.name in left) later.instances.putIfAbsent(i.name, i)?.let { had -> if (had !== i) s.unifyInstances(had, i) }
                            if (row.performed) later.performed = true
                        } else performsUnknownYet(ma.member, picked.targetTypeName, e.loc)
                    }
                    info.fnType = fn
                }
                pin?.let { settled(it, null, ma.member, picked.targetTypeName) }
                passReceiver(fn, receiver, at)
                s.unify(ret, fn.returnType)
                if (fn.abilityConstraints.isNotEmpty()) info.fnType = fn
                if (ofRing(picked.implContentHash, ma.member)) activeRing!!.uses += ma.member to info
                info.implHash = picked.implContentHash
            }
        })
        return DMethod(recv, ma.receiver.loc, arg, ma.member, ma.memberLoc, ma.loc, info, false, e.loc, ret).also {
            it.open = true
            unpinned += Unpinned(it, ma.receiver, e.loc, ambient).also { u -> pin = u }
        }
    }

    /** A call waiting on its receiver's type to choose among inherent methods. */
    private class Unpinned(val call: DMethod, val receiver: ParsedExpr, val loc: Loc, val ambient: Ambient?) {
        /** The row of the function the call is written in, typed to its end while the call still waits: what the call performs is added to it. */
        var later: Later? = null
        var counted = false
    }

    /**
     * The row of a function typed to its end while calls in it still wait on their receivers: a variable, bound once each of
     * them knows its method to what those methods perform — so whatever calls the function performs it too.
     */
    internal class Later(val row: RowVar) {
        var pending = 0
        val names = LinkedHashSet<String>()
        val hashes = HashMap<String, Hash>()
        val instances = LinkedHashMap<String, EffectInstance>()
        var performed = false

        /** The open rows the function performs besides: its own callbacks', and those of fields its calls turned out to read. */
        val tails = ArrayList<RowVar>()

        /** What performs this row and was typed to its end before the row was known: the effects taken from it there, and the row of what is left. */
        val around = ArrayList<Pair<Set<String>, Later>>()

        /** What performs this row. */
        val sites = ArrayList<Ambient>()
        var bound = false
    }

    /** The rows that wait, by their variable. */
    private val laters = HashMap<RowVar, Later>()

    /**
     * A `perform` block typed to its end whose body performs rows that wait on a receiver: what the block leaves of each is
     * what the row comes to less what its handlers take — a row of its own, which what the block is written in performs.
     */
    internal fun leftBy(inner: Ambient, handled: Set<String>, outer: Ambient?) {
        inner.carried = true
        for (l in inner.awaits) {
            if (l.bound) continue
            val left = Later(s.rowBeside(emptyList(), listOf(l.row)))
            left.pending = 1
            laters[left.row] = left
            l.around += handled to left
            // Left to no function at all: nothing it comes to can be performed there.
            val into = outer ?: Ambient().also { it.closed = true }
            into.awaits += left; left.sites += into
        }
    }

    /** The function a call at [site] is written in: a `perform` block typed to its end is part of what it is written in. */
    private fun writtenIn(site: Ambient?): Ambient? {
        var a = site
        while (a != null && a.closed && a.handles != null) a = a.around
        return a
    }

    /**
     * A function typed to its end with calls in it that still wait on their receivers: its row is a variable until they are
     * settled. Its type is not the function's to copy at each use — the receivers are an enclosing function's.
     */
    private fun awaited(mine: Ambient): RowVar? {
        if (unpinned.isEmpty()) return null
        val waiting = unpinned.filter { u -> u.later == null && u.call.info.implHash == null && u.call.info.field == null && writtenIn(u.ambient) === mine }
        val rows = mine.awaits.filter { !it.bound }
        mine.carried = true
        if (waiting.isEmpty() && rows.isEmpty()) return null
        val receivers = waiting.mapNotNull { s.prune(it.call.recv.ty) as? VarType }.filter { s.isUnbound(it) }
        if (receivers.size != waiting.size) return null
        val later = Later(s.rowBeside(receivers, rows.map { it.row }))
        laters[later.row] = later
        mine.tail?.let { later.tails += it }
        later.pending = waiting.size + rows.size
        for (l in rows) l.around += emptySet<String>() to later
        for (u in waiting) u.later = later
        mine.tail = later.row
        return later.row
    }

    /** One call a [Later] row waited on knows what it calls: with the last of them, the row is what they perform between them. */
    private fun settled(u: Unpinned, field: RowVar?, method: String, target: String) {
        val later = u.later ?: return
        if (u.counted) return
        u.counted = true
        field?.let { later.tails += it }
        if (--later.pending == 0) bind(later, method, target, u.loc)
    }

    private fun bind(later: Later, method: String, target: String, at: Loc) {
        var tail: RowVar? = null
        for (t in later.tails) {
            val end = s.effects(EffectRow(emptySet(), rowVar = t))
            later.names += end.effects; later.hashes += end.effectHashes
            for (i in end.effectInstances) later.instances.putIfAbsent(i.name, i)
            val r = end.rowVar ?: continue
            if (tail == null) tail = r else if (tail != r) { s.joinTails(r, tail); tail = s.effects(EffectRow(emptySet(), rowVar = tail)).rowVar }
        }
        later.bound = true
        // What performs the row and is typed to its end performs what the row came to, less what was taken from it there.
        for ((handled, left) in later.around) {
            for (n in later.names) if (n !in handled) { left.names += n; later.hashes[n]?.let { h -> left.hashes[n] = h } }
            for ((n, i) in later.instances) if (n !in handled) left.instances.putIfAbsent(n, i)
            if (later.performed || later.names.any { it in handled }) left.performed = true
            tail?.let { left.tails += it }
        }
        val now = s.effects(EffectRow(emptySet(), rowVar = later.row))
        val end = now.rowVar
        if (end != null && s.rowIsUnbound(end)) {
            var rest = tail
            val nothing = later.names.isEmpty() && later.instances.isEmpty() && !later.performed
            if (end == rest) rest = if (nothing) null else s.rowBeside(emptyList(), listOf(end))
            if (end != tail || !nothing) s.bindEffects(end, EffectRow(later.names, later.instances.values.toCollection(LinkedHashSet()), later.hashes, rest, later.performed))
        } else if (!now.allEffectNames.containsAll(later.names) || (tail != null && tail != end)) {
            // Something said the function's row meanwhile — a slot it was handed to — and it is not this.
            performsUnknownYet(method, target, at)
        }
        for ((_, left) in later.around) if (--left.pending == 0) bind(left, method, target, at)
        // What performs the row and is still being typed performs it as any other.
        for (a in later.sites) {
            if (a.closed) {
                if (!a.carried && (later.names.isNotEmpty() || later.instances.isNotEmpty())) performsUnknownYet(method, target, at)
                continue
            }
            a.names += later.names; a.log += later.names; a.hashes += later.hashes
            for (i in later.instances.values) instance(a, i)
            if (later.performed) a.performed = true
            s.effects(EffectRow(emptySet(), rowVar = later.row)).rowVar?.let { tailInto(a, it) }
        }
    }

    private val unpinned = ArrayList<Unpinned>()

    /** The method of [u], one only a single impl could be for. */
    private fun onlyOne(u: Unpinned): Boolean = u.call.info.candidates.orEmpty().count { c ->
        ((c.methodType as? FunctionType)?.paramType as? RecordType)?.fields?.get(Keywords.IT)?.isGround == true
    } == 1

    /**
     * A free-standing lambda's calls on a parameter of its own that nothing in its body determined, a method only one
     * impl could be for aside: each reads a field of the parameter, a function that performs what its row will say.
     */
    private fun unpinnedParams(mine: Ambient, params: Set<String>, types: Collection<MezzeType>) {
        if (unpinned.isEmpty()) return
        // A name taken out of a parameter — a field, a pattern's binding — is a part of what the function is passed.
        val parts by lazy { HashSet<Int>().also { into -> for (t in types) s.metas(t, into) } }
        val it = unpinned.iterator()
        while (it.hasNext()) {
            val u = it.next()
            val d = u.call
            if (d.info.implHash != null) { if (u.ambient === mine) it.remove(); continue }
            val r = s.prune(d.recv.ty)
            // A call made in a function written inside this one, on what this one is passed: typed there as performing nothing, so the field performs nothing.
            val within = u.ambient !== mine
            if (within && !(r is VarType && s.isUnbound(r) && r.variable.id in parts)) continue
            if (!s.isUnbound(r) || (root(u.receiver) !in params && (r as VarType).variable.id !in parts) || onlyOne(u)) continue
            it.remove()
            val fn = d.info.fnType as FunctionType
            // Typed to its end, that function's row waits on this call: the field's row is in it. With no such row, it was typed as performing nothing.
            val row = if (within && u.later == null) EffectRow(emptySet()) else EffectRow(emptySet(), rowVar = s.freshRow(Store.EFFECT))
            val field = FunctionType(fn.paramType, fn.returnType, row)
            d.info.field = field
            s.unify(r, RecordType(mapOf(d.member to field as MezzeType), s.readRow(r)))
            if (!within) include(row) else settled(u, row.rowVar, d.member, "")
        }
    }

    /**
     * The calls of this binding whose receiver nothing determined, where no function's parameter is the receiver:
     * the impl to call is one no value ever names, the program's fault.
     */
    private fun unpinnedReceivers() {
        if (unpinned.isEmpty()) return
        val it = unpinned.iterator()
        while (it.hasNext()) {
            val u = it.next()
            val d = u.call
            if (d.info.implHash != null) { it.remove(); continue }
            // A receiver no name defines (`true.to_str {}`): the undefined name is the fault, reported as such with
            // what it may have been meant as (`True`), not as a method whose receiver nothing determined.
            if (d.recv is DVar && d.recv.undefined) { it.remove(); continue }
            val r = s.prune(d.recv.ty)
            if (!s.isUnbound(r) || !s.mentionsDeeper(r)) {
                // A receiver an enclosing function holds may yet be said there: what the call takes and gives is that function's
                // to settle too, and is not made generic with the function the call is written in.
                if (s.isUnbound(r)) d.info.fnType?.let(s::lower)
                continue
            }
            // A fault this declaration already has (`x + "1"` with no impl, whose result the method is called on) is why nothing
            // determined the receiver: that fault is reported, not this consequence, which would take its place.
            if (diag?.faulted() == true) { it.remove(); continue }
            // So is a fault an earlier declaration has: what it was left as is unknown, and so is what it gives here.
            if (diag?.mentionsFaulted(d.recv.loc) == true) { it.remove(); continue }
            it.remove()
            throw TypeError("no-method", "a receiver nothing determines").worded { Faults.undeterminedReceiver(d.member, u.loc) }
        }
    }

    /** Whether [u]'s function was handed to something that says its shape, which would have chosen the receiver's type if anything did. */
    private fun passed(u: Unpinned): Boolean = u.ambient in shaped

    /** The lambdas handed straight to a call. */
    private val handed = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<ParsedLambda, Boolean>())

    /** The ambients of lambdas typed against a shape they were given. */
    private val shaped = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Ambient, Boolean>())

    /** The name [e] reads, itself or a field of it. */
    private fun root(e: ParsedExpr): String? = when (e) {
        is ParsedIdentifier -> e.localName.takeIf { e.qualifier == null }
        is ParsedMemberAccess -> root(e.receiver)
        else -> null
    }

    /**
     * `Effect.op` with [given] of its arguments written, as the function of the rest: `{ rest } -> Effect.op { given, rest }`,
     * each given argument evaluated once, where the value is taken. It is typed as the function it is written as, so
     * its row is the operation's and is performed where it is called. Null when the effect has no such operation, or it
     * is `comptime`, which has its own rule.
     */
    internal fun operationValue(access: ParsedMemberAccess, written: String, given: List<ParsedRecordEntry.Field>, env: Env): D? {
        // Its operations are filed under the effect's declared name, whatever spelling (`Logger`, `l::Log`) reached it.
        val effect = registry.lookupEffect(written)?.name ?: written
        val op = (context.getEffectOperationType(effect) as? RecordType)?.fields?.get(access.member) as? FunctionType ?: return null
        if (com.mezze.language.typechecker.comptime.ComptimeRules.isComptime(registry.resolveEffectHash(effect), access.member)) return null
        val declared = (op.paramType as? RecordType)?.fields?.keys ?: return null
        return functionOfTheRest(access, declared, given, env)
    }

    /**
     * `Ability.op` with [given] of its arguments written, as the function of the rest — `Eq.eq` is `{ it, r } -> Eq.eq { it, r }`,
     * `Eq.eq { it = x }` is `{ r } -> Eq.eq { it = x, r }` — by the rule an effect's operation follows ([operationValue]): a
     * function in a record. Each use of the function is a call of the operation, and chooses its impl as that call does.
     */
    internal fun abilityOperationValue(access: ParsedMemberAccess, a: AbilityDef, given: List<ParsedRecordEntry.Field>, env: Env): D? {
        val declared = (a.ops[access.member]?.paramType as? RecordType)?.fields?.keys ?: return null
        return functionOfTheRest(access, declared, given, env)
    }

    /** `{ rest } -> access { given, rest }`, each given argument evaluated once, where the value is taken. */
    private fun functionOfTheRest(access: ParsedMemberAccess, declared: Set<String>, given: List<ParsedRecordEntry.Field>, env: Env): D {
        val loc = access.loc
        val held = given.map { f -> f.name to "__given_${f.name}" }
        val rest = declared.filter { k -> given.none { it.name == k } }
        val call = ParsedFunctionCall(
            access,
            ParsedRecordLit(
                held.map { (k, v) -> ParsedRecordEntry.Field(k, ParsedIdentifier(v, null, loc), loc) } +
                    rest.map { k -> ParsedRecordEntry.Field(k, ParsedIdentifier(k, null, loc), loc) },
                loc,
            ),
            loc,
        )
        val function = ParsedLambda(params = ParsedLambdaParams.Untyped(rest), body = call, loc = loc)
        if (given.isEmpty()) return infer(function, env, null)
        val lets = given.zip(held).map { (f, h) ->
            ParsedStatement.Let(ParsedVariablePattern(h.second, f.loc), null, f.value ?: ParsedIdentifier(f.name, null, f.loc), f.loc)
        }
        return infer(ParsedDo(lets, function, loc), env, null)
    }

    /**
     * `l::Log` in `l::Log.op`, under `use std::effects::log as l`: the effect or ability a whole-module import reaches
     * qualified, by the key the import files it under. Null for anything else — a qualified VALUE's field is a field.
     */
    private fun qualifiedOwner(r: ParsedExpr): String? {
        val q = (r as? ParsedIdentifier)?.qualifier ?: return null
        val key = "${q.segments.joinToString("::")}::${r.localName}"
        return key.takeIf { registry.lookupEffect(it) != null || registry.lookupAbility(it) != null }
    }

    private fun member(e: ParsedMemberAccess, env: Env): D {
        val r = e.receiver
        val named = (r as? ParsedIdentifier)?.takeIf { it.qualifier == null }?.localName
            ?: (r as? ParsedVariantConstruct)?.takeIf { it.value == null }?.constructor
            ?: qualifiedOwner(r)
        if (named != null && env.lookup(named) == null && named !in tops) {
            // An ability's operation follows the rules of a function in a record, as an effect's does: read without being called it
            // is the function of its arguments that calls it, and each call of that function chooses the impl.
            registry.lookupAbility(named)?.let { decl ->
                val a = abilities.of(decl)
                if (decl.operations.none { it.name == e.member }) throw TypeError("no-method", "no operation '${e.member}' in ability '${a.name}'")
                    .worded { Faults.operationNotFound(e, "Method", "ability '${a.name}'", "methods", decl.operations.map { it.name }) }
                abilityOperationValue(e, a, emptyList(), env)?.let { return it }
            }
            if (registry.lookupAbility(named) != null) throw TypeError("ability-as-value", "an ability's operation used as a value").worded {
                com.mezze.language.typechecker.TypeCheckError(
                    message = "Direct ability access '$named.${e.member}' is not allowed. " +
                        "Use 'value.${e.member} { args }' or '$named.${e.member} { it = value, ... }' instead.",
                    loc = e.loc, errorType = com.mezze.language.typechecker.ErrorType.MISSING_FIELD,
                    code = com.mezze.language.parsedast.diagnostics.ErrorCode.T0209_ABILITY_AS_VALUE,
                )
            }
            // An effect's operation follows the rules of a function in a record: read without being called it is the function
            // of its arguments that performs it. Taking the value performs nothing; calling it does.
            if (registry.lookupEffect(named) != null || input.imports?.importedEffects?.containsKey(named) == true) operationValue(e, named, emptyList(), env)?.let { return it }
            if (registry.lookupEffect(named) != null || input.imports?.importedEffects?.containsKey(named) == true) refuse(
                "An effect's operation is not a value: '$named.${e.member}' can only be called, `$named.${e.member} { … }`.",
                com.mezze.language.parsedast.diagnostics.ErrorCode.T0209_ABILITY_AS_VALUE,
                "to pass it along, wrap the call in a function: `{ … } -> $named.${e.member} { … }`",
                e.loc,
            )
            input.build.performerToEffect[named]?.let { effect ->
                throw TypeError("performer-call", "an operation read off its performer").worded { Faults.operationThroughPerformer(e, named, effect, null) }
            }
            if (r is ParsedVariantConstruct && registry.variantConstructorIndex[named].isNullOrEmpty()) {
                throw TypeError("unknown-name", "'$named' is not defined").worded {
                    Faults.undefinedReceiver(e, named, registry.abilityNames + input.imports?.importedAbilities?.keys.orEmpty(),
                        registry.effectNames + input.imports?.importedEffects?.keys.orEmpty())
                }
            }
        }
        val wasTail = tail
        tail = false
        val recv = infer(r, env, null)
        consume(recv.ty)
        tail = wasTail
        val field = s.fresh()
        val known = (s.prune(recv.ty) as? RecordType)?.let { s.record(it).fields.containsKey(e.member) } == true
        diag?.member(e, recv)
        if (!notARecord(recv.ty, e)) s.unify(recv.ty, RecordType(mapOf(e.member to field), s.readRow(recv.ty)))
        s.drain()
        return DField(recv, e.member, e.loc, field).also { it.open = !known || s.isUnbound(s.prune(field)) }
    }

    private fun record(e: ParsedRecordLit, env: Env, expected: MezzeType?): D {
        val expFields = (expected?.let { s.prune(it) } as? RecordType)?.let { s.record(it).fields }
        val wasTail = tail
        tail = false
        val entries = ArrayList<DEntry>(e.entries.size)
        val explicit = LinkedHashMap<String, MezzeType>()
        var spreads = false
        for (entry in e.entries) when (entry) {
            is ParsedRecordEntry.Field -> {
                val v = entry.value
                val d = if (v != null) infer(v, env, expFields?.get(entry.name)) else identifier(ParsedIdentifier(entry.name, null, entry.loc), env)
                if (explicit.put(entry.name, d.ty) != null) throw TypeError("duplicate", "a field given twice").worded { Faults.duplicateField(entry) }
                entries += DFieldEntry(entry.name, d, v == null, entry.loc)
            }
            is ParsedRecordEntry.Spread -> {
                if (spreads) throw Faults.twoSpreads(e.entries.count { it is ParsedRecordEntry.Spread }, e.loc)
                spreads = true
                entries += DSpread(infer(entry.expr, env, null), entry.loc)
            }
        }
        tail = wasTail
        if (!spreads) {
            val seen = LinkedHashMap<String, MezzeType>()
            for (en in entries) if (en is DFieldEntry) seen[en.name] = if (en.value.open) unseen else s.resolve(en.value.ty)
            return DRecord(entries, e.loc, adopted(explicit, seen))
        }
        val fields = LinkedHashMap<String, MezzeType>()
        for (en in entries) when (en) {
            is DSpread -> {
                var base = s.prune(en.expr.ty)
                if (base is TypeApplication) base = s.expand(base) ?: base
                // A record whose fields are still being learned — a parameter only its uses describe, or what a function
                // of such a parameter hands back: the result is that record's own type, and each field written over is
                // one more field it has, at the new value's type. Its other fields are whatever the record turns out to hold.
                if (s.isUnbound(base) || (base is RecordType && s.rowIsInferred(s.record(base).rowVar))) {
                    for ((k, v) in explicit) s.unify(en.expr.ty, RecordType(mapOf(k to v), s.freshRow()))
                    s.drain()
                    return DRecord(entries, e.loc, en.expr.ty).also { it.open = true }
                }
                val r = (base as? RecordType)?.let(s::record) ?: throw TypeError("spread", "a spread of a value that is not a record").worded {
                    Faults.spreadOfNonRecord(e.entries.filterIsInstance<ParsedRecordEntry.Spread>().first(), diag!!.shown(base))
                }
                for ((k, v) in explicit) {
                    val written = e.entries.filterIsInstance<ParsedRecordEntry.Field>().first { it.name == k }
                    val had = r.fields[k] ?: throw TypeError("spread", "a field the spread record does not have").worded {
                        Faults.fieldAddedBySpread(written, r.fields.keys.toList())
                    }
                    // A spread updates: the field written over keeps its type, and a value of another is that value's fault.
                    meetInto(had, v) { Site(written.value?.loc ?: written.loc, "Spread field", com.mezze.language.typechecker.types.ErrorContext.SpreadField(k), flip = true) }
                }
                val row = r.rowVar
                if (row != null) {
                    // A record whose type is written open: its other fields are the row it was written with, and the result
                    // carries that row — the source's own type, the fields it lists and the ones no one here can see. Where it
                    // goes says whether a record of that row may: a `...` of its own is any record's other fields.
                    s.drain()
                    return DRecord(entries, e.loc, RecordType(r.fields, row, r.identity, r.typeArgs, r.outgrown)).also { it.open = true }
                }
                fields.putAll(r.fields)
            }
            is DFieldEntry -> Unit
        }
        s.drain()
        return DRecord(entries, e.loc, adopted(fields, fields.mapValues { s.resolve(it.value) }))
    }

    /** What stands for a field's type that was not known when its record literal was typed. */
    private val unseen: MezzeType = VarType(TypeVar("unseen", 0, Int.MIN_VALUE))

    private val closedRecordAliases: List<Triple<String, Hash, Map<String, MezzeType>>> by lazy {
        registry.typeDeclarations.entries.mapNotNull { (name, decl) ->
            val def = decl.definition as? ParsedRecordDef ?: return@mapNotNull null
            if (def.isOpen) null else Triple(name, decl.identity, def.fields.associate { it.name to TypeAnnotationConverter.convertWith(it.type, config) })
        }
    }

    /**
     * A record literal's type: [fields], under the one closed record alias in
     * scope whose shape the literal has — judged by what was known of the
     * field types where the literal was typed ([seen]).
     */
    private fun adopted(fields: Map<String, MezzeType>, seen: Map<String, MezzeType>): RecordType {
        if (fields.isEmpty()) return RecordType(fields)
        val a = com.mezze.language.ast.adoptRecordAlias(RecordType(seen), closedRecordAliases)
        if (a.identity == com.mezze.language.ast.TypeIdentity.Anonymous) return RecordType(fields)
        // A generic alias's arguments are what the literal's fields are where the alias writes its variables.
        if (a.typeArgs.isNotEmpty()) return RecordType(fields, null, a.identity, genericArgs(a, fields) ?: fittedArgs(a, fields) ?: return RecordType(fields))
        return RecordType(fields, null, a.identity)
    }

    /** The arguments of [a]'s generic alias, read off the live [fields] at the fields the alias writes as a bare variable. */
    private fun genericArgs(a: RecordType, fields: Map<String, MezzeType>): List<MezzeType>? {
        val hash = (a.identity as? com.mezze.language.ast.TypeIdentity.Declared)?.hash ?: return null
        val decl = closedRecordAliases.firstOrNull { it.second == hash }?.let { registry.lookupType(it.first, hash) } ?: return null
        val def = decl.definition as? ParsedRecordDef ?: return null
        return decl.typeParams.map { p ->
            val field = def.fields.firstOrNull { f -> (f.type as? ParsedNamedType)?.name?.removePrefix("'") == p.removePrefix("'") } ?: return null
            fields[field.name] ?: return null
        }
    }

    /** The arguments of [a]'s generic alias where a variable is written inside a field's type (`items: ['a]`): what makes the alias's fields the literal's. */
    private fun fittedArgs(a: RecordType, fields: Map<String, MezzeType>): List<MezzeType>? {
        val hash = (a.identity as? com.mezze.language.ast.TypeIdentity.Declared)?.hash ?: return null
        val name = closedRecordAliases.firstOrNull { it.second == hash }?.first ?: return null
        val decl = registry.lookupType(name, hash) ?: return null
        val args = decl.typeParams.map { s.fresh() }
        val body = s.expand(TypeApplication(name, args, a.identity)) as? RecordType ?: return null
        if (body.fields.keys != fields.keys) return null
        for ((k, t) in body.fields) s.unify(fields.getValue(k), t)
        return args
    }

    private fun variant(e: ParsedVariantConstruct, env: Env): D {
        if (e.value == null && e.constructor == BuiltinTypes.TRUE) return DLit(TypedBoolLit(true, PrimitiveTypes.BOOL_TYPE, e.loc))
        if (e.value == null && e.constructor == BuiltinTypes.FALSE) return DLit(TypedBoolLit(false, PrimitiveTypes.BOOL_TYPE, e.loc))
        if (e.constructor in newtypeConstructors) {
            if (context.lookup(BindingKey.unqualified(e.constructor)) is TypingContext.LookupResult.NotFound) {
                throw TypeError("not-exported", "the constructor of '${e.constructor}' is not in scope").worded { Faults.newtypeConstructorPrivate(e.constructor, e.loc) }
            }
            throw TypeError("not-a-newtype", "newtype '${e.constructor}' built as a variant").worded { Faults.newtypeBuiltAsVariant(e.constructor, e.loc) }
        }
        if (e.value == null && (registry.lookupAbility(e.constructor) != null || registry.lookupEffect(e.constructor) != null ||
                input.imports?.importedEffects?.containsKey(e.constructor) == true || com.mezze.language.typechecker.abilities.BuiltInAbilities.isBuiltInAbility(e.constructor))
        ) throw TypeError("unknown-name", "'${e.constructor}' is an ability or effect, not a value")
        if (claiming(e.constructor).isEmpty() && !builtinList(e.constructor)) {
            // `Name { fields }` where no constructor is named so is a tag of that name carrying what is written, whatever type
            // `Name` also names: records are structural, and a type alias does not make the tag special.
            return structural(e, env)
        }
        val (type, payload, has) = declaredVariant(e.constructor, e.value != null)
        val value = e.value
        val wasTail = tail
        tail = false
        if (value is ParsedRecordLit) { diag?.constructed(e, value, payload); diag?.payload(value, e.constructor) }
        val d = value?.let { infer(it, env, payload) }
        tail = wasTail
        if ((d == null) == has) throw TypeError("payload", "constructor '${e.constructor}' payload mismatch").worded {
            val shown = diag?.shown(type) ?: s.resolve(type)
            val owner = ((shown as? VariantType)?.identity ?: (shown as? TypeApplication)?.identity)?.displayNameOrNull()
            Faults.constructorPayload(e.constructor, owner, has, (payload?.let { s.prune(it) } as? RecordType)?.fields?.keys?.toList(), false, e.loc)
        }
        // While diagnosing, a payload that does not fit is noted where it is written, and typing goes on.
        if (d != null) {
            meet(d.ty, payload!!) { Site(value?.loc ?: e.loc, "Constructor payload", com.mezze.language.typechecker.types.ErrorContext.Payload(e.constructor), expr = value ?: e) }
            s.drain()
        }
        return DVariant(e.constructor, d, e.loc, type)
    }

    /** A constructor no type declares: a variant of that one constructor, open to whatever others it meets. */
    private fun structural(e: ParsedVariantConstruct, env: Env): D {
        val wasTail = tail
        tail = false
        val d = e.value?.let { infer(it, env, null) }
        tail = wasTail
        val row = s.freshRow(Store.VARIANT)
        built += row
        return DVariant(e.constructor, d, e.loc, VariantType(mapOf(e.constructor to d?.ty), row))
    }

    /** The row each group a constructor no type declares was built with, in the module being typed. */
    private val built = HashSet<RowVar>()


    private val newtypeConstructors: Set<String> by lazy {
        registry.typeDeclarations.values.mapNotNullTo(HashSet()) { (it.definition as? ParsedNewtypeDef)?.constructor }
    }

    /** A declared variant with no parameters, as every use of a constructor of it has it: one type, and each constructor's payload once asked for. */
    private class Plain(val type: MezzeType, val app: TypeApplication, val body: VariantType, val data: Map<String, ParsedTypeAnnotation?>?) {
        val payloads = HashMap<String, MezzeType?>()
    }

    private val plain = java.util.IdentityHashMap<ParsedTypeDecl, Plain>()

    /** A declared variant with parameters, converted once over variables of its own, which each use replaces with fresh ones. */
    private class Generic(val vars: Map<String, TypeVar>, val written: MezzeType, val constructors: Set<String>, val data: Map<String, ParsedTypeAnnotation?>)

    /** Each such declaration; null for one whose every use is worked out on its own. */
    private val generic = java.util.IdentityHashMap<ParsedTypeDecl, Generic?>()

    private fun genericOf(decl: ParsedTypeDecl): Generic? {
        if (generic.containsKey(decl)) return generic[decl]
        val made = run {
            val def = decl.definition as? ParsedVariantDef ?: return@run null
            if (decl.typeParams.isEmpty()) return@run null
            val vars = HashMap<String, TypeVar>()
            val written = TypeAnnotationConverter.convertWith(ParsedTypeApp(decl.name, decl.typeParams.map { ParsedNamedType(it, decl.loc) }, decl.loc, decl.identity), config, vars)
            val own = vars.values.toHashSet()
            // Every variable in it is one a use replaces: nothing of this conversion is left in a use's type.
            val probe = com.mezze.language.typechecker.types.substituteTypeVars(written, own.associateWith { IntType as MezzeType })
            val left = HashSet<TypeVar>()
            com.mezze.language.ast.collectTypeVariables(probe, left)
            if (left.any { it in own }) return@run null
            val args = decl.typeParams.map { p -> VarType(vars[p] ?: return@run null) as MezzeType }
            val body = s.expand(TypeApplication(decl.name, args, com.mezze.language.ast.TypeIdentity.declared(decl.name, decl.identity))) as? VariantType
                ?: return@run null
            val data = HashMap<String, ParsedTypeAnnotation?>()
            for (c in def.constructors) data.putIfAbsent(c.name, c.dataType)
            // A constructor written with no payload has none where the declaration is opened, and every one opened is one written.
            if (body.constructors.keys.any { it !in data } || data.any { (n, d) -> d == null && body.constructors[n] != null }) return@run null
            Generic(vars, written, body.constructors.keys.toHashSet(), data)
        }
        generic[decl] = made
        return made
    }

    private fun builtinList(constructor: String) =
        (constructor == BuiltinTypes.CONS || constructor == BuiltinTypes.NIL) && claiming(constructor).isEmpty()

    /** One use's copy of a declared variant with parameters: its type, and each parameter's variable for that use. */
    internal class Instance(val type: MezzeType, val fresh: Map<TypeVar, MezzeType>, val identity: com.mezze.language.ast.TypeIdentity)

    /**
     * The declarations that claim a bare tag here: those this module names — declared here, imported by name, or builtin.
     * A type merely loaded, reaching this module through another's signature, claims nothing: its tags are structural (rule 4).
     */
    private var inPattern = false
    private var scopedArms = false

    /** Whether one declaration loaded anywhere holds every tag [e]'s cases name. */
    private fun oneLoadedHolds(e: ParsedMatch): Boolean {
        var decls: Set<ParsedTypeDecl>? = null
        for (c in e.cases) for (p in c.patterns) {
            if (p !is ParsedConstructorPattern || p.constructor == BuiltinTypes.TRUE || p.constructor == BuiltinTypes.FALSE) continue
            val mine = registry.variantConstructorIndex[p.constructor].orEmpty().mapTo(HashSet()) { it.first }
            decls = decls?.let { it intersect mine } ?: mine
            if (decls.isEmpty()) return false
        }
        return true
    }

    private fun claiming(constructor: String): List<Pair<ParsedTypeDecl, com.mezze.language.parsedast.ParsedVariantDef>> {
        val all = registry.variantConstructorIndex[constructor] ?: return emptyList()
        // A pattern selects within the group its value already has, which may have arrived through a signature; over a
        // value nothing has said the type of, the arms decide the group, and a loaded one decides it only if it holds them all.
        if (inPattern && !scopedArms) return all
        val here = com.mezze.language.typechecker.types.namedHereTypeNamesOrNull() ?: return all
        return all.filter { it.first.name in here }
    }

    /** The declared type [constructor] belongs to, its parameters fresh, and that constructor's payload; [given] says whether the use has one. */
    private fun declaredVariant(
        constructor: String, given: Boolean, arms: java.util.IdentityHashMap<ParsedTypeDecl, Instance>? = null,
    ): Triple<MezzeType, MezzeType?, Boolean> {
        val declaring = claiming(constructor)
        // `Cons`/`Nil` that no declaration in scope claims are the builtin `List`'s.
        if (declaring.isEmpty() && builtinList(constructor)) {
            val elem = s.fresh()
            return if (constructor == BuiltinTypes.CONS) Triple(BuiltinTypes.listApp(elem), BuiltinTypes.consPayload(elem), true)
                else Triple(BuiltinTypes.listApp(elem), null, false)
        }
        // A constructor two declarations in scope claim is refused before anything is typed (V0701): one declares it here.
        val decl = declaring.singleOrNull()?.first ?: refuse(
            "Constructor '$constructor' is declared by several types loaded here (${declaring.joinToString(", ") { "'${it.first.name}'" }}), and nothing says which one this is.",
            com.mezze.language.parsedast.diagnostics.ErrorCode.V0704_UNKNOWN_CONSTRUCTOR,
            "import the type this constructor belongs to, so the name means one type in this module",
        )
        // Nothing in a declaration with no parameters differs from one use to the next: it is converted and opened once, not once per constructor met.
        val known = if (decl.typeParams.isNotEmpty()) null else plain[decl] ?: run {
            val written = TypeAnnotationConverter.convertWith(ParsedNamedType(decl.name, decl.loc, decl.identity), config, HashMap())
            // A declaration that writes a row is opened per use: its rows are each use's own.
            if (!written.isGround || s.declared(written) !== written) return@run null
            val app = TypeApplication(decl.name, emptyList(), com.mezze.language.ast.TypeIdentity.declared(decl.name, decl.identity))
            val body = s.expand(app) as VariantType
            val data = (decl.definition as? ParsedVariantDef)?.let { def -> HashMap<String, ParsedTypeAnnotation?>().also { m -> for (c in def.constructors) m.putIfAbsent(c.name, c.dataType) } }
            Plain(written, app, body, data).also { plain[decl] = it }
        }
        if (known != null) {
            if (known.payloads.containsKey(constructor)) return known.payloads[constructor].let { Triple(known.type, it, it != null) }
            val data = known.data?.get(constructor)
            val own = HashMap<String, TypeVar>()
            val payload = if (data == null) known.body.constructors[constructor] else s.declared(folded(TypeAnnotationConverter.convertWith(data, config, own), known.app.identity, decl.name))
            // A payload that writes a variable the declaration does not take has that variable anew at each use.
            if (own.isEmpty()) known.payloads[constructor] = payload
            return Triple(known.type, payload, payload != null)
        }
        val template = genericOf(decl)
        if (template != null) {
            // Every arm of one match is a constructor of the scrutinee's one type: one copy of the declaration serves them all.
            val use = arms?.get(decl) ?: run {
                val fresh = HashMap<TypeVar, MezzeType>()
                for (v in template.vars.values) fresh[v] = s.fresh()
                Instance(s.declared(com.mezze.language.typechecker.types.substituteTypeVars(template.written, fresh)), fresh,
                    com.mezze.language.ast.TypeIdentity.declared(decl.name, decl.identity)).also { arms?.put(decl, it) }
            }
            val data = template.data[constructor] ?: return Triple(use.type, null, false)
            // A variable the payload writes that the declaration does not take is that use's own.
            val payload = com.mezze.language.typechecker.types.substituteTypeVars(
                s.declared(folded(TypeAnnotationConverter.convertWith(data, config, HashMap(template.vars)), use.identity, decl.name)), use.fresh)
            return Triple(use.type, payload, true)
        }
        val named: ParsedTypeAnnotation = if (decl.typeParams.isEmpty()) ParsedNamedType(decl.name, decl.loc, decl.identity)
            else ParsedTypeApp(decl.name, decl.typeParams.map { ParsedNamedType(it, decl.loc) }, decl.loc, decl.identity)
        val vars = HashMap<String, TypeVar>()
        val written = TypeAnnotationConverter.convertWith(named, config, vars)
        val fresh = HashMap<TypeVar, MezzeType>()
        for (v in vars.values) fresh[v] = s.fresh()
        val type = s.declared(if (fresh.isEmpty()) written else com.mezze.language.typechecker.types.substituteTypeVars(written, fresh))
        // The payload as the declaration writes it: a type it names stays a name.
        val app = TypeApplication(decl.name, decl.typeParams.map { p -> fresh.getValue(vars.getValue(p)) },
            com.mezze.language.ast.TypeIdentity.declared(decl.name, decl.identity))
        val body = s.expand(app) as VariantType
        // The payload as its annotation converts: the types it names opened once.
        val data = (decl.definition as? ParsedVariantDef)?.constructors?.firstOrNull { it.name == constructor }?.dataType
        val payload = if (data == null) body.constructors[constructor]
            else s.declared(folded(TypeAnnotationConverter.convertWith(data, config, vars), app.identity, decl.name))
                .let { if (fresh.isEmpty()) it else com.mezze.language.typechecker.types.substituteTypeVars(it, fresh) }
        return Triple(type, payload, payload != null)
    }

    /** [t] with the declared type of [identity] left as its name wherever it occurs: a type is not opened inside itself. */
    private fun folded(t: MezzeType, identity: com.mezze.language.ast.TypeIdentity, name: String): MezzeType = when (t) {
        IntType, FloatType, StringType, FracType, CharType, BytesType, is VarType, is EffectRow -> t
        is VariantType -> if (t.identity == identity) TypeApplication(name, t.typeArgs, identity)
            else VariantType(t.constructors.mapValues { it.value?.let { x -> folded(x, identity, name) } }, t.rowVar, t.typeArgs.map { folded(it, identity, name) }, t.identity, t.ascriptionWall)
        is RecordType -> if (t.identity == identity) TypeApplication(name, t.typeArgs, identity)
            else RecordType(t.fields.mapValues { folded(it.value, identity, name) }, t.rowVar, t.identity, t.typeArgs.map { folded(it, identity, name) }, t.outgrown)
        is NewtypeType -> t.copy(wrappedType = folded(t.wrappedType, identity, name))
        is TypeApplication -> TypeApplication(t.constructor, t.args.map { folded(it, identity, name) }, t.identity)
        is FunctionType -> t.copy(paramType = folded(t.paramType, identity, name), returnType = folded(t.returnType, identity, name))
    }

    /** In the cases of the match being typed: each group a constructor pattern no type declares stands for. */
    private var matched: ArrayList<MezzeType>? = null

    private fun match(e: ParsedMatch, env: Env, expected: MezzeType?): D {
        val wasTail = tail
        tail = false
        val scrutinee = infer(e.scrutinee, env, null)
        consume(scrutinee.ty)
        val wasMatched = matched
        val made = ArrayList<MezzeType>()
        matched = made
        val d = try { matchCases(e, env, expected, scrutinee, wasTail) } finally { matched = wasMatched }
        // Matching never widens: with no case for anything else, a group the cases name is those constructors alone.
        if (made.isNotEmpty() && e.cases.none { c -> c.patterns.any { it is ParsedWildcardPattern || it is ParsedVariablePattern } }) for (t in made) s.closeMatched(t)
        return d
    }

    private fun matchCases(e: ParsedMatch, env: Env, expected: MezzeType?, scrutinee: D, wasTail: Boolean): D {
        val wasScoped = scopedArms
        scopedArms = s.isUnbound(s.prune(scrutinee.ty)) && !oneLoadedHolds(e)
        try { return cases(e, env, expected, scrutinee, wasTail) } finally { scopedArms = wasScoped }
    }

    private fun cases(e: ParsedMatch, env: Env, expected: MezzeType?, scrutinee: D, wasTail: Boolean): D {
        val result = s.fresh()
        var joinedArms: MezzeType? = null
        // While diagnosing, the arms are made one type once all are typed: the one reported is the one that differs.
        val deferred = if (diag != null && handedOut(expected) == null) ArrayList<Pair<ParsedExpr, MezzeType>>() else null
        val arms = java.util.IdentityHashMap<ParsedTypeDecl, Instance>()
        // A case for anything else, over a value nothing has said the type of: a record pattern beside it views part of the value.
        val partial = s.isUnbound(s.prune(scrutinee.ty)) &&
            e.cases.any { c -> c.patterns.any { it is ParsedWildcardPattern || it is ParsedVariablePattern || (it is ParsedRecordPattern && it.isOpen) } }
        if (partial) viewed += scrutinee.ty
        for (c in e.cases) for (p in c.patterns) {
            val seen = HashSet<String>()
            val dupes = p.extractBindings().filterTo(LinkedHashSet()) { !seen.add(it) }
            if (dupes.isNotEmpty()) throw TypeError("non-linear", "a pattern that binds a name twice").worded { Faults.nonLinearPattern(dupes, e.loc) }
        }
        val cases = e.cases.map { c ->
            val bindings = LinkedHashMap<String, MezzeType>()
            val types = java.util.IdentityHashMap<ParsedPattern, MezzeType>()
            recording(types) { pattern(c.patterns[0], scrutinee.ty, bindings, arms, partial) }
            // Every alternative binds the same names, each at one type.
            for (i in 1 until c.patterns.size) {
                val more = LinkedHashMap<String, MezzeType>()
                recording(types) { pattern(c.patterns[i], scrutinee.ty, more, arms, partial) }
                if (more.keys != bindings.keys) throw TypeError("or-pattern", "alternatives that bind different names").worded { Faults.orPatternBindings(e, bindings.keys, more.keys) }
                for ((n, t) in more) s.unify(bindings.getValue(n), t)
            }
            val bound = bindings.keys.toList()
            val since = useCount
            var scope = env.with(bindings.mapValues { Local(it.value, false) })
            tail = false
            fun guarding(g: ParsedExpr): D = infer(g, scope, PrimitiveTypes.BOOL_TYPE).also {
                // A guard that is all that says what its value is makes it the two constructors, not the declared Bool.
                if (s.isUnbound(s.prune(it.ty))) s.unify(it.ty, VariantType(linkedMapOf(BuiltinTypes.TRUE to null, BuiltinTypes.FALSE to null)))
                else meet(it.ty, PrimitiveTypes.BOOL_TYPE) { guarded(g) }
            }
            val guard = c.guard?.let(::guarding)
            // A guard per alternative reads the names every alternative binds, each at its one type.
            val altGuards = c.altGuards.map { g -> g?.let(::guarding) }
            val ifLets = c.ifLetBindings.map { g ->
                val d = infer(g.expr, scope, null)
                val more = LinkedHashMap<String, MezzeType>()
                recording(types) { pattern(g.pattern, d.ty, more) }
                bindings.putAll(more)
                scope = scope.with(more.mapValues { Local(it.value, false) })
                DIfLet(g.pattern, d, g.loc)
            }
            tail = wasTail
            val body = infer(c.body, scope, expected)
            val out = handedOut(expected)
            if (deferred != null) deferred += c.body to body.ty
            else joinedArms = if (out != null) { meetInto(out, body.ty) { arm(c.body, true) }; out } else joinedArms?.let { join(it, body.ty) { arm(c.body, false) } } ?: body.ty
            s.drain()
            if (bound.isNotEmpty()) {
                val where = HashMap<String, Loc>()
                for (p in c.patterns) bindingLocs(p, where)
                for (n in bound) reportUnused(n, since, where[n] ?: c.body.loc, Unused.Kind.PATTERN, c.patterns)
            }
            DCase(c, bindings, guard, ifLets, body, altGuards, types)
        }
        tail = wasTail
        if (deferred != null) {
            joinedArms = joinedBranches(deferred, expected) { body, _, others, which, first ->
                arm(body, false, others, which ?: "this arm").against(first?.let { resultOf(it).loc }, "${armName(e, first)} is")
            }
            s.drain()
        }
        joinedArms?.let { meet(result, it) { arms(e) } }
        val bool = e.cases.size == 2 &&
            e.cases.any { c -> c.patterns.any { it is ParsedConstructorPattern && it.constructor == BuiltinTypes.TRUE } } &&
            e.cases.any { c -> c.patterns.any { it is ParsedConstructorPattern && it.constructor == BuiltinTypes.FALSE } }
        return DMatch(scrutinee, cases, bool, e.loc, result).also { it.open = true }
    }

    /** While a case's patterns are typed: the type each of their nodes is matched at, for the typed tree to write out solved. */
    private var patternTypes: MutableMap<ParsedPattern, MezzeType>? = null

    private inline fun recording(into: MutableMap<ParsedPattern, MezzeType>, body: () -> Unit) {
        val was = patternTypes
        patternTypes = into
        try { body() } finally { patternTypes = was }
    }

    /** [arms] is given for a match's own patterns, each against the scrutinee: the copies of declared variants they share. */
    private fun pattern(
        p: ParsedPattern, ty: MezzeType, bindings: MutableMap<String, MezzeType>,
        arms: java.util.IdentityHashMap<ParsedTypeDecl, Instance>? = null, partial: Boolean = false,
    ) {
        patternTypes?.put(p, ty)
        val was = inPattern
        inPattern = true
        patternDepth++
        try { patternOf(p, ty, bindings, arms, partial) } finally { inPattern = was; patternDepth-- }
    }

    /** How deep in a pattern the part being typed is: 0 for the pattern a case is written as. */
    private var patternDepth = 0

    /** A constructor pattern [p] over a value of type [ty]: the value's group must hold it. One it does not is the pattern's fault, named there. */
    private fun constructorOf(p: ParsedConstructorPattern, ty: MezzeType, asked: MezzeType) {
        val before = (s.prune(ty) as? VariantType)?.let { s.variant(it) }
        try { s.unify(ty, asked) } catch (x: TypeError) {
            // At depth the fault is the field's the group is the type of, worded with the way to it by whoever catches it.
            if (x.worded == null && x.code == null && before != null && before.rowVar == null && p.constructor !in before.constructors && patternDepth <= 1) {
                val names = before.constructors.keys.toList()
                x.at(p).worded {
                    val owner = before.identity.displayNameOrNull()
                    val meant = com.mezze.language.typechecker.util.StringDistance.suggestDidYouMean(p.constructor, names)?.let { " ($it)" } ?: ""
                    com.mezze.language.typechecker.TypeCheckError(
                        if (owner != null) "The closed variant '$owner' does not have constructor '${p.constructor}'$meant. Constructor '${p.constructor}' not found; available constructors: ${names.joinToString(", ")}"
                        else "Variant type does not have constructor '${p.constructor}'. ${com.mezze.language.typechecker.util.StringDistance.suggestOrList(p.constructor, names, "constructors")}",
                        p.loc, code = com.mezze.language.parsedast.diagnostics.ErrorCode.V0704_UNKNOWN_CONSTRUCTOR,
                    )
                }
            } else if (x.code == null && x.worded == null && patternDepth > 1) x.coded(com.mezze.language.parsedast.diagnostics.ErrorCode.T0201_TYPE_MISMATCH)
            throw x
        }
    }

    private fun patternOf(
        p: ParsedPattern, ty: MezzeType, bindings: MutableMap<String, MezzeType>,
        arms: java.util.IdentityHashMap<ParsedTypeDecl, Instance>?, partial: Boolean,
    ) {
        when (p) {
            is ParsedWildcardPattern -> Unit
            is ParsedVariablePattern -> if (bindings.put(p.name, ty) != null) throw Faults.nonLinearPattern(listOf(p.name), p.loc)
            is ParsedLiteralPattern -> meet(ty, when (p.value) {
                is ParsedLiteralValue.IntValue -> IntType
                is ParsedLiteralValue.FloatValue -> FloatType.also { patternWarnings += Faults.floatPatternWarning((p.value as ParsedLiteralValue.FloatValue).value, p.loc) }
                is ParsedLiteralValue.StringValue -> StringType
                is ParsedLiteralValue.BoolValue -> PrimitiveTypes.BOOL_TYPE
                is ParsedLiteralValue.NatValue -> nat
            }) { matched(p, "Literal pattern must match scrutinee type") }
            is ParsedRecordPattern -> {
                val fields = LinkedHashMap<String, MezzeType>()
                for (en in p.entries) fields[en.name] = s.fresh()
                // `{ f, ... }` over a value nothing has said the type of views part of it, as does any record pattern of a match with a case for anything else.
                if (p.isOpen && s.isUnbound(s.prune(ty))) viewed += ty
                if (!p.isOpen && !partial) diag?.recordPattern(p, ty)
                s.unify(ty, RecordType(fields, if (p.isOpen || partial) s.readRow(ty) else null))
                for (en in p.entries) pattern(en.pattern ?: ParsedVariablePattern(en.name, en.loc), fields.getValue(en.name), bindings)
            }
            is ParsedConstructorPattern -> {
                // `N { … }` over a newtype's name: a newtype is erased to its payload, so there is no `N` tag to match.
                if (registry.typeDeclarations[p.constructor]?.definition is ParsedNewtypeDef) throw com.mezze.language.typechecker.TypeCheckError(
                    "`${p.constructor}` is a newtype, not a variant constructor. Match it with `${p.constructor}.(inner)`: a newtype is erased to its " +
                        "payload at runtime, so there is no `${p.constructor}` tag for `${p.constructor} { … }` to match.",
                    p.loc, code = com.mezze.language.parsedast.diagnostics.ErrorCode.V0704_UNKNOWN_CONSTRUCTOR,
                )
                if (p.payload == null && (p.constructor == BuiltinTypes.TRUE || p.constructor == BuiltinTypes.FALSE)) {
                    if (diag?.notAVariant(listOf(p.constructor), ty, p.loc) != true) s.unify(ty, PrimitiveTypes.BOOL_TYPE)
                    return
                }
                // A constructor no type declares: the value matched has it, among whatever others the other cases name. So is one
                // of a group no declaration here names that the value already is: the pattern selects within it — a written
                // group (`{ f: | On, Off | }`) too, whatever a loaded type (std's LogLevel has `Off`) also declares.
                val within = (s.prune(ty) as? VariantType)?.let { s.variant(it) }?.takeIf { it.identity == com.mezze.language.ast.TypeIdentity.Anonymous }
                if ((within != null && p.constructor in within.constructors) || (claiming(p.constructor).isEmpty() && !builtinList(p.constructor))) {
                    val payload = p.payload?.let { s.fresh() }
                    val made = VariantType(mapOf(p.constructor to payload), s.freshRow(Store.VARIANT))
                    matched?.add(made)
                    if (diag?.notAVariant(listOf(p.constructor), ty, p.loc) != true) constructorOf(p, ty, made)
                    p.payload?.let { pattern(it, payload!!, bindings) }
                    return
                }
                val (type, payload, has) = declaredVariant(p.constructor, p.payload != null, arms)
                if (diag?.notAVariant(listOf(p.constructor), ty, p.loc) != true) constructorOf(p, ty, type)
                val sub = p.payload
                if ((sub != null) != has) throw TypeError("payload", "constructor '${p.constructor}' and its pattern disagree about a payload")
                    .worded { Faults.constructorPayload(p.constructor, null, has, null, true, p.loc) }
                if (sub is ParsedRecordPattern) payloadFields(p, sub, payload!!)
                if (sub != null) pattern(sub, payload!!, bindings)
            }
            is ParsedSeqPattern -> {
                val elem = s.fresh()
                val seq = BuiltinTypes.seqApp(elem)
                meet(ty, seq) { matched(p, "Seq pattern requires seq type") }
                for (el in p.elements) pattern(el, elem, bindings)
                // An unnamed `...` binds nothing.
                p.restPattern?.takeIf { it != ParsedSeqPattern.IGNORED_REST }?.let { bindings[it] = seq }
            }
            is ParsedStringInterpPattern -> {
                meet(ty, StringType) { matched(p, "String interpolation pattern requires String type") }
                // A `$(_)` hole binds nothing.
                for (part in p.parts) if (part is ParsedStringPatternPart.Capture && part.variableName != "_") bindings[part.variableName] = StringType
            }
            is ParsedNewtypePattern -> {
                val def = registry.typeDeclarations[p.typeName]?.definition as? ParsedNewtypeDef
                    ?: throw TypeError("not-a-newtype", "'${p.typeName}' is not a newtype")
                val found = context.lookup(BindingKey.unqualified(def.constructor)) as? TypingContext.LookupResult.Found
                    ?: (diag?.current?.loc ?: p.loc).let { at -> throw TypeError("not-exported", "the constructor of '${p.typeName}' is not in scope").worded { Faults.newtypeDestructurePrivate(p.typeName, at) } }
                val fn = use(importedType(found.binding)) as FunctionType
                meet(ty, fn.returnType) { matched(p, "Newtype pattern '${p.typeName}' must match scrutinee type") }
                pattern(p.inner, fn.paramType, bindings)
            }
        }
    }

    /** `C { f, … }` naming a field [p]'s declared payload does not have: the pattern's fault, named with the fields the payload has. */
    private fun payloadFields(p: ParsedConstructorPattern, sub: ParsedRecordPattern, payload: MezzeType) {
        val t = s.prune(payload)
        val r = ((t as? RecordType) ?: (t as? TypeApplication)?.let { s.expand(it) as? RecordType })?.let(s::record) ?: return
        if (r.rowVar != null) return
        val named = sub.entries.map { it.name }
        val extra = named.filter { it !in r.fields }
        if (extra.isEmpty()) return
        throw TypeError("record-fields", "a constructor pattern naming a field its payload does not have").worded {
            Faults.constructorPatternFields(p, sub, extra, r.fields.keys.filter { it !in named }, r.fields.keys)
        }
    }

    /** The type of a natural-number literal: the standard `Nat`, a newtype over Int. */
    private val nat: MezzeType by lazy {
        val decl = registry.typeDeclarations["Nat"]
        val def = decl?.definition as? ParsedNewtypeDef
        if (def == null) NewtypeType("Nat", "Nat", IntType)
        else NewtypeType("Nat", def.constructor, IntType, decl.contentHash?.let { com.mezze.language.ast.TypeIdentity.Declared(it, "Nat") } ?: com.mezze.language.ast.TypeIdentity.Anonymous)
    }

    private fun unhashed(t: MezzeType): MezzeType = when (t) {
        is FunctionType -> t.copy(paramType = unhashed(t.paramType), returnType = unhashed(t.returnType),
            effects = t.effects?.let { if (it.effectHashes.isEmpty()) it else it.copy(effectHashes = emptyMap()) })
        is RecordType -> if (t.fields.values.none { it is FunctionType }) t else RecordType(t.fields.mapValues { unhashed(it.value) }, t.rowVar, t.identity, t.typeArgs, t.outgrown)
        IntType, FloatType, StringType, FracType, CharType, BytesType, is VarType, is VariantType, is NewtypeType, is TypeApplication, is EffectRow -> t
    }

    private fun bindingLocs(p: ParsedPattern, out: MutableMap<String, Loc>) {
        when (p) {
            is ParsedVariablePattern -> out[p.name] = p.loc
            is ParsedConstructorPattern -> p.payload?.let { bindingLocs(it, out) }
            is ParsedNewtypePattern -> bindingLocs(p.inner, out)
            is ParsedRecordPattern -> for (en in p.entries) en.pattern?.let { bindingLocs(it, out) } ?: run { out[en.name] = en.loc }
            // A list's elements are where they are written; its tail's name, kept without a span, is written last
            // before the `]` when nothing follows it (`[a, ...rest]`), else the list's span is where it is.
            is ParsedSeqPattern -> {
                for (el in p.elements) bindingLocs(el, out)
                p.restPattern?.takeIf { it != ParsedSeqPattern.IGNORED_REST }?.let { rest ->
                    val l = p.loc
                    out.putIfAbsent(rest, if (p.suffixCount == 0 && l.endCol - rest.length >= l.startCol)
                        Loc(l.file, l.endLine, l.endCol - rest.length, l.endLine, l.endCol - 1) else l)
                }
            }
            // A capture in a string pattern has no span of its own: the pattern's is where it is.
            is ParsedStringInterpPattern -> for (part in p.parts) if (part is ParsedStringPatternPart.Capture) out.putIfAbsent(part.variableName, p.loc)
            is ParsedWildcardPattern, is ParsedLiteralPattern -> Unit
        }
    }

    private fun block(e: ParsedDo, env: Env, expected: MezzeType?): D {
        val wasTail = tail
        val since = useCount
        val lets = ArrayList<Unused>()
        // The block's own names, each added once its value is typed: one scope for the block, not one per statement.
        val frame = HashMap<String, Local>()
        val scope = Env(frame, env)
        val statements = ArrayList<DStmt>(e.statements.size)
        val wasInResult = inResult
        for (st in e.statements) {
            tail = false
            inResult = false
            when (st) {
                is ParsedStatement.Let -> {
                    val shape = st.pattern
                    if (shape is ParsedRecordPattern) {
                        val ann = st.typeAnnotation?.let { convert(it) }
                        if (ann != null) requireFirstOrder(ann)
                        val mark = ambient?.log?.size ?: 0
                        val value = infer(st.value, scope, ann)
                        ambient?.let { a -> if (a.log.size > mark) a.bindings += value.ty to a.log.subList(mark, a.log.size).toHashSet() }
                    if (ann != null) trying(value.ty, ann, { Site(st.value.loc, "Type annotation on let binding in do block") }) { checkAgainst(value.ty, ann, at = st.value.loc) }
                        else consume(value.ty)
                        val bound = LinkedHashMap<String, MezzeType>()
                        pattern(shape, ann ?: value.ty, bound)
                        s.drain()
                        for (n in bound.keys) shadows(n, frame, shape.loc)
                        for ((n, t) in bound) frame[n] = Local(t, false)
                        statements += DDestructure(shape, ann, value, st.loc)
                        val where = HashMap<String, Loc>()
                        bindingLocs(shape, where)
                        for (n in bound.keys) lets += Unused(n, where[n] ?: shape.loc, Unused.Kind.PATTERN, listOf(shape))
                        continue
                    }
                    // `let _ = value`: bound under a name nothing can read.
                    val discarded = shape is ParsedWildcardPattern
                    val name = if (discarded) "__pattern__" else (st.pattern as ParsedVariablePattern).name
                    val isLambda = st.value is ParsedLambda && !discarded
                    val namedBefore = if (isLambda && st.typeAnnotation != null) HashSet(annotationVars.keys) else null
                    // A local function's annotation is read as a declaration's: a callback's bare `<...>` that nothing in it carries is `<>`.
                    val ann = st.typeAnnotation?.let { com.mezze.language.typechecker.types.closeUncarriedCallbackTails(convert(it)) { r -> carriesRow(r, HashSet()) } }
                    if (ann != null) requireFirstOrder(ann)
                    // A variable a local function's annotation is the first to write is that function's own: each use has its own.
                    val ownWritten = namedBefore?.let { before -> annotationVars.filterKeys { it !in before } }.orEmpty()
                    val outerFn = enclosingFn
                    val outerValue = enclosingValue
                    if (isLambda) { enclosingFn = name; enclosingValue = st.value }
                    if (!discarded) shadows(name, frame, st.pattern.loc)
                    val writtenBefore = if (isLambda && ann == null) HashSet(annotationVars.keys) else null
                    s.level++
                    val self = if (isLambda && ann == null) selfOf(st.value) else null
                    val inner = when {
                        self != null -> scope.with(mapOf(name to Local(self.type, false, self)))
                        isLambda -> scope.with(mapOf(name to Local(ann!!, false)))
                        else -> scope
                    }
                    val opened = abilities.open.size
                    val mark = ambient?.log?.size ?: 0
                    val outerGivens = abilities.givens
                    val outerAnnotated = abilities.annotated
                    val outerWrittenHere = abilities.writtenHere
                    if (isLambda && ann is FunctionType) {
                        // What its annotation asks of its variables is given to its body, and what the body asks of them the annotation must.
                        if (ann.abilityConstraints.isNotEmpty()) abilities.givens = outerGivens + ann.abilityConstraints
                        if (ownWritten.isNotEmpty()) {
                            val own = ownWritten.values.toHashSet()
                            abilities.annotated = (outerAnnotated ?: emptySet()) + own
                            abilities.writtenHere = outerWrittenHere?.let { w -> { v -> v !in own && w(v) } }
                        }
                    }
                    val value: D
                    var rowed: MezzeType? = null
                    // The signatures its annotation and its own typed parameters write come after this.
                    val signaturesBefore = s.signatureCount
                    try {
                        ann?.let(s::suppliedByCaller)
                        if (!discarded) written(ann, name)
                        value = try { infer(st.value, inner, ann) } finally { s.level--; enclosingFn = outerFn; enclosingValue = outerValue }
                        ambient?.let { a ->
                            if (a.log.size > mark) a.bindings += value.ty to a.log.subList(mark, a.log.size).toHashSet()
                        }
                        if (ann != null && !com.mezze.language.typechecker.types.bodyContainsNativeCall(st.value)) overpromised(st.value.loc, name, value.ty, ann, under = true)
                        if (ann != null) trying(value.ty, ann, { Site(st.value.loc, "Type annotation on let binding in do block") }) {
                            enclosingRow = false
                            val checked = checkAgainst(value.ty, ann, at = st.value.loc)
                            if (enclosingRow) { rowed = checked; enclosingRow = false }
                        }
                        // What the annotation settles of the body's uses is answered while what it gives is still given.
                        if (abilities.givens !== outerGivens) s.drain()
                    } finally { abilities.givens = outerGivens; abilities.annotated = outerAnnotated; abilities.writtenHere = outerWrittenHere }
                    // Once bound, a local annotation's rows name their effects without the hashes its value's type carries.
                    var ty = (rowed ?: ann)?.let(::unhashed) ?: if (self != null) settle(self, value.ty, name, st.value) else value.ty
                    self?.row?.let { selfRows.remove(it) }
                    s.drain()
                    // A bound value's group is fixed where it is bound: a case that names another constructor is one too many.
                    if (ann == null && !isLambda) s.closeBuilt(ty, built)
                    var poly = false
                    // What the function's body asks of variables that are not its own stays the enclosing function's to answer; its type says it all the same.
                    var asked: List<FunctionAbilityConstraint> = emptyList()
                    // A function a call made (`let h = compose { f = …, g = … }`) is made once, where the `let` stands. While it
                    // asks an ability of a type it leaves open, it is one function at one type — the type its uses here
                    // settle — and not a function of each use's type: nothing would make it again with another impl.
                    val madeOnce = !isLambda && abilities.open.size > opened &&
                        abilities.open.subList(opened, abilities.open.size).any { o -> !o.resolved && o.args.any { s.mentionsDeeper(it) } }
                    if (ann == null && !madeOnce && generalizes(st.value, ty)) {
                        requireOfNeedy()
                        unpinnedReceivers()
                        lowerDetermined(opened)
                        // An ability its body asks of its own variables is asked of each use, as a top-level function's is.
                        val constrained = abilities.open.size > opened && abilities.open.any { o -> o.args.any { s.mentionsDeeper(it) } }
                        s.generalize(ty)
                        ty = s.shared(ty)
                        if (constrained) ty = withConstraints(ty, 1)
                        if (abilities.open.size > opened && s.prune(ty) is FunctionType) {
                            asked = abilities.open.subList(opened, abilities.open.size).filter { !it.resolved }
                                .map { o -> FunctionAbilityConstraint(o.ability.name, o.args, o.assoc, o.ability.hash) }
                        }
                        poly = true
                        // A variable the function's own parameters write is that function's: each use has its own.
                        val own = writtenBefore?.let { before -> annotationVars.filterKeys { it !in before } }.orEmpty()
                        if (own.isNotEmpty()) {
                            s.level++
                            val copies = own.values.associateWith { s.fresh() as MezzeType }
                            s.level--
                            val general = com.mezze.language.typechecker.types.substituteTypeVars(s.resolve(ty), copies)
                            s.generalize(general)
                            for (n in own.keys) annotationVars.remove(n)
                            frame[name] = Local(general, true).also { if (isLambda) it.recordRows = s.ownCallerRows(general, signaturesBefore) }
                            // The binding's type is written over variables of its own, named as the function wrote them.
                            val bound = com.mezze.language.typechecker.types.substituteTypeVars(s.resolve(ty), own.values.associateWith { VarType(TypeVar.freshWithName(it.name)) as MezzeType })
                            statements += DLet(name, rowed ?: ann, value, isLambda, bound, st.loc)
                            if (!discarded) lets += Unused(name, st.pattern.loc, Unused.Kind.LET, binding = bindingSpan(st))
                            continue
                        }
                    }
                    if (ann != null && ownWritten.isNotEmpty()) {
                        s.level++
                        val copies = ownWritten.values.associateWith { s.fresh() as MezzeType }
                        s.level--
                        val general = com.mezze.language.typechecker.types.substituteTypeVars(s.resolve(ty), copies)
                        s.generalize(general)
                        for (n in ownWritten.keys) annotationVars.remove(n)
                        if (!discarded) frame[name] = Local(general, true).also {
                            it.rows = ownRows(ann, general, isLambda, st.value)
                            if (isLambda) it.recordRows = s.ownCallerRows(general, signaturesBefore)
                        }
                        // The binding's type is written over variables of its own, named as the annotation wrote them.
                        val bound = com.mezze.language.typechecker.types.substituteTypeVars(s.resolve(ty), ownWritten.values.associateWith { VarType(TypeVar.freshWithName(it.name)) as MezzeType })
                        statements += DLet(name, rowed ?: ann, value, isLambda, bound, st.loc)
                        if (!discarded) lets += Unused(name, st.pattern.loc, Unused.Kind.LET, binding = bindingSpan(st))
                        continue
                    }
                    // A value bound without being generalised is this level's: a function bound after it does not generalise what it holds.
                    if (!poly) {
                        s.lower(ty)
                        for (i in opened until abilities.open.size) abilities.open[i].let { o -> for (x in o.args) s.lower(x); for (x in o.assoc.values) s.lower(x) }
                    }
                    if (!discarded) frame[name] = Local(ty, poly).also {
                        it.rows = ownRows(ann, ty, isLambda, st.value)
                        if (isLambda) it.recordRows = s.ownCallerRows(ty, signaturesBefore)
                        if (diag != null && ann == null && !isLambda) it.value = st.value
                    }
                    val shown = if (asked.isEmpty()) ty else (s.prune(ty) as FunctionType).let { it.copy(abilityConstraints = it.abilityConstraints + asked) }
                    statements += DLet(name, rowed ?: ann, value, isLambda, shown, st.loc)
                    if (!discarded) lets += Unused(name, st.pattern.loc, Unused.Kind.LET, binding = bindingSpan(st))
                }
                is ParsedStatement.Expr -> statements += DExprStmt(infer(st.expr, scope, null), st.loc)
            }
        }
        tail = wasTail
        inResult = wasInResult
        val result = infer(e.result, scope, expected)
        for (u in lets) reportUnused(u.name, since, u.loc, u.kind, u.patterns, u.binding)
        return DBlock(statements, result, e.loc, result.ty).also { it.open = result.open }
    }

}

