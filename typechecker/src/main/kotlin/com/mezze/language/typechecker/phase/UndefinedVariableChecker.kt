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

    return undefinedVars.map { undefinedVar ->
        var privateItemForFix: PrivateItemResult? = null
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
                val similarNames = validator.findSimilarNames(undefinedVar.name, candidateNames)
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
                    if (similarNames.isNotEmpty()) {
                        append(". Did you mean: ${similarNames.joinToString()}")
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
                val similarNames = validator.findSimilarNames(undefinedVar.name, candidateNames)
                if (similarNames.isNotEmpty()) {
                    add(FixHint.Rename(
                        undefinedVar.loc!!, similarNames.take(3)
                    ))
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
        )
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
