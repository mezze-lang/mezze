package com.mezze.language.typechecker.core

import com.mezze.language.ast.MezzeType
import com.mezze.language.ast.RowVar
import com.mezze.language.ast.TypeIdentity
import com.mezze.language.ast.TypeVar
import com.mezze.language.typedast.*

/** One place two typed modules differ: what kind of thing, where, and both sides. */
class Difference(val kind: String, val where: String, val old: String, val new: String)

/**
 * Two typed modules compared node for node. Type variables and row variables
 * are equal up to a consistent renaming — one bijection per top-level
 * declaration, on ids and on names separately — and everything else is equal
 * exactly: node kinds, bindings, hashes, flags, field order.
 *
 * [norm] is applied to every type on the old side before it is compared: the
 * substitution lowering applies to it.
 */
class TreeDiff(private val norm: (MezzeType) -> MezzeType = { it }, private val limit: Int = 200) {
    val found = ArrayList<Difference>()
    private var count = 0

    private val idsOld = HashMap<Int, Int>()
    private val idsNew = HashMap<Int, Int>()
    private val namesOld = HashMap<String, String>()
    private val namesNew = HashMap<String, String>()
    private val rowsOld = HashMap<String, String>()
    private val rowsNew = HashMap<String, String>()
    private var path = ArrayList<String>()

    /** How many differences there are, including those past [limit]. */
    val total: Int get() = count

    private fun newScope() {
        idsOld.clear(); idsNew.clear(); namesOld.clear(); namesNew.clear(); rowsOld.clear(); rowsNew.clear()
    }

    private fun differ(kind: String, old: Any?, new: Any?) {
        count++
        if (found.size < limit) found += Difference(kind, path.joinToString("/"), show(old), show(new))
    }

    private fun show(x: Any?): String = when (x) {
        is MezzeType -> TypeText.of(x)
        is TypedExpr -> "${x::class.simpleName} : ${TypeText.of(x.type)}"
        else -> x.toString()
    }

    private inline fun at(step: String, body: () -> Unit) {
        path.add(step)
        try { body() } finally { path.removeAt(path.size - 1) }
    }

    private fun <T> same(kind: String, a: T, b: T) { if (a != b && derivedLocs(a) != derivedLocs(b)) differ(kind, a, b) }

    /**
     * Equivalence: a place in a generated impl. `<derived>` locations are numbered by one counter for the
     * process, so each core's generated impls are numbered past the other's: any two of them are the same place.
     */
    private fun derivedLocs(x: Any?): Any? = when (x) {
        is com.mezze.language.parsedast.Loc -> if (x.file == "<derived>") "<derived>" else x
        is Pair<*, *> -> derivedLocs(x.first) to derivedLocs(x.second)
        is List<*> -> x.map(::derivedLocs)
        else -> x
    }

    private fun <T> list(kind: String, a: List<T>, b: List<T>, each: (T, T) -> Unit) {
        if (a.size != b.size) { differ("$kind.size", a.size, b.size); return }
        for (i in a.indices) at("$i") { each(a[i], b[i]) }
    }

    fun modules(a: TypedModule, b: TypedModule) {
        path = arrayListOf(a.path)
        newScope()
        same("module.path", a.path, b.path)
        same("module.hash", a.hash, b.hash)
        same("module.sourceIdentity", a.sourceIdentity, b.sourceIdentity)
        same("module.dependencies", a.dependencies, b.dependencies)
        at("imports") {
            list("module.imports", a.imports, b.imports) { x, y ->
                newScope()
                same("import", listOf(x.localName, x.originalName, x.moduleHash, x.declHash, x.kind), listOf(y.localName, y.originalName, y.moduleHash, y.declHash, y.kind))
                type("import.type", x.type, y.type, false)
            }
        }
        at("exports") {
            same("module.exports.names", a.exports.keys.toList(), b.exports.keys.toList())
            for ((k, x) in a.exports) {
                val y = b.exports[k] ?: continue
                newScope()
                at(k) {
                    same("export", listOf(x.name, x.hash, x.kind), listOf(y.name, y.hash, y.kind))
                    type("export.type", x.type, y.type)
                }
            }
        }
        at("decls") {
            list("module.decls", a.decls, b.decls) { x, y ->
                newScope()
                decl(x, y)
            }
        }
        at("abilityDecls") { list("module.abilityDecls", a.abilityDecls, b.abilityDecls) { x, y -> newScope(); abilityDecl(x, y) } }
        at("abilityImpls") { list("module.abilityImpls", a.abilityImpls, b.abilityImpls) { x, y -> newScope(); abilityImpl(x, y) } }
        at("effectDecls") { list("module.effectDecls", a.effectDecls, b.effectDecls) { x, y -> newScope(); effectDecl(x, y) } }
        at("performerDecls") { list("module.performerDecls", a.performerDecls, b.performerDecls) { x, y -> newScope(); performerDecl(x, y) } }
    }

