package com.mezze.language.typechecker.context

import com.mezze.language.ast.*
import com.mezze.language.parsedast.*
import com.mezze.language.parsedast.Visibility as ParsedVisibility
import com.mezze.language.typechecker.TypeCheckError
import com.mezze.language.typechecker.WellKnownHashConstants
import com.mezze.language.typechecker.abilities.BuiltInAbilities
import com.mezze.language.ast.ScopedEffectConstants
import com.mezze.language.typechecker.util.AbilityImplFactory
import com.mezze.language.typechecker.util.TypeAnnotationConverter
import com.mezze.language.typechecker.util.EffectNames
import com.mezze.language.typechecker.util.WellKnownTypeApp
import com.mezze.language.typechecker.validation.AbilityValidator
import com.mezze.language.typechecker.validation.DuplicateDeclarationValidator
import com.mezze.language.typechecker.validation.TypeAliasTargetValidator
import com.mezze.language.parsedast.diagnostics.ErrorCode
import com.mezze.language.typedast.Hash

class ContextBuilder {
    private val typeVarCache = mutableMapOf<String, TypeVar>()

    private val sharedRowVar = TypeAnnotationConverter.SharedRowVar()

    private var currentEffectDecls: Map<String, ParsedEffectDecl> = emptyMap()
    private var currentAbilityDecls: Map<String, ParsedAbilityDecl> = emptyMap()
    private var currentTypeDecls: Map<String, ParsedTypeDecl> = emptyMap()

    data class BuildResult(
        val context: TypingContext,
        val registry: DeclarationRegistry,
        val performerToEffect: Map<String, String>,
        val performerToEffectHash: Map<Hash, Hash> = emptyMap(),
        val performerAddedEffects: Map<String, Set<String>> = emptyMap(),
        /** Performers declaring `initialize_scope` — see C7. */
        val scopedPerformers: Set<String> = emptySet(),
        val implDeclarations: Map<String, ParsedPerformerDecl> = emptyMap(),
        val resolvedModule: ParsedModule? = null,
    )

    fun build(
        module: ParsedModule,
        parentContext: TypingContext = TypingContext.empty,
        importedImpls: Map<String, ParsedPerformerDecl> = emptyMap(),
        importedAbilities: Map<String, ParsedAbilityDecl> = emptyMap(),
        importedTypes: Map<String, ParsedTypeDecl> = emptyMap(),
        importedEffects: Map<String, ParsedEffectDecl> = emptyMap(),
        currentModulePath: String? = null
    ): BuildResult {
        val file = module.path

        val typeDecls = module.decls.filterIsInstance<ParsedTypeDecl>()
            .associateBy { it.name }
            .toMutableMap()
        // A type this module DECLARES is what its bare name means here: an import
        // that only brought along a same-named type (`use a`, whose `Widget` is
        // reachable bare) does not replace it. (A type imported BY NAME beside a
        // local one is a duplicate declaration, refused by the validator.)
        @Suppress("NAME_SHADOWING")
        val importedTypes = importedTypes.filterKeys { it !in typeDecls }

        addBuiltInParsedTypes(typeDecls)

        val abilityDecls = module.decls.filterIsInstance<ParsedAbilityDecl>()
            .associateBy { it.name }

        val effectDecls = module.decls.filterIsInstance<ParsedEffectDecl>()
            .associateBy { it.name }

        val allAbilityNames = abilityDecls.keys + importedAbilities.keys +
            importedAbilities.values.map { it.name }.toSet()
        val allEffectNames = effectDecls.keys + importedEffects.keys +
            importedEffects.values.map { it.name }.toSet()

        val resolvedParsedPerformerDecls = mutableListOf<ParsedPerformerDecl>()
        val resolvedAbilityImplDecls = mutableListOf<ParsedImplAbilityDecl>()
        val convertedPerformerDecls = mutableMapOf<ParsedPerformerDecl, ParsedImplAbilityDecl>()

        for (impl in module.decls.filterIsInstance<ParsedImplAbilityDecl>()) {
            resolvedAbilityImplDecls.add(impl)
        }

        for (perfDecl in module.decls.filterIsInstance<ParsedPerformerDecl>()) {
            val refName = perfDecl.effect.localName

            if (ImplClassifier.isAbilityImpl(refName, allAbilityNames, allEffectNames)) {
                val converted = ImplClassifier.performerToAbilityImpl(
                    perfDecl = perfDecl,
                    forallVars = emptyList(),
                    stripEmptyRecordParams = true,
                    targetLoc = perfDecl.loc,
                )
                // The same declaration, read as the impl it is: same identity.
                val withHash = converted.copy(contentHash = perfDecl.identity)
                resolvedAbilityImplDecls.add(withHash)
                convertedPerformerDecls[perfDecl] = withHash
            } else {
                resolvedParsedPerformerDecls.add(perfDecl)
            }
        }

        val abilityImplDecls = resolvedAbilityImplDecls

        val allDeclsForValidation: List<ParsedDecl> = module.decls.filterIsInstance<ParsedTypeDecl>() +
            module.decls.filterIsInstance<ParsedAbilityDecl>() +
            module.decls.filterIsInstance<ParsedEffectDecl>() +
            resolvedParsedPerformerDecls +
            abilityImplDecls +
            module.decls.filterIsInstance<ParsedLetDecl>()
        // Every tag an IMPORTED group claims, so 8.3 sees imported and declared
        // claims alike. A group's own name maps to itself and is filtered out by
        // the validator, so re-importing the same group by two routes is not a
        // clash — only a second, different group is.
        // Only names the module imported BY NAME claim anything.
        //
        // `importedTypes` is the TRANSITIVE set of loaded type decls, not the
        // by-name imports, and using it directly is the "too broad" failure the
        // spec warns about: `http.mz` imports FUNCTIONS from `async`, which
        // dragged `AsyncError`'s claim on `Timeout` into a module that declares
        // its own `Timeout`, and the stdlib stopped compiling. A group inside an
        // imported function's signature travels as STRUCTURE; a claim comes from
        // importing the name (spec 8.4, and the reason two libraries sharing a
        // tag still compose).
        val importedByName: Set<String> = buildSet {
            for (decl in module.decls.filterIsInstance<ParsedUseDecl>()) {
                when (val path = decl.path) {
                    is ParsedUsePath.Selective ->
                        for (item in path.items) add(item.alias ?: item.name)
                    else -> {}
                }
            }
        }
        // The group each claiming name stands for, as its arm set. Two NAMES for
        // ONE group are not a clash: macro hygiene hands a name over under a
        // hidden spelling (`~std~syntax~Expr` beside `Expr`), and a renamed
        // import does the same thing in user code. Comparing spellings reported
        // `IntExpr` as claimed by both and broke every macro test.
        val claimArms = mutableMapOf<String, Set<String>>()
        fun armsOfDecl(decl: ParsedTypeDecl): Set<String> = when (val d = decl.definition) {
            is ParsedVariantDef -> d.constructors.map { it.name }.toSet()
            is ParsedNewtypeDef -> setOf(d.constructor)
            else -> emptySet()
        }
        val importedClaims: Map<String, String> = buildMap {
            for ((typeName, decl) in importedTypes) {
                if (typeName !in importedByName) continue
                claimArms[typeName] = armsOfDecl(decl)
                fun claim(tag: String) {
                    val holder = this@buildMap[tag]
                    val sameGroup = holder != null &&
                        claimArms[holder] == claimArms[typeName] &&
                        claimArms[typeName]?.isNotEmpty() == true
                    // Two IMPORTED groups claiming one tag is the same clash as two
                    // declared ones (8.3) -- the route a name arrived by does not
                    // change its claim. Refused at the import, not deferred to the
                    // first use of the tag: the clash exists whether or not the tag
                    // is ever written, and a module that imports both names has no
                    // answer for a bare one.
                    if (holder != null && holder != typeName && !sameGroup) {
                        throw com.mezze.language.typechecker.TypeCheckError(
                            "Constructor '" + tag + "' is claimed by both '" + holder +
                                "' and '" + typeName + "', which are different groups. A tag " +
                                "belongs to one group per module, however the name arrived — " +
                                "import only one of them, or reach the other module through a " +
                                "function in its signature.",
                            decl.loc,
                            code = ErrorCode.V0701_DUPLICATE_DECLARATION,
                        )
                    }
                    put(tag, typeName)
                }
                when (val def = decl.definition) {
                    is ParsedVariantDef -> for (ctor in def.constructors) claim(ctor.name)
                    is ParsedNewtypeDef -> claim(def.constructor)
                    else -> {}
                }
            }
        }
        // The record counterpart of `importedClaims` (11.5). Same `importedByName`
        // gate and the same reason for it: a shape reachable only through an
        // imported function's signature claims nothing here.
        // Which DECLARATION each claiming name stands for. Two names for ONE
        // declaration are not a clash: macro hygiene hands a name over under a
        // hidden spelling (`~SyntaxDecl` beside `SyntaxDecl`), and a renamed
        // import does the same in user code. Comparing SPELLINGS reported them as
        // two records of one shape and broke every macro test — the identical
        // mistake the variant claim rule made, where the fix was to compare the
        // group rather than the name.
        //
        // Shapes cannot distinguish them (the shapes ARE equal, that is the
        // premise), so the discriminator has to be the declaration's identity.
        val shapeDecl = mutableMapOf<String, com.mezze.language.typedast.Hash>()
        val importedRecordShapes: Map<String, String> = buildMap {
            for ((typeName, decl) in importedTypes) {
                if (typeName !in importedByName) continue
                val def = decl.definition
                if (def is ParsedRecordDef) {
                    val key = DuplicateDeclarationValidator.recordShapeKey(def) ?: continue
                    val heldDecl = shapeDecl[key]
                    val thisDecl = decl.contentHash
                    // Both hashes present AND equal: one declaration seen under a
                    // second name, not a rival. A MISSING hash is not evidence of
                    // sameness, so it falls through and is judged as a clash.
                    if (heldDecl != null && thisDecl != null && heldDecl == thisDecl) continue
                    // Two IMPORTED names for one shape is the same clash as two
                    // declared ones (11.5) and has to be caught HERE: the
                    // validator's collision check runs while walking LOCAL
                    // declarations, so a module that imports both names and
                    // declares no record of its own never compares them.
                    //
                    // A type re-imported by two routes is not a clash; only a
                    // second, DIFFERENT name for one shape is.
                    val held = this[key]
                    if (held != null && held != typeName) {
                        throw com.mezze.language.typechecker.TypeCheckError(
                            "Record types '" + held + "' and '" + typeName + "' have the " +
                                "same fields, so they are one shape wearing two names. A " +
                                "shape belongs to one named record per module, however the " +
                                "name arrived — import only one of them, or reach the other " +
                                "through a function in its signature.",
                            decl.loc,
                            code = ErrorCode.V0701_DUPLICATE_DECLARATION,
                        )
                    }
                    put(key, typeName)
                    decl.contentHash?.let { shapeDecl[key] = it }
                }
            }
        }
        DuplicateDeclarationValidator.validateDecls(
            allDeclsForValidation, importedClaims, importedRecordShapes,
        )

        val allEffectDecls = effectDecls + importedEffects
        currentEffectDecls = allEffectDecls
        currentAbilityDecls = abilityDecls + importedAbilities
        currentTypeDecls = typeDecls + importedTypes

        val localMapping = resolvedParsedPerformerDecls.associate { perf ->
            val effectDecl = allEffectDecls[perf.effect.localName]
            val effectName = effectDecl?.name ?: perf.effect.localName
            perf.performerName to effectName
        }
        val importedMapping = importedImpls.mapValues { (_, perf) ->
            val effectDecl = allEffectDecls[perf.effect.localName]
            effectDecl?.name ?: perf.effect.localName
        }
        val performerToEffectMap = importedMapping + localMapping

        val performerToEffectHashMap = buildMap<Hash, Hash> {
            for (perf in resolvedParsedPerformerDecls + importedImpls.values) {
                val perfHash = perf.contentHash ?: continue
                val effHash = allEffectDecls[perf.effect.localName]?.contentHash ?: continue
                put(perfHash, effHash)
            }
        }

        var ctx = parentContext

        for (typeDecl in typeDecls.values) {
            ctx = addParsedTypeConstructors(ctx, typeDecl)
        }

        for (abilityDecl in abilityDecls.values) {
            ctx = addAbilityMethods(ctx, abilityDecl)
        }
        for (abilityDecl in importedAbilities.values) {
            if (ctx.getAbilityOperationType(abilityDecl.name) == null) {
                ctx = addAbilityMethods(ctx, abilityDecl)
            }
        }
        // Seed the built-in abilities (NumAdd, Ord, Eq, …) with their REAL,
        // class-param-preserving method types so `2 + 3` (which desugars to
        // `2.add {r=3}` and never `use`s NumAdd) resolves through the same
        // class-param-aware ability path as a user ability — not the single-var
        // flattening in BuiltInAbilities.getAbilityMethodType. Lowest precedence:
        // only seed a name a local/imported decl hasn't already registered, so a
        // module that explicitly imports the ability always wins.
        for (abilityDecl in BuiltInAbilities.getRawAbilityDeclarations().values) {
            if (ctx.getAbilityOperationType(abilityDecl.name) == null) {
                ctx = addAbilityMethods(ctx, abilityDecl)
            }
        }

        for (effectDecl in effectDecls.values) {
            ctx = addEffectOperations(ctx, effectDecl)
        }

        for (perfDecl in resolvedParsedPerformerDecls) {
            ctx = addEffectPerformer(ctx, perfDecl, allEffectDecls)
        }
        // Under the name this module calls it: `{ ExceptionToResult as ToResult }` is `perform ToResult in …`, and a
        // whole-module import's `perform exception::ExceptionToResult in …`; `perform` looks its types up by that name.
        for ((localName, perfDecl) in importedImpls) {
            ctx = addEffectPerformer(ctx, perfDecl, allEffectDecls, localName)
        }

        val allParsedAbilityDeclsForHash = abilityDecls + importedAbilities
        for (abilityImplDecl in abilityImplDecls) {
            ctx = addAbilityImpl(ctx, abilityImplDecl, allParsedAbilityDeclsForHash, importedAbilities, file)
        }

        // DERIVED instances — Rust `#[derive]` / Haskell `deriving`, written by the
        // compiler: every record / variant this module OWNS whose components all have
        // `Eq` gets a generated `impl Eq` (DerivedImplGenerator). It is the type's ONE
        // instance and is exported like any hand-written impl. Decided only now, with
        // the explicit impls already in `ctx`, so a newtype field's declared `Eq`
        // counts — derivation is conditional, and a shape holding a newtype with no
        // `Eq` simply gets no instance (`==` on it stays a type error).
        val derivedImplDecls = deriveAbilityImpls(
            module, typeDecls, abilityImplDecls, importedTypes,
            allParsedAbilityDeclsForHash, effectDecls, currentModulePath, ctx,
        )
        for (derivedDecl in derivedImplDecls) {
            resolvedAbilityImplDecls.add(derivedDecl)
            ctx = addAbilityImpl(ctx, derivedDecl, allParsedAbilityDeclsForHash, importedAbilities, file)
        }

        validateAbilities(
            module, abilityDecls, abilityImplDecls,
            typeDecls, importedTypes, importedAbilities,
            effectDecls, currentModulePath,
            context = ctx,
        )

        val performerAddedEffectsMap = (resolvedParsedPerformerDecls + importedImpls.values).associate { perf ->
            perf.performerName to perf.operations.flatMap { op ->
                op.effects?.effects ?: emptyList()
            }.toSet()
        }.filterValues { it.isNotEmpty() }

        // Performers that declare `initialize_scope`, so their ops read a
        // `scope` that `finalize_scope` tears down when the perform block exits.
        //
        // Built HERE, from every performer, rather than carried on
        // `PerformerTypeInfo`: `addEffectPerformer` skips a performer with no
        // associated types and no parameters entirely, which is the shape of a
        // plain scoped handler, so that record does not exist for the ones this
        // is about.
        val scopedPerformerNames = (resolvedParsedPerformerDecls + importedImpls.values)
            .filter { perf ->
                perf.operations.any { it.name == ScopedEffectConstants.INITIALIZE_SCOPE }
            }
            .map { it.performerName }
            .toSet()

        val implDeclarationsMap: Map<String, ParsedPerformerDecl> = resolvedParsedPerformerDecls.associateBy { it.performerName } +
            importedImpls

        // The resolved module is what the constraint generator typechecks and what
        // importers index (ProgramIndex), so derived impls ride along in it.
        val resolvedMod = if (convertedPerformerDecls.isEmpty() && derivedImplDecls.isEmpty()) {
            module
        } else {
            val resolvedDecls = module.decls.map { decl ->
                if (decl is ParsedPerformerDecl) {
                    convertedPerformerDecls[decl] ?: decl
                } else {
                    decl
                }
            } + derivedImplDecls
            ParsedModule(module.path, resolvedDecls)
        }

        return BuildResult(
            context = ctx,
            registry = DeclarationRegistry.from(typeDecls, abilityDecls, effectDecls),
            performerToEffect = performerToEffectMap,
            performerToEffectHash = performerToEffectHashMap,
            performerAddedEffects = performerAddedEffectsMap,
            scopedPerformers = scopedPerformerNames,
            implDeclarations = implDeclarationsMap,
            resolvedModule = resolvedMod,
        )
    }

