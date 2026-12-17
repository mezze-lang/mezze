package com.mezze.language.lsp

import com.mezze.language.ast.MezzeType
import com.mezze.language.ast.TypeIdentity
import com.mezze.language.parsedast.*
import com.mezze.language.typedast.*
import org.eclipse.lsp4j.Range

/**
 * A field of a record no declaration names, where the checker left it structural: `{ id = 1, name = "a" }` with no
 * type around it, `r.name` of an `r` known only to have a `name`. Renaming a declared type's field cannot tell
 * whether such a use is that type's — [fields] null means the record is open (any record with the field fits).
 */
internal data class StructuralField(val name: String, val range: Range, val fields: Set<String>?)

/** A constructor written where no one declared type can claim it: a tag two declared types share, or an inline variant's. */
internal data class StructuralCtor(val tag: String, val range: Range)

/**
 * Every place a module writes the name of a TYPE, a CONSTRUCTOR, a FIELD of a declared type, or an OPERATION of an
 * effect or ability — each keyed by the declaration it names (its identity, the same in every module), and only where
 * the checker resolved it to that declaration. Plus the [StructuralField]s, which no key can claim.
 */
internal object NamedSymbols {

    class Result(val occurrences: List<Occurrence>, val structural: List<StructuralField>, val structuralCtors: List<StructuralCtor>)

