package com.mezze.language.typechecker.phase

import com.mezze.language.ast.ModulePath
import com.mezze.language.parsedast.*
import com.mezze.language.parsedast.diagnostics.ErrorCode
import com.mezze.language.parsedast.diagnostics.FixHint
import com.mezze.language.typechecker.PrecompiledStdlib
import com.mezze.language.typechecker.TypeChecker
import com.mezze.language.typechecker.abilities.BuiltInAbilities
import com.mezze.language.typechecker.context.DeclarationRegistry
import com.mezze.language.typechecker.context.TypingContext
import com.mezze.language.typechecker.module.ModuleCatalog
import com.mezze.language.typechecker.module.ModuleImportContext
import com.mezze.language.typechecker.module.TypedModuleResult
import com.mezze.language.typechecker.validation.TypeValidator
import com.mezze.language.typechecker.validation.ForeignNames
import com.mezze.language.typechecker.util.StringDistance

/** Each of [undefinedVars] as its diagnostic; [peerBindingNames] are the module's own names it may have been meant as. */
internal fun checkUndefinedVariables(
    undefinedVars: List<com.mezze.language.typechecker.types.UndefinedVariable>,
    peerBindingNames: List<String>,
    context: TypingContext,
    registry: DeclarationRegistry,
    implDeclarations: Map<String, ParsedPerformerDecl>,
    loadedModules: Map<ModulePath, TypedModuleResult>,
    importContext: ModuleImportContext?,
    /** The module being checked: its `use` lines are where a missing name is best added. */
    parsedModule: ParsedModule? = null,
    /** The project's modules and what they export, beyond the ones this module imports. */
    catalog: ModuleCatalog? = null,
): List<TypeChecker.TypeCheckError> {
    if (undefinedVars.isEmpty()) return emptyList()

    val validator = TypeValidator(
        context,
        registry,
        implDeclarations
    )
    val allVariables = context.getAllBindings()

    // One error per NAME: every use of a name that is missing is the same mistake, fixed in one place (an import,
    // a declaration, a spelling). The first use carries it; the others are listed with it.
    val byName = undefinedVars.groupBy { it.name to it.qualifier?.fullPath }
    return byName.values.map { uses ->
        val undefinedVar = uses.first()
        val otherUses = uses.drop(1).mapNotNull { it.loc }
        var privateItemForFix: PrivateItemResult? = null
        // What another language calls this, said the Mezze way (`nil`, `self`): a note, not a guess at a spelling.
        var habitHint: String? = null
        // The modules that export the name, when it is one an import would bring in.
        var importFrom: List<String> = emptyList()
        val isBuiltInAbility = BuiltInAbilities.isBuiltInAbility(undefinedVar.name)
        val isUserDefinedAbility = registry.lookupAbility(undefinedVar.name) != null
        val isEffect = registry.lookupEffect(undefinedVar.name) != null

        val matchingAbilityOp = registry.abilityDeclarations.entries.firstOrNull { (_, ability) ->
            ability.operations.any { it.name == undefinedVar.name }
        }

        val matchingEffectOp = registry.effectDeclarations.entries.firstOrNull { (_, effect) ->
            effect.operations.any { it.name == undefinedVar.name }
        }

        val message = if (isBuiltInAbility || isUserDefinedAbility) {
            "Ability '${undefinedVar.name}' cannot be used as a value. " +
            "Did you mean to access a method like ${undefinedVar.name}.method_name?"
        } else if (isEffect) {
            "Effect '${undefinedVar.name}' cannot be used as a value. " +
            "Did you mean to access an operation like ${undefinedVar.name}.operation_name?"
        } else if (matchingAbilityOp != null) {
            val abilityName = matchingAbilityOp.key
            "Undefined variable: ${undefinedVar.name}. " +
            "Did you mean to call an ability method? Use: $abilityName.${undefinedVar.name}"
        } else if (matchingEffectOp != null) {
            val effectName = matchingEffectOp.key
            // An operation a module also exports as a function (`return` of `std::effects::early_return`): the import
            // is what the name was written for; the operation's own spelling is the alternative.
            val carriers = if (!undefinedVar.isQualified) findStdlibFreeFunctionCarriers(undefinedVar.name, loadedModules) else emptyList()
            if (carriers.isNotEmpty()) {
                importFrom = carriers
                val m = carriers.first()
                "Undefined variable or function: ${undefinedVar.name}. '${undefinedVar.name}' is exported by $m — " +
                    "`use $m::{ ${undefinedVar.name} }`. It performs the `$effectName` effect, so run the code that calls it " +
                    "under a `perform` of a `$effectName` handler from $m; or call the operation itself: `$effectName.${undefinedVar.name}`."
            } else {
                "Undefined variable: ${undefinedVar.name}. " +
                "Did you mean to call an effect operation? Use: $effectName.${undefinedVar.name}"
            }
        } else {
            privateItemForFix = checkIfPrivateQualifiedItem(undefinedVar, loadedModules, importContext)

            if (privateItemForFix != null) {
                privateItemForFix!!.message
            } else {
                val candidateNames = allVariables.keys.map { key -> key.toKeyString() } + peerBindingNames
                val habit = if (undefinedVar.isQualified) null
                    else unboundByPattern(parsedModule, undefinedVar.name, undefinedVar.loc, registry)
                        ?: ForeignNames.valueNote(undefinedVar.name)
                val similarNames = if (habit != null) emptyList() else closeValueNames(undefinedVar.name, candidateNames)
                // Nothing in scope is close: a name a `use` would bring in may be (`prnt` with nothing imported).
                val importable = if (habit != null || similarNames.isNotEmpty() || undefinedVar.isQualified) null
                    else closeImportableValue(undefinedVar.name, loadedModules)
                val preludeMethodCarriers = findPreludeMethodCarriers(undefinedVar.name)
                val freeFunctionCarriers =
                    if (!undefinedVar.isQualified) (findStdlibFreeFunctionCarriers(undefinedVar.name, loadedModules) +
                        projectValueExporters(undefinedVar.name, catalog)).distinct().take(3)
                    else emptyList()
                if (preludeMethodCarriers.isEmpty()) importFrom = freeFunctionCarriers
                // `q::name` with nothing imported as `q`: the module a `use` would bring in.
                // Imported is what the module WRITES: a `use` of a module that failed brings no bindings,
                // and is still not a missing import.
                val qualifierImported = undefinedVar.qualifier?.fullPath?.let { q ->
                    importContext?.importedBindings?.keys?.any { it.startsWith("$q::") } == true ||
                        parsedModule == null || writesQualifier(parsedModule, q)
                } ?: true
                val unimportedQualifier = if (undefinedVar.isQualified && !qualifierImported) unimportedModuleFor(undefinedVar, catalog) else null
                buildString {
                    append("Undefined variable or function: ${undefinedVar.name}")
                    if (habit != null) habitHint = buildString {
                        append(habit)
                        if (undefinedVar.name == "self" || undefinedVar.name == "this") {
                            val params = enclosingParams(parsedModule, undefinedVar.loc)
                            if (params.size == 1) append(" — here, `${params[0]}`")
                            else if (params.isNotEmpty()) append(" — here, one of ${params.joinToString { "`$it`" }}")
                        }
                    }
                    if (similarNames.isNotEmpty()) {
                        append(". Did you mean: ${similarNames.joinToString()}")
                    }
                    if (importable != null) {
                        val (meant, from) = importable
                        append(". Did you mean `$meant`? It is exported from $from — ${importAdvice(from, meant, parsedModule)}")
                    }
                    if (preludeMethodCarriers.isNotEmpty()) {
                        val carriers = preludeMethodCarriers.take(3).joinToString(", ")
                        append(". '${undefinedVar.name}' is available as a method on $carriers")
                        append(" — try `<receiver>.${undefinedVar.name} {…}` or import the function explicitly")
                    }
                    if (freeFunctionCarriers.isNotEmpty() && preludeMethodCarriers.isEmpty()) {
                        val first = freeFunctionCarriers.first()
                        append(". '${undefinedVar.name}' is exported from $first")
                        if (freeFunctionCarriers.size > 1) {
                            append(" (also: ${freeFunctionCarriers.drop(1).joinToString(", ")})")
                        }
                        append(" — ${importAdvice(first, undefinedVar.name, parsedModule)}")
                    }
                    if (unimportedQualifier != null) {
                        val q = undefinedVar.qualifier?.fullPath
                        append(". '$q' is not imported here; '${undefinedVar.name.substringAfterLast("::")}' is exported from $unimportedQualifier")
                        append(" — add `use $unimportedQualifier`")
                    }
                }
            }
        }
        // Emit structured FixHints so the LSP can offer one-click QuickFix
        val undefFixHints: List<FixHint> = buildList {
            if (undefinedVar.loc != null && privateItemForFix != null) {
                add(FixHint.AddPub(
                    undefinedVar.loc!!,
                    privateItemForFix!!.declModulePath,
                    privateItemForFix!!.declName,
                ))
            }
            if (undefinedVar.loc != null && privateItemForFix == null &&
                !isBuiltInAbility && !isUserDefinedAbility && !isEffect &&
                matchingAbilityOp == null && matchingEffectOp == null) {
                val candidateNames = allVariables.keys.map { key -> key.toKeyString() } + peerBindingNames
                val similarNames = if (!undefinedVar.isQualified && ForeignNames.valueNote(undefinedVar.name) != null) emptyList()
                    else closeValueNames(undefinedVar.name, candidateNames)
                if (similarNames.size == 1) {
                    // One name it reads as: the fix as code.
                    add(FixHint.Suggestion(undefinedVar.loc!!, similarNames[0], "did you mean `${similarNames[0]}`?"))
                } else if (similarNames.isNotEmpty()) {
                    add(FixHint.Rename(
                        undefinedVar.loc!!, similarNames.take(3)
                    ))
                } else if (!undefinedVar.isQualified && ForeignNames.valueNote(undefinedVar.name) == null) {
                    // Nothing in scope is close, but a stdlib function is: its name, and the `use` that brings it.
                    closeImportableValue(undefinedVar.name, loadedModules)?.let { (meant, from) ->
                        add(FixHint.Suggestion(undefinedVar.loc!!, meant, "use `$meant` from $from")
                            .and(com.mezze.language.typechecker.module.ImportHints.importEdit(from, meant, parsedModule, undefinedVar.loc!!.file)))
                    }
                }
            }
            // Bring it in: the editor adds it to an existing `use` of that module, or writes one. Also for an
            // effect's operation a module exports as a function (`return`): the message names that import first,
            // and the fix is the same — under `mez check`, where `Return` is known, it had been left out.
            if (undefinedVar.loc != null && privateItemForFix == null && importFrom.isNotEmpty()) {
                add(FixHint.Import(undefinedVar.loc!!, undefinedVar.name, importFrom))
            }
        }
        if (!undefinedVar.isQualified && !undefinedVar.called && undefinedVar.name == "return") {
            // `return` alone, with no `return` imported: another language's keyword, as `return x` is to the
            // parser (P0139); the same words. Called (`return { val = x }`), it is early_return's function, and
            // the message above names its import. The import stays a fix either way.
            TypeChecker.TypeCheckError(
                phase = "Validation",
                message = com.mezze.language.parsedast.diagnostics.ForeignSyntax.RETURN_MESSAGE,
                loc = undefinedVar.loc,
                code = ErrorCode.P0139_NOT_MEZZE_SYNTAX,
                hints = listOf(com.mezze.language.parsedast.diagnostics.ForeignSyntax.returnHint(null)),
                fixHints = undefFixHints,
            )
        } else TypeChecker.TypeCheckError(
            phase = "Validation",
            message = message,
            loc = undefinedVar.loc,
            code = ErrorCode.V0702_UNDEFINED_VARIABLE,
            fixHints = undefFixHints,
            hints = listOfNotNull(
                habitHint,
                otherUses.takeIf { it.isNotEmpty() }?.let { o ->
                    val lines = (listOfNotNull(undefinedVar.loc) + o).map { it.startLine }.distinct()
                    "`${undefinedVar.name}` is used ${o.size + 1} times (" +
                        (if (lines.size == 1) "line " else "lines ") + lines.joinToString(", ") +
                        "); the same fix covers every use"
                },
            ),
            related = otherUses.filter { o -> o.startLine != undefinedVar.loc?.startLine }.distinctBy { it.startLine },
        )
    }
}