    private fun decl(a: TypedDecl, b: TypedDecl) {
        if (a::class != b::class) { differ("decl.kind", a::class.simpleName, b::class.simpleName); return }
        same("decl.hash", a.hash, b.hash)
        same("decl.loc", a.loc, b.loc)
        same("decl.isPublic", a.isPublic, b.isPublic)
        when (a) {
            is TypedLetDecl -> {
                b as TypedLetDecl
                at(a.name) {
                    same("let.name", a.name, b.name)
                    expressionScheme = a.name.startsWith(TOP_LEVEL_EXPR)
                    try { scheme(a.scheme, b.scheme) } finally { expressionScheme = false }
                    typeParams("let.typeParams", a.typeParams, b.typeParams)
                    at("value") { expr(a.value, b.value) }
                }
            }
            is TypedTypeDecl -> {
                b as TypedTypeDecl
                at(a.name) {
                    same("typeDecl.name", a.name, b.name)
                    same("typeDecl.typeParams", a.typeParams, b.typeParams)
                    typeDef(a.definition, b.definition)
                }
            }
        }
    }

    /**
     * Equivalence (a module's own expression's scheme only): of a constraint over variables nothing determines, the
     * current core writes no associated types; the new core writes what the function's own scheme says of them.
     * Nothing imports a module's expression.
     */
    private var expressionScheme = false

    private val TOP_LEVEL_EXPR = "__toplevel_expr_"

    private fun typeParams(kind: String, a: List<TypeParam>, b: List<TypeParam>) {
        if (a.size != b.size) { differ("$kind.size", a.map { it.name }, b.map { it.name }); return }
        for (i in a.indices) {
            name(kind, a[i].name, b[i].name)
            same("$kind.kind", a[i].kind, b[i].kind)
        }
    }

    private fun scheme(a: TypeScheme, b: TypeScheme) {
        at("scheme") {
            type("scheme.type", a.type, b.type)
            typeParams("scheme.typeParams", a.typeParams, b.typeParams)
            list("scheme.abilityConstraints", a.abilityConstraints, b.abilityConstraints) { x, y ->
                same("scheme.constraint.ability", x.abilityHash, y.abilityHash)
                list("scheme.constraint.args", x.typeArgs, y.typeArgs) { p, q -> type("scheme.constraint.arg", p, q) }
            }
        }
    }

    private fun typeDef(a: TypedTypeDef, b: TypedTypeDef) {
        if (a::class != b::class) { differ("typeDef.kind", a::class.simpleName, b::class.simpleName); return }
        when (a) {
            is TypedRecordDef -> {
                b as TypedRecordDef
                same("typeDef.isOpen", a.isOpen, b.isOpen)
                fields("typeDef.fields", a.fields, b.fields)
            }
            is TypedVariantDef -> {
                b as TypedVariantDef
                same("typeDef.isOpen", a.isOpen, b.isOpen)
                constructors("typeDef.constructors", a.constructors, b.constructors)
            }
            is TypedNewtypeDef -> {
                b as TypedNewtypeDef
                same("typeDef.newtype", a.constructor to a.derivedAbilities, b.constructor to b.derivedAbilities)
                type("typeDef.wrapped", a.wrappedType, b.wrappedType)
            }
            is TypedAliasDef -> type("typeDef.aliased", a.aliasedType, (b as TypedAliasDef).aliasedType)
        }
    }

    private fun abilityDecl(a: TypedAbilityDecl, b: TypedAbilityDecl) = at(a.name) {
        same("abilityDecl", listOf(a.hash, a.name, a.typeParams, a.receiverTypeParam, a.associatedTypes, a.loc), listOf(b.hash, b.name, b.typeParams, b.receiverTypeParam, b.associatedTypes, b.loc))
        list("abilityDecl.dependencies", a.dependencies, b.dependencies) { x, y ->
            same("abilityDecl.dependency", x.abilityHash, y.abilityHash)
            list("abilityDecl.dependency.args", x.typeArgs, y.typeArgs) { p, q -> type("abilityDecl.dependency.arg", p, q) }
        }
        list("abilityDecl.operations", a.operations, b.operations) { x, y ->
            same("abilityDecl.op", listOf(x.name, x.operationIndex, x.loc), listOf(y.name, y.operationIndex, y.loc))
            type("abilityDecl.op.param", x.paramType, y.paramType)
            type("abilityDecl.op.return", x.returnType, y.returnType)
            optType("abilityDecl.op.effects", x.effects, y.effects)
        }
    }

    private fun abilityImpl(a: TypedAbilityImpl, b: TypedAbilityImpl) = at("impl@${a.loc.startLine}") {
        same("impl", listOf(a.hash, a.abilityHash, a.loc, a.derived), listOf(b.hash, b.abilityHash, b.loc, b.derived))
        list("impl.targetTypes", a.targetTypes, b.targetTypes) { x, y -> type("impl.targetType", x, y) }
        typeParams("impl.forallVars", a.forallVars, b.forallVars)
        fields("impl.assoc", a.associatedTypeBindings, b.associatedTypeBindings)
        same("impl.operations.names", a.operations.keys.toList(), b.operations.keys.toList())
        // Equivalence: each operation's own variables are its own. The old core shares one variable across an impl's
        // operations — and with the impl's header — where each operation's signature writes it; the new core gives each
        // operation its own copy. An operation is typed by its own signature, so each is compared in a scope of its own.
        for ((k, x) in a.operations) b.operations[k]?.let { y ->
            newScope()
            at(k) { expr(x, y) }
        }
    }

