package com.mezze.language.typechecker.core

import com.mezze.language.ast.MezzeType
import com.mezze.language.ast.MezzeType.*
import com.mezze.language.parsedast.*
import com.mezze.language.parsedast.diagnostics.ErrorCode
import com.mezze.language.parsedast.diagnostics.FixHint
import com.mezze.language.parsedast.diagnostics.Label
import com.mezze.language.typechecker.TypeCheckError
import com.mezze.language.typechecker.util.StringDistance

/**
 * What a type that nothing can satisfy was written as, found where it was written: a tag no type declares that is
 * one or two letters from one that is (`Truen`), a method no type has that is as near one that does (`b.aera {}`),
 * a lowercase type name read as a type variable (`{ x: int }`). Each is the real cause of a fault reported far
 * from it — a type variable nothing determines, a structural requirement no caller meets — and is reported as that.
 */
internal class Blame(private val input: CoreInput) {
    constructor(c: Checker) : this(c.input)

    private val registry get() = input.registry
    private val context get() = input.context

    /** Methods called on values in the module, by name, each call's `value.method`, in the order written. */
    private val methodCalls: Map<String, List<ParsedMemberAccess>> by lazy {
        val out = LinkedHashMap<String, MutableList<ParsedMemberAccess>>()
        walk { e -> if (e is ParsedFunctionCall) (e.function as? ParsedMemberAccess)?.let { out.getOrPut(it.member) { ArrayList() } += it } }
        out
    }

    /** Tags the module writes that no declaration has, by name, where each is first written. */
    private val tags: Map<String, Loc> by lazy {
        val out = LinkedHashMap<String, Loc>()
        walk { e -> if (e is ParsedVariantConstruct && registry.variantConstructorIndex[e.constructor] == null) e.loc?.let { out.putIfAbsent(e.constructor, it) } }
        out
    }

    /** [visit] each expression of the module's `let`s, outermost first. */
    private fun walk(visit: (ParsedExpr) -> Unit) {
        fun go(e: ParsedExpr) { visit(e); e.forEachChild(::go) }
        for (d in input.module.decls) if (d is ParsedLetDecl) go(d.value)
    }

    /**
     * The misspelling written within [span] — a tag nothing declares, a method nothing has, a lowercase type name — when
     * exactly one is: the real cause of a fault reported over the expression that holds it.
     */
    fun within(span: Loc?): TypeCheckError? {
        if (span == null) return null
        fun inside(l: Loc?) = l != null && (l.startLine > span.startLine || (l.startLine == span.startLine && l.startCol >= span.startCol)) &&
            (l.endLine < span.endLine || (l.endLine == span.endLine && l.endCol <= span.endCol))
        val found = ArrayList<TypeCheckError>()
        for ((k, at) in tags) if (inside(at)) tagFault(k)?.let { found += it }
        for ((k, calls) in methodCalls) if (calls.any { inside(it.loc) }) methodFault(k)?.takeIf { inside(it.loc) }?.let { found += it }
        return found.singleOrNull()
    }

    /**
     * How near two names must be to be the same name misspelled: one edit (two letters swapped count as one) for names of
     * four letters or fewer, two beyond; a name of two letters only by a letter added to it (`idd` for `id`).
     */
    internal fun near(a: String, b: String): Boolean = Companion.near(a, b)

    /** Every name one edit from [name]: what an inherent method under a nearby spelling would be looked up as. */
    private fun edits(name: String): Sequence<String> = sequence {
        val letters = "abcdefghijklmnopqrstuvwxyz_"
        for (i in name.indices) yield(name.removeRange(i, i + 1))
        for (i in 0 until name.length - 1) yield(name.substring(0, i) + name[i + 1] + name[i] + name.substring(i + 2))
        for (i in name.indices) for (ch in letters) if (ch != name[i]) yield(name.substring(0, i) + ch + name.substring(i + 1))
        for (i in 0..name.length) for (ch in letters) yield(name.substring(0, i) + ch + name.substring(i))
    }

    /** The method a value may have under a spelling near [name] — an ability's operation, or an inherent method — when [name] is none. */
    fun nearMethod(name: String): String? {
        val ops = registry.allAbilityDecls.flatMap { a -> a.operations.map { it.name } }.toSet()
        if (name in ops || context.findAnonymousMethodsByName(name).isNotEmpty()) return null
        ops.filter { near(name, it) }.minByOrNull { distance(name, it) }?.let { return it }
        if (name.length < 3) return null
        return edits(name).distinct().firstOrNull { it.length >= 3 && context.findAnonymousMethodsByName(it).isNotEmpty() }
    }