/**
 * The names in scope [name] reads as a misspelling of — of its own kind (a value for a lowercase name, a
 * constructor or performer for a capitalised one), never padded with unrelated names.
 */
internal fun closeValueNames(name: String, candidates: List<String>): List<String> {
    if (!name.contains("::")) return StringDistance.closeNames(name, candidates.filter { !it.contains("::") }.distinct(), maxResults = 3)
    // `seq::flrst`: the names under the same qualifier, compared by what follows it.
    val prefix = name.substringBeforeLast("::") + "::"
    val under = candidates.filter { it.startsWith(prefix) && !it.substring(prefix.length).contains("::") }.distinct()
    return StringDistance.closeNames(name.removePrefix(prefix), under.map { it.removePrefix(prefix) }, maxResults = 3).map { prefix + it }
}

/**
 * For a lowercase name nothing in scope is close to: the stdlib function it reads as a misspelling of, and the
 * module that exports it — `prnt` → (`println`, std::effects::log) — or null.
 */
private fun closeImportableValue(name: String, loadedModules: Map<ModulePath, TypedModuleResult>): Pair<String, String>? {
    // Short names are near too much of the stdlib to guess from: `zq` is not `eq`.
    if (name.length < 4 || !name.first().isLowerCase()) return null
    val exported = runCatching { PrecompiledStdlib.valueExporters.keys }.getOrDefault(emptySet())
    val meant = StringDistance.closeNames(name, exported, maxResults = 1).firstOrNull() ?: return null
    val from = findStdlibFreeFunctionCarriers(meant, loadedModules).firstOrNull() ?: return null
    return meant to from
}