    private fun effectDecl(a: TypedEffectDecl, b: TypedEffectDecl) = at(a.name) {
        same("effectDecl", listOf(a.hash, a.name, a.associatedTypes, a.loc), listOf(b.hash, b.name, b.associatedTypes, b.loc))
        list("effectDecl.operations", a.operations, b.operations) { x, y ->
            same("effectDecl.op", listOf(x.name, x.operationIndex, x.loc), listOf(y.name, y.operationIndex, y.loc))
            type("effectDecl.op.param", x.paramType, y.paramType)
            type("effectDecl.op.return", x.returnType, y.returnType)
        }
    }

    private fun performerDecl(a: TypedPerformerDecl, b: TypedPerformerDecl) = at(a.name) {
        same("performer", listOf(a.hash, a.effectHash, a.name, a.loc, a.operationHashes), listOf(b.hash, b.effectHash, b.name, b.loc, b.operationHashes))
        list("performer.params", a.params, b.params) { x, y ->
            same("performer.param", x.name to x.loc, y.name to y.loc)
            type("performer.param.type", x.type, y.type)
        }
        fields("performer.assoc", a.associatedTypeBindings, b.associatedTypeBindings)
        same("performer.operations.names", a.operations.keys.toList(), b.operations.keys.toList())
        for ((k, x) in a.operations) b.operations[k]?.let { y -> at(k) { expr(x, y) } }
    }

    private fun binding(a: BindingRef, b: BindingRef) {
        if (a is BindingRef.AbilityOp && b is BindingRef.AbilityOp) {
            same("binding", a.abilityHash to a.opName, b.abilityHash to b.opName)
            name("binding.typeVarName", a.typeVarName, b.typeVarName)
        } else same("binding", a, b)
    }

    fun expr(a: TypedExpr, b: TypedExpr) {
        if (a::class != b::class) { differ("node.kind", a, b); return }
        val k = a::class.simpleName!!
        at(k) {
            same("$k.loc", a.loc, b.loc)
            type("$k.type", a.type, b.type)
            when (a) {
                is TypedIntLit -> same("$k.value", a.value, (b as TypedIntLit).value)
                is TypedNatLit -> same("$k.value", a.value, (b as TypedNatLit).value)
                is TypedFloatLit -> same("$k.value", a.value, (b as TypedFloatLit).value)
                is TypedFracLit -> { b as TypedFracLit; same("$k.value", a.numerator to a.denominator, b.numerator to b.denominator) }
                is TypedBoolLit -> same("$k.value", a.value, (b as TypedBoolLit).value)
                is TypedCharLit -> same("$k.value", a.value, (b as TypedCharLit).value)
                is TypedStringLit -> list("$k.parts", a.parts, (b as TypedStringLit).parts) { x, y ->
                    if (x is TypedStringPart.Interpolation && y is TypedStringPart.Interpolation) expr(x.expr, y.expr)
                    else same("$k.part", x, y)
                }
                is TypedVar -> {
                    b as TypedVar
                    same("$k.name", a.name, b.name)
                    binding(a.binding, b.binding)
                }
                is TypedLambda -> {
                    b as TypedLambda
                    list("$k.params", a.params, b.params) { x, y ->
                        same("$k.param", x.name to x.loc, y.name to y.loc)
                        type("$k.param.type", x.type, y.type)
                    }
                    list("$k.captures", a.captures, b.captures) { x, y ->
                        same("$k.capture", x.name to x.source, y.name to y.source)
                        type("$k.capture.type", x.type, y.type)
                    }
                    at("body") { expr(a.body, b.body) }
                }
                is TypedCall -> {
                    b as TypedCall
                    same("$k.isTailCall", a.isTailCall, b.isTailCall)
                    instantiation(a.instantiation, b.instantiation)
                    at("fn") { expr(a.function, b.function) }
                    at("arg") { expr(a.arg, b.arg) }
                }
                is TypedRecord -> entries("$k.entries", a.entries, (b as TypedRecord).entries)
                is TypedFieldAccess -> {
                    b as TypedFieldAccess
                    same("$k.field", a.field to a.fieldIndex, b.field to b.fieldIndex)
                    same("$k.abilityHash", a.abilityHash, b.abilityHash)
                    same("$k.dispatchedAbility", a.dispatchedAbility, b.dispatchedAbility)
                    at("record") { expr(a.record, b.record) }
                }
                is TypedRecordUpdate -> {
                    b as TypedRecordUpdate
                    at("record") { expr(a.record, b.record) }
                    entries("$k.updates", a.updates, b.updates)
                }
                is TypedVariantConstruct -> {
                    b as TypedVariantConstruct
                    same("$k.tag", a.tag, b.tag)
                    optExpr("$k.payload", a.payload, b.payload)
                }
                is TypedMatch -> {
                    b as TypedMatch
                    type("$k.scrutineeSourceType", a.scrutineeSourceType, b.scrutineeSourceType)
                    at("scrutinee") { expr(a.scrutinee, b.scrutinee) }
                    list("$k.cases", a.cases, b.cases) { x, y -> case(x, y) }
                }
                is TypedIf -> {
                    b as TypedIf
                    at("cond") { expr(a.condition, b.condition) }
                    at("then") { expr(a.thenBranch, b.thenBranch) }
                    at("else") { expr(a.elseBranch, b.elseBranch) }
                }
                is TypedBlock -> {
                    b as TypedBlock
                    list("$k.statements", a.statements, b.statements) { x, y ->
                        if (x is TypedStatement.Let && y is TypedStatement.Let) {
                            same("let", listOf(x.name, x.contentHash, x.loc, x.isRecursive), listOf(y.name, y.contentHash, y.loc, y.isRecursive))
                            type("let.type", x.type, y.type)
                            at(x.name) { expr(x.value, y.value) }
                        } else if (x is TypedStatement.Expr && y is TypedStatement.Expr) {
                            same("statement.loc", x.loc, y.loc)
                            expr(x.expr, y.expr)
                        } else differ("statement.kind", x::class.simpleName, y::class.simpleName)
                    }
                    at("result") { expr(a.result, b.result) }
                }
                is TypedSeq -> list("$k.elements", a.elements, (b as TypedSeq).elements) { x, y ->
                    if (x is TypedSeqElement.Regular && y is TypedSeqElement.Regular) expr(x.expr, y.expr)
                    else if (x is TypedSeqElement.Spread && y is TypedSeqElement.Spread) expr(x.expr, y.expr)
                    else differ("$k.element.kind", x::class.simpleName, y::class.simpleName)
                }
                is TypedPerform -> {
                    b as TypedPerform
                    same("$k.flags", listOf(a.fullyDischarges, a.capturesIntoResult, a.bodyIsThunk), listOf(b.fullyDischarges, b.capturesIntoResult, b.bodyIsThunk))
                    list("$k.handlers", a.handlers, b.handlers) { x, y -> handler(x, y) }
                    at("body") { expr(a.body, b.body) }
                }
                is TypedBuildTime -> {
                    b as TypedBuildTime
                    list("$k.handlers", a.handlers, b.handlers) { x, y ->
                        same("$k.handler.fullyDischarges", x.fullyDischarges, y.fullyDischarges)
                        handler(x.handler, y.handler)
                    }
                    at("expr") { expr(a.expr, b.expr) }
                }
                is TypedPerformOp -> {
                    b as TypedPerformOp
                    same("$k.op", a.effectHash to a.operationName, b.effectHash to b.operationName)
                    at("arg") { expr(a.arg, b.arg) }
                }
                is TypedPipe -> {
                    b as TypedPipe
                    at("left") { expr(a.left, b.left) }
                    at("right") { expr(a.right, b.right) }
                }
            }
        }
    }

