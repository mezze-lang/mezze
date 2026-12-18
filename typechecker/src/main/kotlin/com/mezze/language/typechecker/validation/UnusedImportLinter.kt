package com.mezze.language.typechecker.validation

import com.mezze.language.parsedast.*
import com.mezze.language.parsedast.diagnostics.WarningCode

/**
 * #84 linter: [WarningCode.W0102_UNUSED_IMPORT] — an imported name that is never
 * referenced anywhere in the module. Computed purely from the parsed AST.
 *
 * Deliberately PERMISSIVE about what counts as "referenced": it collects every
 * name-like token from expressions AND type annotations AND effect/ability
 * clauses. A false negative (missing an unused import) is fine; a false positive
 * (flagging an import that IS used, e.g. one used only in a type signature) is
 * not, so when in doubt we treat a name as referenced.
 *
 * `pub use` re-exports are never flagged — the whole point of a re-export is to
 * expose a name this module doesn't itself use.
 */
object UnusedImportLinter {

    data class Finding(
        val message: String,
        val loc: Loc,
        val code: WarningCode,
        /** The edit that removes it: the item with its separator, or the whole `use` when it is the only one. */
        val fixHints: List<com.mezze.language.parsedast.diagnostics.FixHint> = emptyList(),
    )

    /**
     * Whether [name], imported from [modulePath], is in scope without the import: an ability of a module the
     * prelude brings into every module that has one.
     */
    fun inScopeThroughPrelude(modulePath: String, name: String): Boolean =
        com.mezze.language.typechecker.ModuleResolver.isPreludeModule(modulePath) &&
            modulePath in com.mezze.language.typechecker.module.ImportHints.stdlibExporters(
                name, com.mezze.language.typechecker.module.ExportedItemType.ABILITY,
            )

    /** What removes [item] from [decl]: the item and the `, ` beside it, or the whole `use` when it is the only item. */
    private fun removal(decl: ParsedUseDecl, path: ParsedUsePath.Selective, item: ParsedImportItem): com.mezze.language.parsedast.diagnostics.FixHint {
        val local = item.alias ?: item.name
        val span = com.mezze.language.typechecker.module.ImportHints.itemRemoval(decl.loc, path.items.map { it.loc }, item.loc)
        return com.mezze.language.parsedast.diagnostics.FixHint.RemoveRange(
            span, if (path.items.size == 1) "Remove the `use` of `$local`" else "Remove `$local` from the `use`",
        )
    }