/**
 * `X {} -> val`: [name] used in a match arm whose constructor pattern could have bound it and did not — its
 * record pattern leaves it out, or the constructor's declared payload has that field. Says so, with the pattern
 * that binds it; null when no arm around [at] is like that.
 */
private fun unboundByPattern(module: ParsedModule?, name: String, at: Loc?, registry: DeclarationRegistry): String? {
    if (module == null || at == null || name.isEmpty() || !name[0].isLowerCase()) return null
    var found: String? = null
    fun declaredFields(ctor: String): Set<String>? {
        for (d in registry.typeDeclarations.values) {
            val def = d.definition as? ParsedVariantDef ?: continue
            val c = def.constructors.firstOrNull { it.name == ctor } ?: continue
            return (c.dataType as? ParsedRecordType)?.entries?.map { it.name }?.toSet()
        }
        return when (ctor) { "Some", "Ok" -> setOf("val"); "Err" -> setOf("error"); else -> null }
    }
    fun walk(e: ParsedExpr) {
        if (!e.loc.holdsLoc(at)) return
        if (e is ParsedMatch) for (c in e.cases) {
            if (!c.body.loc.holdsLoc(at)) continue
            for (p in c.patterns) {
                val cp = p as? ParsedConstructorPattern ?: continue
                val rec = cp.payload as? ParsedRecordPattern
                if (rec != null && rec.entries.any { (it.pattern as? ParsedVariablePattern)?.name == name || (it.pattern == null && it.name == name) }) continue
                val fields = declaredFields(cp.constructor)
                if ((cp.payload == null || rec != null) && (fields?.contains(name) == true || (fields == null && rec != null))) {
                    val open = rec?.isOpen == true
                    fun shape(names: List<String>): String {
                        val parts = names + (if (open) listOf("...") else emptyList())
                        return if (parts.isEmpty()) "${cp.constructor} {}" else "${cp.constructor} { ${parts.joinToString(", ")} }"
                    }
                    val have = rec?.entries?.map { it.name }.orEmpty()
                    val written = if (rec == null) cp.constructor else shape(have)
                    found = "`$written` does not bind `$name`; write `${shape(have + name)} -> …`"
                }
            }
        }
        e.forEachChild { walk(it) }
    }
    for (d in module.decls) d.forEachExpr { walk(it) }
    return found
}