    /**
     * [moduleOf]: the checked module a `use` path (`model`, `std::collections::list`) names — or, with `qualifier`
     * true, the module a qualifier written in code (`m` of `m::User`) stands for. [ctorOwner]: the one declared type
     * the project gives a constructor of that name, or null when none or several do.
     */
    fun of(
        typed: TypedModule,
        parsed: ParsedModule?,
        source: String,
        moduleOf: (segments: List<String>, qualifier: Boolean) -> TypedModule? = { _, _ -> null },
        ctorOwner: (String) -> Hash? = { null },
    ): Result {
        val lines = source.split('\n')
        val out = mutableListOf<Occurrence>()
        val structural = mutableListOf<StructuralField>()
        val structuralCtors = mutableListOf<StructuralCtor>()
        fun range(loc: Loc, name: String, last: Boolean = false) = Occurrences.nameIn(lines, loc, name, last)
        fun add(name: String, r: Range?, key: SymbolKey, isDef: Boolean = false, note: String? = null) {
            if (r == null) return
            out += Occurrence(name, r, key, isDef, binderKind = null, punned = Occurrences.punnedAt(lines, r), note = note)
        }

        // The types this module names without a qualifier: its own, and each `use m::{ T }` (as written, or its alias).
        val types = LinkedHashMap<String, Hash>()
        for (pd in parsed?.decls.orEmpty()) {
            val path = when (pd) {
                is ParsedUseDecl -> pd.path
                is ParsedPubUseDecl -> pd.path
                else -> null
            } as? ParsedUsePath.Selective ?: continue
            val from = moduleOf(path.modulePath.segments, false) ?: continue
            for (item in path.items) typeIn(from, item.name)?.let { types[item.alias ?: item.name] = it }
        }
        for (d in typed.decls) if (d is TypedTypeDecl) types[d.name] = d.hash

        // ---- Declarations ------------------------------------------------------------------------------------
        val typeDecls = typed.decls.filterIsInstance<TypedTypeDecl>().associateBy { it.name }
        for (pd in parsed?.decls.orEmpty()) {
            when (pd) {
                is ParsedTypeDecl -> {
                    val h = typeDecls[pd.name]?.hash ?: continue
                    add(pd.name, range(pd.loc, pd.name), SymbolKey.TypeName(h), isDef = true)
                    when (val def = pd.definition) {
                        is ParsedRecordDef -> for (f in def.fields) add(f.name, range(f.loc, f.name), SymbolKey.Field(h, null, f.name), isDef = true)
                        is ParsedVariantDef -> for (c in def.constructors) {
                            add(c.name, range(c.loc, c.name), SymbolKey.Ctor(h, c.name), isDef = true)
                            (c.dataType as? ParsedRecordType)?.entries?.forEach { en ->
                                add(en.name, range(en.loc, en.name), SymbolKey.Field(h, c.name, en.name), isDef = true)
                            }
                        }
                        else -> {}
                    }
                }
                is ParsedEffectDecl -> {
                    val td = typed.effectDecls.firstOrNull { it.name == pd.name } ?: continue
                    for (op in pd.operations) add(op.name, range(op.loc, op.name), SymbolKey.Op(td.hash, op.name), isDef = true)
                }
                is ParsedAbilityDecl -> {
                    val td = typed.abilityDecls.firstOrNull { it.name == pd.name } ?: continue
                    for (op in pd.operations) add(op.name, range(op.loc, op.name), SymbolKey.Op(td.hash, op.name), isDef = true)
                }
                is ParsedImplAbilityDecl -> {
                    val ti = typed.abilityImpls.firstOrNull { it.loc.startLine == pd.loc.startLine && it.loc.startCol == pd.loc.startCol }
                    if (ti != null && !pd.isInherent) for (op in pd.operations) add(op.name, range(op.loc, op.name), SymbolKey.Op(ti.abilityHash, op.name))
                }
                is ParsedPerformerDecl -> {
                    val tp = typed.performerDecls.firstOrNull { it.name == pd.performerName && it.loc.startLine == pd.loc.startLine }
                        ?: typed.performerDecls.firstOrNull { it.name == pd.performerName }
                    if (tp != null) for (op in pd.operations) add(op.name, range(op.loc, op.name), SymbolKey.Op(tp.effectHash, op.name))
                }
                is ParsedUseDecl, is ParsedPubUseDecl -> {
                    val path = (if (pd is ParsedUseDecl) pd.path else (pd as ParsedPubUseDecl).path) as? ParsedUsePath.Selective ?: continue
                    val from = moduleOf(path.modulePath.segments, false) ?: continue
                    for (item in path.items) {
                        val h = typeIn(from, item.name) ?: continue
                        val others = othersNamed(from, item.name)
                        val note = if (others.isNotEmpty()) {
                            "`${item.name}` in `use ${path.modulePath.segments.joinToString("::")}::{ … }` also imports " +
                                others.joinToString(" and ") { "the $it `${item.name}`" } +
                                ": renaming it there would rename that too."
                        } else null
                        add(item.name, range(item.loc, item.name), SymbolKey.TypeName(h), note = note)
                    }
                }
                else -> {}
            }
        }

        // ---- Type names written in annotations ----------------------------------------------------------------
        fun annotation(t: ParsedTypeAnnotation?) {
            if (t == null) return
            when (t) {
                is ParsedNamedType -> types[t.name]?.let { add(t.name, range(t.loc, t.name), SymbolKey.TypeName(it)) }
                is ParsedTypeApp -> types[t.constructor]?.let { add(t.constructor, range(t.loc, t.constructor), SymbolKey.TypeName(it)) }
                is ParsedQualifiedType -> moduleOf(t.modulePath, true)?.let { typeIn(it, t.typeName) }
                    ?.let { add(t.typeName, range(t.loc, t.typeName, last = true), SymbolKey.TypeName(it)) }
                // A variant written inline is no declaration: its constructors are tags any declared type may share.
                is ParsedVariantType -> t.constructors.forEach { c -> range(c.loc, c.name)?.let { r -> structuralCtors += StructuralCtor(c.name, r) } }
                else -> {}
            }
            t.children().forEach(::annotation)
        }
        fun constraints(cs: List<ParsedFnAbilityConstraint>) = cs.forEach { c -> c.typeArgs.forEach(::annotation); c.associatedTypeBindings.values.forEach(::annotation) }
        fun expr(e: ParsedExpr) {
            when (e) {
                is ParsedLambda -> {
                    (e.params as? ParsedLambdaParams.Typed)?.fields?.forEach { annotation(it.type) }
                    annotation(e.returnType)
                    constraints(e.abilityConstraints)
                }
                is ParsedDo -> e.statements.forEach { s -> if (s is ParsedStatement.Let) annotation(s.typeAnnotation) }
                else -> {}
            }
            e.children().forEach(::expr)
        }
        for (pd in parsed?.decls.orEmpty()) {
            when (pd) {
                is ParsedLetDecl -> { annotation(pd.typeAnnotation); expr(pd.value) }
                is ParsedTypeDecl -> when (val def = pd.definition) {
                    is ParsedRecordDef -> def.fields.forEach { annotation(it.type) }
                    is ParsedVariantDef -> def.constructors.forEach { annotation(it.dataType) }
                    is ParsedNewtypeDef -> annotation(def.wrappedType)
                    is ParsedTypeAliasDef -> annotation(def.aliasedType)
                }
                is ParsedEffectDecl -> pd.operations.forEach { annotation(it.paramType); annotation(it.returnType); constraints(it.abilityConstraints) }
                is ParsedAbilityDecl -> pd.operations.forEach { annotation(it.paramType); annotation(it.returnType); constraints(it.abilityConstraints) }
                is ParsedImplAbilityDecl -> {
                    pd.abilityTypeArgs.forEach(::annotation)
                    for (t in pd.targetTypes) {
                        // `impl Describe for Shape`: the target's own span need not hold its name; the header does.
                        val name = (t as? ParsedNamedType)?.name ?: (t as? ParsedTypeApp)?.constructor
                        val h = name?.let { types[it] }
                        if (name != null && h != null && range(t.loc, name) == null) {
                            val header = lines.getOrNull(pd.loc.startLine - 1).orEmpty()
                            val forAt = header.indexOf(" for ")
                            val r = if (forAt < 0) null else Occurrences.nameIn(lines, Loc(pd.loc.file, pd.loc.startLine, forAt + 5, pd.loc.startLine, header.length), name, last = false)
                            add(name, r, SymbolKey.TypeName(h))
                            if (t is ParsedTypeApp) t.args.forEach(::annotation)
                        } else annotation(t)
                    }
                    pd.associatedTypeBindings.values.forEach(::annotation)
                    pd.operations.forEach { annotation(it.paramType); annotation(it.returnType); constraints(it.abilityConstraints); expr(it.implementation) }
                }
                is ParsedPerformerDecl -> {
                    pd.params.forEach { annotation(it.type) }
                    pd.associatedTypeBindings.values.forEach(::annotation)
                    pd.operations.forEach { annotation(it.paramType); annotation(it.returnType); constraints(it.abilityConstraints); expr(it.implementation) }
                }
                is ParsedTopLevelExpr -> expr(pd.expression)
                else -> {}
            }
        }

        // ---- Constructors, fields and operations the checker resolved ----------------------------------------
        val w = TypedWalk(lines, ::add, structural, structuralCtors, ctorOwner)
        for (d in typed.decls) if (d is TypedLetDecl) w.visit(d.value)
        for (impl in typed.abilityImpls) for (body in impl.operations.values) w.visit(body)
        for (perf in typed.performerDecls) for (body in perf.operations.values) w.visit(body)

        // A pattern's field is read again by the code the checker builds to bind it (`__destr.r`, typed by shape alone):
        // where the pattern already named the field of its type, that read is no structural use of its own.
        val claimed = out.filter { it.key is SymbolKey.Field }.map { it.range }.toSet()
        return Result(out.distinctBy { Triple(it.range, it.key, it.isDef) }, structural.filter { it.range !in claimed }, structuralCtors)
    }