    /** The declared constructor a tag [name] that nothing declares is a misspelling of, if one is. */
    fun nearConstructor(name: String): String? {
        if (registry.variantConstructorIndex[name] != null) return null
        return registry.variantConstructorIndex.keys.filter { near(name, it) }.minByOrNull { distance(name, it) }
    }

    /** The type a lowercase name written where a type goes is a misspelling of: `int` for `Int`, `string` for `Str`. */
    fun typeFor(variable: String): String? {
        val n = variable.removePrefix("'")
        LOWERCASE[n]?.let { return it }
        return registry.typeDeclarations.keys.firstOrNull { it.length > 1 && it.equals(n, ignoreCase = true) }
    }

    /** Where a lambda's parameter is typed with the bare name [variable], read as a type variable. */
    private fun writtenAsType(variable: String): Loc? {
        val n = variable.removePrefix("'")
        var found: Loc? = null
        fun walk(e: ParsedExpr) {
            if (found != null) return
            if (e is ParsedLambda) (e.params as? ParsedLambdaParams.Typed)?.fields?.forEach { f ->
                if (found == null) found = typeLoc(f.type, n)
            }
            e.forEachChild(::walk)
        }
        for (d in input.module.decls) if (d is ParsedLetDecl) {
            d.typeAnnotation?.let { a -> typeLoc(a, n)?.let { return it } }
            walk(d.value)
        }
        return found
    }

    private fun typeLoc(t: ParsedTypeAnnotation, n: String): Loc? {
        var found: Loc? = null
        // Written bare (`int`): `'int` is a type variable the program meant as one.
        t.anyDeep { x -> ((x as? ParsedNamedType)?.takeIf { it.name == n })?.let { found = it.loc; true } ?: false }
        return found
    }

    /**
     * The real cause behind an ability needed at [shown], a type nothing determines, or null when none is found: a tag
     * nothing declares, a method nothing has, a lowercase type name. Reported where it is written, as what it is.
     */
    fun cause(shown: MezzeType, ability: String): TypeCheckError? {
        val seen = java.util.IdentityHashMap<MezzeType, Boolean>()
        var result: TypeCheckError? = null
        fun visit(t: MezzeType) {
            if (result != null || seen.put(t, true) != null) return
            when (t) {
                is VariantType -> {
                    for (k in t.constructors.keys) tagFault(k)?.let { result = it; return }
                    t.constructors.values.forEach { it?.let(::visit) }
                }
                is RecordType -> {
                    for ((k, v) in t.fields) if (v is FunctionType) methodFault(k)?.let { result = it; return }
                    t.fields.values.forEach(::visit)
                }
                is VarType -> lowercaseFault(t.variable.name)?.let { result = it }
                is FunctionType -> { visit(t.paramType); visit(t.returnType) }
                is TypeApplication -> t.args.forEach(::visit)
                else -> {}
            }
        }
        visit(shown)
        return result
    }

    /** A tag [name] nothing declares, near one something does: the misspelled constructor, at where it is written. */
    fun tagFault(name: String): TypeCheckError? {
        val at = tags[name] ?: return null
        val meant = nearConstructor(name) ?: return null
        return TypeCheckError(
            "`$name` is not a constructor any type here declares — did you mean `$meant`?", at,
            code = ErrorCode.V0704_UNKNOWN_CONSTRUCTOR,
            hints = listOf("a tag no type declares is a value of its own (a structural variant), so a misspelled constructor is not caught where it is written"),
            fixHints = listOf(FixHint.Suggestion(at, meant, "use the declared constructor")),
            labels = listOf(Label.primary(at, "no type declares `$name`")),
        )
    }

    /** A method [name] no type has, near one some type does: the misspelled method, at its first call. */
    fun methodFault(name: String, receiver: String? = null): TypeCheckError? {
        val access = methodCalls[name]?.firstOrNull() ?: return null
        val meant = nearMethod(name) ?: return null
        val recv = access.receiver as? ParsedIdentifier
        val fix = recv?.takeIf { it.qualifier == null }?.let { FixHint.Suggestion(access.loc, "${it.localName}.$meant", "call `$meant`") }
        return TypeCheckError(
            "No method `$name`${receiver?.let { " on $it" } ?: ""} — did you mean `$meant`?", access.loc,
            code = ErrorCode.T0206_METHOD_NOT_FOUND,
            hints = listOf("a method no type has is read as a requirement on the value (any record with a `$name` field), so the misspelling is reported where the value is passed"),
            fixHints = listOfNotNull(fix),
            labels = listOf(Label.primary(access.loc, "no type has a method `$name`")),
        )
    }