    /**
     * The derived `Eq` instances this module owns — one generated impl per record /
     * variant that (a) is DECLARED here or is a builtin synthetic variant whose home
     * module this is (Option → std::option, Result → std::result), so the instance
     * exists exactly once program-wide; (b) is not a primitive (`Bool` is a native
     * BoolType with its own impl); (c) has no hand-written `Eq` impl here (that one
     * is rejected as a duplicate by ImplValidator — one error, not two); and (d)
     * structurally derives `Eq` by the solver's own predicate, with every explicit
     * impl already in [ctx] so a newtype component's declared `Eq` counts.
     * Needs `Eq` nameable in this module (its decl in scope), as a source impl would.
     */
    /**
     * The type NAMES this module already writes an `<ability>` impl for.
     *
     * Only used to stay OUT of the way: where a module writes its own instance the
     * compiler generates none, so the duplicate is reported once, by the validator,
     * rather than being manufactured here and then rejected.
     */
    private fun explicitImplTargetNames(
        explicitImpls: List<ParsedImplAbilityDecl>,
        abilityName: String,
    ): Set<String> = explicitImpls
        .filter { it.abilityName == abilityName }
        .mapNotNull { impl ->
            when (val t = impl.targetTypes.lastOrNull()) {
                is ParsedNamedType -> t.name
                is ParsedTypeApp -> t.constructor
                else -> null
            }
        }
        .toSet()