    /** The public type [name] of module [m]. */
    private fun typeIn(m: TypedModule, name: String): Hash? =
        m.decls.firstOrNull { it is TypedTypeDecl && it.name == name }?.hash ?: m.exports[name]?.takeIf { it.kind == ExportKind.TYPE }?.hash

    /** What else module [m] declares under [name] — what `use m::{ name }` brings in along with the type. */
    private fun othersNamed(m: TypedModule, name: String): List<String> = buildList {
        if (m.decls.any { it is TypedLetDecl && it.name == name }) add("value")
        if (m.performerDecls.any { it.name == name }) add("performer")
        if (m.effectDecls.any { it.name == name }) add("effect")
        if (m.abilityDecls.any { it.name == name }) add("ability")
    }

    /** The declaration a type is, when the checker knows it by one — or null for a structural or built-in type. */
    fun declaredOwner(t: MezzeType?): Hash? {
        val id = when (t) {
            is MezzeType.RecordType -> t.identity
            is MezzeType.VariantType -> t.identity
            is MezzeType.TypeApplication -> t.identity
            is MezzeType.NewtypeType -> t.identity
            else -> null
        }
        return (id as? TypeIdentity.Declared)?.hash
    }

    private class TypedWalk(
        val lines: List<String>,
        val add: (String, Range?, SymbolKey, Boolean, String?) -> Unit,
        val structural: MutableList<StructuralField>,
        val structuralCtors: MutableList<StructuralCtor>,
        val ctorOwner: (String) -> Hash?,
    ) {
        /**
         * The declared type a constructor [tag] is of: the checker's, when it gave the value a declared type; else the
         * one type of the project declaring that constructor (a constructor is a tag — the checker types a lone
         * `Suspended { … }` by its own shape until something asks for `Status`).
         */
        fun ctorType(t: MezzeType, tag: String, r: Range?): Hash? {
            declaredOwner(t)?.let { return it }
            val owner = ctorOwner(tag)
            if (owner == null && r != null) structuralCtors += StructuralCtor(tag, r)
            return owner
        }

        fun range(loc: Loc, name: String, last: Boolean = false) = Occurrences.nameIn(lines, loc, name, last)

        /** `.name` in [loc]: the name written right after a dot — the op of `Repo.find`, the field of `u.name`. */
        fun afterDot(loc: Loc, name: String): Range? {
            if (loc.startLine < 1 || loc.startLine > lines.size) return null
            for (ln in loc.startLine..minOf(loc.endLine, lines.size)) {
                val text = lines[ln - 1]
                val from = if (ln == loc.startLine) (loc.startCol - 1).coerceAtLeast(0) else 0
                val to = if (ln == loc.endLine) minOf(loc.endCol, text.length) else text.length
                var i = text.indexOf(".$name", from)
                while (i >= 0 && i + 1 + name.length <= to) {
                    val after = text.getOrNull(i + 1 + name.length)
                    if (after == null || !Occurrences.isIdent(after)) {
                        return Range(org.eclipse.lsp4j.Position(ln - 1, i + 1), org.eclipse.lsp4j.Position(ln - 1, i + 1 + name.length))
                    }
                    i = text.indexOf(".$name", i + 1)
                }
            }
            return null
        }

        fun structuralOf(t: MezzeType, name: String, r: Range?) {
            if (r == null) return
            when (t) {
                is MezzeType.RecordType -> structural += StructuralField(name, r, if (t.rowVar != null) null else t.fields.keys)
                is MezzeType.VarType -> structural += StructuralField(name, r, null)
                else -> {}
            }
        }

        /** The name at [r] is followed by `=` or written alone between `{`/`,` and `,`/`}`. */
        fun writtenAsField(r: Range): Boolean {
            if (Occurrences.punnedAt(lines, r)) return true
            val text = lines.getOrNull(r.end.line) ?: return false
            var i = r.end.character
            while (i < text.length && text[i] == ' ') i++
            return i < text.length && text[i] == '=' && text.getOrNull(i + 1) != '='
        }

        fun entries(es: List<TypedRecordEntry>, recordType: MezzeType, owner: Hash?, ctor: String?) {
            for (en in es) when (en) {
                is TypedRecordEntry.Field -> {
                    // Only a field written as one — `name = …`, or `{ name }` alone — not a record the checker built
                    // around a value it found there (an operator's operands).
                    val r = range(en.loc, en.name)?.takeIf { writtenAsField(it) }
                    if (owner != null) add(en.name, r, SymbolKey.Field(owner, ctor, en.name), false, null) else structuralOf(recordType, en.name, r)
                    visit(en.value)
                }
                is TypedRecordEntry.Spread -> visit(en.expr)
            }
        }

        fun pattern(p: TypedPattern?, ctorOwner: Hash? = null, ctor: String? = null) {
            when (p) {
                null -> {}
                is TypedVariantPattern -> {
                    val r = range(p.loc, p.tag)
                    val owner = ctorType(p.type, p.tag, r)
                    if (owner != null) add(p.tag, r, SymbolKey.Ctor(owner, p.tag), false, null)
                    if (owner != null && p.payload is TypedRecordPattern) pattern(p.payload, owner, p.tag) else pattern(p.payload)
                }
                is TypedRecordPattern -> {
                    val owner = ctorOwner ?: declaredOwner(p.type)
                    for (f in p.fields) {
                        val r = range(f.loc, f.name)
                        if (owner != null) add(f.name, r, SymbolKey.Field(owner, ctor, f.name), false, null)
                        else structuralOf(p.type, f.name, r)
                        pattern(f.pattern)
                    }
                }
                is TypedSeqPattern -> p.elements.forEach { pattern(it) }
                else -> {}
            }
        }

        fun visit(e: TypedExpr) {
            when (e) {
                is TypedVariantConstruct -> {
                    val r = range(e.loc, e.tag)
                    val owner = ctorType(e.type, e.tag, r)
                    if (owner != null) add(e.tag, r, SymbolKey.Ctor(owner, e.tag), false, null)
                    val pl = e.payload
                    if (owner != null && pl is TypedRecord) { entries(pl.entries, pl.type, owner, e.tag); return }
                }
                is TypedRecord -> { entries(e.entries, e.type, declaredOwner(e.type), null); return }
                is TypedRecordUpdate -> {
                    visit(e.record)
                    entries(e.updates, e.type, declaredOwner(e.record.type) ?: declaredOwner(e.type), null)
                    return
                }
                is TypedFieldAccess -> {
                    val ability = e.dispatchedAbility ?: e.abilityHash
                    if (ability != null) add(e.field, afterDot(e.loc, e.field) ?: range(e.loc, e.field, last = true), SymbolKey.Op(ability, e.field), false, null)
                    else {
                        val r = afterDot(e.loc, e.field) ?: range(e.loc, e.field, last = true)
                        val owner = declaredOwner(e.record.type)
                        if (owner != null) add(e.field, r, SymbolKey.Field(owner, null, e.field), false, null) else structuralOf(e.record.type, e.field, r)
                    }
                }
                is TypedPerformOp -> add(e.operationName, afterDot(e.loc, e.operationName) ?: range(e.loc, e.operationName), SymbolKey.Op(e.effectHash, e.operationName), false, null)
                is TypedVar -> (e.binding as? BindingRef.AbilityOp)?.let { b ->
                    add(b.opName, range(e.loc, b.opName, last = true), SymbolKey.Op(b.abilityHash, b.opName), false, null)
                }
                is TypedMatch -> {
                    visit(e.scrutinee)
                    for (c in e.cases) {
                        c.patterns.forEach { pattern(it) }
                        for (ilb in c.ifLetBindings) { pattern(ilb.pattern); visit(ilb.expr) }
                        c.guard?.let { visit(it) }
                        visit(c.body)
                    }
                    return
                }
                else -> {}
            }
            e.forEachChild { visit(it) }
        }
    }
}