private fun Loc.holdsLoc(l: Loc): Boolean =
    (startLine < l.startLine || (startLine == l.startLine && startCol <= l.startCol)) &&
        (endLine > l.endLine || (endLine == l.endLine && endCol >= l.endCol))

/** The parameters of the innermost function around [at] in [module], as written: what `self`/`this` stands for there. */
private fun enclosingParams(module: ParsedModule?, at: Loc?): List<String> {
    if (module == null || at == null) return emptyList()
    fun Loc.holds(l: Loc): Boolean =
        (startLine < l.startLine || (startLine == l.startLine && startCol <= l.startCol)) &&
            (endLine > l.endLine || (endLine == l.endLine && endCol >= l.endCol))
    var best: ParsedLambda? = null
    fun walk(e: ParsedExpr) {
        if (!e.loc.holds(at)) return
        if (e is ParsedLambda) best = e
        e.forEachChild { walk(it) }
    }
    for (d in module.decls) d.forEachExpr { walk(it) }
    return when (val ps = best?.params) {
        is ParsedLambdaParams.Typed -> ps.fields.map { it.name }
        is ParsedLambdaParams.Untyped -> ps.names
        else -> emptyList()
    }
}

/**
 * How to bring [name] in from [modulePath], said against what [module] already
 * imports: added to the `use` of that module it has, reached through a whole-module
 * `use` it has, or a new `use`.
 */