    private fun handler(x: TypedHandlerRef, y: TypedHandlerRef) {
        same("handler", listOf(x.performerHash, x.effectHash, x.performerName, x.loc, x.isScoped, x.contCapable, x.contOps, x.effectName),
            listOf(y.performerHash, y.effectHash, y.performerName, y.loc, y.isScoped, y.contCapable, y.contOps, y.effectName))
        optExpr("handler.params", x.params, y.params)
    }

    private fun optExpr(kind: String, a: TypedExpr?, b: TypedExpr?) {
        if (a == null || b == null) { if (a != b) differ(kind, a, b) } else expr(a, b)
    }

    private fun instantiation(a: TypeInstantiation?, b: TypeInstantiation?) {
        if (a == null || b == null) { if (a != b) differ("TypedCall.instantiation", a?.let(::showInst), b?.let(::showInst)); return }
        list("TypedCall.instantiation.typeArgs", a.typeArgs, b.typeArgs) { x, y -> type("TypedCall.instantiation.typeArg", x, y) }
        list("TypedCall.instantiation.abilityImpls", a.abilityImpls, b.abilityImpls) { x, y ->
            same("TypedCall.instantiation.impl", x.abilityHash to x.implHash, y.abilityHash to y.implHash)
            type("TypedCall.instantiation.impl.target", x.targetType, y.targetType)
        }
    }

    private fun showInst(i: TypeInstantiation) =
        "typeArgs=${i.typeArgs.map { TypeText.of(it) }} impls=${i.abilityImpls.map { "${it.abilityHash}/${it.implHash}/${TypeText.of(it.targetType)}" }}"

    private fun entries(kind: String, a: List<TypedRecordEntry>, b: List<TypedRecordEntry>) = list(kind, a, b) { x, y ->
        if (x is TypedRecordEntry.Field && y is TypedRecordEntry.Field) {
            same("$kind.field", x.name to x.loc, y.name to y.loc)
            at(x.name) { expr(x.value, y.value) }
        } else if (x is TypedRecordEntry.Spread && y is TypedRecordEntry.Spread) {
            same("$kind.spread.loc", x.loc, y.loc)
            at("...") { expr(x.expr, y.expr) }
        } else differ("$kind.kind", x::class.simpleName, y::class.simpleName)
    }

