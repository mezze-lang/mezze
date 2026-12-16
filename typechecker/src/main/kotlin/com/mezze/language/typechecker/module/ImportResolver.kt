package com.mezze.language.typechecker.module

import com.mezze.language.ast.*
import com.mezze.language.parsedast.*
import com.mezze.language.parsedast.Visibility
import com.mezze.language.typechecker.ProgramIndex
import com.mezze.language.typedast.Hash
import com.mezze.language.typedast.TypedExpr
import com.mezze.language.typedast.TypedLambda
import com.mezze.language.typedast.TypedModule as TypedAstModule
import com.mezze.language.typechecker.util.parsedUsePathToCore

class ImportResolver(
    private val loader: ModuleLoader,
    private val typeChecker: ModuleTypeChecker? = null
) {
    /**
     * Names that two `use` statements would both bind to DIFFERENT declarations.
     *
     * Compares the declaration's content hash, so a `pub use` re-export — one
     * declaration reached by several paths — is not a collision. A declaration
     * with no hash is skipped rather than guessed at: reporting a collision we
     * cannot prove would refuse working programs.
     */
    private fun ambiguousImportedNames(
        accumulated: ModuleImportContext,
        incoming: ModuleImportContext,
        incomingPath: String,
    ): List<ModuleError> = buildList {
        // Each declaration's own file is the most useful thing to name: the
        // import path says where a name was reached FROM, the file says where
        // the declaration lives, and with a re-export those differ.
        fun declaredIn(file: String, fallback: String) = file.ifEmpty { fallback }

        for ((name, incomingEffect) in incoming.importedEffects) {
            val existing = accumulated.importedEffects[name] ?: continue
            val a = existing.contentHash ?: continue
            val b = incomingEffect.contentHash ?: continue
            if (a != b) {
                add(ModuleError.AmbiguousImportedName(
                    "effect", name,
                    declaredIn(existing.loc.file, "an earlier import"),
                    declaredIn(incomingEffect.loc.file, incomingPath),
                ))
            }
        }
        for ((name, incomingAbility) in incoming.importedAbilities) {
            val existing = accumulated.importedAbilities[name] ?: continue
            val a = existing.contentHash ?: continue
            val b = incomingAbility.contentHash ?: continue
            if (a != b) {
                add(ModuleError.AmbiguousImportedName(
                    "ability", name,
                    declaredIn(existing.loc.file, "an earlier import"),
                    declaredIn(incomingAbility.loc.file, incomingPath),
                ))
            }
        }
        // A TYPE or a VALUE written in two `use` groups: the same question, and a
        // map union answered it with whichever line came last. Only names both
        // imports WRITE — a type another import merely brought along yields to a
        // written one (ModuleImportContext.selectedTypeNames), and two of those
        // are refused where the bare name is used, not here.
        for (name in incoming.selectedTypeNames) {
            if (name !in accumulated.selectedTypeNames) continue
            val existing = accumulated.importedTypes[name] ?: continue
            val incomingType = incoming.importedTypes[name] ?: continue
            val a = existing.contentHash ?: continue
            val b = incomingType.contentHash ?: continue
            if (a != b) {
                add(ModuleError.AmbiguousImportedName(
                    "type", name,
                    accumulated.typeOrigins[name] ?: declaredIn(existing.loc.file, "an earlier import"),
                    incoming.typeOrigins[name] ?: declaredIn(incomingType.loc.file, incomingPath),
                ))
            }
        }
        for ((name, incomingBinding) in incoming.importedBindings) {
            if (incomingBinding.isQualified) continue
            val existing = accumulated.importedBindings[name] ?: continue
            if (existing.isQualified || existing.contentHash == incomingBinding.contentHash) continue
            add(ModuleError.AmbiguousImportedName(
                "value", name, existing.modulePath, incomingBinding.modulePath,
            ))
        }
    }

    fun resolveImports(module: ParsedModule): ImportResolutionResult {
        val errors = mutableListOf<ModuleError>()
        val errorsAt = mutableListOf<Loc?>()
        val seenOrigins = HashSet<ErrorOrigin>()
        var importContext = ModuleImportContext.empty()
        val loadedModules = mutableMapOf<ModulePath, TypedModuleResult>()

        for (decl in module.decls) {
            val (usePath, alias, isPublic, loc) = when (decl) {
                is ParsedUseDecl -> UseInfo(
                    parsedUsePathToCore(decl.path), decl.alias, false,
                    decl.loc
                )
                is ParsedPubUseDecl -> UseInfo(
                    parsedUsePathToCore(decl.path), decl.alias, true,
                    decl.loc
                )
                else -> continue
            }
            // Where its segments are written: what a "module not found" points at.
            val segmentLocs = (decl as? ParsedUseDecl)?.path?.segmentLocs ?: (decl as? ParsedPubUseDecl)?.path?.segmentLocs ?: emptyList()
            val result = processUseDeclaration(usePath, alias, isPublic, loc, segmentLocs)
            when (result) {
                is ProcessResult.Success -> {
                    // Two `use` statements may not bring DIFFERENT declarations
                    // into scope under one name. Effects and abilities take no
                    // `pub` — they "must be usable in type signatures across
                    // modules" — so identity is keyed by name and two modules
                    // may each declare `Tick`. Declaring both is fine; importing
                    // both is not, because no use site can say which is meant,
                    // and `merge` below is a map union where the second simply
                    // wins.
                    //
                    // On CONTENT HASH, not name: a `pub use` re-export carries
                    // one declaration through several paths and stays legal.
                    // `usePath` is a sealed UsePath whose Selective variant has no
                    // single rendered path, so the resolved module is the label.
                    val incomingLabel = result.modules.firstOrNull()?.modulePath ?: "another import"
                    ambiguousImportedNames(importContext, result.context, incomingLabel).forEach { errors += it; errorsAt += null }
                    importContext = importContext.merge(result.context)
                    result.modules.forEach { loadedModules[ModulePath.parse(it.modulePath)] = it }
                }
                is ProcessResult.Failure -> {
                    for (e in result.errors) {
                        // A diagnostic reached through two imports is reported once,
                        // through the first: without this, once per import path.
                        errors += when (e) {
                            is ModuleError.ImportedModuleFailed ->
                                e.copy(diagnostics = e.diagnostics.filter { d -> d.origin.let { it == null || seenOrigins.add(it) } })
                            is ModuleError.ImportedModuleIncomplete ->
                                e.copy(diagnostics = e.diagnostics.filter { d -> d.origin.let { it == null || seenOrigins.add(it) } })
                            else -> e
                        }
                        errorsAt += loc
                    }
                    // What it imported all the same is in scope, as any import's is.
                    result.context?.let { partial ->
                        val incomingLabel = result.modules.firstOrNull()?.modulePath ?: "another import"
                        ambiguousImportedNames(importContext, partial, incomingLabel).forEach { errors += it; errorsAt += null }
                        importContext = importContext.merge(partial)
                        result.modules.forEach { loadedModules[ModulePath.parse(it.modulePath)] = it }
                    }
                }
            }
        }

        return if (errors.isEmpty()) {
            ImportResolutionResult.Success(importContext, loadedModules)
        } else {
            // Carry the partial context + loaded modules so the caller can still
            // typecheck the body from the imports that resolved.
            ImportResolutionResult.Failure(errors, importContext, loadedModules, errorsAt)
        }
    }

    private data class UseInfo(
        val path: UsePath,
        val alias: String?,
        val isPublic: Boolean,
        val loc: Loc?
    )

    private fun processUseDeclaration(
        usePath: UsePath,
        alias: String?,
        isPublic: Boolean,
        sourceLoc: Loc?,
        segmentLocs: List<Loc>,
    ): ProcessResult {
        return when (usePath) {
            is ModulePath -> {
                processModulePath(usePath, alias, isPublic, sourceLoc, segmentLocs)
            }
            is SelectivePath -> {
                processSelectivePath(usePath, isPublic, sourceLoc, segmentLocs)
            }
        }
    }

    private fun processModulePath(
        path: ModulePath,
        alias: String?,
        isPublic: Boolean,
        sourceLoc: Loc? = null,
        segmentLocs: List<Loc> = emptyList(),
    ): ProcessResult {
        if (!loader.getResolver().canAccessInternal(null, path)) {
            return ProcessResult.Failure(
                listOf(ModuleError.InternalModuleAccess("", path.fullPath, sourceLoc))
            )
        }

        val loadResult = loader.loadModule(path)
        val modulePath = path.fullPath

        return when (loadResult) {
            is ModuleLoadResult.Success -> {
                var module = loadResult.module

                // What a module it imports, with syntax errors, makes it fail by: then it is imported as checked.
                var failedImpls: List<FailedImpl> = emptyList()
                // What checked of it, when not all of it did: what is read of it here.
                var readAs: LoadedModule? = null
                var importsIncomplete: List<com.mezze.language.typechecker.TypeChecker.TypeCheckError> = emptyList()
                // Its declarations that failed to check, when the rest of it did: what it would declare but does not.
                var unchecked: Map<String, Unparsed> = emptyMap()
                val typedModule = typeChecker?.let { checker ->
                    cycleClosedBy(module.modulePath, sourceLoc)?.let { return it }
                    val typeCheckResult = checker.typeCheckModule(module)
                    when (typeCheckResult) {
                        is ModuleTypeCheckResult.Success -> typeCheckResult.module
                        is ModuleTypeCheckResult.Failure -> typeCheckResult.partial?.also {
                            importsIncomplete = diagnosticsOf(typeCheckResult.errors)
                            unchecked = typeCheckResult.unavailable
                            failedImpls = typeCheckResult.failedImpls
                            // What failed is not what an importer reads of it: the rest, as checked.
                            typeCheckResult.checkedPart?.let { part -> module = part; readAs = part }
                        }
                            ?: return failedImport(modulePath, typeCheckResult.errors, module)
                    }
                }

                val qualifierName = alias ?: path.segments.lastOrNull()
                if (module.syntaxErrors != null || importsIncomplete.isNotEmpty()) {
                    val ownExports = typedModule?.exports?.takeIf { it.isNotEmpty() || unchecked.isNotEmpty() } ?: module.exports
                    val exportsToUse = reexportedExports(module, mutableSetOf()).mapValues { (_, v) -> v.second } + ownExports
                    val context = buildContextFromExports(exports = exportsToUse, modulePath = modulePath, alias = qualifierName, isQualified = true, given = readAs)
                    return incomplete(module, emptyList(), context, typedModule, qualifierName, importsIncomplete, unchecked, failedImpls)
                }

                // Everything below is a function of the module as checked, its
                // qualifier and the view of the sources: shared by its importers.
                // (Not where it re-exports: that reads other modules' surfaces too.)
                val shared = typedModule?.takeIf { !module.reexports }
                val sharedKey = com.mezze.language.typechecker.ModuleResolver.checkEpoch(loader.getResolver().world) to qualifierName
                shared?.importedWhole?.get(sharedKey)?.let { return ProcessResult.Success(context = it, module = typedModule) }

                val ownExports = typedModule?.exports?.takeIf { it.isNotEmpty() } ?: module.exports
                // What the module re-exports is part of its surface: `use mid` then
                // `mid::greet` must see what `use mid::{ greet }` sees. The module's
                // OWN exports win on a name clash — a module that declares `greet`
                // and also re-exports one means its own.
                val reexports = reexportedExports(module, mutableSetOf())
                    .mapValues { (_, v) -> v.second }
                val exportsToUse = reexports + ownExports

                var context = buildContextFromExports(
                    exports = exportsToUse,
                    modulePath = modulePath,
                    alias = qualifierName,
                    isQualified = true,
                    given = readAs,
                )

                // `xs.length {}` render as `'a`. (See issue #213.)
                // Named `typedAst` rather than `module`: a LoadedModule called
                // `module` is already in scope here, and the two are different
                // things — the loaded module and the typed AST inside its result.
                // Kept with a cached module's interface; harvested from the typed
                // AST otherwise. Either way the same facts.
                val ops = typedModule?.inherentOps
                    ?: typedModule?.typedShell?.let { harvestInherentImplOps(it, exportsToUse) }
                if (ops != null) {
                    val opTypes = ops.returnTypes
                    if (opTypes.isNotEmpty()) {
                        context = context.copy(inherentImplOpReturnTypes = opTypes)
                    }
                    // Same harvest, but for param-record types (#230). Without
                    // this, `nums.all { p = 5 }` typechecks because `p` was
                    // registered as a free TypeVar — anything unifies.
                    val opParamTypes = ops.paramTypes
                    if (opParamTypes.isNotEmpty()) {
                        context = context.copy(inherentImplOpParamTypes = opParamTypes)
                    }
                    // #181: harvest effect rows so impl methods whose
                    // bodies perform effects keep that effect-row across
                    // the module boundary.
                    val opEffects = ops.effects
                    if (opEffects.isNotEmpty()) {
                        context = context.copy(inherentImplOpEffects = opEffects)
                    }
                    // Harvest inferred ability constraints (`with FromJson 'a Str`,
                    // etc.) so a `.decode {}`-style target-directed op re-surfaces
                    // them at the call site (else the decode target never pins).
                    val opConstraints = ops.constraints
                    if (opConstraints.isNotEmpty()) {
                        context = context.copy(inherentImplOpConstraints = opConstraints)
                    }
                }

                if (shared != null) {
                    // One view at a time is kept.
                    if (shared.importedWhole.keys.any { it.first != sharedKey.first }) shared.importedWhole.keys.removeIf { it.first != sharedKey.first }
                    context = shared.importedWhole.putIfAbsent(sharedKey, context) ?: context
                }

                ProcessResult.Success(
                    context = context,
                    module = typedModule
                )
            }
            is ModuleLoadResult.Failure -> failedLoad(modulePath, loadResult.errors.map { explainNotFound(it, path.segments, segmentLocs, sourceLoc, alias) })
        }
    }

    /**
     * A "module not found" for a `use` of [segments], said of the segment that is
     * wrong: which one, what its folder holds instead, the closest of those — or,
     * when the last segment is a name its module exports rather than a module
     * (`use std::option::Option`), that, and the `use` that imports it.
     *
     * Anything else, and a path whose every segment exists, is returned as it is.
     */
    private fun explainNotFound(e: ModuleError, segments: List<String>, segmentLocs: List<Loc>, useLoc: Loc?, alias: String? = null): ModuleError {
        if (e !is ModuleError.ModuleNotFound || e.missing != null || segments.isEmpty()) return e
        // A catalog that cannot be read (no stdlib list, an unreadable project) says nothing more.
        return runCatching { explainNotFoundIn(loader.getResolver().catalog, e, segments, segmentLocs, useLoc, alias) }.getOrNull() ?: e
    }

    private fun explainNotFoundIn(
        catalog: ModuleCatalog,
        e: ModuleError.ModuleNotFound,
        segments: List<String>,
        segmentLocs: List<Loc>,
        useLoc: Loc?,
        alias: String?,
    ): ModuleError {
        var known = 0
        while (known < segments.size && catalog.isModuleOrFolder(segments.take(known + 1))) known++
        if (known == segments.size) {
            // Every segment exists, and the whole is a folder: name its modules.
            val inside = catalog.childrenOf(segments).toList()
            if (inside.isEmpty()) return e
            val path = segments.joinToString("::")
            return e.copy(
                missing = ModuleError.MissingSegment(segments.size - 1, segments.last(), path, inside, emptyList(), folder = true),
                loc = segmentLocs.lastOrNull()?.takeIf { segmentLocs.size == segments.size } ?: useLoc,
            )
        }
        val segmentLoc = segmentLocs.getOrNull(known)?.takeIf { segmentLocs.size == segments.size }
        val parent = segments.take(known)
        val parentPath = parent.joinToString("::")
        val bad = segments[known]
        // The last segment, under a module that exports it: a name, not a module.
        if (known == segments.size - 1 && known > 0) {
            catalog.exportsOf(parentPath)?.firstOrNull { it.name == bad }?.let { item ->
                val rewritten = "use $parentPath::{ $bad${alias?.let { " as $it" } ?: ""} }"
                return e.copy(
                    missing = ModuleError.MissingSegment(
                        known, bad, parentPath, emptyList(), emptyList(),
                        item = item.name to item.kind, rewrittenUse = rewritten, useLoc = useLoc,
                    ),
                    loc = segmentLoc ?: useLoc,
                )
            }
        }
        // The last segment, a built-in type or constructor: `use std::option::Option` imports what is always in scope.
        if (known == segments.size - 1 && (com.mezze.language.ast.BuiltinTypes.isReservedTypeName(bad) ||
                bad in com.mezze.language.ast.BuiltinTypeDocs.constructors)
        ) return ModuleError.BuiltinImport(parentPath, bad, segmentLoc ?: useLoc, useLoc)
        val siblings = catalog.childrenOf(parent).toList()
        val closest = NameSuggest.closest(bad, siblings, 3)
        // The whole path with each wrong segment spelled the closest way, when that is a module.
        val corrected = closest.firstOrNull()?.let { fix ->
            var path = parent + fix
            for (seg in segments.drop(known + 1)) {
                path = path + (if (catalog.isModuleOrFolder(path + seg)) seg
                    else NameSuggest.closest(seg, catalog.childrenOf(path), 1).firstOrNull() ?: return@let null)
            }
            path.joinToString("::").takeIf { it in catalog.modules }
        }
        return e.copy(
            missing = ModuleError.MissingSegment(known, bad, parentPath, siblings, closest, correctedPath = corrected),
            loc = segmentLoc ?: useLoc,
        )
    }

    /**
     * A `use` of [modulePath], which failed with [errors]: the module's own
     * diagnostics, as it reported them, for the importer to report once each.
     */
    private fun failedImport(modulePath: String, errors: List<ModuleTypeCheckResult.TypeCheckError>, module: LoadedModule? = null) =
        ProcessResult.Failure(listOf(ModuleError.ImportedModuleFailed(modulePath, syntaxDiagnostics(module?.syntaxErrors) + diagnosticsOf(errors))))

    /** A module's errors as it said them, for its importer to report once each. */
    private fun diagnosticsOf(errors: List<ModuleTypeCheckResult.TypeCheckError>) = errors.map { e ->
        e.diagnostic ?: com.mezze.language.typechecker.TypeChecker.TypeCheckError(
            phase = e.phase, message = e.message, loc = e.loc, code = e.code, origin = e.origin,
        )
    }

    /**
     * A `use` of [module], which has syntax errors, or declarations that failed to check: what parsed
     * and checked is imported ([context]); the importer reports each error once, where it is, and is
     * told at its `use` that the module is incomplete — with [errors], this `use`'s own (a name that
     * did not parse or check, among them).
     */
    private fun incomplete(
        module: LoadedModule,
        errors: List<ModuleError>,
        context: ModuleImportContext,
        typedModule: TypedModuleResult?,
        qualifier: String?,
        /** Its own type errors, and the errors of modules it imports, which it was checked against what parsed of. */
        imported: List<com.mezze.language.typechecker.TypeChecker.TypeCheckError>,
        /** Its declarations that failed to check (or use one that did). */
        unchecked: Map<String, Unparsed>,
        /** Its impls that failed to check (or use a declaration that did). */
        failedImpls: List<FailedImpl>,
    ): ProcessResult.Failure = ProcessResult.Failure(
        listOf(ModuleError.ImportedModuleIncomplete(module.modulePath, syntaxDiagnostics(module.syntaxErrors) + imported, module.unparsed + unchecked, qualifier, failedImpls = failedImpls)) + errors,
        context,
        listOfNotNull(typedModule),
    )

    /** Every syntax error of a module, each as the parser said it and where: one origin each, so an importer keeps one copy of each. */
    private fun syntaxDiagnostics(e: ModuleError.ParseError?): List<com.mezze.language.typechecker.TypeChecker.TypeCheckError> =
        if (e == null) emptyList() else (listOf(e) + e.more).filter { it.loc != null }.mapIndexed { i, p ->
            com.mezze.language.typechecker.TypeChecker.TypeCheckError(
                phase = "Parse",
                message = p.detail ?: p.message,
                loc = p.loc,
                // As the parser says it of a file it is given: its code, where it has one.
                code = p.parseCode,
                hints = p.parseHints,
                origin = ErrorOrigin(p.modulePath, i),
            )
        }

    /**
     * A `use` of [modulePath], which could not be loaded. A module that does not
     * parse has that as its own diagnostic, where the parser said it: reported once,
     * like any other module's, and not again by each importer.
     */
    private fun failedLoad(modulePath: String, errors: List<ModuleError>) = ProcessResult.Failure(errors.map { e ->
        if (e !is ModuleError.ParseError || e.loc == null) return@map e
        // Every syntax error of the module, not only the first the parser met.
        ModuleError.ImportedModuleFailed(modulePath, syntaxDiagnostics(e))
    })

    /**
     * The import cycle a `use` of [modulePath] at [at] closes, or null when it
     * closes none. Named from its least module, so every module of a cycle names
     * it alike, with each module's `use` of the next.
     */
    private fun cycleClosedBy(modulePath: String, at: Loc?): ProcessResult.Failure? {
        val members = typeChecker?.cycleThrough(modulePath) ?: return null
        val importer = members.last()
        val start = members.indices.minBy { members[it] }
        val cycle = members.drop(start) + members.take(start)
        val uses = cycle.indices.mapNotNull { i ->
            val from = cycle[i]
            val to = cycle[(i + 1) % cycle.size]
            if (from == importer && to == modulePath) at else useOf(from, to)
        }
        return ProcessResult.Failure(listOf(ModuleError.CircularDependency(cycle + cycle.first(), uses)))
    }

    /** Where module [from] imports module [to]: its first `use` naming it. */
    private fun useOf(from: String, to: String): Loc? {
        val parsed = (loader.loadModule(from) as? ModuleLoadResult.Success)?.module?.parsedModule ?: return null
        for (decl in parsed.decls) {
            val (path, loc) = when (decl) {
                is ParsedUseDecl -> decl.path to decl.loc
                is ParsedPubUseDecl -> decl.path to decl.loc
                else -> continue
            }
            val names = when (val p = parsedUsePathToCore(path)) {
                is ModulePath -> p.fullPath == to
                is SelectivePath -> ModulePath(p.module).fullPath == to || p.items.any { ModulePath(p.module + it.name).fullPath == to }
            }
            if (names) return loc
        }
        return null
    }

    private fun processSelectivePath(
        path: SelectivePath,
        isPublic: Boolean,
        sourceLoc: Loc? = null,
        segmentLocs: List<Loc> = emptyList(),
    ): ProcessResult {
        val structuredPath = ModulePath(path.module)

        if (!loader.getResolver().canAccessInternal(null, structuredPath)) {
            return ProcessResult.Failure(
                listOf(ModuleError.InternalModuleAccess("", structuredPath.fullPath, sourceLoc))
            )
        }

        val loadResult = loader.loadModule(structuredPath)
        val modulePath = structuredPath.fullPath

        return when (loadResult) {
            is ModuleLoadResult.Success -> {
                var module = loadResult.module

                var failedImpls: List<FailedImpl> = emptyList()
                // What checked of it, when not all of it did: what is read of it here.
                var readAs: LoadedModule? = null
                var importsIncomplete: List<com.mezze.language.typechecker.TypeChecker.TypeCheckError> = emptyList()
                // Its declarations that failed to check, when the rest of it did: what it would declare but does not.
                var unchecked: Map<String, Unparsed> = emptyMap()
                val typedModule = typeChecker?.let { checker ->
                    cycleClosedBy(module.modulePath, sourceLoc)?.let { return it }
                    val typeCheckResult = checker.typeCheckModule(module)
                    when (typeCheckResult) {
                        is ModuleTypeCheckResult.Success -> typeCheckResult.module
                        is ModuleTypeCheckResult.Failure -> typeCheckResult.partial?.also {
                            importsIncomplete = diagnosticsOf(typeCheckResult.errors)
                            unchecked = typeCheckResult.unavailable
                            failedImpls = typeCheckResult.failedImpls
                            // What failed is not what an importer reads of it: the rest, as checked.
                            typeCheckResult.checkedPart?.let { part -> module = part; readAs = part }
                        }
                            ?: return failedImport(modulePath, typeCheckResult.errors, module)
                    }
                }
                val isIncomplete = module.syntaxErrors != null || importsIncomplete.isNotEmpty()

                val exportsToUse = typedModule?.exports?.takeIf { it.isNotEmpty() || unchecked.isNotEmpty() } ?: module.exports

                var context = buildContextFromSelectiveImports(
                    exports = exportsToUse,
                    modulePath = modulePath,
                    items = path.items,
                    given = readAs,
                )

                // dispatch produces a bare TypeVar. (Same fix as #213, extended
                // to selective imports for #175.)
                // Kept with a cached module's interface; harvested from the typed
                // AST otherwise. Either way the same facts.
                val ops = typedModule?.inherentOps
                    ?: typedModule?.typedShell?.let { harvestInherentImplOps(it, exportsToUse) }
                if (ops != null) {
                    val opTypes = ops.returnTypes
                    if (opTypes.isNotEmpty()) {
                        context = context.copy(inherentImplOpReturnTypes = opTypes)
                    }
                    val opParamTypes = ops.paramTypes
                    if (opParamTypes.isNotEmpty()) {
                        context = context.copy(inherentImplOpParamTypes = opParamTypes)
                    }
                    // #181: harvest effect rows (selective-import path).
                    val opEffects = ops.effects
                    if (opEffects.isNotEmpty()) {
                        context = context.copy(inherentImplOpEffects = opEffects)
                    }
                    val opConstraints = ops.constraints
                    if (opConstraints.isNotEmpty()) {
                        context = context.copy(inherentImplOpConstraints = opConstraints)
                    }
                }

                val errors = mutableListOf<ModuleError>()

                // #228: items this module re-exports via `pub use` are not in its own
                // `exports` map (that map holds only its OWN declarations). Resolve them
                // transitively and fold them into the import context so a downstream
                // `use mid::{ greet }` sees `greet` that `mid` re-exports from `inner`.
                val reexportedBindings = mutableMapOf<String, ImportedBinding>()
                // #275: a re-exported ABILITY/EFFECT needs more than a binding — its
                // DECL (+ ops, + impls) must reach the consumer's registries, else
                // `Ability.method` / `Effect.op` fails ("Cannot access field … on
                // variant type"). We read them from the ORIGIN module's index (the
                // intermediary that re-exports it doesn't declare it).
                val reexportedAbilities = mutableMapOf<String, ParsedAbilityDecl>()
                val reexportedEffects = mutableMapOf<String, ParsedEffectDecl>()
                // A re-exported TYPE needs its DECL too, for the same reason an
                // ability does: a binding alone gives the consumer a name with no
                // declaration behind it, so `pub use inner::{ Color }` then
                // `use mid::{ Color }` failed with "unknown type 'Color'". Its
                // module's inherent impls come along, so `b.bump {}` on a
                // re-exported type dispatches instead of reading a record field.
                val reexportedTypes = mutableMapOf<String, ParsedTypeDecl>()
                val reexportedInherentImpls = mutableMapOf<Hash, ParsedImplAbilityDecl>()
                val reexportedAbilitiesByHash = mutableMapOf<Hash, ParsedAbilityDecl>()
                val reexportedEffectsByHash = mutableMapOf<Hash, ParsedEffectDecl>()
                val reexportedMetadata = mutableMapOf<Hash, com.mezze.language.parsedast.ParsedMetadata>()
                val reexportedAbilityImpls = mutableMapOf<Hash, ParsedImplAbilityDecl>()
                // A PERFORMER is not an export. `ExportedItemType` has no PERFORMER
                // case, so a performer never appears in `module.exports` and the
                // export-keyed re-export lookup below cannot see one. It reaches a
                // DIRECT importer through a separate channel (`importedImpls`,
                // built from `index.performersByName`), and that channel had no
                // re-export equivalent — so a facade carried the effect and
                // silently dropped its performers.
                val reexportedPerformers = mutableMapOf<String, ParsedPerformerDecl>()

                for (item in path.items) {
                    // Spec 7.2: a tag belongs to no module, so there is nothing to
                    // import. A tag is written freely wherever its group is in
                    // scope — naming it in a `use` adds nothing and reads as if it
                    // did. `use http::{ Method }` is enough for `Get`.
                    //
                    // A constructor whose name IS its type's name is a different
                    // thing: `type Box = | Box { n: Int } |` exports as CONSTRUCTOR,
                    // and `use m::{ Box }` imports the TYPE. That case has a
                    // matching type declaration; a bare tag does not, and that is
                    // the whole discriminator.
                    val asCtor = module.exports[item.name]
                    if (asCtor != null && asCtor.type == ExportedItemType.CONSTRUCTOR &&
                        module.index.typeDeclarations[asCtor.originalName] == null
                    ) {
                        errors.add(ModuleError.ImportError(
                            modulePath = modulePath,
                            itemName = item.name,
                            reason = "'${item.name}' is a variant constructor, not an " +
                                "exportable item. A constructor belongs to no module — " +
                                "write it freely wherever its type is in scope, and import " +
                                "the type instead.",
                        ))
                        continue
                    }
                    // A name the module would declare but does not: where its syntax error is, not "not found".
                    // Or one whose declaration failed to check: where its type error is.
                    val unparsed = module.unparsed[item.name]?.takeIf { !module.exports.containsKey(item.name) } ?: unchecked[item.name]
                    if (unparsed != null) {
                        errors.add(ModuleError.UnparsedImport(modulePath, item.name, unparsed, nameLoc(item) ?: sourceLoc, item.alias ?: item.name))
                        continue
                    }
                    if (!module.exports.containsKey(item.name)) {
                        val reexport = resolvePubUseReexport(module, item.name, mutableSetOf())
                        if (reexport != null) {
                            val (originModulePath, export) = reexport
                            val localName = item.alias ?: item.name
                            reexportedBindings[localName] = ImportedBinding(
                                name = localName,
                                originalName = export.originalName,
                                modulePath = originModulePath,
                                type = export.mezzeType,
                                isQualified = false,
                                contentHash = export.contentHash,
                                valueConstraints = export.valueConstraints,
                            )
                            // #275: fold the re-exported ability/effect decl (and, for
                            // an ability, every impl the origin knows) into the context
                            // so its operations dispatch downstream.
                            val originModule = loader.getModule(originModulePath)
                            originModule?.let { exportMetadata(it)[export.contentHash] }
                                ?.let { reexportedMetadata[export.contentHash] = it }
                            // A PERFORMER is exported as `ExportedItemType.FUNCTION`
                            // (there is no PERFORMER kind), so the `when` below cannot
                            // recognise one and dropped it through `else -> {}`. The
                            // consequence was silent and far away: a facade carried the
                            // effect, lost its performers, and `perform X` then failed
                            // at the consumer with "the body performs <E> but the
                            // annotation doesn't allow it" — pointing at the annotation
                            // rather than at the missing performer.
                            //
                            // Ask the ORIGIN whether the name is a performer instead of
                            // asking the export what kind it is.
                            originModule?.index?.performersByName?.get(export.originalName)?.let { perf ->
                                reexportedPerformers[localName] = perf
                                // Register the performer's EFFECT by hash, not by name,
                                // so `perform X { field = … }` can type-check its config
                                // record while the effect stays un-referenceable without
                                // its own import. Same reason the direct path gives:
                                // without it the config subtree is skipped, no codec is
                                // derived, and it fails at runtime with
                                // `Field not found: encode`.
                                originModule.index.effectDeclarations[perf.effect.localName]?.let { eff ->
                                    eff.contentHash?.let { h ->
                                        if (h !in reexportedEffectsByHash) reexportedEffectsByHash[h] = eff
                                    }
                                }
                            }
                            when (export.type) {
                                ExportedItemType.ABILITY -> {
                                    originModule?.index?.abilityDeclarations?.get(export.originalName)?.let { ab ->
                                        reexportedAbilities[localName] = ab
                                        ab.contentHash?.let { reexportedAbilitiesByHash[it] = ab }
                                    }
                                    // Impls of a re-exported ability are keyed by hash,
                                    // not name — carry them all so use-site dispatch finds them.
                                    originModule?.index?.abilityImplsByHash?.let { reexportedAbilityImpls.putAll(it) }
                                }
                                ExportedItemType.EFFECT -> {
                                    originModule?.index?.effectDeclarations?.get(export.originalName)?.let { eff ->
                                        reexportedEffects[localName] = eff
                                        eff.contentHash?.let { reexportedEffectsByHash[it] = eff }
                                        // Importing an effect carries every performer OF
                                        // that effect — the same rule the direct path
                                        // applies via `index.performersByEffect`. Without
                                        // it `perform SomePerformer` through a facade does
                                        // not discharge, and the failure surfaces far away
                                        // as "the body performs <E> but the annotation
                                        // doesn't allow it".
                                        for (perf in originModule.index.performersByEffect[eff.name] ?: emptyList()) {
                                            reexportedPerformers[perf.performerName] = perf
                                        }
                                    }
                                }
                                // A CONSTRUCTOR export is the same case: a variant whose
                                // constructor shares the type's name (`type Box = | Box
                                // { n: Int } |`) exports as CONSTRUCTOR, not TYPE, and
                                // without its decl the consumer's `b: Box` resolved to
                                // the payload record — `b.bump {}` then read a field
                                // instead of dispatching ("Available fields: 'n'"). The
                                // direct import path already handles both the same way.
                                ExportedItemType.TYPE, ExportedItemType.CONSTRUCTOR -> {
                                    originModule?.index?.typeDeclarations?.get(export.originalName)?.let { td ->
                                        reexportedTypes[localName] = td
                                    }
                                    // An inherent `impl <Type> where { … }` lives in the
                                    // ORIGIN module and is keyed by hash, so carry them
                                    // all — the same rule the ability arm uses.
                                    originModule?.index?.abilityImplsByHash?.let { reexportedInherentImpls.putAll(it) }
                                }
                                else -> {}
                            }
                            continue
                        }

                        // A built-in type or constructor: no module has it to give, and none need give it.
                        if (com.mezze.language.ast.BuiltinTypes.isReservedTypeName(item.name) ||
                            item.name in com.mezze.language.ast.BuiltinTypeDocs.constructors
                        ) {
                            val at = item.loc
                            val removal = if (at != null && sourceLoc != null)
                                ImportHints.itemRemoval(sourceLoc, path.items.mapNotNull { it.loc }, at) else null
                            errors.add(ModuleError.BuiltinImport(modulePath, item.name, nameLoc(item) ?: sourceLoc, removal))
                            continue
                        }

                        val privateDecl = privateDeclaration(module, item.name)

                        if (privateDecl != null) {
                            errors.add(ModuleError.PrivateExport(
                                modulePath = modulePath,
                                exportName = item.name,
                                // The SPECIFIC symbol's span, not the whole `use`
                                // line — the caret should sit under the one name
                                // that failed to import, not the entire statement.
                                loc = nameLoc(item) ?: sourceLoc,
                                declaredAt = privateDecl.second,
                                kind = privateDecl.first,
                            ))
                        } else {
                            // What the module offers instead: its own exports and what it
                            // re-exports — never a bare tag, which belongs to no module and
                            // cannot be imported (see the constructor check above).
                            val kinds = (reexportedExports(module, mutableSetOf()).mapValues { it.value.second.type } +
                                module.exports.mapValues { it.value.type })
                                .filter { (n, k) -> k != ExportedItemType.CONSTRUCTOR || module.index.typeDeclarations[n] != null }
                                .mapValues { (_, k) -> if (k == ExportedItemType.CONSTRUCTOR) ExportedItemType.TYPE else k }
                            val elsewhere = runCatching { loader.getResolver().catalog.exportersOf(item.name) }
                                .getOrDefault(emptyList())
                                .filter { it.first != modulePath }
                            errors.add(ModuleError.ExportNotFound(
                                modulePath = modulePath,
                                exportName = item.name,
                                loc = nameLoc(item) ?: sourceLoc,
                                availableExports = kinds.keys.sorted(),
                                exportKinds = kinds,
                                elsewhere = elsewhere,
                            ))
                        }
                    }
                }

                if (errors.isNotEmpty() && !isIncomplete) {
                    return ProcessResult.Failure(errors)
                }

                if (reexportedBindings.isNotEmpty() || reexportedAbilities.isNotEmpty() ||
                    reexportedEffects.isNotEmpty() || reexportedTypes.isNotEmpty() ||
                    reexportedPerformers.isNotEmpty()
                ) {
                    context = context.merge(
                        ModuleImportContext.empty().copy(
                            importedBindings = reexportedBindings,
                            importedTypes = reexportedTypes,
                            // A type named in a `use … { … }` group is EXPLICIT, and
                            // a re-exported one is no less so — it must act as the
                            // same nominal wall (#148) as a directly imported one.
                            explicitlyImportedTypeNames = reexportedTypes.keys,
                            selectedTypeNames = reexportedTypes.keys,
                            typeOrigins = reexportedTypes.mapValues { modulePath },
                            importedAbilities = reexportedAbilities,
                            importedEffects = reexportedEffects,
                            importedAbilityImpls = reexportedAbilityImpls + reexportedInherentImpls,
                            abilitiesByHash = reexportedAbilitiesByHash,
                            effectsByHash = reexportedEffectsByHash,
                            importedImpls = reexportedPerformers,
                            metadataByHash = reexportedMetadata,
                        )
                    )
                }

                if (isIncomplete) return incomplete(module, errors, context, typedModule, null, importsIncomplete, unchecked, failedImpls)

                ProcessResult.Success(
                    context = context,
                    module = typedModule
                )
            }
            is ModuleLoadResult.Failure -> {
                // #340: `use std::collections::{ map, seq }` names a directory-only
                // path — `std::collections` has no module file, it is a folder of
                // submodules — so the load fails with a bare "Module not found".
                // Every grouped item is a submodule here, and the group means the
                // same as one `use` per submodule.
                val submodulePaths = path.items.associateWith { ModulePath(path.module + it.name) }
                    .filterValues { loader.loadModule(it) is ModuleLoadResult.Success }
                if (submodulePaths.size == path.items.size && path.items.isNotEmpty()) {
                    return processSubmoduleGroup(submodulePaths, isPublic, sourceLoc)
                }
                // A MIXED group: the path has no module file, so the items that are
                // not submodules cannot resolve to anything. Name them — the group
                // is not the problem, those items are.
                if (submodulePaths.isNotEmpty()) {
                    val unknown = path.items.filter { it !in submodulePaths }.joinToString(", ") { it.name }
                    return ProcessResult.Failure(listOf(ModuleError.ImportError(
                        modulePath = modulePath,
                        itemName = unknown,
                        reason = "'$modulePath' is a folder of submodules, not a module — it declares " +
                            "nothing itself, so it cannot export $unknown. The other names in this " +
                            "group are submodules and resolve; these do not."
                    )))
                }
                failedLoad(modulePath, loadResult.errors.map { explainNotFound(it, path.module, segmentLocs, sourceLoc) })
            }
        }
    }

    /**
     * `use a::{ b, c }` where b and c are SUBMODULES.
     *
     * Exactly `use a::b` + `use a::c`: each is imported QUALIFIED under its own
     * last segment (or its alias), so the group is a spelling, not a second
     * meaning. Each submodule is processed by the same [processModulePath] a
     * single-line `use` goes through, and the contexts merge in written order.
     *
     * This used to be an error that told the reader to split the group by hand.
     */
    private fun processSubmoduleGroup(
        submodulePaths: Map<ImportItem, ModulePath>,
        isPublic: Boolean,
        sourceLoc: Loc?,
    ): ProcessResult {
        var merged = ModuleImportContext.empty()
        val loaded = mutableListOf<TypedModuleResult>()
        val errors = mutableListOf<ModuleError>()
        for ((item, submodule) in submodulePaths) {
            when (val r = processModulePath(submodule, item.alias, isPublic, sourceLoc)) {
                is ProcessResult.Success -> {
                    merged = merged.merge(r.context)
                    loaded.addAll(r.modules)
                }
                is ProcessResult.Failure -> errors.addAll(r.errors)
            }
        }
        return if (errors.isEmpty()) ProcessResult.Success(merged, loaded)
        else ProcessResult.Failure(errors)
    }

    private fun buildContextFromExports(
        exports: Map<String, ExportedItem>,
        modulePath: String,
        alias: String?,
        isQualified: Boolean,
        /** The module as it is read: what checked of it, when not all of it did. */
        given: LoadedModule? = null,
    ): ModuleImportContext {
        val bindings = mutableMapOf<String, ImportedBinding>()
        val types = mutableMapOf<String, ParsedTypeDecl>()
        // Used by the structural-alias check (#148) to decide whether a type name
        // acts as a nominal wall.
        val explicitTypeNames = mutableSetOf<String>()
        val abilities = mutableMapOf<String, ParsedAbilityDecl>()
        val effects = mutableMapOf<String, ParsedEffectDecl>()
        val impls = mutableMapOf<String, ParsedPerformerDecl>()
        val abilityImpls = mutableMapOf<Hash, ParsedImplAbilityDecl>()
        val effectsByHash = mutableMapOf<Hash, ParsedEffectDecl>()
        val abilitiesByHash = mutableMapOf<Hash, ParsedAbilityDecl>()

        val module = given ?: loader.getModule(modulePath)

        for ((name, export) in exports) {
            val bindingKey = if (isQualified && alias != null) {
                BindingKey.qualified(alias, name)
            } else {
                BindingKey.unqualified(name)
            }
            val localName = bindingKey.toKeyString()

            when (export.type) {
                ExportedItemType.FUNCTION -> {
                    bindings[localName] = ImportedBinding(
                        name = localName,
                        originalName = export.originalName,
                        modulePath = modulePath,
                        type = export.mezzeType,
                        isQualified = isQualified,
                        contentHash = export.contentHash,
                        valueConstraints = export.valueConstraints,
                    )
                }
                ExportedItemType.TYPE -> {
                    val typeDecl = module?.index?.typeDeclarations?.get(export.originalName)

                    if (typeDecl != null) {
                        types[export.originalName] = typeDecl
                        // This is an explicit `use foo::{TypeName}` — record it for #148.
                        explicitTypeNames.add(export.originalName)
                    }

                    bindings[localName] = ImportedBinding(
                        name = localName,
                        originalName = export.originalName,
                        modulePath = modulePath,
                        type = export.mezzeType,
                        isQualified = isQualified,
                        contentHash = export.contentHash,
                        valueConstraints = export.valueConstraints,
                    )
                }
                ExportedItemType.CONSTRUCTOR -> {
                    bindings[localName] = ImportedBinding(
                        name = localName,
                        originalName = export.originalName,
                        modulePath = modulePath,
                        type = export.mezzeType,
                        isQualified = isQualified,
                        contentHash = export.contentHash,
                        valueConstraints = export.valueConstraints,
                    )
                    val typeDecl = module?.index?.typeDeclarations?.get(export.originalName)
                    if (typeDecl != null) {
                        types[export.originalName] = typeDecl
                        // constructor brings the type name into scope as well (#148).
                        explicitTypeNames.add(export.originalName)
                    }
                }
                ExportedItemType.ABILITY -> {
                    val abilityDecl = module?.index?.abilityDeclarations?.get(export.originalName)

                    if (abilityDecl != null) {
                        abilities[localName] = abilityDecl
                        abilityDecl.contentHash?.let { hash ->
                            abilitiesByHash[hash] = abilityDecl
                        }
                    }

                    bindings[localName] = ImportedBinding(
                        name = localName,
                        originalName = export.originalName,
                        modulePath = modulePath,
                        type = export.mezzeType,
                        isQualified = isQualified,
                        contentHash = export.contentHash,
                        valueConstraints = export.valueConstraints,
                    )
                }
                ExportedItemType.EFFECT -> {
                    val effectDecl = module?.index?.effectDeclarations?.get(export.originalName)

                    if (effectDecl != null) {
                        effects[localName] = effectDecl
                        effectDecl.contentHash?.let { hash ->
                            effectsByHash[hash] = effectDecl
                        }
                    }

                    bindings[localName] = ImportedBinding(
                        name = localName,
                        originalName = export.originalName,
                        modulePath = modulePath,
                        type = export.mezzeType,
                        isQualified = isQualified,
                        contentHash = export.contentHash,
                        valueConstraints = export.valueConstraints,
                    )
                }
            }
        }

        // #183 follow-up: also collect from inherent impl method types. When the
        // user imports `client` from std::effects::http but doesn't explicitly
        // import `Request`, a chain like `client {}.get { path }.headers` needs
        // `Request` in scope so HasField can expand the TypeApplication.
        // Without this, the solver reports "Cannot expand type application
        // Request to check field 'headers'".
        if (module != null) {
            val referencedTypes = mutableSetOf<String>()
            for ((_, binding) in bindings) {
                collectTypeApplicationConstructors(binding.type, referencedTypes)
            }
            for ((_, implDecl) in module.index.abilityImplsByHash) {
                for (targetAnn in implDecl.targetTypes) {
                    collectTypeAnnotationConstructors(targetAnn, referencedTypes)
                }
                for (op in implDecl.operations) {
                    op.paramType?.let { collectTypeAnnotationConstructors(it, referencedTypes) }
                    op.returnType?.let { collectTypeAnnotationConstructors(it, referencedTypes) }
                }
            }
            for (typeName in referencedTypes) {
                if (typeName !in types) {
                    module.index.typeDeclarations[typeName]?.let { typeDecl ->
                        types[typeName] = typeDecl
                    }
                }
            }
        }

        var closureImpls: ImplClosure? = null
        if (module != null) {
            for ((performerName, perf) in module.index.performersByName) {
                impls[performerName] = perf
                if (isQualified && alias != null) {
                    val qualifiedKey = BindingKey.qualified(alias, performerName)
                    impls[qualifiedKey.toKeyString()] = perf
                }
            }

            abilityImpls.putAll(module.index.abilityImplsByHash)
            // Coherent impls reachable transitively (see transitiveAbilityImpls):
            // a constraint on an imported fn may be discharged by an impl a hop
            // past the module it was imported from.
            closureImpls = transitiveAbilityImpls(module)
        }

        return ModuleImportContext(
            importedBindings = bindings,
            importedTypes = types,
            explicitlyImportedTypeNames = explicitTypeNames,
            typeOrigins = types.mapValues { modulePath },
            importedAbilities = abilities,
            importedEffects = effects,
            importedImpls = impls,
            importedAbilityImpls = abilityImpls,
            closureImpls = closureImpls,
            effectsByHash = effectsByHash,
            abilitiesByHash = abilitiesByHash,
            moduleAbilitiesByHash = module?.index?.abilityDeclarations?.values?.mapNotNull { d -> d.contentHash?.let { it to d } }?.toMap() ?: emptyMap(),
            abilityDeclHashByImpl = module?.let { abilityIdentityForImpls(it.index) } ?: emptyMap(),
            inherentTargetHashByImpl = module?.let { inherentTargetIdentityForImpls(it.index) } ?: emptyMap(),
            metadataByHash = module?.let { exportMetadata(it) } ?: emptyMap(),
        )
    }

    /**
     * The `#{ … }` metadata of everything [module] exports, by the exported
     * declaration's identity. Read off the module's own parsed declarations, where
     * the author wrote it.
     */
    private fun exportMetadata(module: LoadedModule): Map<Hash, com.mezze.language.parsedast.ParsedMetadata> {
        val index = module.index
        return buildMap {
            for (export in module.exports.values) {
                val name = export.originalName
                val metadata = when (export.type) {
                    ExportedItemType.FUNCTION ->
                        index.letBindings[name]?.metadata ?: index.performersByName[name]?.metadata
                    ExportedItemType.TYPE, ExportedItemType.CONSTRUCTOR -> index.typeDeclarations[name]?.metadata
                    ExportedItemType.ABILITY -> index.abilityDeclarations[name]?.metadata
                    ExportedItemType.EFFECT -> index.effectDeclarations[name]?.metadata
                } ?: continue
                put(export.contentHash, metadata)
            }
        }
    }

    private fun buildContextFromSelectiveImports(
        exports: Map<String, ExportedItem>,
        modulePath: String,
        items: List<ImportItem>,
        /** The module as it is read: what checked of it, when not all of it did. */
        given: LoadedModule? = null,
    ): ModuleImportContext {
        val bindings = mutableMapOf<String, ImportedBinding>()
        val types = mutableMapOf<String, ParsedTypeDecl>()
        // Used by the structural-alias check (#148) to decide whether a type name
        // acts as a nominal wall.
        val explicitTypeNames = mutableSetOf<String>()
        val abilities = mutableMapOf<String, ParsedAbilityDecl>()
        val effects = mutableMapOf<String, ParsedEffectDecl>()
        val impls = mutableMapOf<String, ParsedPerformerDecl>()
        val abilityImpls = mutableMapOf<Hash, ParsedImplAbilityDecl>()
        val effectsByHash = mutableMapOf<Hash, ParsedEffectDecl>()
        val abilitiesByHash = mutableMapOf<Hash, ParsedAbilityDecl>()

        val module = given ?: loader.getModule(modulePath)

        for (item in items) {
            val export = exports[item.name] ?: continue

            val localName = item.alias ?: item.name

            when (export.type) {
                ExportedItemType.FUNCTION, ExportedItemType.CONSTRUCTOR -> {
                    bindings[localName] = ImportedBinding(
                        name = localName,
                        originalName = export.originalName,
                        modulePath = modulePath,
                        type = export.mezzeType,
                        isQualified = false,
                        contentHash = export.contentHash,
                        valueConstraints = export.valueConstraints,
                    )
                    if (export.type == ExportedItemType.CONSTRUCTOR) {
                        val typeDecl = module?.index?.typeDeclarations?.get(item.name)
                        if (typeDecl != null) {
                            types[localName] = typeDecl
                            // newtype-style constructor brings type name into scope (#148)
                            explicitTypeNames.add(localName)
                        }
                    }
                }
                ExportedItemType.TYPE -> {
                    val typeDecl = module?.index?.typeDeclarations?.get(item.name)
                    if (typeDecl != null) {
                        types[localName] = typeDecl
                        // Explicit `use foo::{TypeName}` (#148)
                        explicitTypeNames.add(localName)
                    }
                }
                ExportedItemType.ABILITY -> {
                    val abilityDecl = module?.index?.abilityDeclarations?.get(item.name)
                    if (abilityDecl != null) {
                        abilities[localName] = abilityDecl
                        abilityDecl.contentHash?.let { hash ->
                            abilitiesByHash[hash] = abilityDecl
                        }
                    }
                }
                ExportedItemType.EFFECT -> {
                    val effectDecl = module?.index?.effectDeclarations?.get(item.name)
                    if (effectDecl != null) {
                        effects[localName] = effectDecl
                        effectDecl.contentHash?.let { hash ->
                            effectsByHash[hash] = effectDecl
                        }
                    }
                }
            }
        }

        var closureImpls: ImplClosure? = null
        if (module != null) {
            val index = module.index

            for (item in items) {
                val effectDecl = index.effectDeclarations[item.name]

                if (effectDecl != null) {
                    val effectPerformers = index.performersByEffect[effectDecl.name] ?: emptyList()

                    for (perf in effectPerformers) {
                        impls[perf.performerName] = perf
                    }
                }

                val performerImpl = index.performersByName[item.name]
                // Known here by the name the import gives it: `{ Console as Out }` makes `perform Out in …`,
                // as a whole-module import makes `perform log::Console in …` (see buildContextFromExports).
                val performerLocal = item.alias ?: item.name
                if (performerImpl != null && !impls.containsKey(performerLocal)) {
                    impls[performerLocal] = performerImpl
                    // A performer is `impl SomeEffect for X`, and registering its
                    // PerformerTypeInfo (which is what lets a `perform X { … }`
                    // handler-config record be type-checked) requires the EFFECT
                    // decl to be in scope. But the user only imported the
                    // performer name — not the effect — so pull the effect decl
                    // out of the same module and register it by hash (not by
                    // name, so it stays un-referenceable without its own import).
                    // Without this, `perform X { field = … }` silently skips the
                    // whole config subtree: an ability obligation inside it (a
                    // `.encode {}` / `.to_json {}`) is never generated, so no
                    // codec is derived and it fails at runtime with
                    // `Field not found: encode`.
                    index.effectDeclarations[performerImpl.effect.localName]?.let { effectDecl ->
                        effectDecl.contentHash?.let { hash ->
                            if (hash !in effectsByHash) effectsByHash[hash] = effectDecl
                        }
                    }
                }
            }

            for (item in items) {
                val abilityDecl = index.abilityDeclarations[item.name]

                if (abilityDecl != null) {
                    val abilityImplsList = index.abilityImplsByAbility[abilityDecl.name] ?: emptyList()

                    for (abilityImpl in abilityImplsList) {
                        val implKey = abilityImpl.contentHash
                            ?: throw IllegalStateException(
                                "Content hash not computed for imported impl: ${abilityImpl.abilityName ?: "inherent"} ${abilityImpl.targetTypes}"
                            )
                        abilityImpls[implKey] = abilityImpl
                    }
                }
            }

            abilityImpls.putAll(index.abilityImplsByHash)
            // …and the impls of whatever this module re-exports. See
            // reexportedAbilityImpls for why a `pub use` has to carry them.
            module?.let { abilityImpls.putAll(reexportedAbilityImpls(it, mutableSetOf())) }
            // …and the coherent impls reachable through its transitive imports,
            // so a constraint on an imported fn whose discharging impl lives a
            // hop past the imported module still resolves. See transitiveAbilityImpls.
            closureImpls = transitiveAbilityImpls(module)

            // #183 follow-up: also collect from inherent impl op annotations
            // (param + return + impl target) so chain expressions like
            // `client {}.get { path }.headers` can expand `Request` even
            // when the user didn't explicitly import it.
            val referencedTypes = mutableSetOf<String>()
            for ((_, binding) in bindings) {
                collectTypeApplicationConstructors(binding.type, referencedTypes)
            }
            for ((_, implDecl) in index.abilityImplsByHash) {
                for (targetAnn in implDecl.targetTypes) {
                    collectTypeAnnotationConstructors(targetAnn, referencedTypes)
                }
                for (op in implDecl.operations) {
                    op.paramType?.let { collectTypeAnnotationConstructors(it, referencedTypes) }
                    op.returnType?.let { collectTypeAnnotationConstructors(it, referencedTypes) }
                }
            }
            for (typeName in referencedTypes) {
                if (typeName !in types) {
                    index.typeDeclarations[typeName]?.let { typeDecl ->
                        types[typeName] = typeDecl
                    }
                }
            }
        }

        return ModuleImportContext(
            importedBindings = bindings,
            importedTypes = types,
            explicitlyImportedTypeNames = explicitTypeNames,
            // The names written in the group: they outrank a same-named type that
            // another import only brought along (see selectedTypeNames).
            selectedTypeNames = explicitTypeNames,
            typeOrigins = types.mapValues { modulePath },
            importedAbilities = abilities,
            importedEffects = effects,
            importedImpls = impls,
            importedAbilityImpls = abilityImpls,
            closureImpls = closureImpls,
            effectsByHash = effectsByHash,
            abilitiesByHash = abilitiesByHash,
            moduleAbilitiesByHash = module?.index?.abilityDeclarations?.values?.mapNotNull { d -> d.contentHash?.let { it to d } }?.toMap() ?: emptyMap(),
            abilityDeclHashByImpl = module?.let { abilityIdentityForImpls(it.index) } ?: emptyMap(),
            inherentTargetHashByImpl = module?.let { inherentTargetIdentityForImpls(it.index) } ?: emptyMap(),
            metadataByHash = module?.let { exportMetadata(it) } ?: emptyMap(),
        )
    }

    /**
     * #228: resolve an item that `module` re-exports via `pub use`. A module's own
     * `exports` map holds only its declarations, so `pub use inner::{ greet }` leaves
     * `greet` invisible to importers. This walks `module`'s `pub use` decls: for each
     * that could supply [wantedName] (a selective `pub use src::{ … greet … }`, or a
     * bare `pub use src` glob), it loads `src`, resolves the item there (recursing so
     * re-export chains work), and returns the (origin module path, export). `visited`
     * breaks `pub use` cycles. Returns null if no re-export provides the name.
     */
    private fun resolvePubUseReexport(
        module: LoadedModule,
        wantedName: String,
        visited: MutableSet<String>,
    ): Pair<String, ExportedItem>? = reexportedExports(module, visited)[wantedName]

    /**
     * Everything [module] re-exports via `pub use`, as localName -> (origin module
     * path, the origin's export).
     *
     * One walk for both questions asked of a re-export: "does this module supply
     * NAME?" (a selective `use mid::{ greet }`) and "what does this module supply?"
     * (a qualified `use mid` that then writes `mid::greet`). The second used to have
     * no answer at all — `processModulePath` built its namespace from the module's
     * OWN exports, so `mid::greet` was an undefined variable while
     * `use mid::{ greet }` resolved. A re-export is part of a module's surface in
     * both spellings or in neither.
     *
     * A selective `pub use src::{ a, b as c }` supplies `a` and `c`; a glob
     * `pub use src` supplies every one of src's exports under its own name. Chains
     * are followed, and [visited] breaks `pub use` cycles.
     */
    private fun reexportedExports(
        module: LoadedModule,
        visited: MutableSet<String>,
    ): Map<String, Pair<String, ExportedItem>> {
        if (!visited.add(module.modulePath)) return emptyMap()
        // Known without the tree: a module that re-exports nothing (a released one's tree is not read).
        if (!module.reexports) return emptyMap()
        val out = mutableMapOf<String, Pair<String, ExportedItem>>()
        for (pubUse in module.index.pubUseDeclarations) {
            val srcSegments = when (val p = pubUse.path) {
                is ParsedUsePath.Selective -> p.modulePath.segments
                is ParsedUsePath.Module -> p.path.segments
            }
            val srcModule = when (val r = loader.loadModule(ModulePath(srcSegments))) {
                is ModuleLoadResult.Success -> r.module
                is ModuleLoadResult.Failure -> continue
            }
            // What the source supplies, its own exports first and then whatever it
            // re-exports in turn.
            val fromSource: Map<String, Pair<String, ExportedItem>> =
                srcModule.exports.mapValues { (_, e) -> srcModule.modulePath to e } +
                    reexportedExports(srcModule, visited)

            when (val p = pubUse.path) {
                is ParsedUsePath.Selective ->
                    for (item in p.items) {
                        fromSource[item.name]?.let { out[item.alias ?: item.name] = it }
                    }
                is ParsedUsePath.Module -> out.putAll(fromSource)
            }
        }
        return out
    }

    /**
     * The ability impls of every module [module] re-exports, transitively.
     *
     * A plain `use some::module::{ anything }` carries that module's OWN impls
     * wholesale, and it has to: an impl is not a named item anyone can ask for.
     * It is the reason a constraint can be discharged, and a constraint is
     * discharged at the CALL SITE — so the caller is who needs it.
     *
     * A `pub use`d impl travelled with nothing. The re-export path carries
     * impls only for items the consumer happens to NAME, so a facade module
     * could re-export an ability and still leave its consumers unable to use
     * it. `http.mz` does exactly that with `ToQuery` for `with_query`, and
     * `use std::effects::http::{ request }` then failed with "`ToQuery` isn't
     * imported here" — the module had said "get it from me" and could not
     * deliver.
     *
     * A module that writes `pub use` is asking for its source's surface to be
     * part of its own, and the instances are part of that surface. [visited]
     * breaks `pub use` cycles, keyed apart from the name walk's own marks.
     */
    private fun reexportedAbilityImpls(
        module: LoadedModule,
        visited: MutableSet<String>,
    ): Map<Hash, ParsedImplAbilityDecl> {
        if (!visited.add("impls:${module.modulePath}")) return emptyMap()
        val out = mutableMapOf<Hash, ParsedImplAbilityDecl>()
        for (pubUse in module.index.pubUseDeclarations) {
            val srcSegments = when (val p = pubUse.path) {
                is ParsedUsePath.Selective -> p.modulePath.segments
                is ParsedUsePath.Module -> p.path.segments
            }
            val srcModule = when (val r = loader.loadModule(ModulePath(srcSegments))) {
                is ModuleLoadResult.Success -> r.module
                is ModuleLoadResult.Failure -> continue
            }
            out.putAll(srcModule.index.abilityImplsByHash)
            out.putAll(reexportedAbilityImpls(srcModule, visited))
        }
        return out
    }

    /**
     * Every ability impl reachable through [module]'s TRANSITIVE import closure.
     *
     * A plain `use http_server::{ on_get }` already carries http_server's OWN
     * impls (above) — the model is that a constraint is discharged at the CALL
     * site, so the caller needs the instances. But a constraint can be satisfied
     * by an impl that lives one hop PAST the imported module: `on_get`'s
     * `with IntoResponse 'r` is discharged by `impl IntoResponse for Str`, which
     * is declared in `std::effects::http` — a module `http_server` merely `use`s.
     * Without this closure that impl is invisible to the caller and the
     * constraint fails with a spurious "Str does not implement IntoResponse",
     * even though `http_server` itself type-checked fine against it.
     *
     * Collecting the whole closure is SOUND: ability impls are COHERENT (the
     * orphan rule admits at most one impl per ability/type across the program),
     * so a wider view can only COMPLETE a discharge, never change WHICH impl is
     * chosen or create ambiguity. Only DEFINING an impl is scope-gated;
     * discharging one is global. [visited] breaks import cycles.
     */
    private fun transitiveAbilityImpls(module: LoadedModule): ImplClosure? {
        val universe = loader.getResolver().implUniverse()
        return closureOf(universe, module.modulePath, module.dependencies)?.bits?.let { ImplClosure.of(universe, it) }
    }

    /** A module's closure as one walk found it; [pure] when the walk met no import cycle, so it is the whole closure. */
    private class Reach(val bits: java.util.BitSet, val pure: Boolean)

    /**
     * The modules [modulePath]'s imports reach, transitively, as numbered in
     * [universe]: kept there per module once worked out without meeting an import
     * cycle. Null while this thread is working it out (a cycle). A module met on a
     * cycle is in the closure; what only it reaches is reached again from the
     * module the cycle started at, which finishes that walk.
     */
    private fun closureOf(universe: ImplUniverse, modulePath: String, dependencies: List<ModulePath>): Reach? {
        universe.closureOf(modulePath)?.let { return Reach(it, true) }
        val working = walking.get()
        if (!working.add(modulePath)) return null
        val bits = java.util.BitSet()
        var pure = true
        try {
            for (dep in dependencies) {
                val info = loader.closureInfo(dep) ?: continue
                bits.set(universe.idOf(dep.fullPath, info))
                val sub = closureOf(universe, dep.fullPath, info.dependencies)
                if (sub == null || !sub.pure) pure = false
                if (sub != null) bits.or(sub.bits)
            }
        } finally {
            working.remove(modulePath)
        }
        if (pure) universe.keep(modulePath, bits)
        return Reach(bits, pure)
    }

    private companion object {
        /** The modules whose closures this thread is working out. */
        val walking: ThreadLocal<HashSet<String>> = ThreadLocal.withInitial { HashSet() }
    }

    /**
     * Where [item]'s NAME is written — not its `as` alias: what a diagnostic points
     * at and a rename replaces (`printn as p` keeps its `as p`).
     */
    private fun nameLoc(item: ImportItem): Loc? = item.loc?.let { l ->
        if (item.alias == null) l else l.copy(endLine = l.startLine, endCol = l.startCol + item.name.length - 1)
    }

    /**
     * The declaration [module] has of [itemName] but keeps private, as its keyword
     * and where it is written — or null when it has none, or makes it public.
     * Effects and abilities are always exported, so they are never private.
     */
    private fun privateDeclaration(module: LoadedModule, itemName: String): Pair<String, Loc?>? {
        val index = module.index

        index.letBindings[itemName]?.let { binding ->
            return if (binding.visibility != Visibility.PUBLIC) "let" to binding.loc else null
        }

        index.typeDeclarations[itemName]?.let { typeDecl ->
            return if (typeDecl.visibility != Visibility.PUBLIC) "type" to typeDecl.loc else null
        }

        return null
    }

    private fun collectTypeApplicationConstructors(type: MezzeType?, result: MutableSet<String>) =
        collectTypeApplicationConstructors(type, result, com.mezze.language.ast.SharedWalk())

    /** A part met again adds no constructor: see [com.mezze.language.ast.SharedWalk]. */
    private fun collectTypeApplicationConstructors(type: MezzeType?, result: MutableSet<String>, walk: com.mezze.language.ast.SharedWalk<Unit>) {
        if (type != null && !walk.first(type)) return
        when (type) {
            null -> {}
            is MezzeType.TypeApplication -> {
                result.add(type.constructor)
                type.args.forEach { collectTypeApplicationConstructors(it, result, walk) }
            }
            is MezzeType.FunctionType -> {
                collectTypeApplicationConstructors(type.paramType, result, walk)
                collectTypeApplicationConstructors(type.returnType, result, walk)
            }
            is MezzeType.RecordType -> {
                type.fields.values.forEach { collectTypeApplicationConstructors(it, result, walk) }
            }
            is MezzeType.VariantType -> {
                type.constructors.values.forEach { collectTypeApplicationConstructors(it, result, walk) }
            }
            is MezzeType.EffectRow -> {
            }
            is MezzeType.NewtypeType -> {
                collectTypeApplicationConstructors(type.wrappedType, result, walk)
            }
            is MezzeType.VarType,
            is MezzeType.IntType,
            is MezzeType.FloatType,
            is MezzeType.FracType,
            is MezzeType.StringType,
            is MezzeType.BytesType,
            is MezzeType.CharType -> {}
        }
    }

    private fun collectTypeAnnotationConstructors(
        ann: ParsedTypeAnnotation?,
        result: MutableSet<String>
    ) {
        when (ann) {
            null -> {}
            is ParsedNamedType -> {
                if (ann.name.isNotEmpty() && ann.name[0].isUpperCase()) result.add(ann.name)
            }
            is ParsedQualifiedType -> {
                result.add(ann.typeName)
                ann.args.forEach { collectTypeAnnotationConstructors(it, result) }
            }
            is ParsedTypeApp -> {
                if (ann.constructor.isNotEmpty() && ann.constructor[0].isUpperCase()) result.add(ann.constructor)
                ann.args.forEach { collectTypeAnnotationConstructors(it, result) }
            }
            is ParsedRecordType -> {
                ann.entries.forEach { collectTypeAnnotationConstructors(it.type, result) }
            }
            is ParsedVariantType -> {
                ann.constructors.forEach { collectTypeAnnotationConstructors(it.dataType, result) }
            }
            is ParsedFunctionType -> {
                collectTypeAnnotationConstructors(ann.paramType, result)
                collectTypeAnnotationConstructors(ann.returnType, result)
            }
            is ParsedSeqType -> {
                collectTypeAnnotationConstructors(ann.elementType, result)
            }
        }
    }

    private sealed class ProcessResult {
        data class Success(
            val context: ModuleImportContext,
            /**
             * Every module this `use` loaded. A list because one `use` can load
             * several: `use a::{ b, c }` where b and c are SUBMODULES is the same
             * import as two `use` lines, so it loads two modules.
             */
            val modules: List<TypedModuleResult> = emptyList()
        ) : ProcessResult() {
            constructor(context: ModuleImportContext, module: TypedModuleResult?) :
                this(context, listOfNotNull(module))
        }

        data class Failure(
            val errors: List<ModuleError>,
            /** What the `use` imported all the same: from a module with syntax errors, what parsed. */
            val context: ModuleImportContext? = null,
            val modules: List<TypedModuleResult> = emptyList(),
        ) : ProcessResult()
    }

}