    /**
     * @param abilityOperations local ability name → the method names it
     *   declares. An ability is imported to make its methods callable, and the
     *   methods are called by their OWN name (`x.from_json {}`), never by the
     *   ability's — so a purely syntactic scan sees the ability name nowhere and
     *   wrongly reports it unused, then "fixing" it breaks the build. Supplied
     *   by the typechecker, which has resolved the imports; an empty map (a
     *   caller with no resolution, e.g. a parser-only lint) simply falls back to
     *   the syntactic check.
     */
    fun lint(
        module: ParsedModule,
        abilityOperations: Map<String, Set<String>> = emptyMap(),
        implementedAbilities: (ParsedUseDecl) -> Set<String> = { emptySet() },
        /** Whether the module has the prelude: then an import of one of its abilities is unnecessary. */
        prelude: Boolean = false,
        /** Each imported performer's local name to the effect it handles. */
        performerEffects: Map<String, String> = emptyMap(),
        /** Each effect a top-level function of this module performs and leaves unhandled, to that function's name. */
        unhandledEffects: Map<String, String> = emptyMap(),
    ): List<Finding> {
        val referenced = HashSet<String>()
        for (decl in module.decls) collectReferenced(decl, referenced)

        // An ability whose method was called counts as used, even though its own
        // name never appears. `referenced` already contains every `.member` name
        // (collected below), so a dedicated method-name pass is unnecessary —
        // matching an ability's ops against it is enough.
        for ((abilityName, ops) in abilityOperations) {
            if (ops.any { it in referenced }) referenced.add(abilityName)
        }

        val namedReceivers = HashSet<String>().also { into ->
            fun walk(e: ParsedExpr) {
                if (e is ParsedMemberAccess) when (val r = e.receiver) {
                    is ParsedIdentifier -> if (!r.isQualified) into += r.localName
                    is ParsedVariantConstruct -> if (r.value == null) into += r.constructor
                    else -> {}
                }
                e.forEachChild(::walk)
            }
            for (d in module.decls) d.forEachExpr(::walk)
        }
        val out = mutableListOf<Finding>()
        for (decl in module.decls) {
            if (decl !is ParsedUseDecl) continue // ParsedPubUseDecl is a deliberate re-export
            // Only selective imports are checked (see unusedItems); a whole-module
            // `use` is left alone. One finding PER unused item, pointed at that
            // item's own loc — so an editor faints ONLY the unused name, not the
            // whole `use a::{ used, unused }` line (B-1).
            val path = decl.path
            if (path !is ParsedUsePath.Selective) continue
            // An ability the prelude brings is in scope already: importing it adds nothing, used or not.
            val modulePath = path.modulePath.toString()
            // Not an ability named as a receiver (`Default.default {}`): such a call resolves its impl only with the
            // ability imported by name today, so removing the import breaks the program.
            val needless = if (!prelude) emptySet() else path.items.filter {
                it.alias == null && inScopeThroughPrelude(modulePath, it.name) && it.name !in namedReceivers
            }.toSet()
            for (item in needless) out.add(Finding(
                message = "Unnecessary import: `${item.name}` is the standard library's ability ($modulePath), " +
                    "always in scope through the prelude. Remove it from the `use` clause.",
                loc = item.loc,
                code = WarningCode.W0105_UNNECESSARY_IMPORT,
                fixHints = listOf(removal(decl, path, item)),
            ))
            // BUG 49b: importing ANYTHING from a module brings its impls into
            // dispatch. When that module implements an ability this module USES
            // and no item is named, the `use` is load-bearing as a whole —
            // deleting it turned a working program into V0402.
            if (isLoadBearingForDispatch(decl, path, referenced, implementedAbilities)) continue
            for (item in unusedItemNodes(path, referenced)) {
                if (item in needless) continue
                val local = item.alias ?: item.name
                // A performer imported for an effect the module performs and nothing handles: the `perform` is
                // what is missing, not the import — removing it would remove the fix.
                val effect = performerEffects[local]
                val performer = effect?.let { unhandledEffects[it] }
                if (effect != null && performer != null) {
                    out.add(Finding(
                        message = "'$local' is imported but never installed: `$performer` performs `$effect` and nothing " +
                            "handles it. Run its body under the performer: `perform $local in …`",
                        loc = item.loc,
                        code = WarningCode.W0102_UNUSED_IMPORT,
                    ))
                    continue
                }
                out.add(Finding(
                    message = "Unused import: '$local' is never referenced in this module. " +
                        "Remove it from the `use` clause.",
                    loc = item.loc,
                    code = WarningCode.W0102_UNUSED_IMPORT,
                    fixHints = listOf(removal(decl, path, item)),
                ))
            }
        }
        return out
    }

    /**
     * For a `use` decl at [useLoc]'s start line, the local names it imports that
     * are never referenced. Empty if the decl isn't a selective `use` or nothing
     * is unused. Lets the LSP build a surgical "remove just these items" fix
     * instead of deleting a whole line that still has used imports.
     */
    /**
     * The unused items of ONE `use` clause. Callers must pass the same
     * ability name → operation names map [lint] gets: an ability imported only so
     * its methods resolve (`j.from_json {}`) has its own name nowhere in the
     * source, and dropping it breaks the build. A caller that recomputes this
     * without the map — as the LSP's remove-unused-import fix used to — deletes
     * imports the diagnostic never flagged.
     */
    fun unusedItemsFor(
        module: ParsedModule,
        useDecl: ParsedUseDecl,
        abilityOperations: Map<String, Set<String>> = emptyMap(),
        implementedAbilities: (ParsedUseDecl) -> Set<String> = { emptySet() },
    ): List<String> {
        val referenced = HashSet<String>()
        for (decl in module.decls) collectReferenced(decl, referenced)
        for ((abilityName, ops) in abilityOperations) {
            if (ops.any { it in referenced }) referenced.add(abilityName)
        }
        val path = useDecl.path
        if (path is ParsedUsePath.Selective &&
            isLoadBearingForDispatch(useDecl, path, referenced, implementedAbilities)) return emptyList()
        return unusedItems(useDecl, referenced)
    }