    private fun deriveAbilityImpls(
        module: ParsedModule,
        typeDecls: Map<String, ParsedTypeDecl>,
        explicitImpls: List<ParsedImplAbilityDecl>,
        importedTypes: Map<String, ParsedTypeDecl>,
        allAbilityDecls: Map<String, ParsedAbilityDecl>,
        effectDecls: Map<String, ParsedEffectDecl>,
        currentModulePath: String?,
        ctx: TypingContext,
    ): List<ParsedImplAbilityDecl> {
        // Per-ability nameability, not one gate for the whole pass. This used to
        // `return emptyList()` when `Eq` was absent, which silently meant "a module
        // that does not import Eq derives NOTHING" — invisible for Eq itself, since
        // `==` on a primitive is answered by an inline comparison node whether or not
        // an instance exists. `Arbitrary` has no such node: the instance is the only
        // way to generate a value, so inheriting Eq's gate made derivation depend on
        // whether the module happened to import an unrelated ability.
        val eqDecl = allAbilityDecls["Eq"]
        val eqHash = eqDecl?.let { it.identity }
        val eqNameable = WellKnownHashConstants.isEq(eqHash)
        // In a module that does not name `Eq`, `==` is still the built-in ability's. A type there that is structure all
        // the way down needs no instance — comparing its values by structure IS its equality — but one over parameters,
        // or holding a newtype with an equality of its own, would have that equality passed by: it gets its instance.
        val builtInEq = if (eqDecl != null) null else BuiltInAbilities.getRawAbilityDeclarations()["Eq"]?.takeIf { WellKnownHashConstants.isEq(it.identity) }

        val declaredHere = module.decls.filterIsInstance<ParsedTypeDecl>().map { it.name }.toSet()
        val homeHere = currentModulePath?.let { BuiltinTypeRegistry.getLocalTypesForModule(ModulePath.parse(it)) } ?: emptySet()
        val explicitEqTargets = explicitImplTargetNames(explicitImpls, "Eq")
        val registry = DeclarationRegistry.from(typeDecls + importedTypes, allAbilityDecls, effectDecls)
        val checker = com.mezze.language.typechecker.derive.ImplDerivation(ctx, registry)

        // A generated impl's names resolve as the receiving module's do.
        val derivedIn = currentModulePath ?: ""
        val derivedScope = registry.identityScope()

        // A PRIMITIVE has no `ParsedTypeDecl` to walk, so it is generated from its
        // home module rather than from the decl list — `Int` in `std::int`, `Str` in
        // `std::str`, exactly where a hand-written impl was allowed to live. The
        // instance has to exist for the same reason every other one does: a generic
        // position needs an `Eq Str` DICT to pass, and derivability alone is not one.
        // `Eq` and `Hash` are generated together, because they are one decision: a
        // hash container buckets by `hash` and compares by `eq`, and a derived
        // equality paired with a hand-written hash is the pairing the coherence rule
        // rejects for every other type.
        // Each generated impl needs its ability NAMEABLE here, exactly as a source
        // impl would — the `Eq` guard at the top of this function is the same rule.
        // `Hash` is checked separately because a module can perfectly well import
        // one and not the other, and generating an impl of an ability the module
        // cannot name fails later with "Ability 'Hash' is not defined or not
        // imported", pointing at an impl the author never wrote.
        val hashDecl = allAbilityDecls["Hash"]
        val hashNameable = hashDecl != null && WellKnownHashConstants.isHash(
            hashDecl.identity
        )
        val explicitHashTargets = explicitImplTargetNames(explicitImpls, "Hash")
        // A type's generated `Hash` needs no import: it is the built-in ability unless the module names another `Hash`.
        val hashDerivable = hashNameable || (hashDecl == null &&
            WellKnownHashConstants.isHash(BuiltInAbilities.getRawAbilityDeclarations()["Hash"]?.identity))
        val primitiveImpls = com.mezze.language.typechecker.derive.DerivedImplGenerator.primitiveEqNames
            .filter { it in homeHere }
            .flatMap { name ->
                listOfNotNull(
                    // `eqNameable` was implicit in the early return this function used
                    // to do; splitting the gate per ability makes it explicit here.
                    if (!eqNameable || name in explicitEqTargets) null
                    else com.mezze.language.typechecker.derive.DerivedImplGenerator.primitiveEqImpl(name),
                    if (!hashNameable || name in explicitHashTargets) null
                    else com.mezze.language.typechecker.derive.DerivedImplGenerator.primitiveHashImpl(name),
                )
            }
            .map { DeclIdentity.stampSynthetic(it, derivedScope, derivedIn) }

        // `Arbitrary` derives for the same shapes and by the same rule.
        //
        // The BUILT-IN decl is the fallback, and that is what makes it behave like
        // `Eq` rather than like an ordinary import. `allAbilityDecls` holds what the
        // module declares or imports, so keying off it alone would derive only in
        // modules that happen to `use` the ability — and generation must be available
        // wherever a type is declared, since the instance is the only way to produce a
        // value of it. `BuiltInAbilities` is the same channel `==` resolves through.
        val arbitraryDecl = allAbilityDecls["Arbitrary"]
        val arbitraryHash = arbitraryDecl?.let { it.identity }
        val arbitraryNameable = WellKnownHashConstants.isArbitrary(arbitraryHash)
        val explicitArbitraryTargets = explicitImplTargetNames(explicitImpls, "Arbitrary")

        // The BUILTIN types' `Arbitrary`, written by the compiler the way
        // `impl Eq for Int` is — a builtin does not get a hand-written impl in a
        // stdlib file.
        //
        // Gated on the module that DECLARES the ability, not on the type's home, and
        // that is the one way this differs from `Eq`. An `Arbitrary` body performs
        // `Sample`, so the generated impl has to land where `Sample` is in scope;
        // generating `impl Arbitrary for Int` into `std::int` would need that module
        // to import `std::effects::sample`, and `sample.mz` imports `std::int` for
        // its arithmetic — a cycle. The ability's own module already has both the
        // effect and the draw functions the generated impls forward to.
        val arbitraryDeclaredHere = declaresArbitrary(module)
        val builtinArbitraryImpls =
            if (!arbitraryNameable || !arbitraryDeclaredHere) emptyList()
            else com.mezze.language.typechecker.derive.DerivedImplGenerator.builtinArbitraryNames
                .filter { it !in explicitArbitraryTargets }
                .mapNotNull {
                    com.mezze.language.typechecker.derive.DerivedImplGenerator.builtinArbitraryImpl(it)
                }
                .map { DeclIdentity.stampSynthetic(it, derivedScope, derivedIn) }

        return primitiveImpls + builtinArbitraryImpls + typeDecls.values.flatMap { decl ->
            if (decl.name !in declaredHere && decl.name !in homeHere) return@flatMap emptyList()
            if (PrimitiveTypes.fromName(decl.name) != null) return@flatMap emptyList()

            val eqGenerated =
                if (decl.name in explicitEqTargets) null
                else if (eqNameable) com.mezze.language.typechecker.derive.DerivedImplGenerator.eqImpl(decl)
                    ?.takeIf { g -> checker.canDeriveAbility("Eq", receiverOf(decl, g), eqHash) }
                else if (builtInEq != null && decl.name in declaredHere) com.mezze.language.typechecker.derive.DerivedImplGenerator.eqImpl(decl)
                    ?.takeIf { g -> g.forallVars.isNotEmpty() || checker.hasDeclaredImplLeaf(receiverOf(decl, g)) }
                    ?.takeIf { g -> checker.canDeriveAbility("Eq", receiverOf(decl, g), builtInEq.identity) }
                else null

            val arbitraryGenerated =
                if (!arbitraryNameable || decl.name in explicitArbitraryTargets) null
                else com.mezze.language.typechecker.derive.DerivedImplGenerator.arbitraryImpl(decl)
                    ?.takeIf { g -> checker.canDeriveAbility("Arbitrary", receiverOf(decl, g), arbitraryHash) }

            // `Hash` beside the derived `Eq`, wherever the value's structural hash could disagree with it: a type over
            // parameters (one may be a newtype with an equality of its own) or one holding such a newtype. A type that
            // is structure all the way down keeps the structural hash, which is its derived instance already.
            val hashGenerated =
                if (eqGenerated == null || decl.name in explicitHashTargets || !hashDerivable) null
                else com.mezze.language.typechecker.derive.DerivedImplGenerator.hashImpl(decl)
                    ?.takeIf { g -> g.forallVars.isNotEmpty() || checker.hasDeclaredImplLeaf(receiverOf(decl, g)) }

            listOfNotNull(eqGenerated, hashGenerated, arbitraryGenerated)
                .map { DeclIdentity.stampSynthetic(it, derivedScope, derivedIn) }
        }
    }

    private fun declaresArbitrary(module: ParsedModule): Boolean =
        module.decls.filterIsInstance<ParsedAbilityDecl>().any { it.name == "Arbitrary" }

    /** The impl's receiver as a type, for the derivability question. */
    private fun receiverOf(decl: ParsedTypeDecl, generated: ParsedImplAbilityDecl): MezzeType =
        MezzeType.TypeApplication(
            decl.name,
            generated.forallVars.map { MezzeType.VarType(TypeVar.freshWithName(it)) },
        )