    /** A type written as the lowercase name [variable], read as a type variable, where a type of that name is meant. */
    fun lowercaseFault(variable: String): TypeCheckError? {
        val meant = typeFor(variable) ?: return null
        val at = writtenAsType(variable) ?: return null
        val n = variable.removePrefix("'")
        return TypeCheckError(
            "`$n` is not a type — did you mean `$meant`?", at,
            code = ErrorCode.T0201_TYPE_MISMATCH,
            hints = listOf("a lowercase name where a type goes is a type variable (any type at all, as `'a` is); types are capitalised: `$meant`"),
            fixHints = listOf(FixHint.Suggestion(at, meant, "write the type")),
            labels = listOf(Label.primary(at, "read as a type variable")),
        )
    }

    /**
     * Warnings for a module that checks, each a misspelling or a mistake no use of the code can get past, met where nothing
     * reports it yet: [strRight], operators of the arithmetic abilities written with a Str literal on the right, which no
     * impl of the ability takes there (`{ x } -> x * "x"` checks, as `NumMul Str 'a`, and nothing can ever call it);
     * and calls of a method no type has, under a spelling near one some type has (`x.too_dbg {}` becomes a requirement
     * that the value is a record with a `too_dbg` field).
     */
    fun lints(strRight: List<Pair<ParsedBinaryOp, String>>): List<com.mezze.language.typechecker.TypeChecker.TypeCheckWarning> {
        val out = ArrayList<com.mezze.language.typechecker.TypeChecker.TypeCheckWarning>()
        for ((op, ability) in strRight) {
            val impls = com.mezze.language.typechecker.printing.abilityImplsFor(context, registry, ability).filter { (it.targetTypeAnnotations?.size ?: 0) == 2 }
            if (impls.isEmpty()) continue
            // An impl whose right side is Str, or any type: something may take a Str there.
            if (impls.any { i -> (i.targetTypeAnnotations!!.first() as? ParsedNamedType)?.name.let { it == null || it == "Str" || it.startsWith("'") } }) continue
            val lit = op.right as? ParsedStringLit ?: continue
            val at = lit.loc ?: continue
            val sym = op.op.symbol
            // A name in quotes (`"x"`) where the name in scope is meant: the name.
            val text = (lit.parts.singleOrNull() as? ParsedStringPart.Literal)?.value
            val meant = text?.takeIf { Regex("[a-z_][A-Za-z0-9_]*").matches(it) && named(op, it) }
            out += com.mezze.language.typechecker.TypeChecker.TypeCheckWarning(
                message = "Nothing can be used with `$sym` and a Str on the right: no type's `$sym` takes Str, so no call of this code can check",
                loc = at, code = com.mezze.language.parsedast.diagnostics.WarningCode.W0305_UNSATISFIABLE_OPERATOR,
                hints = listOf(if (meant != null) "did you mean the name `$meant`, without quotes?" else "`$sym` takes numbers: write a number here, or parse the text first (`int::from_str { s = … }`)"),
                fixHints = listOfNotNull(meant?.let { FixHint.Suggestion(at, it, "use `$it`, not the text \"$it\"") }),
            )
        }
        // Methods called on a lambda's own parameter: what such a call asks of the parameter is all that is known of its type.
        val onParams = LinkedHashMap<String, ParsedMemberAccess>()
        fun walk(e: ParsedExpr, params: Set<String>) {
            var inner = params
            if (e is ParsedLambda) inner = params + when (val p = e.params) { is ParsedLambdaParams.Untyped -> p.names; is ParsedLambdaParams.Typed -> p.fields.filter { f -> (f.type as? ParsedNamedType)?.name == "'" + f.name }.map { it.name } }
            if (e is ParsedFunctionCall) (e.function as? ParsedMemberAccess)?.let { a ->
                val r = a.receiver as? ParsedIdentifier
                if (r != null && r.qualifier == null && r.localName in params) onParams.putIfAbsent(a.member, a)
            }
            e.forEachChild { walk(it, inner) }
        }
        for (d in input.module.decls) if (d is ParsedLetDecl) walk(d.value, emptySet())
        for ((name, access) in onParams) {
            if (fieldWritten(name)) continue
            val meant = nearMethod(name) ?: continue
            val recv = access.receiver as? ParsedIdentifier
            out += com.mezze.language.typechecker.TypeChecker.TypeCheckWarning(
                message = "No type has a method `$name` — did you mean `$meant`? As written, `$name` is asked of the value as a record field",
                loc = access.loc, code = com.mezze.language.parsedast.diagnostics.WarningCode.W0306_UNKNOWN_METHOD,
                hints = listOf("a method no type has is read as a requirement that the value is a record with a `$name` field holding a function"),
                fixHints = listOfNotNull(recv?.takeIf { it.qualifier == null }?.let { FixHint.Suggestion(access.loc, "${it.localName}.$meant", "call `$meant`") }),
            )
        }
        return out
    }

