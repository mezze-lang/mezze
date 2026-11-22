package com.mezze.language.typechecker.infer

import com.mezze.front.Front
import com.mezze.front.Identities
import com.mezze.front.TypeTable
import com.mezze.language.ast.BindingKey
import com.mezze.language.ast.BuiltinTypes
import com.mezze.language.ast.MezzeType
import com.mezze.language.ast.OperatorMapping
import com.mezze.language.ast.PrimitiveTypes
import com.mezze.language.ast.TypeVar
import com.mezze.language.parsedast.*
import com.mezze.language.typechecker.context.DeclarationRegistry
import com.mezze.language.typechecker.context.TypingContext
import com.mezze.language.typechecker.util.TypeAnnotationConverter
import com.mezze.language.typechecker.infer.Terms.Companion.NONE

/**
 * A binding's type as this core keeps it: a settled type (an imported name, a
 * finished top-level binding) instantiated afresh at each use, or a term of the
 * current arena — generalised (its generic variables copied at each use) or
 * monomorphic (shared).
 */
class Scheme private constructor(val term: Int, val settled: Int, val constrained: Boolean) {
    companion object {
        fun local(term: Int) = Scheme(term, NONE, false)
        fun settled(typeId: Int) = Scheme(NONE, typeId, false)

        /**
         * A type whose ability constraints decide part of it (`+` on `'a` picks
         * the result type through its impl): until this core solves abilities,
         * using it is not this core's to type.
         */
        fun constrained(typeId: Int) = Scheme(NONE, typeId, true)
    }
}

/**
 * The new core's inference, for the part of the language it handles so far.
 *
 * One walk per binding: each sub-expression's type is unified into place as it
 * is met — no constraint list, no substitution, no re-solving. Terms live in
 * this thread's arena ([Terms]); a finished binding's type is settled into the
 * shared [TypeTable]. What this core does not handle yet throws [Unsupported],
 * and the binding is left to the current core (see [Differential]); nothing is
 * guessed.
 *
 * Imported names come from the current core's [context], converted once each.
 */