    private fun validateAbilities(
        module: ParsedModule,
        abilityDecls: Map<String, ParsedAbilityDecl>,
        abilityImplDecls: List<ParsedImplAbilityDecl>,
        typeDecls: Map<String, ParsedTypeDecl>,
        importedTypes: Map<String, ParsedTypeDecl>,
        importedAbilities: Map<String, ParsedAbilityDecl>,
        effectDecls: Map<String, ParsedEffectDecl>,
        currentModulePath: String?,
        // Fully-assembled context (local + prelude/imported impls). Used by F4 to see
        // inherent methods across modules when checking ability-impl shadowing.
        context: TypingContext,
    ) {
        val allParsedAbilityDecls = abilityDecls + importedAbilities
        val allParsedTypeDecls = typeDecls + importedTypes

        val localValidationRegistry = DeclarationRegistry.from(allParsedTypeDecls, abilityDecls, effectDecls)
        AbilityValidator.validateNameCollisions(localValidationRegistry, localTypeNames = module.decls.filterIsInstance<ParsedTypeDecl>().mapTo(HashSet()) { it.name })
        // Before the impl checks below, so the ROOT CAUSE wins: `type Id = Int;
        // impl Norm for Id` would otherwise report V0706 ("the impl can never be
        // found"), which is true but downstream — the alias is the mistake, and
        // V0706 narrows to function-type aliases once this rule is in force.
        TypeAliasTargetValidator.validate(module, localValidationRegistry)
        // An imported ability is placed at the item of this module's `use` that names it.
        val importItems = module.decls.filterIsInstance<ParsedUseDecl>().flatMap { (it.path as? ParsedUsePath.Selective)?.items.orEmpty() }
        AbilityValidator.validateNoSharedOperationNames(abilityDecls, importedAbilities) { name -> importItems.firstOrNull { (it.alias ?: it.name) == name }?.loc }

        for (abilityDecl in abilityDecls.values) {
            AbilityValidator.validateAbilityDeclaration(abilityDecl)
        }

        val implValidationRegistry = DeclarationRegistry.from(allParsedTypeDecls, allParsedAbilityDecls, effectDecls)
        for (abilityImplDecl in abilityImplDecls) {
            AbilityValidator.validateAbilityImplementation(
                impl = abilityImplDecl,
                registry = implValidationRegistry,
                context = context,
            )
        }

        val localAbilityNames = abilityDecls.keys
        val declaredTypeNames = module.decls.filterIsInstance<ParsedTypeDecl>().map { it.name }.toSet()
        val homeTypeNames = if (currentModulePath != null) {
            BuiltinTypeRegistry.getLocalTypesForModule(ModulePath.parse(currentModulePath))
        } else emptySet()
        val localTypeNames = declaredTypeNames + homeTypeNames
        val importedAbilityNames = importedAbilities.keys
        val importedTypeNames = importedTypes.keys

        for (abilityImplDecl in abilityImplDecls) {
            AbilityValidator.validateOrphanRules(
                impl = abilityImplDecl,
                localAbilityNames = localAbilityNames,
                localTypeNames = localTypeNames,
                importedAbilityNames = importedAbilityNames,
                importedTypeNames = importedTypeNames,
                currentModulePath = currentModulePath?.let { ModulePath.parse(it) },
                registry = implValidationRegistry,
            )
        }
    }

    fun addParsedTypeConstructors(ctx: TypingContext, typeDecl: ParsedTypeDecl, isImported: Boolean = false): TypingContext {
        var result = ctx
        when (val definition = typeDecl.definition) {
            is ParsedVariantDef -> {
                // A declaration with no parameters is one type whichever constructor builds it: converted once, not
                // once per constructor (which made a wide variant quadratic).
                val shared = if (typeDecl.typeParams.isEmpty() && definition.constructors.size > 1) {
                    typeVarCache.clear()
                    declaredResultType(typeDecl).takeIf { it.isGround }
                } else null
                for (constructor in definition.constructors) {
                    result = result.extendPoly(constructor.name, constructorScheme(typeDecl, constructor, shared))
                }
            }
            is ParsedRecordDef -> { }
            is ParsedNewtypeDef -> {
                if (isImported) return result
                typeVarCache.clear()
                val wrappedMezzeType = convertParsedTypeAnnotationInternal(definition.wrappedType)
                val typeArgs = typeDecl.typeParams.map { param -> typeParamVar(param) }
                val newtypeResult = WellKnownTypeApp.of(
                    typeDecl.name, typeArgs,
                    typeHash = typeDecl.identity
                )
                val constructorType = MezzeType.FunctionType(paramType = wrappedMezzeType, returnType = newtypeResult)
                val typeVars = mutableSetOf<TypeVar>()
                collectTypeVariables(constructorType, typeVars)
                result = result.extendPoly(definition.constructor, TypeScheme(typeVars.toList(), emptyList(), constructorType))
            }
            is ParsedTypeAliasDef -> { /* transparent alias — no constructor to bind */ }
        }
        return result
    }

    /** What a variant's [constructor] is bound to. */
    internal fun constructorScheme(typeDecl: ParsedTypeDecl, constructor: ParsedVariantCtorDef, result: MezzeType? = null): TypeScheme {
        val constructorType = buildParsedConstructorType(typeDecl, constructor, result)
        val typeVars = mutableSetOf<TypeVar>()
        collectTypeVariables(constructorType, typeVars)
        return TypeScheme(typeVars.toList(), emptyList(), constructorType)
    }

    /**
     * The declarations in scope as [build] sets them for a module that is one
     * imported [effect] or [ability] — what every conversion of an import reads.
     */
    internal fun scopeOfImported(effect: ParsedEffectDecl?, ability: ParsedAbilityDecl?, importedEffects: Map<String, ParsedEffectDecl>) {
        currentEffectDecls = (if (effect != null) mapOf(effect.name to effect) else emptyMap()) + importedEffects
        currentAbilityDecls = if (ability != null) mapOf(ability.name to ability) else emptyMap()
        currentTypeDecls = BUILTIN_TYPES_BY_NAME
    }

    /** An ability's operations as the record [build] registers for it. */
    internal fun abilityOperations(decl: ParsedAbilityDecl): MezzeType =
        addAbilityMethods(TypingContext.empty, decl).getAbilityOperationType(decl.name)!!

    /** An effect's operations as the record [build] registers for it. */
    internal fun effectOperations(decl: ParsedEffectDecl): MezzeType =
        addEffectOperations(TypingContext.empty, decl).getEffectOperationType(decl.name)!!

    /** The impls [build] derives for a module that is the one imported [ability]. */
    internal fun derivedForImported(ability: ParsedAbilityDecl): List<ParsedImplAbilityDecl> {
        val module = ParsedModule("<import-ability>", listOf(ability))
        // A module with no type of its own, and home to none, derives only the built-in types' `Arbitrary`.
        if (!declaresArbitrary(module)) return emptyList()
        return deriveAbilityImpls(
            module, BUILTIN_TYPES_BY_NAME, emptyList(), emptyMap(),
            mapOf(ability.name to ability), emptyMap(), null, TypingContext.empty,
        )
    }

    private fun buildParsedConstructorType(typeDecl: ParsedTypeDecl, constructor: ParsedVariantCtorDef, result: MezzeType? = null): MezzeType {
        typeVarCache.clear()
        val resultType = result ?: declaredResultType(typeDecl)
        val ctorType = when (val dataType = constructor.dataType) {
            null -> resultType
            else -> {
                val paramType = convertParsedTypeAnnotationInternal(dataType)
                MezzeType.FunctionType(
                    paramType = paramType,
                    returnType = resultType
                )
            }
        }
        return ctorType
    }

    /** The type a constructor of [typeDecl] builds, over the variables in [typeVarCache]. */
    private fun declaredResultType(typeDecl: ParsedTypeDecl): MezzeType {
        return if (typeDecl.typeParams.isEmpty()) {
            when (val def = typeDecl.definition) {
                is ParsedNewtypeDef -> WellKnownTypeApp.of(
                    typeDecl.name, emptyList(),
                    typeHash = typeDecl.identity
                )
                else -> {
                    val constructors = when (def) {
                        is ParsedVariantDef -> def.constructors.associate { ctor ->
                            ctor.name to ctor.dataType?.let { convertParsedTypeAnnotationInternal(it) }
                        }
                        is ParsedRecordDef -> emptyMap()
                        is ParsedNewtypeDef -> emptyMap()
                        is ParsedTypeAliasDef -> emptyMap()
                    }
                    MezzeType.VariantType(
                        constructors = constructors, rowVar = null,
                        // A declared variant always has an identity (stamped with its
                        // module), never a hashless fallback. S3.1: via the factory.
                        identity = TypeIdentity.declared(
                            typeDecl.name,
                            typeDecl.identity
                        )
                    )
                }
            }
        } else {
            WellKnownTypeApp.of(
                constructor = typeDecl.name,
                args = typeDecl.typeParams.map { param -> typeParamVar(param) },
                typeHash = typeDecl.identity
            )
        }
    }

    private fun addAbilityMethods(ctx: TypingContext, abilityDecl: ParsedAbilityDecl): TypingContext {
        typeVarCache.clear()
        val abilityRecordType = MezzeType.RecordType(
            fields = abilityDecl.operations.associate { op ->
                val constraints = op.abilityConstraints.map { constraint ->
                    MezzeType.FunctionAbilityConstraint(
                        abilityName = constraint.abilityName,
                        typeArgs = constraint.typeArgs.map { convertParsedTypeAnnotationInternal(it) },
                        abilityHash = currentAbilityDecls[constraint.abilityName]?.contentHash
                    )
                }
                val opEffects = op.effects?.let { effectRow ->
                    val hashes = effectRow.effects.mapNotNull { name ->
                        currentEffectDecls[name]?.contentHash?.let { name to it }
                    }.toMap()
                    MezzeType.EffectRow.simple(
                        effectRow.effects.toSet(), rowVar = null,
                        performed = effectRow.isPerformed, effectHashes = hashes
                    )
                }
                // Row subtraction on nested callback rows: any effect
                // declared on a callback's row that ISN'T declared on the
                // enclosing op's return row is HANDLED by the op (e.g.,
                // `spawn : {f: {} -> 'a <Exception, ...>} -> Promise 'a
                // <Async, ...>` — Exception is caught by spawn).
                val outerReturnEffectNames = opEffects?.allEffectNames ?: emptySet()
                val rawConvertedParam = convertParsedTypeAnnotationInternal(op.paramType)
                val convertedParam = TypeAnnotationConverter.stampCaughtOnCallbackRowsPublic(
                    rawConvertedParam,
                    outerReturnEffectNames
                )
                op.name to MezzeType.FunctionType(
                    paramType = convertedParam,
                    returnType = convertParsedTypeAnnotationInternal(op.returnType),
                    effects = opEffects, abilityConstraints = constraints
                )
            }
        )
        return ctx.extendWithAbilityOperationType(abilityDecl.name, abilityRecordType, abilityDecl.contentHash)
    }