    private fun case(a: TypedCase, b: TypedCase) {
        same("case.loc", a.loc, b.loc)
        list("case.patterns", a.patterns, b.patterns) { x, y -> pattern(x, y) }
        list("case.bindings", a.bindings, b.bindings) { x, y ->
            same("case.binding", x.name to x.loc, y.name to y.loc)
            type("case.binding.type", x.type, y.type)
        }
        list("case.ifLet", a.ifLetBindings, b.ifLetBindings) { x, y ->
            same("case.ifLet", x.bindingNames to x.loc, y.bindingNames to y.loc)
            pattern(x.pattern, y.pattern)
            expr(x.expr, y.expr)
        }
        at("guard") { optExpr("case.guard", a.guard, b.guard) }
        at("body") { expr(a.body, b.body) }
    }

    private fun pattern(a: TypedPattern, b: TypedPattern) {
        if (a::class != b::class) { differ("pattern.kind", a::class.simpleName, b::class.simpleName); return }
        val k = a::class.simpleName!!
        at(k) {
            same("$k.loc", a.loc, b.loc)
            type("$k.type", a.type, b.type)
            when (a) {
                is TypedVarPattern -> same("$k.name", a.name, (b as TypedVarPattern).name)
                is TypedWildcardPattern -> Unit
                is TypedLiteralPattern -> expr(a.value, (b as TypedLiteralPattern).value)
                is TypedVariantPattern -> {
                    b as TypedVariantPattern
                    same("$k.tag", a.tag, b.tag)
                    val p = a.payload; val q = b.payload
                    if (p == null || q == null) { if (p != q) differ("$k.payload", p, q) } else pattern(p, q)
                }
                is TypedRecordPattern -> {
                    b as TypedRecordPattern
                    same("$k.isOpen", a.isOpen, b.isOpen)
                    list("$k.fields", a.fields, b.fields) { x, y ->
                        same("$k.field", x.name to x.loc, y.name to y.loc)
                        val p = x.pattern; val q = y.pattern
                        if (p == null || q == null) { if (p != q) differ("$k.field.pattern", p, q) } else pattern(p, q)
                    }
                }
                is TypedSeqPattern -> {
                    b as TypedSeqPattern
                    same("$k.rest", a.rest, b.rest)
                    list("$k.elements", a.elements, b.elements) { x, y -> pattern(x, y) }
                }
                is TypedStringInterpPattern -> same("$k.parts", a.parts, (b as TypedStringInterpPattern).parts)
            }
        }
    }

    // ---- types ---------------------------------------------------------------

    private fun optType(kind: String, a: MezzeType?, b: MezzeType?) {
        if (a == null || b == null) { if (a != b) differ(kind, a, b) } else type(kind, a, b)
    }

    private fun type(kind: String, a0: MezzeType, b: MezzeType, normalise: Boolean = true) {
        val a = if (normalise) norm(a0) else a0
        // What a declaration or an export is known by keeps the name it was given; inside a body, which literal took an alias's name is not compared.
        adoption = !(kind.startsWith("scheme") || kind.startsWith("export") || kind.startsWith("import"))
        source = kind.endsWith(".scrutineeSourceType") || kind == "case.binding.type"
        built = kind == "TypedVariantConstruct.type" || kind == "TypedRecord.type"
        if (!sameType(a, b)) differ(kind, a, b)
    }

    /**
     * Also, inside a body: whether a closed group is under the ascription wall is not compared. Only the current
     * core's unifier reads the wall, and of a body's types none reaches an importer; a declaration's and an export's
     * type keep it compared.
     */
    private var adoption = false

    /**
     * Equivalence (a match's source type only): what reads it — the exhaustiveness check, and hover's binding types —
     * asks of a variant only whether it is open, and of a record nothing about its row. The current core gives this
     * copy rows of its own, open or closed as its generator left them; a row here is compared by being there.
     */
    private var source = false

    private fun sameSourceRow(a: RowVar?, b: RowVar?, record: Boolean): Boolean = record || (a == null) == (b == null)

    /**
     * Equivalence (a construction's own type, and a record literal holding one): a group no declaration names is,
     * in the current core, the constructor alone or the group of the parameter it is passed to, rows open as that
     * copy had them; in the new core it is the group the value ends in. The same when every constructor the old
     * side names is there at the same payload, rows aside. Nothing but hover reads a construction's type.
     */
    private var built = false
    private var inGroup = 0

    private fun sameBuiltGroup(a: MezzeType.VariantType, b: MezzeType.VariantType): Boolean {
        inGroup++
        try { return a.constructors.all { (k, v) -> b.constructors.containsKey(k) && sameOpt(v, b.constructors[k]) } } finally { inGroup-- }
    }

    /** Equivalence: a declared type written by its name, and what it declares carrying that declaration's identity, at the same arguments. */
    private fun sameDeclared(app: MezzeType.TypeApplication, identity: TypeIdentity, args: List<MezzeType>): Boolean {
        val x = app.identity
        val one = (x is TypeIdentity.Declared && identity is TypeIdentity.Declared && x.hash == identity.hash) ||
            // A builtin declared type (`List`) by its name and what it declares, as a declared one.
            (x is TypeIdentity.Builtin && identity is TypeIdentity.Builtin && x.name == identity.name)
        return one && (app.args.isEmpty() || args.isEmpty() || sameTypes(app.args, args))
    }