    /** Whether [name] is a parameter or a `let` name visible where [op] is written: some lambda or binding of the module names it. */
    private fun named(op: ParsedBinaryOp, name: String): Boolean {
        var found = false
        val at = op.loc ?: return false
        fun walk(e: ParsedExpr) {
            if (found) return
            if (e is ParsedLambda && e.loc?.let { l -> (l.startLine < at.startLine || (l.startLine == at.startLine && l.startCol <= at.startCol)) && (l.endLine > at.endLine || (l.endLine == at.endLine && l.endCol >= at.endCol)) } == true) {
                val names = when (val p = e.params) { is ParsedLambdaParams.Untyped -> p.names; is ParsedLambdaParams.Typed -> p.fields.map { it.name } }
                if (name in names) { found = true; return }
            }
            e.forEachChild(::walk)
        }
        for (d in input.module.decls) if (d is ParsedLetDecl) walk(d.value)
        return found
    }

    /** Whether some record of the module — a declared record type, a record literal, a lambda's parameters — has a field [name]. */
    private fun fieldWritten(name: String): Boolean {
        for (d in registry.typeDeclarations.values) {
            val def = d.definition
            if (def is ParsedRecordDef && def.fields.any { it.name == name }) return true
        }
        var found = false
        fun walk(e: ParsedExpr) {
            if (found) return
            if (e is ParsedRecordLit && e.entries.any { (it as? ParsedRecordEntry.Field)?.name == name }) { found = true; return }
            e.forEachChild(::walk)
        }
        for (d in input.module.decls) {
            if (d is ParsedLetDecl) { walk(d.value); if (d.typeAnnotation?.anyDeep { (it as? ParsedRecordType)?.entries?.any { e -> e.name == name } == true } == true) return true }
        }
        return found
    }

    companion object {
        /** [Blame.near]. */
        fun near(a: String, b: String): Boolean {
            if (a == b || minOf(a.length, b.length) < 2) return false
            val d = distance(a, b)
            if (minOf(a.length, b.length) == 2) return d == 1 && maxOf(a.length, b.length) == 3
            return d <= (if (minOf(a.length, b.length) <= 4) 1 else 2)
        }

        /** Edits from [a] to [b]: a letter added, dropped or changed, or two neighbours swapped, each one. */
        fun distance(a: String, b: String): Int {
            val d = Array(a.length + 1) { IntArray(b.length + 1) }
            for (i in 0..a.length) d[i][0] = i
            for (j in 0..b.length) d[0][j] = j
            for (i in 1..a.length) for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                d[i][j] = minOf(d[i - 1][j] + 1, d[i][j - 1] + 1, d[i - 1][j - 1] + cost)
                if (i > 1 && j > 1 && a[i - 1] == b[j - 2] && a[i - 2] == b[j - 1]) d[i][j] = minOf(d[i][j], d[i - 2][j - 2] + 1)
            }
            return d[a.length][b.length]
        }

        /** Type names people write lowercase, from other languages, and the Mezze type each means. */
        val LOWERCASE = mapOf(
            "int" to "Int", "integer" to "Int", "long" to "Int", "i32" to "Int", "i64" to "Int", "float" to "Float", "double" to "Float",
            "f64" to "Float", "str" to "Str", "string" to "Str", "bool" to "Bool", "boolean" to "Bool", "char" to "Char", "nat" to "Nat",
            "bytes" to "Bytes", "frac" to "Frac",
        )
    }
}