    private fun addEffectOperations(ctx: TypingContext, effectDecl: ParsedEffectDecl): TypingContext {
        typeVarCache.clear()
        val effectRecordType = MezzeType.RecordType(
            fields = effectDecl.operations.associate { op ->
                // Row subtraction: compute callback rows' extras that are
                // NOT on this op's outer return row — they're "handled"
                // by this op. Stamp caughtByAncestor on all nested
                // callback rows to encode this.
                val outerReturnEffectNames = op.effects.toSet()
                val rawConvertedParam = convertParsedTypeAnnotationInternal(op.paramType)
                val convertedParam = TypeAnnotationConverter.stampCaughtOnCallbackRowsPublic(
                    rawConvertedParam,
                    outerReturnEffectNames
                )
                // Collect caught effects from all nested callback rows —
                // these are what this op catches. Stamp caughtByAncestor
                // on any FunctionType's effect row in the return type
                // (needed when the return is itself a function returning
                // a Promise or similar with its own effect row).
                val caughtEffects = TypeAnnotationConverter.collectCaughtByAncestorFromType(convertedParam)
                val rawConvertedReturn = convertParsedTypeAnnotationInternal(op.returnType)
                val convertedReturn = TypeAnnotationConverter.stampCaughtOnAllEffectRowsPublic(
                    rawConvertedReturn, caughtEffects
                )
                // An op's `with` clause becomes a constraint on its type, exactly
                // as for an ability method (see addAbilityMethods) and an ordinary
                // function. Omitting it made the clause parse-and-vanish: the call
                // site emits `AbilityRequired` from the callee type's constraints,
                // so an empty list there means the obligation is never checked.
                val opAbilityConstraints = op.abilityConstraints.map { constraint ->
                    MezzeType.FunctionAbilityConstraint(
                        abilityName = constraint.abilityName,
                        typeArgs = constraint.typeArgs.map { convertParsedTypeAnnotationInternal(it) },
                        abilityHash = currentAbilityDecls[constraint.abilityName]?.contentHash
                    )
                }
                op.name to MezzeType.FunctionType(
                    paramType = convertedParam,
                    returnType = convertedReturn,
                    effects = null,
                    abilityConstraints = opAbilityConstraints
                )
            }
        )
        return ctx.extendWithEffectOperationType(effectDecl.name, effectRecordType, effectDecl.contentHash)
    }

    private fun extractSuspensionType(
        implDecl: ParsedPerformerDecl,
        associatedTypes: Map<String, MezzeType>
    ): MezzeType? {
        for (op in implDecl.operations) {
            val impl = op.implementation
            if (impl !is ParsedLambda) continue
            val suspendWithValue = findSuspendWithValueParsed(impl.body)
            if (suspendWithValue != null) {
                return inferParsedPayloadType(suspendWithValue, associatedTypes)
            }
        }
        return null
    }

    private fun findSuspendWithValueParsed(expr: ParsedExpr): ParsedExpr? {
        return when (expr) {
            is ParsedFunctionCall -> {
                val callee = expr.function
                if (ScopedEffectConstants.contHandle(callee) == ScopedEffectConstants.CONT_ABORT) {
                    val v = extractRecordField(expr.arguments, ScopedEffectConstants.VAL_FIELD)
                    if (v != null) return v
                }
                findSuspendWithValueParsed(expr.arguments)
            }
            is ParsedDo -> {
                findSuspendWithValueParsed(expr.result) ?: run {
                    for (stmt in expr.statements.reversed()) {
                        when (stmt) {
                            is ParsedStatement.Expr -> {
                                val found = findSuspendWithValueParsed(stmt.expr)
                                if (found != null) return found
                            }
                            is ParsedStatement.Let -> {
                                val found = findSuspendWithValueParsed(stmt.value)
                                if (found != null) return found
                            }
                        }
                    }
                    null
                }
            }
            is ParsedIf -> {
                findSuspendWithValueParsed(expr.thenBranch) ?: findSuspendWithValueParsed(expr.elseBranch)
            }
            is ParsedMatch -> {
                for (case in expr.cases) {
                    val found = findSuspendWithValueParsed(case.body)
                    if (found != null) return found
                }
                null
            }
            is ParsedLambda -> findSuspendWithValueParsed(expr.body)
            else -> null
        }
    }

    private fun extractRecordField(args: ParsedExpr, fieldName: String): ParsedExpr? {
        if (args !is ParsedRecordLit) return null
        for (entry in args.entries) {
            if (entry is ParsedRecordEntry.Field && entry.name == fieldName) {
                return entry.value
            }
        }
        return null
    }

    private fun inferParsedPayloadType(expr: ParsedExpr, associatedTypes: Map<String, MezzeType>): MezzeType =
        when (expr) {
            is ParsedVariantConstruct -> {
                val payloadType = expr.value?.let { inferParsedPayloadType(it, associatedTypes) }
                when (expr.constructor) {
                    BuiltinTypes.ERR, BuiltinTypes.OK -> {
                        val errorType = associatedTypes["error"] ?: MezzeType.VarType(TypeVar.fresh())
                        WellKnownTypeApp.of(
                            constructor = BuiltinTypes.RESULT,
                            args = listOf(MezzeType.VarType(TypeVar.fresh()), errorType)
                        )
                    }
                    BuiltinTypes.NONE -> WellKnownTypeApp.of(
                        constructor = BuiltinTypes.OPTION,
                        args = listOf(MezzeType.VarType(TypeVar.fresh()))
                    )
                    BuiltinTypes.SOME -> WellKnownTypeApp.of(
                        constructor = BuiltinTypes.OPTION,
                        args = listOf(payloadType ?: MezzeType.VarType(TypeVar.fresh()))
                    )
                    else -> MezzeType.VariantType(
                        constructors = mapOf(expr.constructor to payloadType),
                        rowVar = RowVar.fresh()
                    )
                }
            }
            is ParsedRecordLit -> {
                val fields = mutableMapOf<String, MezzeType>()
                for (entry in expr.entries) {
                    if (entry is ParsedRecordEntry.Field) {
                        fields[entry.name] = entry.value?.let { inferParsedPayloadType(it, associatedTypes) }
                            ?: associatedTypes[entry.name]
                            ?: MezzeType.VarType(TypeVar.fresh())
                    }
                }
                MezzeType.RecordType(fields)
            }
            is ParsedIdentifier -> associatedTypes[expr.localName] ?: MezzeType.VarType(TypeVar.fresh())
            // A LITERAL payload has a type that needs no inference, and leaving it
            // to the `else` below was a silent soundness hole, not a gap in
            // coverage. The suspension type is unified with the perform block's
            // type ("perform body must return the same type that handler X
            // produces"), so a fresh variable there does not mean "unknown" — it
            // UNIFIES WITH ANYTHING and the comparison succeeds vacuously.
            // Measured with `throw = { error } -> cont.abort { val = "ABORTED-STRING" }`
            // against a block declared Int: `run : {} -> Int` checked clean, then
            // printed the Str and died at `Cannot multiply String and Long`.
            //
            // Spelled from ExprLiteralConstraints, which is authoritative for what
            // each literal's type is. `Nat` is deliberately absent: its type is a
            // newtype read from `typeDeclarations` (see `natLiteralType`), which is
            // not what this walker has, and guessing it would be worse than
            // leaving it to the general case.
            is ParsedIntLit -> MezzeType.IntType
            is ParsedFloatLit -> MezzeType.FloatType
            is ParsedFracLit -> MezzeType.FracType
            is ParsedStringLit -> MezzeType.StringType
            is ParsedCharLit -> MezzeType.CharType
            // STILL A HOLE for a COMPUTED payload (`cont.abort { val = f {} }`): this
            // walker runs at context-build time over PARSED, un-typechecked
            // expressions, so it cannot type a call. A fresh variable keeps the
            // comparison vacuous for those, exactly as above.
            //
            // The real fix is not more cases here — it is to stop guessing: the
            // SOLVED `performReturn` from `ImplValidator`'s per-op solve is the
            // honest answer, compared against each perform site's block type in a
            // post-solve pass like `TypeChecker.checkConstructorPayloads` (which
            // exists for the same reason — a check that deferred and never came
            // back). Ordering is why it cannot simply be fed forward: that solve
            // runs during constraint generation, and a perform site may precede
            // the impl in the file. Pinned as a BREAK in
            // PerformAbortPayloadSpecTest.
            else -> MezzeType.VarType(TypeVar.fresh())
        }