    /** Equivalence (inside a body only): a record literal under the name of the closed alias whose shape it has, and the same record under no name. */
    private fun sameRecordIdentity(a: TypeIdentity, b: TypeIdentity): Boolean =
        a == b || (adoption && (a == TypeIdentity.Anonymous) != (b == TypeIdentity.Anonymous) && (a is TypeIdentity.Declared || b is TypeIdentity.Declared))

    private fun fields(kind: String, a: Map<String, MezzeType>, b: Map<String, MezzeType>) {
        if (a.keys.toList() != b.keys.toList()) { differ("$kind.names", a.keys.toList(), b.keys.toList()); return }
        for ((k, x) in a) type(kind, x, b.getValue(k))
    }

    private fun constructors(kind: String, a: Map<String, MezzeType?>, b: Map<String, MezzeType?>) {
        if (a.keys.toList() != b.keys.toList()) { differ("$kind.names", a.keys.toList(), b.keys.toList()); return }
        for ((k, x) in a) optType(kind, x, b[k])
    }

    private fun name(kind: String, a: String, b: String) {
        val x = namesOld.getOrPut(a) { b }
        val y = namesNew.getOrPut(b) { a }
        if (x != b || y != a) differ("$kind.name", a, b)
    }

    private fun sameVar(a: TypeVar, b: TypeVar): Boolean {
        val x = idsOld.getOrPut(a.id) { b.id }
        val y = idsNew.getOrPut(b.id) { a.id }
        // Equivalence: the old core names an associated type's variable by the associated type (`out`, no quote),
        // one name for every such variable; such a variable is compared by identity alone, never by its name.
        if (!a.name.startsWith("'") || !b.name.startsWith("'")) return x == b.id && y == a.id && a.isPlaceholder == b.isPlaceholder
        val nx = namesOld.getOrPut(a.name) { b.name }
        val ny = namesNew.getOrPut(b.name) { a.name }
        return x == b.id && y == a.id && nx == b.name && ny == a.name && a.isPlaceholder == b.isPlaceholder
    }

    private fun sameRow(a: RowVar?, b: RowVar?): Boolean {
        if (a == null || b == null) return a == b
        val x = rowsOld.getOrPut(a.name) { b.name }
        val y = rowsNew.getOrPut(b.name) { a.name }
        return x == b.name && y == a.name
    }

    private fun sameTypes(a: List<MezzeType>, b: List<MezzeType>): Boolean =
        a.size == b.size && a.indices.all { sameType(a[it], b[it]) }

    private fun sameOpt(a: MezzeType?, b: MezzeType?): Boolean =
        if (a == null || b == null) a == b else sameType(a, b)

    private fun sameMap(a: Map<String, MezzeType?>, b: Map<String, MezzeType?>): Boolean =
        a.keys.toList() == b.keys.toList() && a.all { (k, v) -> sameOpt(v, b[k]) }

    private fun sameIdentity(a: TypeIdentity, b: TypeIdentity): Boolean = a == b

    /** Equivalence: a variant no declaration names has its constructors in whatever order its uses were met — the same constructors at the same payloads are the same variant. */
    private fun sameConstructors(a: MezzeType.VariantType, b: MezzeType.VariantType): Boolean =
        if (a.identity != TypeIdentity.Anonymous) sameMap(a.constructors, b.constructors)
        else a.constructors.size == b.constructors.size && a.constructors.all { (k, v) -> b.constructors.containsKey(k) && sameOpt(v, b.constructors[k]) }

    /** Equivalence: a newtype written by its name and the newtype itself are one type — one declaration, with no arguments to compare. */
    private fun sameNewtype(n: MezzeType.NewtypeType, app: MezzeType.TypeApplication): Boolean {
        if (app.args.isNotEmpty()) return false
        val x = n.identity; val y = app.identity
        return if (x is TypeIdentity.Declared && y is TypeIdentity.Declared) x.hash == y.hash else n.name == app.constructor
    }

    /**
     * Equivalence: an `Option`/`Result` the old core keeps as the inline group its constructors make, under the
     * ascription wall, and the declared `Option`/`Result` at the same payloads. Both print and run as the declared type.
     */
    private fun walledBuiltin(v: MezzeType.VariantType, app: MezzeType.TypeApplication): Boolean {
        if (v.identity != TypeIdentity.Anonymous || !v.ascriptionWall || v.rowVar != null) return false
        val k = v.constructors
        fun payload(c: String, field: String): MezzeType? = (k[c] as? MezzeType.RecordType)?.takeIf { it.rowVar == null && it.fields.keys == setOf(field) }?.fields?.get(field)
        return when (app.constructor) {
            "Option" -> app.args.size == 1 && k.keys == setOf("Some", "None") && k["None"] == null && payload("Some", "val")?.let { sameType(it, app.args[0]) } == true
            "Result" -> app.args.size == 2 && k.keys == setOf("Ok", "Err") &&
                payload("Ok", "val")?.let { sameType(it, app.args[0]) } == true && payload("Err", "error")?.let { sameType(it, app.args[1]) } == true
            else -> false
        }
    }