class Infer(
    private val context: TypingContext,
    private val registry: DeclarationRegistry,
    /** Which effect each performer in scope handles — every performer, including those with no type info. */
    private val performerToEffect: Map<String, String> = emptyMap(),
) {
    /**
     * This thread's free arena, or a new one when it is taken: checking one module
     * can load and check another (an expansion, an import) whose own inference
     * must not reset the terms of the first. Given back by [close].
     */
    val terms: Terms = (ARENAS.get().removeLastOrNull() ?: Terms(Front.types)).also { it.reset() }

    /** This inference is done: its arena goes back to the thread's pool. */
    fun close() { ARENAS.get().addLast(terms) }
    private val t = terms
    private val names = Front.names
    private val old = Front.old

    init {
        t.expand = ::expandNominal
    }

    /**
     * How a binding's or parameter's annotation is read — aliases inlined, open
     * rows honoured — exactly as the current core reads one. Naming a declared
     * type to build its values (constructors, newtypes) keeps the name instead.
     */
    private val annotationConfig = com.mezze.language.typechecker.constraints.constraintConversionConfigFor(registry)

    private val abilities = Abilities(t, context, registry, annotationConfig)

    /**
     * The effect row of the function whose body is being typed: what the body
     * performs is added to it. [NONE] outside any function — a top-level value's
     * own effects are the top-level rule's, not this core's.
     */
    private var ambient = NONE

    /** Row variables made by reading a field off an unknown record: closed when a binding is finished. */
    private val generatedRows = IntList()
    private val generatedVariantRows = IntList()

    private val imported = HashMap<TypingContext.Binding, Int>()

    /** Declared types as their bodies, generic in their parameters: (identity, constructor, arity) → settled body, or NONE. */
    private val expansions = HashMap<Long, Int>()

    /** Local names, innermost first. */
    class Env(private val names: Map<String, Scheme>, private val parent: Env?, private val local: Boolean = false) {
        fun lookup(name: String): Scheme? = names[name] ?: parent?.lookup(name)

        /** [more] in scope; [local] for a lambda's parameters, a pattern's or a do-block's names. */
        fun with(more: Map<String, Scheme>, local: Boolean = true): Env = if (more.isEmpty()) this else Env(more, this, local)

        /** Whether [name] is a local's — bound inside the top-level binding being typed. */
        fun isLocal(name: String): Boolean = when {
            name in names -> local
            else -> parent?.isLocal(name) ?: false
        }
    }

    /** A top-level `let`'s type: inferred, checked against its annotation, generalised when a function. */
    fun inferBinding(decl: ParsedLetDecl, env: Env): Scheme {
        val name = (decl.pattern as? ParsedVariablePattern)?.name ?: throw Unsupported("a destructuring top-level let")
        generatedRows.clear()
        generatedVariantRows.clear()
        val obligationsFrom = abilities.obligations.size
        // An annotation IS the binding's type: the value is checked against a copy
        // of it, and what the value turns out to be does not narrow it.
        val declared = decl.typeAnnotation?.let { annotationId(it) } ?: NONE
        val ty = t.deeper {
            val annotated = if (declared != NONE) t.instantiateSettled(declared) else NONE
            // A function refers to itself through its own name.
            val self = if (annotated != NONE) annotated else t.fresh()
            val inner = env.with(mapOf(name to Scheme.local(self)))
            val inferred = infer(decl.value, inner, annotated)
            if (annotated != NONE) checkAgainst(inferred, annotated) else t.unify(self, inferred)
            if (annotated != NONE) annotated else inferred
        }
        closeGeneratedRows()
        abilities.solve()
        if (declared != NONE) return Scheme.settled(declared)
        if (!generalizes(decl.value, ty)) return Scheme.local(ty)
        t.generalize(ty)
        return Scheme.settled(settleWithConstraints(ty, obligationsFrom))
    }

    /**
     * Generalised [ty] as a settled type whose constraints are the obligations
     * made since [from] that are still open over its generic variables — each use
     * of the binding makes its own. One waiting only on an outer variable is not
     * this binding's: it stays where it is.
     */
    private fun settleWithConstraints(ty: Int, from: Int): Int {
        abilities.solve()
        val gens = HashMap<Int, Int>()
        val body = t.settle(ty, gens)
        val residue = ArrayList<Int>()
        for (i in from until abilities.obligations.size) {
            val o = abilities.obligations[i]
            if (o.resolved || o.args.none { t.mentionsGeneric(it) }) continue
            val args = IntArray(o.args.size) { t.settle(o.args[it], gens) }
            val pairs = IntArray(o.assoc.size * 2)
            for (j in o.assoc.indices) { pairs[j * 2] = names.intern(o.ability.assoc[j]); pairs[j * 2 + 1] = t.settle(o.assoc[j], gens) }
            residue += types.constraint(o.ability.identity, args, pairs)
            o.resolved = true
        }
        if (residue.isEmpty()) return body
        if (types.kind(body) != TypeTable.Kind.FUN) throw Unsupported("a constrained value that is not a function")
        val all = IntArray(types.poolSize(body)) { types.pool(body, it) } + residue.toIntArray()
        return types.function(types.a(body), types.b(body), types.c(body), all)
    }

    /** Settled [id] instantiated: its generics fresh, each of its constraints an obligation. */
    private fun instantiateScheme(id: Int): Int {
        val gens = IntArray(t.genericsOf(id)) { NONE }
        val term = t.load(id, gens)
        if (types.kind(id) == TypeTable.Kind.FUN) for (i in 0 until types.poolSize(id)) obligation(types.pool(id, i), gens)
        abilities.solve()
        return term
    }

    private fun obligation(c: Int, gens: IntArray) {
        val a = abilities.ability(types.a(c)) ?: throw Unsupported("a constraint on an ability not in scope")
        val n = types.pool(c, 0)
        if (n != a.params.size) throw Unsupported("a constraint with $n arguments on ${a.name} (${a.params.size} parameters)")
        val args = IntArray(n) { t.load(types.pool(c, 1 + it), gens) }
        val assoc = IntArray(a.assoc.size) { j ->
            val want = a.assoc[j].removePrefix("'")
            var found = NONE
            for (k in 1 + n until types.poolSize(c) step 2) {
                if (names.name(types.pool(c, k)).removePrefix("'") == want) found = t.load(types.pool(c, k + 1), gens)
            }
            if (found != NONE) found else t.fresh()
        }
        abilities.require(a, args, assoc)
    }

    private val types = Front.types

    /**
     * The module's simple top-level `let`s as groups of mutually recursive
     * bindings, every group after the groups it uses (Tarjan's algorithm, linear
     * in the references). A name is a reference when it is an unqualified
     * identifier naming another top-level `let` — over-approximate where a local
     * shadows it, which only ever merges groups, never misorders them.
     */
    fun groups(decls: List<ParsedLetDecl>): List<List<ParsedLetDecl>> {
        val byName = HashMap<String, Int>()
        for ((i, d) in decls.withIndex()) (d.pattern as? ParsedVariablePattern)?.let { byName[it.name] = i }
        val edges = Array(decls.size) { i ->
            val out = LinkedHashSet<Int>()
            references(decls[i].value, emptySet()) { name -> byName[name]?.let { out += it } }
            out.toIntArray()
        }
        val index = IntArray(decls.size) { -1 }
        val low = IntArray(decls.size)
        val onStack = BooleanArray(decls.size)
        val stack = IntList()
        val out = ArrayList<List<ParsedLetDecl>>()
        var next = 0
        fun strong(v: Int) {
            index[v] = next; low[v] = next; next++
            stack.add(v); onStack[v] = true
            for (w in edges[v]) {
                if (index[w] == -1) { strong(w); low[v] = minOf(low[v], low[w]) }
                else if (onStack[w]) low[v] = minOf(low[v], index[w])
            }
            if (low[v] == index[v]) {
                val group = ArrayList<Int>()
                while (true) {
                    val w = stack.pop()
                    onStack[w] = false
                    group += w
                    if (w == v) break
                }
                group.sort()
                out += group.map { decls[it] }
            }
        }
        for (v in decls.indices) if (index[v] == -1) strong(v)
        return out
    }

    /**
     * Each unqualified name [e] uses that no binder around it ([bound], and what
     * [e] itself binds) shadows — a lambda's parameters, a do-block's `let`s from
     * their statement on, a case's pattern and if-let names.
     */
    private fun references(e: ParsedExpr, bound: Set<String>, use: (String) -> Unit) {
        when (e) {
            is ParsedIdentifier -> if (e.qualifier == null && e.localName !in bound) use(e.localName)
            is ParsedMacroCall -> references(e.compiled(), bound, use)
            is ParsedLambda -> {
                val params = when (val p = e.params) {
                    is ParsedLambdaParams.Untyped -> p.names
                    is ParsedLambdaParams.Typed -> p.fields.map { it.name }
                }
                references(e.body, bound + params, use)
            }
            is ParsedDo -> {
                var scope = bound
                for (st in e.statements) when (st) {
                    is ParsedStatement.Let -> {
                        references(st.value, scope, use)
                        scope = scope + patternNames(st.pattern)
                    }
                    else -> for (c in statementChildren(st)) references(c, scope, use)
                }
                references(e.result, scope, use)
            }
            is ParsedMatch -> {
                references(e.scrutinee, bound, use)
                for (case in e.cases) {
                    var scope = bound + case.patterns.flatMap(::patternNames)
                    case.guard?.let { references(it, scope, use) }
                    for (g in case.ifLetBindings) {
                        references(g.expr, scope, use)
                        scope = scope + patternNames(g.pattern)
                    }
                    references(case.body, scope, use)
                }
            }
            else -> for (c in e.children()) references(c, bound, use)
        }
    }

    /** The expressions a statement other than a `let` holds. */
    private fun statementChildren(st: ParsedStatement): List<ParsedExpr> {
        val wrapper = ParsedDo(listOf(st), ParsedIntLit(0, st.loc), st.loc)
        return wrapper.children().dropLast(1)
    }

    private fun patternNames(p: ParsedPattern): List<String> = when (p) {
        is ParsedVariablePattern -> listOf(p.name)
        is ParsedRecordPattern -> p.entries.flatMap { en -> en.pattern?.let(::patternNames) ?: listOf(en.name) }
        is ParsedConstructorPattern -> p.payload?.let(::patternNames).orEmpty()
        is ParsedNewtypePattern -> patternNames(p.inner)
        is ParsedSeqPattern -> p.elements.flatMap(::patternNames) + listOfNotNull(p.restPattern)
        is ParsedStringInterpPattern -> p.parts.filterIsInstance<ParsedStringPatternPart.Capture>().map { it.variableName }
        else -> emptyList()
    }

    /**
     * A group of mutually recursive top-level `let`s, typed together: each is
     * its annotation (or a fresh variable) while the group is inferred — so a
     * member's use of another is monomorphic, as in ML — then each is
     * generalised, if it is a function.
     */
    fun inferGroup(group: List<ParsedLetDecl>, env: Env): Map<String, Scheme> {
        if (group.size == 1) {
            val d = group[0]
            return mapOf((d.pattern as ParsedVariablePattern).name to inferBinding(d, env))
        }
        generatedRows.clear()
        generatedVariantRows.clear()
        val obligationsFrom = abilities.obligations.size
        val selves = LinkedHashMap<String, Int>()
        val types = t.deeper {
            for (d in group) {
                val name = (d.pattern as? ParsedVariablePattern)?.name ?: throw Unsupported("a destructuring top-level let")
                selves[name] = d.typeAnnotation?.let { t.instantiateSettled(annotationId(it)) } ?: t.fresh()
            }
            val inner = env.with(selves.mapValues { Scheme.local(it.value) })
            group.map { d ->
                val self = selves.getValue((d.pattern as ParsedVariablePattern).name)
                val annotated = if (d.typeAnnotation != null) self else NONE
                val inferred = infer(d.value, inner, annotated)
                if (annotated != NONE) checkAgainst(inferred, annotated) else t.unify(self, inferred)
                self
            }
        }
        closeGeneratedRows()
        val out = LinkedHashMap<String, Scheme>()
        for ((d, ty) in group.zip(types)) {
            val name = (d.pattern as ParsedVariablePattern).name
            if (d.typeAnnotation != null) {
                out[name] = Scheme.settled(annotationId(d.typeAnnotation!!))
            } else if (generalizes(d.value, ty)) {
                t.generalize(ty)
                out[name] = Scheme.settled(settleWithConstraints(ty, obligationsFrom))
            } else out[name] = Scheme.local(ty)
        }
        return out
    }

    /**
     * A value checked against its annotation. For a function, its parameters and
     * result must be the annotation's, and what its body performs must fit the
     * annotation's row: each effect named there, or the row open. The row is
     * not equated: an open `<...>` the function shares with a callback's row
     * still lets the function perform effects of its own, as the current core
     * reads it.
     */
    private fun checkAgainst(inferred0: Int, annotated0: Int) {
        val inferred = t.find(inferred0)
        val annotated = t.find(annotated0)
        if (t.kindOf(inferred) != Terms.FUN || t.kindOf(annotated) != Terms.FUN) { t.unify(inferred, annotated); return }
        t.unify(t.a(inferred), t.a(annotated))
        t.unify(t.b(inferred), t.b(annotated))
        val has = t.c(inferred)
        if (has == NONE) return
        val s = t.scratch()
        val from = s.size
        val tail = if (t.c(annotated) == NONE) NONE else t.effects(t.c(annotated), s)
        val declared = s.size
        val hasTail = t.effects(has, s)
        val missing = ArrayList<Int>()
        for (i in declared until s.size) {
            val e = t.find(s.data[i])
            val match = (from until declared).firstOrNull { t.sameEffect(t.a(t.find(s.data[it])), t.a(e)) }
            if (match != null) t.unify(e, s.data[match]) else missing += e
        }
        val declaredNames = (from until declared).map { effectNameOf(t.find(s.data[it])) }.sorted()
        s.size = from
        if (missing.isNotEmpty() && tail == NONE) {
            throw UnifyError("Effects differ: ${missing.map { effectNameOf(it) }.sorted()} performed, the annotation has $declaredNames")
        }
        // Against a closed (or pure) annotation, the body's still-open row has no
        // more room: it closes. Against an open one it may stay open.
        if (hasTail != NONE && tail == NONE && t.isFree(hasTail)) t.unify(hasTail, t.emptyRow())
    }

    /** [s]'s type as a settled type — for comparing with the current core. */
    fun settled(s: Scheme): Int = if (s.settled != NONE) s.settled else t.settle(s.term)

    /**
     * Each row a field read made, closed at the end of its chain: a row bound to
     * more fields (a second field read on the same record) ends in a fresh row of
     * its own, and that is the one left open.
     */
    private fun closeGeneratedRows() {
        val s = t.scratch()
        closeRows(generatedRows, variant = false)
        closeRows(generatedVariantRows, variant = true)
    }

    private fun closeRows(rows: IntList, variant: Boolean) {
        val s = t.scratch()
        for (i in 0 until rows.size) {
            val r = t.find(rows[i])
            val tail = when (t.kindOf(r)) {
                Terms.VAR -> r
                Terms.RECORD -> { val from = s.size; val tl = t.fields(r, s); s.size = from; tl }
                Terms.VARIANT -> { val from = s.size; val tl = t.constructors(r, s); s.size = from; tl }
                else -> NONE
            }
            if (tail != NONE && t.isClosable(tail)) {
                // A row closes as the kind of row it is: a record's on no more fields,
                // a variant's on no more constructors.
                t.unify(tail, if (variant) t.variant(Identities.ANONYMOUS, s, s.size, 0, NONE)
                    else t.record(Identities.ANONYMOUS, s, s.size, NONE))
            }
        }
        rows.clear()
    }

    /**
     * The value restriction, relaxed as the current core relaxes it (#257): a
     * binding generalises when it is a function value — a lambda, or anything
     * whose type is a function, such as a partial application. A mutable cell's
     * type is never a function, so that is the soundness line.
     */
    private fun generalizes(value: ParsedExpr, ty: Int): Boolean =
        isSyntacticValue(value) || t.kindOf(t.find(ty)) == Terms.FUN

    private fun capturesLocal(value: ParsedExpr, scope: Env): Boolean {
        var captures = false
        references(value, emptySet()) { if (scope.isLocal(it)) captures = true }
        return captures
    }

    private fun isSyntacticValue(e: ParsedExpr): Boolean = when (e) {
        is ParsedLambda -> true
        is ParsedParens -> isSyntacticValue(e.expr)
        else -> false
    }

    private fun instantiate(s: Scheme): Int {
        if (s.constrained) throw Unsupported("a binding with ability constraints")
        return if (s.settled != NONE) instantiateScheme(s.settled) else t.instantiate(s.term)
    }

    fun infer(e: ParsedExpr, env: Env, expected: Int = NONE): Int = when (e) {
        is ParsedIntLit -> t.prim(TypeTable.Prim.INT)
        is ParsedFloatLit -> t.prim(TypeTable.Prim.FLOAT)
        is ParsedFracLit -> t.prim(TypeTable.Prim.FRAC)
        is ParsedCharLit -> t.prim(TypeTable.Prim.CHAR)
        is ParsedStringLit -> {
            for (p in e.parts) if (p is ParsedStringPart.Interpolation) t.unify(infer(p.expr, env), t.prim(TypeTable.Prim.STR))
            t.prim(TypeTable.Prim.STR)
        }
        is ParsedIdentifier -> identifier(e, env)
        is ParsedParens -> infer(e.expr, env, expected)
        is ParsedMacroCall -> infer(e.compiled(), env, expected)
        is ParsedRecordLit -> record(e, env, expected)
        is ParsedMemberAccess -> memberAccess(e, env)
        is ParsedLambda -> lambda(e, env, expected)
        is ParsedFunctionCall -> call(e, env)
        is ParsedIf -> {
            t.unify(infer(e.condition, env), bool())
            val r = infer(e.thenBranch, env, expected)
            t.unify(r, infer(e.elseBranch, env, expected))
            r
        }
        is ParsedMatch -> match(e, env, expected)
        is ParsedDo -> doBlock(e, env, expected)
        is ParsedBinaryOp -> binary(e, env)
        is ParsedSeqLit -> {
            val elem = t.fresh()
            for (el in e.elements) when (el) {
                is ParsedSeqElement.Regular -> t.unify(infer(el.expr, env), elem)
                is ParsedSeqElement.Spread -> t.unify(infer(el.expr, env), seqOf(elem))
            }
            seqOf(elem)
        }
        is ParsedVariantConstruct -> variant(e, env)
        is ParsedNatLit -> t.instantiateSettled(nat)
        is ParsedNewtypeConstruct -> {
            val nt = newtypeNamed(e.typeName)
            val wrapped = t.b(nt)
            t.unify(infer(e.value, env, wrapped), wrapped)
            nt
        }
        is ParsedPipe, is ParsedPipePlaceholder -> throw Unsupported("a pipe")
        is ParsedPerform -> perform(e, env)
        is ParsedEffectCall -> throw Unsupported("an effect call")
        is ParsedQuote -> throw Unsupported("a quote")
    }

    private fun identifier(e: ParsedIdentifier, env: Env): Int {
        if (e.qualifier == null) env.lookup(e.localName)?.let { return instantiate(it) }
        val key = if (e.qualifier == null) BindingKey.unqualified(e.localName)
            else BindingKey.qualified(e.qualifier!!.segments.joinToString("::"), e.localName)
        val found = context.lookup(key) as? TypingContext.LookupResult.Found
        if (found == null) {
            if (e.qualifier == null && nativeCapable && e.localName.startsWith(com.mezze.language.ast.MagicParams.NATIVE_PREFIX)) {
                // As the current core: the wrapper's type when one declares it, else
                // nothing known — a fresh variable.
                natives[e.localName]?.let { return t.instantiateSettled(it) }
                return t.fresh()
            }
            throw Unsupported("an unknown name '${e.localName}'")
        }
        return instantiateScheme(importedScheme(found.binding))
    }

    /** An imported binding's type, settled: every variable generic (an import is generalised). */
    private fun importedScheme(b: TypingContext.Binding): Int = imported.getOrPut(b) {
        val type = when (b) {
            is TypingContext.Binding.Monomorphic -> b.type
            is TypingContext.Binding.Polymorphic -> withSchemeConstraints(b.scheme)
        }
        requireValueOnly(type)
        old.toTable(type)
    }

    /**
     * [s]'s type with the scheme's constraints on its function — the one place a
     * settled type keeps them. A constraint names its receiver by variable name
     * (or carries it, when it resolved to a concrete type); its class arguments
     * come first, as the ability lists its parameters.
     */
    private fun withSchemeConstraints(s: com.mezze.language.typechecker.context.TypeScheme): MezzeType {
        if (s.constraints.isEmpty()) return s.type
        val fn = s.type as? MezzeType.FunctionType ?: throw Unsupported("a constrained imported value that is not a function")
        if (fn.abilityConstraints.isNotEmpty()) return fn
        val byName = s.quantifiedVars.associateBy { it.name }
        val cs = s.constraints.map { c ->
            val receiver = c.concreteReceiver ?: byName[c.typeParam]?.let { MezzeType.VarType(it) }
                ?: throw Unsupported("a constraint on '${c.typeParam}', which the scheme does not quantify")
            MezzeType.FunctionAbilityConstraint(c.abilityName, c.typeArgs + receiver, c.associatedTypeBindings, c.abilityHash)
        }
        return fn.copy(abilityConstraints = cs)
    }

    /**
     * Ability constraints are not this core's yet: a type carrying them is left
     * alone (they decide value types, through associated types). Effects ride on
     * arrows and are compared separately — not yet — so they pass through.
     */
    private fun requireValueOnly(m: MezzeType) {
        // A scheme's constraints live on its outermost function; one on a function
        // inside it — a callback demanding an ability — is not this core's yet.
        fun go(x: MezzeType, top: Boolean) {
            when (x) {
                is MezzeType.FunctionType -> {
                    if (!top && x.abilityConstraints.isNotEmpty()) throw Unsupported("a callback with ability constraints")
                    go(x.paramType, false); go(x.returnType, false)
                }
                else -> x.anyChild { go(it, false); false }
            }
        }
        go(m, true)
    }

    private fun record(e: ParsedRecordLit, env: Env, expected: Int): Int {
        val s = t.scratch()
        val eFrom = s.size
        val exp = if (expected != NONE) t.find(expected) else NONE
        if (exp != NONE && t.kindOf(exp) == Terms.RECORD) t.fields(exp, s)
        val eTo = s.size
        val from = s.size
        val spreads = ArrayList<ParsedRecordEntry.Spread>()
        for (entry in e.entries) when (entry) {
            is ParsedRecordEntry.Field -> {
                val value = entry.value ?: ParsedIdentifier(entry.name, null, entry.loc)
                val sym = names.intern(entry.name)
                val want = lookup(s, eFrom, eTo, sym)
                val got = infer(value, env, want)
                // At once, not when the whole call is unified: a later field — a
                // callback, say — is typed with what this one settled.
                if (want != NONE) t.unify(got, want)
                s.push(sym); s.push(got)
            }
            is ParsedRecordEntry.Spread -> spreads += entry
        }
        if (spreads.isEmpty()) {
            val r = t.record(Identities.ANONYMOUS, s, from, NONE)
            s.size = eFrom
            return r
        }
        val explicit = IntArray(s.size - from) { s.data[from + it] }
        s.size = eFrom
        return spread(explicit, spreads, env)
    }

    /**
     * `{ ...base, f = v }`, as the current core types it. A base whose fields
     * are known: [explicit] fields may override its fields but not add new ones,
     * and an override keeps the field's type (a closed nested record opened, so
     * it may be overridden with a wider one); the result is the base's fields
     * with the overrides. A base not known yet must have the explicit fields, and
     * the result is open on its row.
     */
    private fun spread(explicit: IntArray, spreads: List<ParsedRecordEntry.Spread>, env: Env): Int {
        val fields = LinkedHashMap<Int, Int>()
        var tail = NONE
        val s = t.scratch()
        for (sp in spreads) {
            var base = t.find(infer(sp.expr, env))
            if (t.kindOf(base) == Terms.APP) expandNominal(base).takeIf { it != NONE }?.let { base = t.find(it) }
            when (t.kindOf(base)) {
                Terms.RECORD -> {
                    val from = s.size
                    t.fields(base, s)
                    val baseFields = (from until s.size step 2).associate { s.data[it] to s.data[it + 1] }
                    s.size = from
                    for (i in explicit.indices step 2) {
                        val f = explicit[i]
                        val have = baseFields[f] ?: throw UnifyError("Cannot add new field '${names.name(f)}' to record type. Only existing fields can be overridden.")
                        t.unify(explicit[i + 1], openNested(have))
                    }
                    fields.putAll(baseFields)
                }
                Terms.VAR -> {
                    val row = t.fresh()
                    val from = s.size
                    for (i in explicit.indices step 2) { s.push(explicit[i]); s.push(explicit[i + 1]) }
                    t.unify(base, t.record(Identities.ANONYMOUS, s, from, row))
                    tail = row
                }
                else -> throw UnifyError("Cannot spread non-record value of type ${t.show(base)}")
            }
        }
        for (i in explicit.indices step 2) fields[explicit[i]] = explicit[i + 1]
        val from = s.size
        for ((k, v) in fields) { s.push(k); s.push(v) }
        return t.record(Identities.ANONYMOUS, s, from, tail)
    }

    /** [ty], when it is a closed record, opened on a fresh row; else itself. */
    private fun openNested(ty: Int): Int {
        val x = t.find(ty)
        if (t.kindOf(x) != Terms.RECORD) return x
        val s = t.scratch()
        val from = s.size
        val tail = t.fields(x, s)
        if (tail != NONE) { s.size = from; return x }
        return t.record(t.a(x), s, from, t.fresh())
    }

    /** The term paired with [sym] among the sorted pairs `s[from until to]`, or NONE. */
    private fun lookup(s: Terms.Scratch, from: Int, to: Int, sym: Int): Int {
        var i = from
        while (i < to) {
            if (s.data[i] == sym) return s.data[i + 1]
            i += 2
        }
        return NONE
    }

    private fun lambda(e: ParsedLambda, env: Env, expected: Int): Int {
        if (e.abilityConstraints.isNotEmpty() || e.returnType != null) throw Unsupported("an annotated lambda")
        val expFn = if (expected != NONE) t.find(expected).takeIf { t.kindOf(it) == Terms.FUN } ?: NONE else NONE
        val s = t.scratch()
        val eFrom = s.size
        var expTail = NONE
        if (expFn != NONE) {
            val p = t.find(t.a(expFn))
            if (t.kindOf(p) == Terms.RECORD) expTail = t.fields(p, s)
        }
        val eTo = s.size
        val params = LinkedHashMap<String, Int>()
        when (val p = e.params) {
            is ParsedLambdaParams.Untyped -> {
                if (p.isOpen) throw Unsupported("an open parameter pattern")
                for (n in p.names) params[n] = lookup(s, eFrom, eTo, names.intern(n)).let { if (it != NONE) it else t.fresh() }
            }
            is ParsedLambdaParams.Typed -> {
                val converted: List<Pair<String, MezzeType>> = TypeAnnotationConverter.convertSignature(
                    p.fields.map { it.name to it.type }, annotationConfig,
                )
                // One numbering for all the parameters: a variable written twice is one variable.
                val vars = HashMap<Any, Int>()
                val ids = converted.map { it.first to old.toTable(it.second, vars) }
                val generics = IntArray(vars.size) { NONE }
                for ((n, id) in ids) params[n] = t.load(id, generics)
            }
        }
        s.size = eFrom
        val outer = ambient
        val row = t.fresh()
        ambient = row
        val body = try {
            infer(e.body, env.with(params.mapValues { Scheme.local(it.value) }), if (expFn != NONE) t.b(expFn) else NONE)
        } finally { ambient = outer }
        val from = s.size
        for ((n, ty) in params) { s.push(names.intern(n)); s.push(ty) }
        // Against an expected open parameter record, the lambda's is that record:
        // its own fields, and the expected row.
        return t.function(t.record(Identities.ANONYMOUS, s, from, expTail), body, row)
    }

    private fun call(e: ParsedFunctionCall, env: Env): Int {
        val f = e.function
        if (f is ParsedMemberAccess) {
            val r = f.receiver
            val named = when {
                r is ParsedIdentifier && r.qualifier == null && r.localName.first().isUpperCase() -> r.localName
                r is ParsedVariantConstruct && r.value == null -> r.constructor
                else -> null
            }
            if (named != null) return namedCall(named, f.member, e.arguments, env)
            return methodCall(f, e.arguments, env)
        }
        return apply(t.find(infer(f, env)), e.arguments, env, NONE)
    }

    /**
     * `Name.op { args }` through an effect (its operation), or an ability (its
     * operation, the receiver left to what the call's type decides). Which one
     * the name is comes from the declarations in scope.
     */
    private fun namedCall(name: String, op: String, args: ParsedExpr, env: Env): Int {
        context.getEffectOperationType(name)?.let { ops ->
            val opType = (ops as? MezzeType.RecordType)?.fields?.get(op)
                ?: throw UnifyError("Operation '$op' not found in effect '$name'")
            return apply(t.find(instantiateScheme(effectOpType(name, op, opType))), args, env, NONE)
        }
        abilities.ability(name)?.let { a ->
            if (op !in a.ops) throw UnifyError("Ability '$name' has no operation '$op'")
            return apply(instantiateOp(a, op), args, env, NONE)
        }
        throw Unsupported("a call through a type '$name'")
    }

    /** `recv.f`: a field of a record — or, through an effect's or ability's name, its operation. */
    private fun memberAccess(e: ParsedMemberAccess, env: Env): Int {
        val r = e.receiver
        val named = when {
            r is ParsedIdentifier && r.qualifier == null && r.localName.first().isUpperCase() -> r.localName
            r is ParsedVariantConstruct && r.value == null -> r.constructor
            else -> null
        }
        if (named != null) return namedValue(named, e.member)
        val field = t.fresh()
        val row = t.fresh().also { generatedRows.add(it); t.markClosable(it) }
        val s = t.scratch()
        val from = s.size
        s.push(names.intern(e.member)); s.push(field)
        t.unify(infer(e.receiver, env), t.record(Identities.ANONYMOUS, s, from, row))
        return field
    }

    /** `Name.op` as a value, not called: the effect's or ability's operation itself. */
    private fun namedValue(name: String, op: String): Int {
        context.getEffectOperationType(name)?.let { ops ->
            val opType = (ops as? MezzeType.RecordType)?.fields?.get(op)
                ?: throw UnifyError("Operation '$op' not found in effect '$name'")
            return instantiateScheme(effectOpType(name, op, opType))
        }
        abilities.ability(name)?.let { a ->
            if (op !in a.ops) throw UnifyError("Ability '$name' has no operation '$op'")
            return instantiateOp(a, op)
        }
        throw Unsupported("a member of a type '$name'")
    }

    private val effectOps = HashMap<Pair<String, String>, Int>()

    private fun effectOpType(effect: String, op: String, type: MezzeType): Int = effectOps.getOrPut(effect to op) {
        requireValueOnly(type)
        old.toTable(type)
    }

    /**
     * `recv.m { args }`: the receiver's own field [m] when its record has one;
     * else the inherent method of the receiver's type; else the one ability
     * operation named [m] — the receiver passed as `it` in every case. Which one
     * is decided by the receiver's type, never by the order candidates are found.
     */
    private fun methodCall(ma: ParsedMemberAccess, args: ParsedExpr, env: Env): Int {
        val m = ma.member
        val sym = names.intern(m)
        val recv = t.find(infer(ma.receiver, env))
        if (t.kindOf(recv) == Terms.RECORD) {
            val s = t.scratch()
            val from = s.size
            t.fields(recv, s)
            val field = lookup(s, from, s.size, sym)
            s.size = from
            if (field != NONE) return apply(t.find(field), args, env, NONE)
        }
        val inherent = context.findAnonymousMethodsByName(m)
        val candidates = context.findAbilitiesByMethodName(m).mapNotNull { abilities.ability(it.first) }.distinctBy { it.identity }
        if (inherent.isNotEmpty()) {
            // An unknown receiver with one method of that name anywhere: that one,
            // as the current core does — there is nothing to choose between.
            val picked = pickInherent(inherent, recv)
                ?: inherent.singleOrNull()?.takeIf { t.kindOf(recv) == Terms.VAR && candidates.isEmpty() }
            if (picked != null) return apply(t.find(instantiateScheme(inherentType(picked))), args, env, recv)
        }
        if (candidates.size == 1 && (inherent.isEmpty() || t.kindOf(recv) != Terms.VAR)) {
            // The receiver IS the ability's receiver parameter, whether or not the
            // operation takes `it` (`apply: { src: Str } -> 'a` is still `x`'s).
            val params = IntArray(candidates[0].params.size)
            val fn = instantiateOp(candidates[0], m, params)
            t.unify(params[params.size - 1], recv)
            return apply(fn, args, env, recv)
        }
        throw Unsupported(
            if (t.kindOf(recv) == Terms.VAR) "a method call on an unknown receiver"
            else "a method '$m' with ${inherent.size} inherent and ${candidates.size} ability candidates"
        )
    }

    private val inherentTypes = java.util.IdentityHashMap<TypingContext.InherentMethodInfo, Int>()

    private fun inherentType(info: TypingContext.InherentMethodInfo): Int = inherentTypes.getOrPut(info) {
        requireValueOnly(info.methodType)
        old.toTable(info.methodType)
    }

    /**
     * The inherent method among [candidates] whose impl targets [recv]'s type:
     * by the declaration's identity, a builtin's name, or a primitive — and
     * among several for one type, the one whose arguments match.
     */
    private fun pickInherent(candidates: List<TypingContext.InherentMethodInfo>, recv: Int): TypingContext.InherentMethodInfo? {
        if (t.kindOf(recv) == Terms.VAR) return null
        val head = headOf(recv) ?: return null
        val sameHead = candidates.filter { c ->
            val target = c.targetType ?: return@filter false
            headOfSettled(targetTable(c, target)) == head
        }
        if (sameHead.size <= 1) return sameHead.singleOrNull()
        // Several impls for one type (`impl Box Int`, `impl Box 'a`): the most specific that matches.
        val specific = sameHead.filter { c -> !generalTarget(targetTable(c, c.targetType!!)) }
        return specific.singleOrNull() ?: sameHead.singleOrNull()
    }

    private val targetTables = java.util.IdentityHashMap<TypingContext.InherentMethodInfo, Int>()
    private fun targetTable(c: TypingContext.InherentMethodInfo, target: MezzeType): Int =
        targetTables.getOrPut(c) { old.toTable(target) }

    private fun generalTarget(id: Int): Boolean = when (types.kind(id)) {
        TypeTable.Kind.APP -> (0 until types.poolSize(id)).all { types.kind(types.pool(id, it)) == TypeTable.Kind.GENERIC }
        TypeTable.Kind.VARIANT -> (1..types.pool(id, 0)).all { types.kind(types.pool(id, it)) == TypeTable.Kind.GENERIC }
        else -> false
    }

    /** What a receiver's type is, for choosing an impl: a primitive, or a declared or builtin identity. */
    private fun headOf(x: Int): String? = when (t.kindOf(x)) {
        Terms.PRIM -> "prim:${t.a(x)}"
        Terms.APP, Terms.NEWTYPE, Terms.VARIANT, Terms.RECORD -> identityKey(t.a(x), if (t.kindOf(x) == Terms.APP) t.b(x) else NONE)
        Terms.FUN -> "fun"
        else -> null
    }

    private fun headOfSettled(id: Int): String? = when (types.kind(id)) {
        TypeTable.Kind.PRIM -> "prim:${types.a(id)}"
        TypeTable.Kind.APP -> identityKey(types.a(id), types.b(id))
        TypeTable.Kind.NEWTYPE, TypeTable.Kind.VARIANT, TypeTable.Kind.RECORD -> identityKey(types.a(id), NONE)
        TypeTable.Kind.FUN -> "fun"
        else -> null
    }

    private fun identityKey(identity: Int, constructor: Int): String? {
        val ids = types.identities
        return when {
            ids.isDeclared(identity) -> "decl:" + ids.hash(identity)!!.hex
            ids.isBuiltin(identity) -> "builtin:" + names.name(ids.name(identity))
            constructor != NONE -> "name:" + names.name(constructor)
            else -> null
        }
    }

    /**
     * [callee] applied to [arguments] — with [receiver] as its `it` when it is a
     * method. Fields the callee asks for and the call does not give make a
     * partial application.
     */
    private fun apply(callee: Int, arguments: ParsedExpr, env: Env, receiver: Int): Int {
        val isFn = t.kindOf(callee) == Terms.FUN
        val param = if (isFn) t.find(t.a(callee)).takeIf { t.kindOf(it) == Terms.RECORD } ?: NONE else NONE
        var arg = infer(arguments, env, param)
        // A method need not take its receiver (`is_red: {} -> Bool`): `it` is passed
        // only where the method's parameters ask for it.
        val takesIt = receiver != NONE && (param == NONE || run {
            val s = t.scratch(); val from = s.size
            val tail = t.fields(param, s)
            val has = lookup(s, from, s.size, names.intern("it")) != NONE
            s.size = from
            has || tail != NONE
        })
        if (takesIt) {
            val given = t.find(arg)
            if (t.kindOf(given) != Terms.RECORD) throw Unsupported("a method call whose arguments are not a record")
            val s = t.scratch()
            val from = s.size
            val tail = t.fields(given, s)
            s.push(names.intern("it")); s.push(receiver)
            arg = t.record(Identities.ANONYMOUS, s, from, tail)
        }
        val argRecord = t.find(arg).takeIf { t.kindOf(it) == Terms.RECORD } ?: NONE
        if (isFn && param != NONE && argRecord != NONE) {
            val s = t.scratch()
            val eFrom = s.size
            val row = t.fields(param, s)
            val pFrom = s.size
            t.fields(argRecord, s)
            val pTo = s.size
            var extra = false
            for (i in pFrom until pTo step 2) if (lookup(s, eFrom, pFrom, s.data[i]) == NONE) extra = true
            val missingFrom = s.size
            for (i in eFrom until pFrom step 2) if (lookup(s, pFrom, pTo, s.data[i]) == NONE) { s.push(s.data[i]); s.push(s.data[i + 1]) }
            if (extra && row == NONE) {
                val extras = (pFrom until pTo step 2).filter { lookup(s, eFrom, pFrom, s.data[it]) == NONE }.map { names.name(s.data[it]) }
                s.size = eFrom
                throw UnifyError("Extra field(s) ${extras.sorted()}")
            }
            if (s.size > missingFrom) {
                // Partial application: what is given is checked, what is missing is asked for.
                for (i in pFrom until pTo step 2) lookup(s, eFrom, pFrom, s.data[i]).let { if (it != NONE) t.unify(s.data[i + 1], it) }
                val missing = t.record(Identities.ANONYMOUS, s, missingFrom, row)
                s.size = eFrom
                return t.function(missing, t.b(callee), t.c(callee))
            }
            s.size = eFrom
        }
        val result = t.fresh()
        val effects = t.fresh()
        t.unify(callee, t.function(arg, result, effects))
        include(effects)
        abilities.solve()
        return result
    }

    /**
     * What a call performs — row [r] — added to the enclosing function's row. Not
     * equated with it: a callee's closed row must not close its caller's. An open
     * tail (a callback's effects, still unknown) is the caller's to perform too.
     */
    private fun include(r: Int) {
        if (ambient == NONE) return
        val s = t.scratch()
        val from = s.size
        val tail = t.effects(r, s)
        val n = s.size - from
        if (n > 0) t.unify(ambient, t.row(s, from, n, 0, t.fresh())) else s.size = from
        if (tail != NONE) joinTail(tail, ambient)
    }

    /**
     * Unknown effects — open tail [tail] — made the enclosing row's to perform:
     * the row CONTAINS them, so they become its open tail (`<E... | tail>`), not
     * the whole row. Equating them with the whole row would read a callback's
     * `<...>` that the function's own `<Async, ...>` shares as "the tail is Async
     * and the tail" — an infinite type. A closed row has no room: what [tail]
     * stands for is then what that row has.
     */
    private fun joinTail(tail: Int, into: Int) {
        val s = t.scratch()
        val from = s.size
        val intoTail = t.effects(into, s)
        s.size = from
        val x = t.find(tail)
        if (x == t.find(into) || (intoTail != NONE && x == t.find(intoTail))) return
        if (intoTail == NONE) t.unify(x, into) else t.unify(intoTail, x)
    }

    /**
     * `perform P in body`: the body typed in a row of its own; each handler's
     * performer binds the associated types of the effect it handles — through
     * that effect's entry in the body's row — checks its parameters, and, when
     * it ends the region with a value of its own (`abort`), is what the whole
     * expression is. What the body performs that no handler here takes is the
     * enclosing function's to perform.
     */
    private fun perform(e: ParsedPerform, env: Env): Int {
        val outer = ambient
        val bodyRow = t.fresh()
        ambient = bodyRow
        val body = try { infer(e.body, env) } finally { ambient = outer }
        var result = body
        val handled = HashSet<String>()
        val s = t.scratch()
        for (h in e.handlers) {
            val name = h.performer.localName
            val info = context.getPerformerTypeInfosByName(name).firstOrNull()
            if (info == null) {
                // A performer of an effect with no associated types, taking no
                // parameters, has no type info: it handles its effect and the region
                // is its body's value, as in the current core.
                val effect = performerToEffect[name] ?: throw Unsupported("a performer '$name' not in scope")
                handled += effect.substringAfterLast("::")
                h.params?.let { infer(it, env) }
                continue
            }
            val effectName = info.effectName.substringAfterLast("::")
            handled += effectName
            // One numbering for the performer's associated types, suspension and fields.
            val vars = HashMap<Any, Int>()
            val assocId = old.toTable(info.associatedTypes, vars)
            val suspId = info.suspensionType?.let { old.toTable(it, vars) } ?: NONE
            val fieldsId = info.performerFields?.let { old.toTable(it, vars) } ?: NONE
            val gens = IntArray(vars.size) { NONE }
            val assoc = t.find(t.load(assocId, gens))
            // The handled effect's associated types are the performer's.
            val from = s.size
            t.effects(bodyRow, s)
            val entry = (from until s.size).map { t.find(s.data[it]) }.firstOrNull { effectNameOf(it) == effectName }
            s.size = from
            if (entry != null && t.kindOf(assoc) == Terms.RECORD) {
                val af = s.size
                t.fields(assoc, s)
                for (i in 0 until t.poolSize(entry) step 2) {
                    val want = names.name(t.pool(entry, i)).removePrefix("'")
                    for (j in af until s.size step 2) if (names.name(s.data[j]).removePrefix("'") == want) t.unify(t.pool(entry, i + 1), s.data[j + 1])
                }
                s.size = af
            }
            h.params?.let { p ->
                if (fieldsId == NONE) throw Unsupported("parameters to a performer that takes none")
                val fields = t.load(fieldsId, gens)
                t.unify(infer(p, env, fields), fields)
            }
            if (suspId != NONE) {
                val susp = t.load(suspId, gens)
                t.unify(result, susp)
                result = susp
            }
        }
        // What no handler here takes flows out.
        if (outer != NONE) {
            val from = s.size
            val tail = t.effects(bodyRow, s)
            var w = from
            for (i in from until s.size) if (effectNameOf(t.find(s.data[i])) !in handled) s.data[w++] = s.data[i]
            s.size = w
            val n = w - from
            if (n > 0) t.unify(outer, t.row(s, from, n, 0, t.fresh())) else s.size = from
            if (tail != NONE) joinTail(tail, outer)
        }
        abilities.solve()
        return result
    }

    private fun effectNameOf(entry: Int): String = names.name(types.identities.name(t.a(entry))).substringAfterLast("::")

    private fun match(e: ParsedMatch, env: Env, expected: Int): Int {
        val scrutinee = infer(e.scrutinee, env)
        val result = if (expected != NONE) expected else t.fresh()
        for (case in e.cases) {
            var bound = env
            for (pattern in case.patterns) {
                val bindings = LinkedHashMap<String, Scheme>()
                pattern(pattern, scrutinee, bindings)
                bound = bound.with(bindings)
            }
            case.guard?.let { t.unify(infer(it, bound), bool()) }
            for (g in case.ifLetBindings) {
                val bindings = LinkedHashMap<String, Scheme>()
                pattern(g.pattern, infer(g.expr, bound), bindings)
                bound = bound.with(bindings)
            }
            t.unify(result, infer(case.body, bound, expected))
        }
        return result
    }

    private fun pattern(p: ParsedPattern, ty: Int, bindings: MutableMap<String, Scheme>) {
        when (p) {
            is ParsedWildcardPattern -> {}
            is ParsedVariablePattern -> bindings[p.name] = Scheme.local(ty)
            is ParsedLiteralPattern -> t.unify(ty, when (p.value) {
                is ParsedLiteralValue.IntValue -> t.prim(TypeTable.Prim.INT)
                is ParsedLiteralValue.FloatValue -> t.prim(TypeTable.Prim.FLOAT)
                is ParsedLiteralValue.StringValue -> t.prim(TypeTable.Prim.STR)
                is ParsedLiteralValue.BoolValue -> bool()
                is ParsedLiteralValue.NatValue -> t.instantiateSettled(nat)
            })
            is ParsedRecordPattern -> {
                val fieldTerms = p.entries.map { names.intern(it.name) to t.fresh() }
                val s = t.scratch()
                val from = s.size
                for ((k, v) in fieldTerms) { s.push(k); s.push(v) }
                t.unify(ty, t.record(Identities.ANONYMOUS, s, from, if (p.isOpen) t.fresh() else NONE))
                for ((entry, ft) in p.entries.zip(fieldTerms)) {
                    pattern(entry.pattern ?: ParsedVariablePattern(entry.name, entry.loc), ft.second, bindings)
                }
            }
            is ParsedConstructorPattern -> {
                if (!declaredOnce(p.constructor)) {
                    val payload = if (p.payload != null) t.fresh() else NONE
                    t.unify(ty, openVariant(p.constructor, payload))
                    if (p.payload != null) pattern(p.payload!!, payload, bindings)
                    return
                }
                val (variant, payload) = declaredVariantFor(p.constructor)
                t.unify(ty, variant)
                when {
                    p.payload == null -> {}
                    payload == NONE -> throw UnifyError("Constructor '${p.constructor}' carries no payload")
                    else -> pattern(p.payload!!, payload, bindings)
                }
            }
            is ParsedSeqPattern -> {
                val elem = t.fresh()
                t.unify(ty, seqOf(elem))
                for (el in p.elements) pattern(el, elem, bindings)
                p.restPattern?.let { bindings[it] = Scheme.local(seqOf(elem)) }
            }
            is ParsedStringInterpPattern -> {
                val str = t.prim(TypeTable.Prim.STR)
                t.unify(ty, str)
                for (part in p.parts) if (part is ParsedStringPatternPart.Capture) bindings[part.variableName] = Scheme.local(str)
            }
            is ParsedNewtypePattern -> {
                val nt = newtypeNamed(p.typeName)
                t.unify(ty, nt)
                pattern(p.inner, t.b(t.find(nt)), bindings)
            }
            else -> throw Unsupported("a ${p::class.simpleName}")
        }
    }

    /** Newtype [name] as its declaration declares it, its parameters fresh variables. */
    private fun newtypeNamed(name: String): Int {
        val decl = registry.typeDeclarations[name] ?: throw Unsupported("a newtype '$name' not declared")
        if (decl.definition !is ParsedNewtypeDef) throw Unsupported("'$name' is not a newtype")
        val named: ParsedTypeAnnotation = if (decl.typeParams.isEmpty()) ParsedNamedType(decl.name, decl.loc)
            else ParsedTypeApp(decl.name, decl.typeParams.map { ParsedNamedType(it, decl.loc) }, decl.loc)
        val declared = TypeAnnotationConverter.convertWith(named, TypeAnnotationConverter.registryConfig(registry))
        val ty = t.instantiateSettled(old.toTable(declared))
        val nt = if (t.kindOf(t.find(ty)) == Terms.APP) expandNominal(t.find(ty)) else ty
        if (nt == NONE || t.kindOf(t.find(nt)) != Terms.NEWTYPE) throw Unsupported("newtype '$name' as ${t.show(ty)}")
        return t.find(nt)
    }

    private fun doBlock(e: ParsedDo, env: Env, expected: Int): Int {
        var scope = env
        for (st in e.statements) when (st) {
            is ParsedStatement.Let -> {
                val letObligations = abilities.obligations.size
                val annotated = st.typeAnnotation?.let { t.deeper { convertAnnotation(it) } } ?: NONE
                val ty = t.deeper {
                    val inferred = infer(st.value, scope, annotated)
                    if (annotated != NONE) { checkAgainst(inferred, annotated); annotated } else inferred
                }
                val name = (st.pattern as? ParsedVariablePattern)?.name
                if (name != null) {
                    // As the current core: a function value generalises — unless it
                    // captures an outer local, whose type is not this let's to quantify.
                    abilities.solve()
                    if (generalizes(st.value, ty) && !capturesLocal(st.value, scope)) {
                        t.generalize(ty)
                        val constrained = (letObligations until abilities.obligations.size).any { i ->
                            abilities.obligations[i].let { o -> !o.resolved && o.args.any { t.mentionsGeneric(it) } }
                        }
                        scope = scope.with(mapOf(name to
                            if (constrained) Scheme.settled(settleWithConstraints(ty, letObligations)) else Scheme.local(ty)))
                    } else scope = scope.with(mapOf(name to Scheme.local(ty)))
                } else {
                    // A destructuring let binds monomorphically, each name its part.
                    val bindings = LinkedHashMap<String, Scheme>()
                    pattern(st.pattern, ty, bindings)
                    scope = scope.with(bindings)
                }
            }
            is ParsedStatement.Expr -> infer(st.expr, scope)
            else -> throw Unsupported("a ${st::class.simpleName} statement")
        }
        return infer(e.result, scope, expected)
    }

    private fun binary(e: ParsedBinaryOp, env: Env): Int {
        val op = e.op.resolved ?: throw Unsupported("an unknown operator '${e.op.symbol}'")
        val l = t.find(infer(e.left, env))
        val r = t.find(infer(e.right, env))
        val lp = if (t.kindOf(l) == Terms.PRIM) t.a(l) else NONE
        val rp = if (t.kindOf(r) == Terms.PRIM) t.a(r) else NONE
        return when (op.ability) {
            OperatorMapping.OpAbility.NumAdd, OperatorMapping.OpAbility.NumSub, OperatorMapping.OpAbility.NumMul,
            OperatorMapping.OpAbility.NumDiv, OperatorMapping.OpAbility.NumMod -> {
                // Two equal primitives need no lookup: their impl is the identity.
                if (lp != NONE && lp == rp && (lp != TypeTable.Prim.STR.ordinal || op.ability == OperatorMapping.OpAbility.NumAdd)) l
                else operation(op.ability.name, op.method, l, r)
            }
            OperatorMapping.OpAbility.Eq, OperatorMapping.OpAbility.Ord -> {
                if (lp != NONE && lp == rp) bool()
                else operation(op.ability.name, op.method, l, r)
            }
            OperatorMapping.OpAbility.LogicalAnd, OperatorMapping.OpAbility.LogicalOr -> {
                t.unify(l, bool()); t.unify(r, bool()); bool()
            }
        }
    }

    /**
     * Ability [abilityName]'s operation [method] applied to `{ it = left, r = right }`
     * — every binary operator's shape — with an obligation for the ability; its
     * associated types come back through the impl that resolves it.
     */
    private fun operation(abilityName: String, method: String, left: Int, right: Int): Int {
        val a = abilities.ability(abilityName) ?: throw Unsupported("the ability $abilityName not in scope")
        val fn = instantiateOp(a, method)
        val s = t.scratch()
        val from = s.size
        s.push(names.intern("it")); s.push(left)
        s.push(names.intern("r")); s.push(right)
        t.unify(t.a(fn), t.record(Identities.ANONYMOUS, s, from, NONE))
        abilities.solve()
        return t.b(fn)
    }

    /** [a]'s operation [method], its parameters and associated types fresh, with the obligation it brings. */
    private fun instantiateOp(a: Abilities.Ability, method: String, params: IntArray? = null): Int {
        val opType = a.ops[method] ?: throw Unsupported("${a.name} has no operation $method")
        val k = a.params.size
        val m = a.assoc.size
        val gens = IntArray(maxOf(k + m, t.genericsOf(opType))) { NONE }
        for (i in 0 until k + m) gens[i] = t.fresh()
        val fn = t.find(t.load(opType, gens))
        params?.let { System.arraycopy(gens, 0, it, 0, k) }
        abilities.require(a, gens.copyOfRange(0, k), gens.copyOfRange(k, k + m))
        return fn
    }

    private fun variant(e: ParsedVariantConstruct, env: Env): Int {
        if (!declaredOnce(e.constructor)) {
            val payload = e.value?.let { infer(it, env) } ?: NONE
            return openVariant(e.constructor, payload)
        }
        val (variant, payload) = declaredVariantFor(e.constructor)
        val value = e.value
        when {
            value == null && payload == NONE -> {}
            value != null && payload != NONE -> t.unify(infer(value, env, payload), payload)
            else -> throw UnifyError("Constructor '${e.constructor}' payload mismatch")
        }
        return variant
    }

    /** Whether exactly one type in scope declares [constructor]. */
    private fun declaredOnce(constructor: String): Boolean =
        registry.variantConstructorIndex[constructor]?.size == 1

    /**
     * A constructor no type in scope declares, or several do: the variant "this
     * constructor, with this payload, and whatever else" — open, so branches
     * merge (`MathError` here, `NetworkError` there) and a declared type it meets
     * fixes the rest. The current core reaches the same through a has-constructor
     * constraint and a fixpoint; here it is one row.
     */
    private fun openVariant(constructor: String, payload: Int): Int {
        val s = t.scratch()
        val from = s.size
        s.push(names.intern(constructor)); s.push(payload)
        // Its row is this core's, like a field read's: closed when the binding is
        // finished, unless something it met keeps it open.
        val row = t.fresh().also { generatedVariantRows.add(it); t.markClosable(it) }
        return t.variant(Identities.ANONYMOUS, s, from, 0, row)
    }

    /**
     * The declared type [constructor] belongs to — as values of it are typed, by
     * name (`Shape`) — and that constructor's payload ([NONE] when it has none).
     */
    private fun declaredVariantFor(constructor: String): Pair<Int, Int> {
        val decl = registry.variantConstructorIndex[constructor]?.singleOrNull()?.first
            ?: throw Unsupported("a constructor '$constructor' not declared exactly once")
        // The type as an annotation naming it would: applied to its own parameters,
        // which become fresh variables here.
        val named: ParsedTypeAnnotation = if (decl.typeParams.isEmpty()) ParsedNamedType(decl.name, decl.loc)
            else ParsedTypeApp(decl.name, decl.typeParams.map { ParsedNamedType(it, decl.loc) }, decl.loc)
        val declared = TypeAnnotationConverter.convertWith(named, TypeAnnotationConverter.registryConfig(registry))
        val (type, body) = when (declared) {
            is MezzeType.TypeApplication -> {
                val app = t.instantiateSettled(old.toTable(declared))
                app to expandNominal(app)
            }
            // Declared as its structure (a builtin such as `| False True |`): it is its own body.
            is MezzeType.VariantType -> t.instantiateSettled(old.toTable(declared)).let { it to it }
            else -> throw Unsupported("a variant declared as ${Canonical.of(declared)}")
        }
        if (body == NONE || t.kindOf(t.find(body)) != Terms.VARIANT) throw Unsupported("a variant that does not expand: ${decl.name}")
        val s = t.scratch()
        val from = s.size
        t.constructors(body, s)
        val payload = lookup(s, from, s.size, names.intern(constructor))
        s.size = from
        return type to payload
    }

    /**
     * Declared type [app] as what it declares, its arguments in place of its
     * parameters — or [NONE] when it declares nothing structural. Each
     * declaration is expanded by the current core once, settled with its
     * parameters as generics 0..n-1, and loaded with the arguments after that.
     */
    private fun expandNominal(app: Int): Int {
        val identity = t.a(app)
        val constructor = t.b(app)
        val arity = t.poolSize(app)
        val key = (identity.toLong() shl 32) or ((constructor.toLong() and 0xffffff) shl 8) or arity.toLong()
        val body = expansions.getOrPut(key) {
            val params = List(arity) { TypeVar.fresh() }
            val m = MezzeType.TypeApplication(names.name(constructor), params.map { MezzeType.VarType(it) }, old.typeIdentity(identity))
            val expanded: MezzeType? = when (val r = com.mezze.language.typechecker.solving.expandTypeApplication(m, registry)) {
                // A builtin with constructors (List's Nil / Cons) has no declaration to
                // expand; the current core gives it its variant shape.
                com.mezze.language.typechecker.solving.TypeExpansionResult.NotFound ->
                    com.mezze.language.typechecker.solving.expandTypeApplicationToVariant(m, registry)
                is com.mezze.language.typechecker.solving.TypeExpansionResult.Record -> r.recordType
                is com.mezze.language.typechecker.solving.TypeExpansionResult.Variant -> r.variantType
                // One form for a newtype: a name for one is the newtype itself, so an
                // annotation's `Nat` and a literal's `Nat` meet as the same kind of term.
                // The expansion gives a newtype as a one-constructor variant whose
                // payload is `{ val: T }` (how its constructor is written); the newtype
                // wraps the `T`.
                is com.mezze.language.typechecker.solving.TypeExpansionResult.Newtype -> {
                    // The variant form's payload is the wrapped type when that is a
                    // record, else `{ val: T }` around it (`expandTypeApplicationToVariant`).
                    val def = registry.typeDeclarations[names.name(constructor)]?.definition as? ParsedNewtypeDef
                    val payload = r.payloadType as? MezzeType.RecordType
                        ?: throw Unsupported("a newtype whose payload is not a record: ${r.payloadType}")
                    val wrapped = if (def?.wrappedType is ParsedRecordType) payload
                        else payload.fields["val"] ?: throw Unsupported("a newtype whose payload has no val: $payload")
                    MezzeType.NewtypeType(names.name(constructor), r.constructorName, wrapped, old.typeIdentity(identity))
                }
            }
            if (expanded == null) NONE
            else old.toTable(expanded, params.withIndex().associateTo(HashMap<Any, Int>()) { it.value to it.index })
        }
        if (body == NONE) return NONE
        val generics = IntArray(maxOf(arity, t.genericsOf(body))) { NONE }
        for (i in 0 until arity) generics[i] = t.pool(app, i)
        val loaded = t.find(t.load(body, generics))
        if (t.kindOf(loaded) != Terms.NEWTYPE || arity == 0) return loaded
        // A newtype keeps the arguments it was applied to: a phantom parameter
        // appears in them and nowhere in what it wraps.
        val s = t.scratch()
        val from = s.size
        for (i in 0 until arity) s.push(t.pool(app, i))
        return t.newtype(t.a(loaded), t.pool(loaded, 0), t.c(loaded), t.b(loaded), s, from)
    }

    private fun seqOf(elem: Int): Int {
        val s = t.scratch()
        val from = s.size
        s.push(elem)
        return t.app(SEQ_IDENTITY, SEQ, s, from)
    }

    private fun bool(): Int = t.instantiateSettled(BOOL)

    /** `Nat`: the stdlib's newtype over Int, by its declaration — as the current core reads it. */
    private val nat: Int by lazy {
        val decl = registry.typeDeclarations["Nat"]
        val def = decl?.definition as? ParsedNewtypeDef
        val hash = decl?.contentHash
        old.toTable(
            if (def != null) MezzeType.NewtypeType("Nat", def.constructor, MezzeType.IntType,
                if (hash != null) com.mezze.language.ast.TypeIdentity.Declared(hash, "Nat") else com.mezze.language.ast.TypeIdentity.Anonymous)
            // As the current core does where no stdlib is loaded (some tests): Nat by name.
            else MezzeType.NewtypeType("Nat", "Nat", MezzeType.IntType)
        )
    }

    /**
     * Each `__native_*` intrinsic's type, read off the `pub let` that wraps it —
     * the current core's own reading (see `collectNativeDeclaredTypes`). Only a
     * native-capable module may name one.
     */
    private var natives: Map<String, Int> = emptyMap()
    private var nativeCapable = false

    fun beginModule(module: ParsedModule, path: String?) {
        nativeCapable = path != null && com.mezze.language.ast.ModulePathConventions.isNativeCapable(path)
        if (!nativeCapable) { natives = emptyMap(); return }
        val annotations = HashMap<ParsedLetDecl, MezzeType>()
        for (d in module.decls) if (d is ParsedLetDecl) d.typeAnnotation?.let {
            annotations[d] = TypeAnnotationConverter.convertWith(it, annotationConfig)
        }
        val out = HashMap<String, MezzeType>()
        com.mezze.language.typechecker.constraints.collectNativeDeclaredTypes(module.decls, annotations, out)
        natives = out.mapValues { (_, type) -> requireValueOnly(type); old.toTable(type) }
    }

    private fun convertAnnotation(a: ParsedTypeAnnotation): Int = t.instantiateSettled(annotationId(a))

    /** [a] as a settled type; one conversion per annotation. */
    private fun annotationId(a: ParsedTypeAnnotation): Int = annotations.getOrPut(a) {
        val m = TypeAnnotationConverter.convertWith(a, annotationConfig)
        requireValueOnly(m)
        old.toTable(m)
    }

    private val annotations = java.util.IdentityHashMap<ParsedTypeAnnotation, Int>()

    /** A growable list of ints. */
    class IntList {
        private var data = IntArray(16)
        var size = 0
            private set
        fun add(v: Int) {
            if (size == data.size) data = data.copyOf(size * 2)
            data[size++] = v
        }
        operator fun get(i: Int) = data[i]
        fun pop(): Int = data[--size]
        fun clear() { size = 0 }
    }

    companion object {
        /** Each thread's free arenas, reused module after module. */
        private val ARENAS = ThreadLocal.withInitial { ArrayDeque<Terms>() }

        private val BOOL: Int by lazy { Front.old.toTable(PrimitiveTypes.BOOL_TYPE) }
        private val SEQ: Int by lazy { Front.names.intern(BuiltinTypes.SEQ) }
        private val SEQ_IDENTITY: Int by lazy { Front.old.identityId(BuiltinTypes.seqApp(MezzeType.IntType).identity) }
    }
}