    private fun addEffectPerformer(
        ctx: TypingContext,
        implDecl: ParsedPerformerDecl,
        effectDecls: Map<String, ParsedEffectDecl>,
        localName: String = implDecl.performerName,
    ): TypingContext {
        val effectDecl = effectDecls[implDecl.effect.localName] ?: return ctx
        val hasAssocTypes = effectDecl.associatedTypes.isNotEmpty()
        if (!hasAssocTypes && implDecl.params.isEmpty()) return ctx

        // Unconditionally — this declaration gets its own variable scope.
        //
        // Gating the clear on `hasAssocTypes` left the other live path (no
        // associated types, but parameters below to convert) reusing whatever the
        // PREVIOUS declaration left in the cache, so this performer's `'a` could
        // silently BE that declaration's `'a`. That is the mirror of splitting one
        // written variable in two: here two unrelated ones are fused. The early
        // returns above already cover the case where there is nothing to convert.
        typeVarCache.clear()

        val contentHash = implDecl.contentHash
            ?: error("Content hash not computed for impl: ${implDecl.performerName}. " +
                "Ensure computeDeclarationHashes was called before ContextBuilder.")

        // #22: `Polyglot` is THE foreign boundary — its associated type `'f` is a
        // guest-language handle. Mint its binding as a FOREIGN-KINDED var: still
        // flexible (it unifies with each provider's `newtype <Lang>Foreign = Foreign`,
        // so chains infer with no annotations), but gated in unification against
        // STRUCTURAL targets so a provider op declared `-> Result XForeign` cannot
        // launder the bare foreign into a `Result` (which crashed `match … is Ok/Err`
        // at runtime). The handler's own `having 'f = 'g` binding is abstract, so
        // there is no structural signal to key on — the effect name is.
        val isForeignEffect = implDecl.effect.localName == TypeVar.POLYGLOT_EFFECT_NAME
        val performerType = if (hasAssocTypes) {
            val bindingFields = implDecl.associatedTypeBindings.mapValues { (_, ann) ->
                convertParsedTypeAnnotationInternal(ann)
            }
            MezzeType.RecordType(
                fields = effectDecl.associatedTypes.associate { assocType ->
                    val varName = assocType.removePrefix("'")
                    val binding = if (isForeignEffect) MezzeType.VarType(TypeVar.foreignKinded())
                        else bindingFields[assocType] ?: bindingFields["'$assocType"] ?: MezzeType.VarType(TypeVar.fresh())
                    varName to binding
                }
            )
        } else MezzeType.RecordType(emptyMap())

        val performerFieldsType = if (implDecl.params.isNotEmpty()) {
            MezzeType.RecordType(fields = implDecl.params.associate { p ->
                p.name to convertParsedTypeAnnotationInternal(p.type)
            })
        } else null

        val associatedTypesMap = if (hasAssocTypes) performerType.fields else emptyMap()
        val suspensionType = extractSuspensionType(implDecl, associatedTypesMap)

        val performerInfo = TypingContext.PerformerTypeInfo(
            performerName = implDecl.performerName,
            effectName = implDecl.effect.localName,
            associatedTypes = performerType,
            performerFields = performerFieldsType,
            suspensionType = suspensionType,
            contentHash = contentHash,
            isScoped = implDecl.operations.any {
                it.name == ScopedEffectConstants.INITIALIZE_SCOPE
            },
        )
        return ctx.extendWithPerformerTypeInfo(contentHash, performerInfo, localName)
    }

    private fun addAbilityImpl(
        ctx: TypingContext,
        implDecl: ParsedImplAbilityDecl,
        allAbilityDecls: Map<String, ParsedAbilityDecl> = emptyMap(),
        importedAbilities: Map<String, ParsedAbilityDecl> = emptyMap(),
        file: String = "<module>"
    ): TypingContext {
        val targetTypeNames = implDecl.targetTypes.map { getTypeName(it) }

        val implKey = implDecl.contentHash
            ?: throw IllegalStateException(
                "Content hash not computed for impl: ${implDecl.abilityName ?: "inherent"} ${implDecl.targetTypes}. " +
                "Ensure computeDeclarationHashes was called before ContextBuilder."
            )

        if (implDecl.isInherent) {
            return addAnonymousImpl(ctx, implDecl, targetTypeNames, implKey, file)
        }

        val abilityDeclHash = allAbilityDecls[implDecl.abilityName!!]?.contentHash
            ?: importedAbilities[implDecl.abilityName!!]?.contentHash
            ?: (if (implDecl.derived) BuiltInAbilities.getRawAbilityDeclarations()[implDecl.abilityName!!]?.contentHash else null)
        val implInfo = AbilityImplFactory.build(
            implDecl, abilityDeclHash
        )

        return ctx.extendWithImpl(implKey, implInfo)
    }

    private fun addAnonymousImpl(
        ctx: TypingContext,
        implDecl: ParsedImplAbilityDecl,
        targetTypeNames: List<String>,
        implKey: Hash,
        @Suppress("UNUSED_PARAMETER") file: String = "<module>"
    ): TypingContext {
        val targetTypeName = targetTypeNames.firstOrNull() ?: return ctx
        // The hash that dispatch keys on: the target type's DECLARED-identity hash.
        // A locally-declared nominal target (`impl JvmForeign`) is keyed by its
        // own decl hash — the AUTHORITATIVE source, kept FIRST so this change is
        // behaviour-neutral for every existing simple-nominal impl. Only when the
        // name isn't a local decl — a TYPE-APPLICATION target like
        // `impl Result JvmForeign InteropError`, whose mangled `targetTypeName`
        // (`Result_JvmForeign_InteropError`) is never a decl key — do we fall back
        // to the CONSTRUCTOR's decl hash (`Result`), the same quantity the receiver
        // produces via declaredHashOf. That fallback is what makes an
        // `impl Result …` block selectable for a `Result …` receiver (previously the
        // target hash came out null and dispatch picked the wrong candidate). See
        // [implTargetDeclaredHash].
        val targetTypeHash = currentTypeDecls[targetTypeName]?.contentHash
            ?: implTargetDeclaredHash(implDecl)
        val implTargetType = implDecl.targetTypes.firstOrNull()?.let { convertParsedTypeAnnotation(it) }

        var result = ctx
        for (op in implDecl.operations) {
            // Clear ONCE per op and convert param + return + constraints through
            // the shared typeVarCache (convertParsedTypeAnnotationInternal does
            // NOT clear). This keeps a var named `'r` the SAME across the
            // signature AND the `with C 'r` constraints below — without it a
            // locally-declared inherent method dropped its constraint, its body's
            // obligation (`x.into_response {}`) resolved eagerly, and the var
            // collapsed to the first concrete type (the limitation documented in
            // http_server.mz routing section). The imported path already carries these.
            typeVarCache.clear()
            val paramType = op.paramType?.let { convertParsedTypeAnnotationInternal(it) }
                ?: inferParamTypeFromLambda(op.implementation) { parsedType, name ->
                    val isSynthetic = (parsedType as? ParsedNamedType)
                        ?.let { it.name.removePrefix("'") == name } ?: false
                    if (isSynthetic) MezzeType.VarType(TypeVar.fresh())
                    else convertParsedTypeAnnotationInternal(parsedType)
                }
            val returnType = op.returnType?.let { convertParsedTypeAnnotationInternal(it) }
                ?: MezzeType.VarType(TypeVar.fresh())
            val opConstraints = op.abilityConstraints.map { c ->
                MezzeType.FunctionAbilityConstraint(
                    abilityName = c.abilityName,
                    typeArgs = c.typeArgs.map { convertParsedTypeAnnotationInternal(it) },
                    abilityHash = currentAbilityDecls[c.abilityName]?.contentHash
                        ?: com.mezze.language.typechecker.StdlibIdentities.ability(c.abilityName),
                )
            }

            result = result.extendWithAnonymousMethod(TypingContext.InherentMethodInfo(
                targetTypeName = targetTypeName, methodName = op.name,
                methodType = MezzeType.FunctionType(paramType = paramType, returnType = returnType, abilityConstraints = opConstraints),
                implContentHash = implKey,
                // Content hash of the TARGET type. Populates the hash index so member
                // dispatch can disambiguate two same-named types from different modules
                // (name stays the fallback for builtins with no decl hash). Additive —
                // the name-keyed maps are unchanged. project_classparam_runtime_dispatch_tuple.
                targetTypeHash = targetTypeHash,
                targetType = implTargetType,
                implStartLine = implDecl.loc.startLine, implStartCol = implDecl.loc.startCol,
                implSourceFile = implDecl.loc.file
            ))
        }

        result = result.extendWithImpl(implKey, AbilityImplFactory.build(implDecl, abilityDeclHash = null))
        return result
    }

    private fun inferParamTypeFromLambda(
        implementation: ParsedExpr,
        // The DEFAULT shares one variable scope across the whole parameter list —
        // see TypeAnnotationConverter.convertSignature. Per-field conversion split
        // the `'a` of `{ x: 'a, y: 'a }` into two variables. (A caller that passes
        // its own converter owns its scoping; both current overrides resolve each
        // field against the ability's declared op type, so they have no shared
        // variable to lose.)
        convertField: (ParsedTypeAnnotation, String) -> MezzeType = { ann, _ ->
            convertParsedTypeAnnotationInternal(ann)
        }
    ): MezzeType {
        val lambda = implementation as? ParsedLambda
            ?: return MezzeType.RecordType(fields = emptyMap(), rowVar = null)
        return when (val params = lambda.params) {
            is ParsedLambdaParams.Typed -> MezzeType.RecordType(
                fields = run {
                    typeVarCache.clear()
                    sharedRowVar.reset()
                    params.fields.associate { it.name to convertField(it.type, it.name) }
                },
                rowVar = null
            )
            is ParsedLambdaParams.Untyped -> MezzeType.RecordType(
                fields = if (params.names.isEmpty()) emptyMap()
                         else params.names.associateWith { MezzeType.VarType(TypeVar.fresh()) },
                rowVar = null
            )
        }
    }

    /** An imported inherent impl's target, as each of its methods reads it. */
    internal class ImportedInherentTarget(
        val name: String,
        val type: MezzeType?,
        val hash: Hash?,
        val varsByName: Map<String, TypeVar>,
        val varsInOrder: List<TypeVar>,
    )

    /** The target of the imported inherent impl [implDecl]; null when it names none. */
    internal fun importedInherentTarget(implDecl: ParsedImplAbilityDecl, ownTargetHash: Hash? = null): ImportedInherentTarget? {
        val targetTypeName = implDecl.targetTypes.map { getTypeName(it) }.firstOrNull() ?: return null
        val implTargetType = implDecl.targetTypes.firstOrNull()?.let { convertParsedTypeAnnotation(it) }
        // Constructor-level declared hash (see the identical note + rationale in
        // addAnonymousImpl/implTargetDeclaredHash). Local decl hash first
        // (authoritative, behaviour-neutral); fall back to the constructor's
        // declared hash ONLY for a genuine type application with args
        // (`impl Result <T> <E>`) — never a bare nominal, whose cross-module hash
        // could differ from the receiver's and break name-fallback dispatch.
        // The impl's own module's answer first: the importer's table is keyed by bare name.
        val targetTypeHash = ownTargetHash
            ?: currentTypeDecls[targetTypeName]?.contentHash
            ?: implTargetType?.takeIf { it is MezzeType.TypeApplication && it.args.isNotEmpty() }
                ?.let { com.mezze.language.typechecker.util.declaredHashOf(it) }
        val targetTypeVarsByName = mutableMapOf<String, TypeVar>()
        if (implTargetType != null) collectVarTypesByName(implTargetType, targetTypeVarsByName)
        val targetVarsInOrder = if (implTargetType != null) collectVarTypesInOrder(implTargetType) else emptyList()
        return ImportedInherentTarget(targetTypeName, implTargetType, targetTypeHash, targetTypeVarsByName, targetVarsInOrder)
    }