internal fun importAdvice(modulePath: String, name: String, module: ParsedModule?): String {
    val uses = module?.decls?.mapNotNull { d ->
        when (d) {
            is ParsedUseDecl -> d.path to d.alias
            is ParsedPubUseDecl -> d.path to d.alias
            else -> null
        }
    } ?: emptyList()
    for ((path, alias) in uses) {
        if (path is ParsedUsePath.Selective && path.modulePath.segments.joinToString("::") == modulePath) {
            val items = path.items.map { it.alias?.let { a -> "${it.name} as $a" } ?: it.name } + name
            return "add it to the existing import: `use $modulePath::{ ${items.joinToString(", ")} }`"
        }
    }
    for ((path, alias) in uses) {
        if (path is ParsedUsePath.Module && path.path.segments.joinToString("::") == modulePath) {
            return "it is reachable through your `use $modulePath` as `${alias ?: path.path.segments.last()}::$name`"
        }
    }
    return "try `use $modulePath::{ $name }`"
}

/** Whether [module] has a `use` that names something [qualifier] — `use a::q`, `use x as q`, or a group of submodules `use a::{ q }`. */
private fun writesQualifier(module: ParsedModule, qualifier: String): Boolean = module.decls.any { d ->
    val (path, alias) = when (d) {
        is ParsedUseDecl -> d.path to d.alias
        is ParsedPubUseDecl -> d.path to d.alias
        else -> return@any false
    }
    when (path) {
        is ParsedUsePath.Module -> (alias ?: path.path.segments.last()) == qualifier || path.path.segments.joinToString("::") == qualifier
        is ParsedUsePath.Selective -> path.items.any { (it.alias ?: it.name) == qualifier }
    }
}

/** The project's own modules (not the stdlib's, which the snapshot answers) that export a value named [name]. */
private fun projectValueExporters(name: String, catalog: ModuleCatalog?): List<String> =
    runCatching {
        catalog?.exportersOf(name)
            ?.filter { (m, k) -> !com.mezze.language.ast.ModulePathConventions.isStdlib(m) && k == com.mezze.language.typechecker.module.ExportedItemType.FUNCTION }
            ?.map { it.first }
    }.getOrNull() ?: emptyList()

/**
 * For `q::name` where nothing is imported as `q`: the module named `…::q` that
 * exports `name`, which `use …::q` would bring in — or null.
 */
private fun unimportedModuleFor(v: com.mezze.language.typechecker.types.UndefinedVariable, catalog: ModuleCatalog?): String? {
    val qualifier = v.qualifier ?: return null
    if (qualifier.segments.size != 1 || catalog == null) return null
    val item = v.name.substringAfterLast("::")
    return runCatching {
        catalog.modules.filter { it == qualifier.fullPath || it.endsWith("::${qualifier.fullPath}") }
            .filter { m -> catalog.exportsOf(m)?.any { it.name == item } == true }
            .sortedWith(compareBy({ !com.mezze.language.ast.ModulePathConventions.isStdlib(it) }, { it }))
            .firstOrNull()
    }.getOrNull()
}

/** Result of a private-qualified-item check: message + the (modulePath, declName) needed for an AddPub fix. */
internal data class PrivateItemResult(val message: String, val declModulePath: String, val declName: String)

/**
 * Check if a qualified name (like "module::function") refers to an item
 * that exists in the module but isn't public.
 *
 * @return A [PrivateItemResult] if the item exists but isn't public, null otherwise.
 */