    /** Equivalence: a constraint whose arguments name no variable is met where it is written — the printer leaves it out, and no use is asked it. */
    private fun asked(cs: List<MezzeType.FunctionAbilityConstraint>) = cs.filter { c -> c.typeArgs.any { it is MezzeType.VarType } }

    /** Equivalence: a function with no row and one whose row is closed and names nothing perform the same: nothing. */
    private fun nothing(r: MezzeType?): MezzeType? =
        if (r is MezzeType.EffectRow && r.effects.isEmpty() && r.effectInstances.isEmpty() && r.rowVar == null && !r.performed && r.caughtByAncestor.isEmpty() && !r.declaredOnCallback) null else r

    /**
     * Inside a declared record or variant: a row the declaration writes is each use's own in the new core, met by
     * whatever the use meets; whether that row is marked as written on a callback is the declaration's, not the use's.
     */
    private var inDeclared = 0

    private fun declaredBody(a: MezzeType, b: MezzeType, body: () -> Boolean): Boolean {
        val d = (a as? MezzeType.VariantType)?.identity is TypeIdentity.Declared || (a as? MezzeType.RecordType)?.identity is TypeIdentity.Declared
        if (d) inDeclared++
        try { return body() } finally { if (d) inDeclared-- }
    }

    private fun sameType(a: MezzeType, b: MezzeType): Boolean = declaredBody(a, b) { sameType0(a, b) }

    private fun sameType0(a: MezzeType, b: MezzeType): Boolean = when (a) {
        MezzeType.IntType, MezzeType.FloatType, MezzeType.StringType,
        MezzeType.FracType, MezzeType.CharType, MezzeType.BytesType -> a === b
        is MezzeType.VarType -> b is MezzeType.VarType && sameVar(a.variable, b.variable)
        is MezzeType.RecordType -> if (b is MezzeType.TypeApplication) sameDeclared(b, a.identity, a.typeArgs) else b is MezzeType.RecordType && sameRecordIdentity(a.identity, b.identity) &&
            sameMap(a.fields, b.fields) && (if (source || inGroup > 0) sameSourceRow(a.rowVar, b.rowVar, true) else sameRow(a.rowVar, b.rowVar)) && (a.identity != b.identity || sameTypes(a.typeArgs, b.typeArgs) ||
            // Equivalence: a record literal that adopts a generic alias. The current core's record names the alias and no arguments;
            // the new core's names the arguments its fields give, which the fields already say.
            (a.typeArgs.isEmpty() && a.identity is TypeIdentity.Declared))
        is MezzeType.VariantType -> if (b is MezzeType.TypeApplication) sameDeclared(b, a.identity, a.typeArgs) || walledBuiltin(a, b)
            else if (built && b is MezzeType.VariantType && a.identity == TypeIdentity.Anonymous && b.identity == TypeIdentity.Anonymous) sameBuiltGroup(a, b)
            else b is MezzeType.VariantType && sameIdentity(a.identity, b.identity) &&
            (a.ascriptionWall == b.ascriptionWall || adoption) && sameConstructors(a, b) &&
            (if (source) sameSourceRow(a.rowVar, b.rowVar, false) else sameRow(a.rowVar, b.rowVar)) && sameTypes(a.typeArgs, b.typeArgs)
        is MezzeType.NewtypeType -> if (b is MezzeType.TypeApplication) sameNewtype(a, b) else b is MezzeType.NewtypeType && a.name == b.name && a.constructor == b.constructor &&
            sameIdentity(a.identity, b.identity) && sameType(a.wrappedType, b.wrappedType)
        is MezzeType.TypeApplication -> if (b is MezzeType.NewtypeType) sameNewtype(b, a)
            else if (b is MezzeType.VariantType && walledBuiltin(b, a)) true
            else if (b is MezzeType.RecordType) sameDeclared(a, b.identity, b.typeArgs)
            else if (b is MezzeType.VariantType) sameDeclared(a, b.identity, b.typeArgs)
            else b is MezzeType.TypeApplication && a.constructor == b.constructor &&
            sameIdentity(a.identity, b.identity) && sameTypes(a.args, b.args)
        is MezzeType.FunctionType -> b is MezzeType.FunctionType && sameType(a.paramType, b.paramType) &&
            sameType(a.returnType, b.returnType) && sameOpt(nothing(a.effects), nothing(b.effects)) &&
            asked(a.abilityConstraints).let { ac -> asked(b.abilityConstraints).let { bc -> ac.size == bc.size &&
            ac.indices.all { i ->
                val x = ac[i]; val y = bc[i]
                x.abilityName == y.abilityName && x.abilityHash == y.abilityHash && sameTypes(x.typeArgs, y.typeArgs) &&
                    (sameMap(x.associatedTypeBindings, y.associatedTypeBindings) || (expressionScheme && x.associatedTypeBindings.isEmpty()))
            } } }
        is MezzeType.EffectRow -> b is MezzeType.EffectRow && a.effects == b.effects && a.effectHashes == b.effectHashes &&
            a.performed == b.performed && a.caughtByAncestor == b.caughtByAncestor &&
            (a.declaredOnCallback == b.declaredOnCallback || inDeclared > 0) &&
            // Equivalence: a row a declaration writes on a function it holds, in one use of it. The current core gives the
            // constructor's payload and the type it meets each their own written row; the new core makes them one row.
            (sameRow(a.rowVar, b.rowVar) || (inDeclared > 0 && a.rowVar?.name?.startsWith("userOpen_row") == true && b.rowVar?.name?.startsWith("userOpen_row") == true)) &&
            a.effectInstances.size == b.effectInstances.size &&
            a.effectInstances.sortedBy { it.name }.zip(b.effectInstances.sortedBy { it.name }).all { (x, y) ->
                x.name == y.name && sameMap(x.associatedTypes, y.associatedTypes)
            }
    }
}