/**
 * Which ability each of a module's impls implements, keyed by the impl's own
 * content hash.
 *
 * Resolved HERE because this is the last point where the answer is unambiguous:
 * inside one module `impl Show for B` can only mean that module's `Show`.
 * Downstream, every module's impls are merged into one flat map and the name
 * means nothing.
 *
 * ONLY the stamped hash. Recomputing one for an unstamped declaration was tried
 * and reverted: the recomputed value does not always equal what the registry
 * stamped, and an impl tagged with a hash nobody else agrees on stops matching
 * its own ability (`impl Default for Int` and `for Bool` vanished that way). An
 * impl whose module merely IMPORTED the ability is left untagged, which is what
 * it had before.
 */
/** Each inherent impl of [index]'s module whose target is a type that module declares, to that type's identity. */
private fun inherentTargetIdentityForImpls(index: ProgramIndex): Map<Hash, Hash> = buildMap {
    for ((implKey, implDecl) in index.abilityImplsByHash) {
        if (!implDecl.isInherent) continue
        val target = implDecl.targetTypes.singleOrNull() as? com.mezze.language.parsedast.ParsedNamedType ?: continue
        val declHash = index.typeDeclarations[target.name]?.contentHash ?: continue
        put(implKey, declHash)
    }
}

private fun abilityIdentityForImpls(index: ProgramIndex): Map<Hash, Hash> = buildMap {
    for ((implKey, implDecl) in index.abilityImplsByHash) {
        if (implDecl.isInherent) continue
        val name = implDecl.abilityName ?: continue
        val declHash = index.abilityDeclarations[name]?.contentHash ?: continue
        put(implKey, declHash)
    }
}