internal fun checkIfPrivateQualifiedItem(
    undefinedVar: com.mezze.language.typechecker.types.UndefinedVariable,
    loadedModules: Map<ModulePath, TypedModuleResult>,
    importContext: ModuleImportContext?
): PrivateItemResult? {
    if (!undefinedVar.isQualified) return null

    val qualifierPath = undefinedVar.qualifier ?: return null
    val itemName = undefinedVar.name.substringAfterLast("::")

    val moduleByPath = loadedModules.values.find { module ->
        val modulePath = ModulePath.parse(module.modulePath)
        modulePath == qualifierPath || modulePath.endsWith(qualifierPath)
    }

    if (moduleByPath != null) {
        val existsButNotExported = checkIfItemExistsInModule(moduleByPath, itemName)
        if (existsButNotExported) {
            return PrivateItemResult(
                "'$itemName' exists in module '${qualifierPath.fullPath}' but is not public. Add 'pub' to export it.",
                moduleByPath.modulePath,
                itemName,
            )
        }
    }

    val matchingBinding = importContext?.importedBindings?.entries?.find { (bindingName, _) ->
        val bindingPath = ModulePath.parse(bindingName.substringBeforeLast("::"))
        bindingPath == qualifierPath || bindingPath.endsWith(qualifierPath)
    }

    if (matchingBinding != null) {
        val modulePath = ModulePath.parse(matchingBinding.value.modulePath)
        val module = loadedModules[modulePath]
        if (module != null) {
            val existsButNotExported = checkIfItemExistsInModule(module, itemName)
            if (existsButNotExported) {
                return PrivateItemResult(
                    "'$itemName' exists in module '${qualifierPath.fullPath}' but is not public. Add 'pub' to export it.",
                    module.modulePath,
                    itemName,
                )
            }
        }
    }

    return null
}

/**
 * Check if an item exists in a module's program but isn't exported.
 */
private fun checkIfItemExistsInModule(module: TypedModuleResult, itemName: String): Boolean {
    if (module.exports.containsKey(itemName)) {
        return false
    }

    val parsedModule = module.parsedModule
    if (parsedModule != null) {
        for (decl in parsedModule.decls) {
            when (decl) {
                is ParsedLetDecl -> {
                    if (decl.isSimpleBinding && decl.variableName == itemName) return true
                }
                is ParsedTypeDecl -> if (decl.name == itemName) return true
                is ParsedAbilityDecl -> if (decl.name == itemName) return true
                is ParsedEffectDecl -> if (decl.name == itemName) return true
                is ParsedPerformerDecl -> if (decl.performerName == itemName) return true
                else -> {}
            }
        }
        return false
    }

    return false
}

/**
 * For an unresolved bare name, the modules that export a top-level value of that name: the
 * stdlib's (from its snapshot) and the modules this one imports. Powers the "is exported from
 * std::xxx -- try `use std::xxx::{name}`" hint. Both sets are fixed by the program alone — never
 * by what else this process checked before, nor by the order modules finished on many threads.
 */
internal fun findStdlibFreeFunctionCarriers(name: String, loadedModules: Map<ModulePath, TypedModuleResult> = emptyMap()): List<String> {
    val modules = LinkedHashSet<String>()
    PrecompiledStdlib.valueExporters[name]?.let { modules.addAll(it) }
    for ((path, m) in loadedModules) {
        val e = m.exports[name] ?: continue
        if (e.type == com.mezze.language.typechecker.module.ExportedItemType.FUNCTION) modules.add(path.fullPath)
    }
    // By path, the stdlib's first.
    return modules.sortedWith(compareBy<String>({ !com.mezze.language.ast.ModulePathConventions.isStdlib(it) }, { it })).take(3)
}

/**
 * For an unresolved name, return the type-constructor names of any
 * prelude inherent impls whose operations include that name.
 */
// These two catches STAY, unlike the ones deleted elsewhere for this pattern.
// This runs while a diagnostic is already being reported, to enrich its hint; a
// failure here must not replace the error it is describing. The rule is the same
// one emit follows — a secondary failure never speaks over the primary
// diagnostic. An empty hint list is a real answer: no carriers to suggest.
internal fun findPreludeMethodCarriers(name: String): List<String> {
    val precompiled = try { PrecompiledStdlib } catch (_: Exception) { return emptyList() }
    val ctx = try { precompiled.preludeImportContext } catch (_: Throwable) { return emptyList() }
    @Suppress("SENSELESS_COMPARISON") if (ctx == null) return emptyList()
    val carriers = mutableListOf<String>()
    for ((_, impl) in ctx.allAbilityImpls()) {
        if (!impl.isInherent) continue
        if (impl.operations.none { it.name == name }) continue
        val target = impl.targetTypes.firstOrNull() ?: continue
        val targetName = when (target) {
            is ParsedNamedType -> target.name
            is ParsedTypeApp -> target.constructor
            else -> null
        } ?: continue
        if (targetName !in carriers) carriers.add(targetName)
    }
    return carriers
}