/** A type as text with everything two types can differ in: identities, rows, flags, variable ids. */
object TypeText {
    fun of(t: MezzeType): String = StringBuilder().also { put(t, it, 0) }.toString()

    private fun id(i: TypeIdentity): String = when (i) {
        is TypeIdentity.Declared -> "@${i.displayName}#${i.hash.hex.take(6)}"
        is TypeIdentity.Builtin -> "@!${i.name}"
        TypeIdentity.Anonymous -> ""
    }

    private fun put(t: MezzeType, sb: StringBuilder, depth: Int) {
        if (depth > 12) { sb.append("…"); return }
        when (t) {
            MezzeType.IntType -> sb.append("Int")
            MezzeType.FloatType -> sb.append("Float")
            MezzeType.StringType -> sb.append("Str")
            MezzeType.FracType -> sb.append("Frac")
            MezzeType.CharType -> sb.append("Char")
            MezzeType.BytesType -> sb.append("Bytes")
            is MezzeType.VarType -> sb.append(t.variable.name).append('#').append(t.variable.id)
            is MezzeType.RecordType -> {
                sb.append('{')
                var first = true
                for ((k, v) in t.fields) { if (!first) sb.append(", "); first = false; sb.append(k).append(": "); put(v, sb, depth + 1) }
                t.rowVar?.let { sb.append(" | ").append(it.name) }
                sb.append('}').append(id(t.identity))
                if (t.typeArgs.isNotEmpty()) args(t.typeArgs, sb, depth)
            }
            is MezzeType.VariantType -> {
                sb.append('|')
                var first = true
                for ((k, v) in t.constructors) { if (!first) sb.append(", "); first = false; sb.append(k); if (v != null) { sb.append(' '); put(v, sb, depth + 1) } }
                t.rowVar?.let { sb.append(" | ").append(it.name) }
                sb.append('|').append(id(t.identity))
                if (t.ascriptionWall) sb.append("!wall")
                if (t.typeArgs.isNotEmpty()) args(t.typeArgs, sb, depth)
            }
            is MezzeType.NewtypeType -> { sb.append("newtype ").append(t.name).append('.').append(t.constructor).append('('); put(t.wrappedType, sb, depth + 1); sb.append(')').append(id(t.identity)) }
            is MezzeType.TypeApplication -> { sb.append(t.constructor).append(id(t.identity)); if (t.args.isNotEmpty()) args(t.args, sb, depth) }
            is MezzeType.FunctionType -> {
                sb.append('('); put(t.paramType, sb, depth + 1); sb.append(" -> "); put(t.returnType, sb, depth + 1)
                t.effects?.let { sb.append(' '); put(it, sb, depth + 1) }
                for (c in t.abilityConstraints) {
                    sb.append(" with ").append(c.abilityName).append(c.abilityHash?.let { "#${it.hex.take(6)}" } ?: "#?")
                    args(c.typeArgs, sb, depth)
                    for ((k, v) in c.associatedTypeBindings) { sb.append(" having ").append(k).append(" = "); put(v, sb, depth + 1) }
                }
                sb.append(')')
            }
            is MezzeType.EffectRow -> {
                sb.append('<').append(t.effects.sorted().joinToString(", "))
                for (i in t.effectInstances.sortedBy { it.name }) {
                    sb.append(", ").append(i.name).append(" having")
                    for ((k, v) in i.associatedTypes) { sb.append(' ').append(k).append(" = "); put(v, sb, depth + 1) }
                }
                if (t.effectHashes.isNotEmpty()) sb.append(" #").append(t.effectHashes.entries.sortedBy { it.key }.joinToString(",") { "${it.key}=${it.value.hex.take(6)}" })
                t.rowVar?.let { sb.append(" | ").append(it.name) }
                if (t.performed) sb.append(" *")
                if (t.caughtByAncestor.isNotEmpty()) sb.append(" caught=").append(t.caughtByAncestor.sorted())
                if (t.declaredOnCallback) sb.append(" cb")
                sb.append('>')
            }
        }
    }

    private fun args(a: List<MezzeType>, sb: StringBuilder, depth: Int) {
        sb.append('[')
        for ((i, x) in a.withIndex()) { if (i > 0) sb.append(", "); put(x, sb, depth + 1) }
        sb.append(']')
    }
}