    /**
     * The local names a `use` decl brings into scope that are NOT referenced.
     *
     * Only SELECTIVE imports (`use x::{a, b}`) are checked — a selective import
     * names specific things the author means to use directly, so an unreferenced
     * item is a real signal. A whole-module import (`use std::int`) is left
     * alone: it commonly exists to bring ability *impls* / instances into scope
     * (e.g. `use std::abilities::sized`, the `_prelude` barrel), which are used
     * implicitly by resolution and never appear by name — flagging those would
     * be a false positive.
     */
    private fun isLoadBearingForDispatch(
        decl: ParsedUseDecl,
        path: ParsedUsePath.Selective,
        referenced: Set<String>,
        implementedAbilities: (ParsedUseDecl) -> Set<String>,
    ): Boolean {
        if (path.items.any { (it.alias ?: it.name) in referenced }) return false
        return implementedAbilities(decl).any { it in referenced }
    }

    private fun unusedItems(decl: ParsedUseDecl, referenced: Set<String>): List<String> =
        when (val path = decl.path) {
            is ParsedUsePath.Module -> emptyList()
            is ParsedUsePath.Selective -> unusedItemNodes(path, referenced).map { it.alias ?: it.name }
        }

    /**
     * The import ITEMS of a selective `use` that are never referenced — the item
     * nodes themselves, so a caller can point a diagnostic at each one's own loc.
     * `unusedItems` is the local-name projection of this; both must agree, so they
     * share this one filter.
     */
    private fun unusedItemNodes(
        path: ParsedUsePath.Selective,
        referenced: Set<String>,
    ): List<ParsedImportItem> =
        path.items.filter { item ->
            val local = item.alias ?: item.name
            // A `~` name is the compiler's own import — for a quote, or for a
            // name a macro's expansion uses — never written, so never the
            // author's to remove.
            local !in referenced && !local.startsWith("~")
        }

    // ── reference collection ─────────────────────────────────────────────

    private fun collectReferenced(decl: ParsedDecl, into: MutableSet<String>) {
        when (decl) {
            is ParsedLetDecl -> {
                decl.typeAnnotation?.let { collectTypeRefs(it, into) }
                collectExprRefs(decl.value, into)
            }
            is ParsedTopLevelExpr -> collectExprRefs(decl.expression, into)
            is ParsedTypeDecl -> collectTypeDefRefs(decl.definition, into)
            is ParsedAbilityDecl -> for (op in decl.operations) {
                collectTypeRefs(op.paramType, into); collectTypeRefs(op.returnType, into)
                op.effects?.let { into.addAll(it.allEffectNames) }
                collectAbilityConstraintRefs(op.abilityConstraints, into)
            }
            is ParsedEffectDecl -> for (op in decl.operations) {
                collectTypeRefs(op.paramType, into); collectTypeRefs(op.returnType, into)
                into.addAll(op.effects)
            }
            is ParsedPerformerDecl -> {
                // The effect this performer implements may itself be an import.
                decl.effect.qualifier?.segments?.firstOrNull()?.let { into.add(it) }
                into.add(decl.effect.localName)
                for (op in decl.operations) collectExprRefs(op.implementation, into)
            }
            is ParsedImplAbilityDecl -> {
                // `impl Format for Str UrlParamFmt where { ... }` references the
                // ability name, the target types, and everything in the bodies —
                // all of which may be selective imports.
                decl.abilityRef?.let {
                    into.add(it.localName)
                    it.qualifier?.segments?.firstOrNull()?.let { q -> into.add(q) }
                }
                for (t in decl.targetTypes) collectTypeRefs(t, into)
                for (t in decl.abilityTypeArgs) collectTypeRefs(t, into)
                for (op in decl.operations) {
                    op.paramType?.let { collectTypeRefs(it, into) }
                    op.returnType?.let { collectTypeRefs(it, into) }
                    collectAbilityConstraintRefs(op.abilityConstraints, into)
                    collectExprRefs(op.implementation, into)
                }
            }
            else -> {}
        }
    }

    private fun collectAbilityConstraintRefs(
        constraints: List<ParsedFnAbilityConstraint>, into: MutableSet<String>
    ) {
        for (ac in constraints) {
            into.add(ac.abilityName)
            for (a in ac.typeArgs) collectTypeRefs(a, into)
        }
    }

    /** Type-annotation refs reachable from a `type`/`newtype` definition. */
    private fun collectTypeDefRefs(def: ParsedTypeDef, into: MutableSet<String>) {
        when (def) {
            is ParsedRecordDef -> for (f in def.fields) collectTypeRefs(f.type, into)
            is ParsedVariantDef -> for (c in def.constructors) c.dataType?.let { collectTypeRefs(it, into) }
            is ParsedNewtypeDef -> collectTypeRefs(def.wrappedType, into)
            is ParsedTypeAliasDef -> collectTypeRefs(def.aliasedType, into)
        }
    }