    /** What the method [op] of the imported inherent impl [implDecl] is registered as. */
    internal fun importedInherentMethod(
        target: ImportedInherentTarget,
        implDecl: ParsedImplAbilityDecl,
        implKey: Hash,
        op: ParsedImplOp,
        opReturnTypes: Map<String, MezzeType>,
        opParamTypes: Map<String, MezzeType>,
        opEffects: Map<String, MezzeType.EffectRow>,
        opConstraints: Map<String, List<MezzeType.FunctionAbilityConstraint>>,
    ): TypingContext.InherentMethodInfo {
        val targetTypeName = target.name
        val implTargetType = target.type
        val targetTypeHash = target.hash
        val targetTypeVarsByName = target.varsByName
        val targetVarsInOrder = target.varsInOrder
        val paramType = opParamTypes[op.name]
            ?: op.paramType?.let { convertParsedTypeAnnotation(it) }
            ?: inferParamTypeFromLambda(op.implementation) { ann, name ->
                if (name == "it" && implTargetType != null) implTargetType
                else convertParsedTypeAnnotation(ann)
            }
        // The type the home module's check settled, as the parameters take theirs: written again here, `-> RouteGroup` is a name this
        // module may not import, and a name carries none of the rows its handlers' effects are in.
        val rawReturnType = opReturnTypes[op.name]
            ?: op.returnType?.let { convertParsedTypeAnnotation(it) } ?: MezzeType.VarType(TypeVar.fresh())

        // Align the param record and the return TOGETHER, as one FunctionType,
        // through a SINGLE alignToTarget pass. Aligning them separately runs two
        // independent var-remaps, so a type var shared between a param and the
        // return (e.g. `get_or: {…, def: 'a} -> 'a`) is re-split into two
        // distinct instances — and `top.get_or{def=..}` then records `'a`
        // instead of the pinned argument type. One pass preserves the sharing.
        // Inferred ability constraints (`with FromJson 'a Str`, etc.) harvested
        // from the imported op's post-solve type. Included IN the FunctionType so
        // alignToTarget's var-remap keeps them consistent with param/return; the
        // constraint's data var already equals the return var (the lambda body IS
        // the return), so pinning the return at the call site pins the codec target.
        // An inherent method's harvested constraints can include a PHANTOM: a
        // `with C 'r` the author declared whose `'r` the home-module solve
        // severed from the parameter it describes (the recurring
        // one-written-typevar-two-typevars shape). For
        // `{ make: {x}->'r } with Widen 'r` the post-solve type carries TWO
        // Widen constraints — `Widen 'e5` (the body's `answered.widen{}`, with
        // `'e5` = make's return, the obligation that is actually tied to a
        // parameter) and `Widen 'r` (the declared one, now an orphan: `'r`
        // occurs nowhere in the method's param or return). The orphan is a
        // duplicate of the tied one, but at a call inside a lambda it is what
        // generalizes onto the caller as `with Widen 'a` — a constraint over a
        // variable absent from the caller's type, which can never discharge or
        // be a type error (`RouteGroup.otherwise`; run_server / main in the
        // showcase). A scheme constraint whose variables all occur nowhere in
        // the signature is not a real quantified obligation, so drop it; ground
        // constraints (no vars) and any constraint with a variable actually in
        // the param/return are kept untouched.
        val opConstraintsForOp = run {
            val raw = opConstraints[op.name].orEmpty()
            if (raw.isEmpty()) raw else {
                val sigVars = (collectVarTypesInOrder(paramType) +
                    collectVarTypesInOrder(rawReturnType)).toSet()
                raw.filter { c ->
                    val cVars = (c.typeArgs + c.associatedTypeBindings.values)
                        .flatMap { collectVarTypesInOrder(it) }
                    cVars.isEmpty() || cVars.any { it in sigVars }
                }
            }
        }
        val methodType: MezzeType.FunctionType =
            if (targetVarsInOrder.isNotEmpty() && paramType is MezzeType.RecordType) {
                val alignedWhole = alignToTarget(
                    MezzeType.FunctionType(paramType = paramType, returnType = rawReturnType, effects = opEffects[op.name], abilityConstraints = opConstraintsForOp),
                    targetVarsInOrder, targetTypeVarsByName
                )
                alignedWhole as? MezzeType.FunctionType
                    ?: MezzeType.FunctionType(paramType = paramType, returnType = rawReturnType, effects = opEffects[op.name], abilityConstraints = opConstraintsForOp)
            } else {
                MezzeType.FunctionType(paramType = paramType, returnType = rawReturnType, effects = opEffects[op.name], abilityConstraints = opConstraintsForOp)
            }

        return TypingContext.InherentMethodInfo(
            targetTypeName = targetTypeName, methodName = op.name,
            methodType = methodType,
            implContentHash = implKey,
            // See addAnonymousImpl — populate the target type's content hash for
            // hash-preferring dispatch (currentTypeDecls covers imported types).
            targetTypeHash = targetTypeHash,
            targetType = implTargetType,
            implStartLine = implDecl.loc.startLine, implStartCol = implDecl.loc.startCol,
            implSourceFile = implDecl.loc.file, isImported = true
        )
    }

    fun registerImportedInherentImpl(
        ctx: TypingContext,
        implDecl: ParsedImplAbilityDecl,
        implKey: Hash,
        @Suppress("UNUSED_PARAMETER") file: String = "<import>",
        opReturnTypes: Map<String, MezzeType> = emptyMap(),
        opParamTypes: Map<String, MezzeType> = emptyMap(),
        opEffects: Map<String, MezzeType.EffectRow> = emptyMap(),
        opConstraints: Map<String, List<MezzeType.FunctionAbilityConstraint>> = emptyMap(),
        ownTargetHash: Hash? = null,
    ): TypingContext {
        val target = importedInherentTarget(implDecl, ownTargetHash) ?: return ctx
        var result = ctx
        for (op in implDecl.operations) {
            result = result.extendWithAnonymousMethod(
                importedInherentMethod(target, implDecl, implKey, op, opReturnTypes, opParamTypes, opEffects, opConstraints),
            )
        }

        result = result.extendWithImpl(implKey, AbilityImplFactory.build(implDecl, abilityDeclHash = null))
        return result
    }

    private fun alignToTarget(type: MezzeType, targetVarsInOrder: List<TypeVar>, targetVarsByName: Map<String, TypeVar>): MezzeType {
        if (targetVarsInOrder.isEmpty()) return type
        val byName = alignVarTypesByName(type, targetVarsByName)
        val freeAfterName = collectVarTypesInOrder(byName)
        if (freeAfterName.size == targetVarsInOrder.size &&
            freeAfterName.zip(targetVarsInOrder).any { (a, b) -> a != b }) {
            return alignVarTypesByMapping(byName, freeAfterName.zip(targetVarsInOrder).toMap())
        }
        return byName
    }

    private fun getTypeName(annotation: ParsedTypeAnnotation): String =
        AbilityImplFactory.typeNameOf(annotation)

    /**
     * The CONSTRUCTOR-level declared hash of a TYPE-APPLICATION impl target —
     * ONLY for a genuine application with type args (`impl Result JvmForeign
     * InteropError`, `impl Option 'a`), never for a bare nominal target
     * (`impl Client`, `impl JvmForeign`). This is a NARROW fallback used only when
     * `currentTypeDecls[mangledName]` misses — which it always does for the mangled
     * `Result_JvmForeign_InteropError` form. It reads the constructor's declared
     * hash (`Result`) via [declaredHashOf], the same STABLE quantity a `Result …`
     * receiver produces at the dispatch site, so an `impl Result <T> <E>` block
     * becomes selectable for a `Result <T> <E>` receiver.
     *
     * Restricting to `args.isNotEmpty()` is load-bearing: a bare nominal target's
     * cross-module conversion can mint a hash that DIFFERS from the receiver's
     * (module-local decl hashes need not agree across the import boundary), so
     * supplying it would turn a working name-match (null hash) into a hash-veto
     * MISMATCH — the #-regression on cross-module `impl Client`/`impl Req` chains.
     * A type application's constructor is a nominal DECLARATION whose hash is
     * stable wherever the constructor is declared (stdlib `Result`/`Option`), so
     * only that case is safe here. Bare nominals return null → the existing
     * name-fallback path (unchanged from before this fix).
     */
    private fun implTargetDeclaredHash(implDecl: ParsedImplAbilityDecl): Hash? =
        implDecl.targetTypes.firstOrNull()
            ?.let { convertParsedTypeAnnotation(it) }
            ?.let { converted ->
                if (converted is MezzeType.TypeApplication && converted.args.isNotEmpty())
                    // BUG 1: prefer the APPLIED hash, so `impl Result PyForeign IErr`
                    // and `impl Result JsForeign IErr` file under DIFFERENT keys
                    // instead of both landing on `Result`'s constructor hash, where
                    // the second silently overwrote the first. A generic
                    // `impl Result 'a 'e` has no concrete arg, mints no applied hash,
                    // and keeps the constructor hash — the receiver side tries the
                    // applied hash first and falls back, so the generic impl stays
                    // reachable exactly as before.
                    com.mezze.language.typechecker.util.appliedHashOf(converted)
                        ?: com.mezze.language.typechecker.util.declaredHashOf(converted)
                // An applied record or variant ALIAS (`impl Box Int` for
                // `type Box 'a = { v: 'a }`) converts to the expanded record,
                // its arguments folded into the fields. File it under the
                // constructor's hash, like the receiver's; which `Box` impl a
                // receiver means is then decided by structure (pickByReceiverHash).
                else if (converted !is MezzeType.TypeApplication &&
                    implDecl.targetTypes.first() is com.mezze.language.parsedast.ParsedTypeApp)
                    com.mezze.language.typechecker.util.declaredHashOf(converted)
                else null
            }