    /**
     * A false W0102 is worse than a missed one — acting on it deletes an import the
     * code needs. So the recursion is NOT written per node: each arm contributes
     * only the names that node owns, and every sub-expression is reached through
     * [ParsedExpr.children], the one walker that is exhaustive by construction.
     *
     * Written out by hand, this walk treated `ParsedStringLit` as a leaf and so
     * never saw the references inside `"$( … )"` holes — the #160 shape, reported
     * to the user as "'sum' is never referenced in this module".
     *
     * The `when` stays exhaustive: it is the list of nodes that OWN a name, and a
     * new node kind must be classified here before it compiles.
     */
    private fun collectExprRefs(expr: ParsedExpr, into: MutableSet<String>) {
        when (expr) {
            is ParsedIdentifier -> {
                into.add(expr.localName)
                expr.qualifier?.segments?.firstOrNull()?.let { into.add(it) }
            }
            is ParsedVariantConstruct -> into.add(expr.constructor)
            is ParsedNewtypeConstruct -> into.add(expr.typeName)
            is ParsedLambda -> {
                // Annotations are not expressions, so children() cannot reach them.
                (expr.params as? ParsedLambdaParams.Typed)?.fields?.forEach { collectTypeRefs(it.type, into) }
                expr.returnType?.let { collectTypeRefs(it, into) }
                collectAbilityConstraintRefs(expr.abilityConstraints, into)
            }
            is ParsedMemberAccess ->
                // The member name matters: `x.from_json {}` is how an ability's
                // method is referenced, and the import-usage check keys ability
                // liveness off exactly these names.
                into.add(expr.member)
            is ParsedDo ->
                // Same as ParsedLambda: the `let x : T = …` annotations are not
                // sub-expressions. The statement VALUES come from children().
                for (stmt in expr.statements) {
                    if (stmt is ParsedStatement.Let) stmt.typeAnnotation?.let { collectTypeRefs(it, into) }
                }
            is ParsedPerform -> for (h in expr.handlers) {
                into.add(h.performer.localName)
                h.performer.qualifier?.segments?.firstOrNull()?.let { into.add(it) }
            }
            is ParsedEffectCall -> {
                into.add(expr.operation.localName)
                expr.operation.qualifier?.segments?.firstOrNull()?.let { into.add(it) }
            }
            // A macro is used by its name; what it expanded to is reached below.
            is ParsedMacroCall -> {
                into.add(expr.macro.localName)
                expr.macro.qualifier?.segments?.firstOrNull()?.let { into.add(it) }
            }
            // Own no name; their sub-expressions are reached below.
            is ParsedFunctionCall, is ParsedBinaryOp, is ParsedPipe, is ParsedParens, is ParsedQuote,
            is ParsedRecordLit, is ParsedSeqLit, is ParsedIf, is ParsedMatch,
            is ParsedIntLit, is ParsedNatLit, is ParsedFloatLit, is ParsedFracLit,
            is ParsedStringLit, is ParsedCharLit, is ParsedPipePlaceholder -> {}
        }
        expr.forEachChild { collectExprRefs(it, into) }
    }

    /**
     * Same shape as [collectExprRefs], and for the same reason: written by hand,
     * this stopped at the arrow and missed the annotations hanging off the effect
     * row (`<Exception having 'error = Map Str Int>`) and the `with` clause's
     * associated-type bindings (`with Format 'a having 'out = Map Str Int`).
     */
    private fun collectTypeRefs(t: ParsedTypeAnnotation, into: MutableSet<String>) {
        when (t) {
            is ParsedNamedType -> into.add(t.name)
            is ParsedQualifiedType -> {
                t.modulePath.firstOrNull()?.let { into.add(it) }
                into.add(t.typeName)
            }
            is ParsedTypeApp -> into.add(t.constructor)
            is ParsedFunctionType -> {
                t.effects?.let { into.addAll(it.allEffectNames) }
                for (ac in t.abilityConstraints) into.add(ac.abilityName)
            }
            // Own no name; their sub-annotations are reached below.
            is ParsedRecordType, is ParsedVariantType, is ParsedSeqType -> {}
        }
        for (child in t.children()) collectTypeRefs(child, into)
    }
}