    private fun buildConversionConfig() = TypeAnnotationConverter.ConversionConfig(
        resolveTypeHash = { currentTypeDecls[it]?.let { d -> d.identity } },
        resolveAbilityHash = { currentAbilityDecls[it]?.contentHash },
        validateEffects = { effectRow ->
            TypeAnnotationConverter.validateUnknownEffects(
                effectRow, currentEffectDecls.keys
            )
        },
        resolveEffectHashes = { names ->
            names.mapNotNull { name ->
                currentEffectDecls[name]?.contentHash?.let { name to it }
            }.toMap()
        },
        effectName = { name, stamped, at ->
            EffectNames.declared(name, stamped, at) { n, h ->
                if (h == null) currentEffectDecls[n] else currentEffectDecls.values.firstOrNull { it.contentHash == h }
            }
        },
        honorOpenRowVars = true,
        stripTickFromTypeVars = true,
        resolveTypeAlias = { name ->
            // Transparent alias inlining for `type X = <anything>`. Fires for
            // every RHS shape of a `type` decl. `newtype` stays labelled.
            currentTypeDecls[name]?.let { decl ->
                aliasedAnnotationForTypeDecl(decl)?.let { ann -> ann to decl.typeParams }
            }
        },
    )

    fun convertParsedTypeAnnotation(annotation: ParsedTypeAnnotation): MezzeType {
        typeVarCache.clear()
        sharedRowVar.reset()
        return TypeAnnotationConverter.convertWith(
            annotation, buildConversionConfig(), typeVarCache, sharedRowVar
        )
    }

    /**
     * The variable a declaration's type parameter [param] stands for, through the
     * SAME converter, and so the same cache key, its body's annotations use.
     *
     * Looked up by the parameter's declared spelling, `'a` became TWO variables:
     * the converter keys `a` (it strips the tick), the lookup keyed `'a`. A
     * constructor was then `{ ['g] } -> Box 'h` — its result's argument unrelated
     * to its payload — so `Box.(["s"])` checked as a `Box Int`.
     */
    private fun typeParamVar(param: String): MezzeType = convertParsedTypeAnnotationInternal(
        ParsedNamedType(if (param.startsWith("'")) param else "'$param", Loc("<type-param>", 0, 0, 0, 0)),
    )

    fun convertParsedTypeAnnotationInternal(annotation: ParsedTypeAnnotation): MezzeType {
        return TypeAnnotationConverter.convertWith(
            annotation, buildConversionConfig(), typeVarCache, sharedRowVar
        )
    }

    private fun addBuiltInParsedTypes(typeDecls: MutableMap<String, ParsedTypeDecl>) {
        for (decl in BUILTIN_TYPE_DECLS) typeDecls.putIfAbsent(decl.name, decl)
    }

    companion object {
        /**
         * The declarations that make `Bool`, `Option` and `Result` constructors resolve. Stamped once: they
         * are the same for every module.
         */
        private val BUILTIN_TYPE_DECLS: List<ParsedTypeDecl> = run {
            val typeDecls = LinkedHashMap<String, ParsedTypeDecl>()
            val loc = Loc(file = "<builtin>", startLine = 0, startCol = 0, endLine = 0, endCol = 0)
            fun payloadField(fieldName: String, typeParam: String) =
                ParsedRecordType(listOf(ParsedRecordTypeEntry(fieldName, ParsedNamedType(typeParam, loc), loc)), false, loc)
            fun syntheticVariant(name: String, typeParams: List<String>, ctors: List<ParsedVariantCtorDef>) {
                if (!typeDecls.containsKey(name)) {
                    typeDecls[name] = DeclIdentity.stampSynthetic(
                        ParsedTypeDecl(name, typeParams,
                            ParsedVariantDef(ctors, isOpen = false, loc = loc),
                            visibility = ParsedVisibility.PUBLIC, loc = loc),
                        IdentityScope.NONE, "<builtin>")
                }
            }
            // Bool's declaration is what makes `True` and `False` RESOLVE — as
            // constructors, in an expression and in a pattern. It is not what decides
            // Bool's type: an annotation `Bool` is answered by `PrimitiveTypes.fromName`
            // with the canonical `BOOL_TYPE`, never by expanding this declaration.
            syntheticVariant(PrimitiveTypes.BOOL, emptyList(), listOf(
                ParsedVariantCtorDef(BuiltinTypes.TRUE, null, loc = loc),
                ParsedVariantCtorDef(BuiltinTypes.FALSE, null, loc = loc)))
            syntheticVariant(BuiltinTypes.OPTION, listOf("a"), listOf(
                ParsedVariantCtorDef(BuiltinTypes.SOME, payloadField(BuiltinTypes.VAL_FIELD, "a"), loc = loc),
                ParsedVariantCtorDef(BuiltinTypes.NONE, null, loc = loc)))
            syntheticVariant(BuiltinTypes.RESULT, listOf("a", "e"), listOf(
                ParsedVariantCtorDef(BuiltinTypes.OK, payloadField(BuiltinTypes.VAL_FIELD, "a"), loc = loc),
                ParsedVariantCtorDef(BuiltinTypes.ERR, payloadField(BuiltinTypes.ERROR_FIELD, "e"), loc = loc)))

            typeDecls.values.toList()
        }

        /** [BUILTIN_TYPE_DECLS] by name: every type a module of no type declarations has. */
        internal val BUILTIN_TYPES_BY_NAME: Map<String, ParsedTypeDecl> =
            LinkedHashMap<String, ParsedTypeDecl>().also { m -> for (d in BUILTIN_TYPE_DECLS) m[d.name] = d }

        /**
         * `type X = <shape>` → parsed annotation for the RHS shape.
         * Newtypes and built-ins return null.
         */
        fun aliasedAnnotationForTypeDecl(decl: ParsedTypeDecl): ParsedTypeAnnotation? {
            if (decl.loc.file == "<builtin>") return null
            return when (val def = decl.definition) {
                is ParsedTypeAliasDef -> def.aliasedType
                is ParsedRecordDef -> ParsedRecordType(
                    entries = def.fields.map { f -> ParsedRecordTypeEntry(f.name, f.type, f.loc) },
                    isOpen = def.isOpen,
                    loc = def.loc,
                )
                is ParsedVariantDef -> ParsedVariantType(
                    constructors = def.constructors.map { c -> ParsedVariantTypeCtor(c.name, c.dataType, c.loc) },
                    isOpen = def.isOpen,
                    loc = def.loc,
                )
                is ParsedNewtypeDef -> null
            }
        }

        fun validateHermeticEffects(
            effects: Set<String>,
            effectHashes: Map<String, Hash> = emptyMap(),
            sourceLoc: Loc? = null
        ) {
            fun resolveHash(name: String): Hash? = effectHashes[name] ?: WellKnownHashConstants.resolveHash(name)

            val hermeticEffect = effects.firstOrNull { name ->
                WellKnownHashConstants.isMut(resolveHash(name))
            }
            if (hermeticEffect != null && effects.size > 1) {
                val otherEffects = effects.filter { name ->
                    !WellKnownHashConstants.isMut(resolveHash(name))
                }.joinToString(", ")
                throw TypeCheckError(
                    "$hermeticEffect effect is hermetic: cannot coexist with other effects ($otherEffects). " +
                        "$hermeticEffect must be the only effect in scope to prevent data races. " +
                        "Either handle the other effects before entering the $hermeticEffect scope, " +
                        "or restructure the code to separate $hermeticEffect from other effectful operations.",
                    sourceLoc,
                    code = ErrorCode.V0504_HERMETIC_EFFECT_CONFLICT,
                )
            }
        }
    }

    private fun collectVarTypesInOrder(type: MezzeType): List<TypeVar> {
        return collectTypeVarsInOrder(type, sortFields = false).distinct()
    }

    private fun mapVarTypes(type: MezzeType, transform: (TypeVar) -> MezzeType?): MezzeType =
        mapVarTypes(type, transform, com.mezze.language.ast.SharedWalk())

    /** Each part mapped once, however often a type built as a graph holds it; a part no variable of changes is kept. */
    private fun mapVarTypes(type: MezzeType, transform: (TypeVar) -> MezzeType?, walk: com.mezze.language.ast.SharedWalk<MezzeType>): MezzeType {
        if (type is MezzeType.VarType) return transform(type.variable) ?: type
        if (type.isGround) return type
        walk.get(type)?.let { return it }
        var changed = false
        val out = type.transformChildren { c -> mapVarTypes(c, transform, walk).also { if (it !== c) changed = true } }
        return walk.put(type, if (changed) out else type)
    }

    private fun alignVarTypesByMapping(
        type: MezzeType,
        mapping: Map<TypeVar, TypeVar>
    ): MezzeType = mapVarTypes(type) { v -> mapping[v]?.let { MezzeType.VarType(it) } }

    private fun collectVarTypesByName(
        type: MezzeType,
        out: MutableMap<String, TypeVar>
    ) {
        for (tv in collectTypeVarsInOrder(type, sortFields = false)) {
            out.putIfAbsent(tv.name, tv)
        }
    }

    private fun alignVarTypesByName(
        type: MezzeType,
        byName: Map<String, TypeVar>
    ): MezzeType = mapVarTypes(type) { v -> byName[v.name]?.let { MezzeType.VarType(it) } }
}
