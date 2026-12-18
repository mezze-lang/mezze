package com.mezze.language.typechecker.validation

import com.mezze.language.ast.BuiltinTypes
import com.mezze.language.parsedast.*
import com.mezze.language.typechecker.TypeCheckError
import com.mezze.language.typechecker.abilities.BuiltInAbilities
import com.mezze.language.parsedast.diagnostics.ErrorCode
import com.mezze.language.ast.ScopedEffectConstants

object DuplicateDeclarationValidator {
        fun validateModule(
            module: ParsedModule,
            alreadyClaimed: Map<String, String> = emptyMap(),
            alreadyShaped: Map<String, String> = emptyMap(),
        ) {
        validateReservedTypeNames(module)
        validateDuplicateTypes(module)
        validateDuplicateConstructors(module, alreadyClaimed, alreadyShaped)
        validateNewtypeConstructors(module)
        validateFreeTypeVariables(module)
        validateDuplicateEffects(module)
        validateDuplicatePerformers(module)
        validateDuplicateAbilities(module)
        validateDuplicateAbilityImpls(module)
        validateDuplicateInherentMethods(module)
        validateDuplicateVariables(module)
        validateHandlerTypeNotDeclared(module)
    }

    /**
     * An EFFECT handler type is introduced by its `impl … for X` line — the stdlib
     * idiom (`impl Log for Console`, `impl Time for SystemTime`) never writes a
     * separate `type`. Declaring an empty-record `type X = {}` that is also the
     * target of an effect impl is redundant and blurs whether `X` is data or a
     * handler. Reject it: remove the `type X = {}` and let the impl introduce it
     * (declare handler state, if any, inline in the impl head — `impl E for XWith { … }`).
     *
     * An empty-record type is a legitimate unit implementer of an ABILITY
     * (`type MyFmt = {}` + `impl Fmt for MyFmt`); those are `ParsedImplAbilityDecl`,
     * a different decl kind, so they are naturally left alone.
     */
    private fun validateHandlerTypeNotDeclared(module: ParsedModule) {
        val emptyRecordTypes = module.decls.filterIsInstance<ParsedTypeDecl>()
            .filter { val d = it.definition; d is ParsedRecordDef && d.fields.isEmpty() && !d.isOpen }
            .associateBy { it.name }
        if (emptyRecordTypes.isEmpty()) return
        // Effect handlers are ParsedPerformerDecl (`impl <Effect> for <Handler>`),
        // where the handler type is `performerName` — introduced by the performer.
        val performerNames = module.decls.filterIsInstance<ParsedPerformerDecl>()
            .map { it.performerName }.toSet()
        for ((name, decl) in emptyRecordTypes) {
            if (name in performerNames) {
                throw TypeCheckError(
                    "Redundant handler type: `type $name = {}` is unnecessary — `impl … for $name` " +
                    "already introduces the handler type. Remove the `type $name = {}` declaration; " +
                    "declare handler state (if any) inline in the impl head (`impl E for ${name}With { … }`).",
                    decl.loc,
                    code = ErrorCode.V0701_DUPLICATE_DECLARATION,
                )
            }
        }
    }

        /**
         * Spec 8.3: within a module a tag belongs to exactly ONE named group,
         * and it makes no difference whether that name arrived by declaration or
         * by import. Two claimants is two claimants.
         *
         * [alreadyClaimed] seeds the claim table with the groups whose names are
         * in scope from elsewhere — imports and re-exports — so a local
         * declaration colliding with an imported one is refused exactly as two
         * local declarations are. Without it the clash was detected globally and
         * only at the first USE of the shared tag, which is both too late
         * (import two names, never write the tag, and nothing is said) and too
         * broad (importing only a FUNCTION subjected you to the global claim, so
         * two libraries sharing a tag could not be used together at all).
         *
         * The group's own origin is not a claim against itself, which is how
         * `std::option` declares `Option`: a name mapping to the same group it is
         * declaring is skipped.
         */
        fun validateDecls(
            decls: List<ParsedDecl>,
            alreadyClaimed: Map<String, String> = emptyMap(),
            alreadyShaped: Map<String, String> = emptyMap(),
        ) {
        val syntheticModule = ParsedModule("<validation>", decls)
        validateModule(syntheticModule, alreadyClaimed, alreadyShaped)
    }

    /**
     * Cross-module coherence for GENERIC impls only:
     *   - If an imported module has a generic `impl X for 'a`, the local
     *     module cannot add a concrete `impl X for T` for any T.
     *   - If the local module has a generic `impl X for 'a`, no concrete
     *     imported impl of X should exist (rare — would be flagged locally
     *     by the same rule on the imported side).
     *
     * This complements the Rust-style orphan rule (V0406) — orphan blocks
     * "foreign ability + foreign type" but does NOT block "foreign generic
     * + local newtype" — which would silently break the coherence invariant
     * that generic impls block all specialization forever.
     *
     * Non-generic overlap (concrete + concrete for same T) is already
     * caught by the orphan rule.
     */
    fun validateGenericAgainstImportedImpls(
        localImpls: List<ParsedImplAbilityDecl>,
        importedImpls: Map<com.mezze.language.typedast.Hash, ParsedImplAbilityDecl>
    ) {
        val importedGenericByAbility = mutableMapOf<String, ParsedImplAbilityDecl>()
        val importedConcreteByAbility = mutableMapOf<String, MutableList<ParsedImplAbilityDecl>>()
        for ((_, imp) in importedImpls) {
            if (imp.abilityName == null || imp.isInherent) continue
            if (isGenericReceiver(imp)) {
                importedGenericByAbility[imp.abilityName!!] = imp
            } else {
                importedConcreteByAbility.getOrPut(imp.abilityName!!) { mutableListOf() }.add(imp)
            }
        }

        for (local in localImpls) {
            if (local.abilityName == null || local.isInherent) continue
            val abilityName = local.abilityName!!
            val importedGeneric = importedGenericByAbility[abilityName]

            when {
                // local concrete vs imported generic → conflict
                importedGeneric != null && !isGenericReceiver(local) -> {
                    throw genericVsConcreteOverlapError(abilityName, importedGeneric, local)
                }
                // local generic vs imported concrete → conflict
                isGenericReceiver(local) -> {
                    val importedConcrete = importedConcreteByAbility[abilityName]?.firstOrNull()
                    if (importedConcrete != null) {
                        throw genericVsConcreteOverlapError(abilityName, local, importedConcrete)
                    }
                    // local generic vs imported generic → duplicate generic
                    if (importedGeneric != null) {
                        throw TypeCheckError(
                            "Duplicate generic impl: `impl $abilityName for 'a` is already declared at ${locString(importedGeneric.loc)} (imported into this module). " +
                            "Only one generic impl per ability is allowed reachable in a compilation.",
                            local.loc,
                            code = ErrorCode.V0407_OVERLAPPING_INSTANCE,
                        )
                    }
                }
            }
        }
    }

    /**
     * A type declaration may not take a name the COMPILER owns.
     *
     * The builtin types are synthetic — no `.mz` file declares `Option` or `Int` —
     * so a declaration under one of those names was never a redeclaration the
     * compiler could notice, and the two meanings simply coexisted:
     *
     *   - `type Int = | Yes, No |` was silently DISCARDED. `Int` went on meaning the
     *     primitive, and the author's only clue was a later mismatch against a type
     *     they believed they had defined.
     *   - `type Option = | Yes, No |` was HONOURED, while the compiler kept applying
     *     `Option`'s own rules. `Option Int` then unified with the local type, and a
     *     well-typed program died at runtime with "no variant tag matched —
     *     typechecker exhaustiveness guarantee violated".
     *
     * Ordinary stdlib types are untouched: `Json`, `HttpError` and friends are plain
     * declarations in `.mz` files, and shadowing one is ordinary module scoping.
     */
    private fun validateReservedTypeNames(module: ParsedModule) {
        for (typeDecl in module.decls.filterIsInstance<ParsedTypeDecl>()) {
            if (!BuiltinTypes.isReservedTypeName(typeDecl.name)) continue
            val name = typeDecl.name
            // Where the other `Option` comes from, as a clash with a prelude declaration says it: no module declares
            // it, so the reader is told it is the language's, in scope everywhere, and where its functions are.
            val doc = com.mezze.language.ast.BuiltinTypeDocs.of(name)
            val functions = doc?.module?.let { "; its functions are in $it" }.orEmpty()
            throw TypeCheckError(
                "Cannot declare a type named `$name`: `$name` is a built-in type (part of the language, " +
                    "always in scope$functions). The compiler keeps its own meaning for `$name` whatever this " +
                    "declaration says, so the two would disagree.",
                typeDecl.loc,
                code = ErrorCode.V0701_DUPLICATE_DECLARATION,
                hints = listOf("give the type another name, such as `My$name`"),
            )
        }
    }

    private fun validateDuplicateTypes(module: ParsedModule) =
        validateNoDuplicates(
            module.decls.filterIsInstance<ParsedTypeDecl>(),
            { it.name }, { it.loc },
            ErrorCode.V0701_DUPLICATE_DECLARATION
        ) { "Duplicate type declaration: type '$it' is already declared" }

    private val RUNTIME_RESERVED_NAMES = setOf(
        ScopedEffectConstants.CONT,
        ScopedEffectConstants.SCOPE
    )


    private fun rejectReservedName(name: String, loc: Loc) {
        if (name in RUNTIME_RESERVED_NAMES) {
            throw TypeCheckError(
                "Name '$name' is reserved by the effect-handler runtime. " +
                "It is bound inside performer op bodies (`cont.resume`, `cont.abort`, " +
                "`cont.park`, and `scope`) and cannot be used as a user-defined binding.",
                loc,
                code = ErrorCode.V0701_DUPLICATE_DECLARATION,
            )
        }
    }

        // Reserved builtin constructors → their owning builtin type. Single-
        // sourced from BuiltinTypes so ALL reserved constructors (incl. Bool's
        // True/False and List's Cons/Nil, previously missing here) are rejected
        // when a user variant tries to redeclare them.
        private val BUILTIN_CONSTRUCTORS = BuiltinTypes.reservedConstructorOwner

        private fun validateDuplicateConstructors(
            module: ParsedModule,
            alreadyClaimed: Map<String, String> = emptyMap(),
            alreadyShaped: Map<String, String> = emptyMap(),
        ) {
        val constructorToTypeMap = mutableMapOf<String, String>()
        // Every locally-declared type/newtype name. A variant constructor may
        // share its OWN type's name (the single-constructor idiom
        // `type Point = | Point {…} |`), but reusing a DIFFERENT type's name is a
        // collision — a bare `Red` would be ambiguous between the constructor and
        // `type Red`. (constructor-vs-constructor and constructor-vs-effect are
        // already checked below / elsewhere; this closes the type axis.)
        val declaredTypeNames = module.decls.filterIsInstance<ParsedTypeDecl>().map { it.name }.toSet()
        // Structural shape → first alias name, for CLOSED record aliases. Because
        // records are structural, two closed aliases with an identical
        // field-name+type set are the SAME type wearing two names (no added
        // safety, and it makes structural→alias inference ambiguous). Reject the
        // second, mirroring the variant duplicate-constructor rule. The nominal
        // "two distinct single-field types" case is what `newtype` is for.
        val recordShapeToType = mutableMapOf<String, String>()
        // A claim arriving by `use` is the same claim as a declared one (11.5),
        // so the imported shapes go in FIRST and a local declaration colliding
        // with one is refused naming the imported type. Only names imported BY
        // NAME are in here: a record inside an imported function's signature
        // travels as structure and claims nothing, which is the escape that lets
        // two libraries sharing a shape still compose.
        recordShapeToType.putAll(alreadyShaped)
        // The shapes THEMSELVES, for the instance test below. A string key can
        // only find an exact match, and `{ v: 'a }` is not the same string as
        // `{ v: Int }` -- so a generic alias and a monomorphic one of its shape
        // slipped past each other. Local declarations only: an imported generic
        // alias travels without its parameters bound, and 11.5's escape hatch
        // (structure claims nothing) should keep widening cheap.
        val closedRecordShapes = mutableListOf<Pair<String, ParsedRecordDef>>()
        // Imported claims come first, so a local declaration colliding with
        // one is refused with the imported group named (spec 8.3).
        constructorToTypeMap.putAll(
            alreadyClaimed.filterKeys { it !in declaredTypeNames }
        )

        for (typeDecl in module.decls.filterIsInstance<ParsedTypeDecl>()) {
            val definition = typeDecl.definition
            when (definition) {
                is ParsedVariantDef -> {
                    for (constructor in definition.constructors) {
                        val constructorName = constructor.name

                        val builtinType = BUILTIN_CONSTRUCTORS[constructorName]
                        if (builtinType != null && typeDecl.name != builtinType) {
                            throw TypeCheckError(
                                "Cannot redefine built-in constructor: '$constructorName' is already defined " +
                                "in built-in type '$builtinType'. Use the built-in '$builtinType' type or choose a different constructor name.",
                                typeDecl.loc,
                                code = ErrorCode.V0701_DUPLICATE_DECLARATION,
                            )
                        }

                        val existingType = constructorToTypeMap[constructorName]
                        if (existingType != null) {
                            throw TypeCheckError(
                                "Duplicate constructor name: constructor '$constructorName' is already defined " +
                                "in type '$existingType', cannot reuse in type '${typeDecl.name}'",
                                typeDecl.loc,
                                code = ErrorCode.V0701_DUPLICATE_DECLARATION,
                            )
                        }
                        if (constructorName != typeDecl.name && constructorName in declaredTypeNames) {
                            throw TypeCheckError(
                                "Constructor '$constructorName' in type '${typeDecl.name}' conflicts with type " +
                                "'$constructorName'. A constructor may share its own type's name, but not a " +
                                "different type's name — choose a distinct constructor name.",
                                typeDecl.loc,
                                code = ErrorCode.V0701_DUPLICATE_DECLARATION,
                            )
                        }
                        constructorToTypeMap[constructorName] = typeDecl.name
                    }
                }
                is ParsedNewtypeDef -> {
                    val constructorName = definition.constructor

                    val builtinType = BUILTIN_CONSTRUCTORS[constructorName]
                    if (builtinType != null && typeDecl.name != builtinType) {
                        throw TypeCheckError(
                            "Cannot redefine built-in constructor: '$constructorName' is already defined " +
                            "in built-in type '$builtinType'. Use the built-in '$builtinType' type or choose a different constructor name.",
                            typeDecl.loc,
                            code = ErrorCode.V0701_DUPLICATE_DECLARATION,
                        )
                    }

                    val existingType = constructorToTypeMap[constructorName]
                    if (existingType != null) {
                        throw TypeCheckError(
                            "Duplicate constructor name: constructor '$constructorName' is already defined " +
                            "in type '$existingType', cannot reuse in type '${typeDecl.name}'",
                            typeDecl.loc,
                            code = ErrorCode.V0701_DUPLICATE_DECLARATION,
                        )
                    }
                    constructorToTypeMap[constructorName] = typeDecl.name
                }
                is ParsedRecordDef -> {
                    // Only CLOSED records collide by shape — an OPEN record
                    // (`{ a, b, ... }`) admits extra fields, so two open aliases
                    // with the same declared fields are genuinely different types.
                    val shapeKey = recordShapeKey(definition)
                    if (shapeKey != null) {
                        // UP TO INSTANTIATION. `type Box 'a = { v: 'a }` beside
                        // `type Wrap = { v: Int }` are not the same shape, so the
                        // key test admits both -- and then `{ v = 1 }` matches Wrap
                        // directly AND Box instantiated, so the ambiguity the claim
                        // exists to make unreachable comes back through the generic
                        // door. Asked BOTH ways: either being an instance of the
                        // other is the clash.
                        for ((otherName, otherDef) in closedRecordShapes) {
                            if (otherName == typeDecl.name) continue
                            if (!shapeInstanceOf(otherDef, definition) &&
                                !shapeInstanceOf(definition, otherDef)
                            ) continue
                            throw TypeCheckError(
                                "Record alias '${typeDecl.name}' has the same shape as " +
                                "'$otherName' up to instantiation. One is an instance of the " +
                                "other, so a record literal of that shape would match both names.",
                                typeDecl.loc,
                                code = ErrorCode.V0701_DUPLICATE_DECLARATION,
                                hints = listOf(
                                    "reuse '$otherName' instead, or if you need two DISTINCT " +
                                    "types with the same fields use a `newtype`"
                                ),
                            )
                        }
                        closedRecordShapes.add(typeDecl.name to definition)
                        val existingType = recordShapeToType[shapeKey]
                        if (existingType != null && existingType != typeDecl.name) {
                            throw TypeCheckError(
                                "Record alias '${typeDecl.name}' has the same shape as '$existingType'. " +
                                "Records are structural, so identical closed record aliases are the same type " +
                                "with two names.",
                                typeDecl.loc,
                                code = ErrorCode.V0701_DUPLICATE_DECLARATION,
                                hints = listOf(
                                    "reuse '$existingType' instead, or if you need two DISTINCT types with the " +
                                    "same fields use a `newtype`"
                                ),
                            )
                        }
                        recordShapeToType[shapeKey] = typeDecl.name
                    }
                }
                is ParsedNewtypeDef -> { /* handled separately in validateNewtypeConstructors */ }
                is ParsedTypeAliasDef -> { /* transparent alias — no ctors/fields to dup-check */ }
            }
        }
    }

        private fun validateNewtypeConstructors(module: ParsedModule) {
        // Uppercase-first rule for ALL type-namespace names: types, newtypes,
        // abilities, effects, and variant constructors. Types are always
        // written capitalised at their use sites, so a lowercase decl name
        // means the value never resolves against a type slot and produces a
        // confusing "Unknown type '<name>'" downstream. Reject at decl time
        // with a rename hint.
        fun requireUppercase(kind: String, name: String, loc: com.mezze.language.parsedast.Loc) {
            if (name.isEmpty()) return
            if (!name.first().isUpperCase()) {
                val capitalised = name.replaceFirstChar { it.uppercase() }
                // Context: what and why. Direction: exact rename to apply.
                throw TypeCheckError(
                    "$kind '$name' must start with an uppercase letter — types, abilities, effects, and variant constructors are always capitalised. Rename to '$capitalised'.",
                    loc,
                    code = ErrorCode.V0707_CONSTRUCTOR_MUST_BE_UPPERCASE,
                    hints = listOf("rename `$name` to `$capitalised`"),
                )
            }
        }

        for (typeDecl in module.decls.filterIsInstance<ParsedTypeDecl>()) {
            requireUppercase("Type", typeDecl.name, typeDecl.loc)

            val definition = typeDecl.definition
            if (definition is ParsedNewtypeDef) {
                val constructorName = definition.constructor

                if (!constructorName.first().isUpperCase()) {
                    throw TypeCheckError(
                        "Newtype constructor '$constructorName' must start with an uppercase letter",
                        typeDecl.loc,
                        code = ErrorCode.V0707_CONSTRUCTOR_MUST_BE_UPPERCASE,
                        hints = listOf("rename to `${constructorName.replaceFirstChar { it.uppercase() }}`"),
                    )
                }

                if (BuiltInAbilities.isBuiltInAbility(constructorName)) {
                    throw TypeCheckError(
                        "Newtype constructor '$constructorName' is already used by a built-in ability",
                        typeDecl.loc,
                        code = ErrorCode.V0701_DUPLICATE_DECLARATION,
                        hints = listOf("pick a different name — `$constructorName` is reserved for a built-in ability"),
                    )
                }
            }

            if (definition is ParsedVariantDef) {
                for (ctor in definition.constructors) {
                    requireUppercase("Variant constructor", ctor.name, ctor.loc)
                }
            }
        }

        for (abilityDecl in module.decls.filterIsInstance<ParsedAbilityDecl>()) {
            requireUppercase("Ability", abilityDecl.name, abilityDecl.loc)
        }

        for (effectDecl in module.decls.filterIsInstance<ParsedEffectDecl>()) {
            requireUppercase("Effect", effectDecl.name, effectDecl.loc)
        }
    }

        private fun validateFreeTypeVariables(module: ParsedModule) {
        for (typeDecl in module.decls.filterIsInstance<ParsedTypeDecl>()) {
            val declaredParams = typeDecl.typeParams.map { it.removePrefix("'") }.toSet()
            val usedTypeVarsWithLocation = collectTypeVariablesWithLocation(typeDecl.definition)

            val freeTypeVars = usedTypeVarsWithLocation.filter { it.first !in declaredParams }
            if (freeTypeVars.isNotEmpty()) {
                val freeVarList = freeTypeVars.map { it.first }.distinct().sorted().joinToString(", ") { "'$it" }
                val suggestion = if (freeTypeVars.map { it.first }.distinct().size == 1) {
                    "Add it as a type parameter: type ${typeDecl.name} '${freeTypeVars.first().first} = ..."
                } else {
                    val params = freeTypeVars.map { it.first }.distinct().sorted().joinToString(" ") { "'$it" }
                    "Add them as type parameters: type ${typeDecl.name} $params = ..."
                }
                val errorLocation = freeTypeVars.firstNotNullOfOrNull { it.second } ?: typeDecl.loc
                throw TypeCheckError(
                    "Type '${typeDecl.name}' has undeclared type variable(s): $freeVarList. $suggestion",
                    errorLocation,
                    code = ErrorCode.T0301_UNBOUND_TYPE_VAR,
                    hints = listOf("add an explicit type annotation to fix the type"),
                )
            }
        }

        // Same check for ability method signatures. Bound-tyvars set:
        //   ability.typeParams      (includes the receiver — parser flattens)
        //   ability.associatedTypes (declared via `having 'x`)
        //   this op's with-constraint tyargs (`with X 'y` introduces 'y)
        // Anything else in the op's param/return/effect row is a "magic tyvar"
        // that gets silently generalized per call — the exact pattern that
        // bit codec's `Encode for 'a where { encode : ... -> Result 'out ... }`.
        for (abilityDecl in module.decls.filterIsInstance<ParsedAbilityDecl>()) {
            val abilityLevelBinders = (abilityDecl.typeParams + abilityDecl.associatedTypes)
                .map { it.removePrefix("'") }
                .toSet()
            for (op in abilityDecl.operations) {
                val opLevelBinders = op.abilityConstraints
                    .flatMap { it.typeArgs }
                    .flatMap { collectTypeVariablesFromParsedAnnotation(it) }
                    .map { it.first }
                    .toSet()
                val bound = abilityLevelBinders + opLevelBinders

                val used = mutableListOf<Pair<String, Loc?>>()
                used.addAll(collectTypeVariablesFromParsedAnnotation(op.paramType))
                used.addAll(collectTypeVariablesFromParsedAnnotation(op.returnType))
                // NB: effects rows are excluded — the row-var machinery handles
                // those separately (`<...>` etc).

                val freeVars = used.filter { it.first !in bound }
                if (freeVars.isNotEmpty()) {
                    val freeVarList = freeVars.map { it.first }.distinct().sorted()
                        .joinToString(", ") { "'$it" }
                    val loc = freeVars.firstNotNullOfOrNull { it.second } ?: op.loc
                    val suggestion = if (freeVars.map { it.first }.distinct().size == 1) {
                        val name = freeVars.first().first
                        "Add it as a parameter of ability '${abilityDecl.name}' " +
                            "(e.g. `ability ${abilityDecl.name} '$name for '${abilityDecl.receiverTypeParam?.removePrefix("'") ?: "a"} where { ... }`), " +
                            "as an associated type (`having '$name`), " +
                            "or introduce it in a per-op constraint (`with Something '$name`)."
                    } else {
                        val names = freeVars.map { it.first }.distinct().sorted()
                            .joinToString(" ") { "'$it" }
                        "Add them as parameters of ability '${abilityDecl.name}', " +
                            "as associated types (`having $names`), or via per-op `with` constraints."
                    }
                    throw TypeCheckError(
                        "Ability '${abilityDecl.name}' operation '${op.name}' has undeclared type variable(s): $freeVarList. $suggestion",
                        loc,
                        code = ErrorCode.T0301_UNBOUND_TYPE_VAR,
                        hints = listOf("every tyvar in an ability method must be bound at the ability level or by a per-op `with` constraint"),
                    )
                }
            }
        }
    }

    private fun collectTypeVariablesWithLocation(definition: ParsedTypeDef): List<Pair<String, Loc?>> = when (definition) {
        is ParsedVariantDef -> definition.constructors.flatMap { ctor ->
            ctor.dataType?.let { collectTypeVariablesFromParsedAnnotation(it) } ?: emptyList()
        }
        is ParsedRecordDef -> definition.fields.flatMap { collectTypeVariablesFromParsedAnnotation(it.type) }
        is ParsedNewtypeDef -> collectTypeVariablesFromParsedAnnotation(definition.wrappedType)
        is ParsedTypeAliasDef -> collectTypeVariablesFromParsedAnnotation(definition.aliasedType)
    }

    private fun collectTypeVariablesFromParsedAnnotation(annotation: ParsedTypeAnnotation): List<Pair<String, Loc?>> = when (annotation) {
        is ParsedNamedType -> when {
            annotation.name.startsWith("'") -> listOf(annotation.name.removePrefix("'") to annotation.loc)
            annotation.name.first().isLowerCase() -> listOf(annotation.name to annotation.loc)
            else -> emptyList()
        }
        is ParsedTypeApp -> annotation.args.flatMap { collectTypeVariablesFromParsedAnnotation(it) }
        is ParsedFunctionType -> collectTypeVariablesFromParsedAnnotation(annotation.paramType) +
            collectTypeVariablesFromParsedAnnotation(annotation.returnType)
        is ParsedRecordType -> annotation.entries.flatMap { collectTypeVariablesFromParsedAnnotation(it.type) }
        is ParsedVariantType -> annotation.constructors.flatMap { ctor ->
            ctor.dataType?.let { collectTypeVariablesFromParsedAnnotation(it) } ?: emptyList()
        }
        is ParsedSeqType -> collectTypeVariablesFromParsedAnnotation(annotation.elementType)
        is ParsedQualifiedType -> annotation.args.flatMap { collectTypeVariablesFromParsedAnnotation(it) }
    }

    private fun validateDuplicateEffects(module: ParsedModule) =
        validateNoDuplicates(
            module.decls.filterIsInstance<ParsedEffectDecl>(),
            { it.name }, { it.loc },
            ErrorCode.V0701_DUPLICATE_DECLARATION
        ) { "Duplicate effect declaration: effect '$it' is already defined" }

    private fun validateDuplicatePerformers(module: ParsedModule) =
        validateNoDuplicates(
            module.decls.filterIsInstance<ParsedPerformerDecl>(),
            { it.performerName }, { it.loc },
            ErrorCode.V0701_DUPLICATE_DECLARATION
        ) { "Duplicate effect handler declaration: performer '$it' is already defined" }

    private fun validateDuplicateAbilities(module: ParsedModule) =
        validateNoDuplicates(
            module.decls.filterIsInstance<ParsedAbilityDecl>(),
            { it.name }, { it.loc },
            ErrorCode.V0403_DUPLICATE_ABILITY_DECL
        ) { "Duplicate ability declaration: ability '$it' is already defined" }

        private fun validateDuplicateAbilityImpls(module: ParsedModule) {
        val firstImplByKey = mutableMapOf<String, ParsedImplAbilityDecl>()
        // H3/#333: prior impls of each ability (by label), to detect a STRUCTURAL
        // overlap (`['a]` vs `[Int]`) that the exact-key map misses.
        val priorImplsByLabel = mutableMapOf<String, MutableList<ParsedImplAbilityDecl>>()

        // L-13 (OWNER DECISION 2026-09-11): a TRANSPARENT alias `type Meters = Int`
        // is the same type as its underlying `Int`, so `impl Show for Meters` and
        // `impl Show for Int` MUST conflict for coherence. The overlap key and the
        // structural scan below compared target types as-written, so an alias vs
        // its underlying got distinct keys and the conflict was silently missed.
        // Resolve transparent aliases to their underlying annotation FIRST (newtype
        // is the nominal wall — a ParsedNewtypeDef is NOT resolved, so
        // `impl for <newtype>` stays distinct from its wrapped type). Cycle-guarded.
        val aliasTargets: Map<String, ParsedTypeAnnotation> = buildMap {
            for (td in module.decls.filterIsInstance<ParsedTypeDecl>()) {
                (td.definition as? ParsedTypeAliasDef)?.let { put(td.name, it.aliasedType) }
            }
        }

        for (impl in module.decls.filterIsInstance<ParsedImplAbilityDecl>()) {
            // Normalize each target through transparent aliases so alias-vs-underlying
            // impls collide (both key and overlap scan use these).
            val normalizedTargets = impl.targetTypes.map { resolveTransparentAlias(it, aliasTargets, mutableSetOf()) }
            val normalizedAbilityArgs = impl.abilityTypeArgs.map { resolveTransparentAlias(it, aliasTargets, mutableSetOf()) }
            val targetTypeNames = impl.targetTypes.map { parsedTypeAnnotationToString(it) }
            val implLabel = impl.abilityName ?: "inherent"
            // Overlap key = ability + the STRUCTURE of its type args. It must NOT
            // include the impl bodies (two impls of the same ability+types overlap
            // regardless of body — that's the coherence rule), and it must NOT be a
            // lossy underscore-join: `parsedTypeAnnotationToString` flattens nested
            // type-app args with `_`, so the separator BETWEEN target types was
            // indistinguishable from the one INSIDE a nested application — e.g.
            // `Conv for Foo [Bar]` (1 target) and `Conv for Foo Array Bar` (3 targets)
            // both rendered "Foo_Array_Bar" and collided. `structuralTypeKey`
            // length-delimits each type so distinct shapes stay distinct.
            val key = "${implLabel}::" +
                normalizedAbilityArgs.joinToString(",") { structuralTypeKey(it) } + "|" +
                normalizedTargets.joinToString(",") { structuralTypeKey(it) }

            val firstOccurrence = firstImplByKey[key]
            if (firstOccurrence != null) {
                if (!impl.isInherent && isGenericReceiver(impl) && isGenericReceiver(firstOccurrence)) {
                    throw TypeCheckError(
                        "Duplicate generic impl: `impl $implLabel for 'a` is already declared at ${locString(firstOccurrence.loc)}. " +
                        "Only one generic impl per ability is allowed — a generic impl already covers every type.",
                        impl.loc,
                        code = ErrorCode.V0407_OVERLAPPING_INSTANCE,
                    )
                }
                throw TypeCheckError(
                    "Duplicate ${if (impl.isInherent) "inherent" else "ability"} impl: `$implLabel` is already implemented " +
                    "for ${targetTypeNames.joinToString(" ")} at ${locString(firstOccurrence.loc)}.",
                    impl.loc,
                    code = ErrorCode.V0407_OVERLAPPING_INSTANCE,
                )
            }
            firstImplByKey[key] = impl

            // H3/#333: even without an EXACT-key collision, a blanket container impl
            // (`['a]`, `Box 'a`) STRUCTURALLY overlaps a concrete one of the same
            // shape (`[Int]`, `Box Int`) — some concrete type satisfies both, so
            // runtime dispatch would be ambiguous (it silently picked the blanket).
            // Reject the overlap (coherence): only one impl may claim a given type.
            if (!impl.isInherent) {
                val prior = priorImplsByLabel.getOrPut(implLabel) { mutableListOf() }
                // A bare-`'a` generic receiver overlapping a concrete one is already
                // handled by validateGenericVsConcrete (below) with a richer message;
                // this check ONLY closes the container-generic gap (`['a]`, `Box 'a`)
                // that the bare-`'a` classifier misses, so skip when either side is a
                // bare-`'a` generic to avoid pre-empting that path (GenericImplTest E1/E2).
                val clash = prior.firstOrNull { p ->
                    !isGenericReceiver(p) && !isGenericReceiver(impl) && implTargetsOverlap(p, impl)
                }
                if (clash != null) {
                    throw TypeCheckError(
                        "Overlapping ability impls: `$implLabel` for `${targetTypeNames.joinToString(" ")}` overlaps the impl " +
                        "for `${clash.targetTypes.joinToString(" ") { parsedTypeAnnotationToString(it) }}` at ${locString(clash.loc)}. " +
                        "A generic impl (e.g. `['a]`, `Box 'a`) already covers every concrete instance of that shape, so a more " +
                        "specific impl for the same shape is not allowed. Keep one: remove the concrete impl to use the generic " +
                        "everywhere, or remove the generic and add concrete impls one type at a time.",
                        impl.loc,
                        code = ErrorCode.V0407_OVERLAPPING_INSTANCE,
                    )
                }
                prior.add(impl)
            }
        }

        validateGenericVsConcrete(module)
    }

    /**
     * Strict coherence for generic impls: within a single module, a generic
     * `impl X for 'a` and any concrete `impl X for T` cannot coexist. This
     * matches Rust's non-overlapping-instances rule — dispatch would be
     * ambiguous otherwise.
     *
     * Only same-module conflicts are checked here; cross-module coherence
     * (generic in std::option + user's concrete `impl Somable for MyType`)
     * belongs in ContextBuilder where cross-module impls converge.
     */
    private fun validateGenericVsConcrete(module: ParsedModule) {
        val implsByAbility: Map<String, List<ParsedImplAbilityDecl>> = module.decls
            .filterIsInstance<ParsedImplAbilityDecl>()
            .filterNot { it.isInherent }
            .filter { it.abilityName != null }
            .groupBy { it.abilityName!! }

        for ((abilityName, impls) in implsByAbility) {
            val generic = impls.firstOrNull { isGenericReceiver(it) }
            if (generic == null) continue

            val concrete = impls.firstOrNull { it !== generic && !isGenericReceiver(it) }
            if (concrete != null) {
                throw genericVsConcreteOverlapError(abilityName, generic, concrete)
            }
        }
    }

    private fun genericVsConcreteOverlapError(
        abilityName: String,
        generic: ParsedImplAbilityDecl,
        concrete: ParsedImplAbilityDecl,
    ): TypeCheckError {
        // Anchor the error on whichever impl comes second in the file — that's
        // typically the "newly-added" one from the user's perspective.
        val (first, second) = if (concrete.loc.startLine < generic.loc.startLine) {
            concrete to generic
        } else {
            generic to concrete
        }
        val secondIsGeneric = second === generic

        val genericSig = "impl $abilityName for 'a"
        val concreteReceiver = concrete.targetTypes.joinToString(" ") { parsedTypeAnnotationToString(it) }
        val concreteSig = "impl $abilityName for $concreteReceiver"

        val secondSig = if (secondIsGeneric) genericSig else concreteSig
        val firstSig = if (secondIsGeneric) concreteSig else genericSig

        val msg = buildString {
            append("Overlapping impl: `$secondSig` conflicts with `$firstSig` ")
            append("(declared at ${locString(first.loc)}).")
            appendLine()
            appendLine()
            append("A generic impl (`$genericSig`) already covers every type, ")
            append("including `$concreteReceiver`. Only one of the two is allowed — Mezze does not support impl specialization.")
            appendLine()
            appendLine()
            append("Fixes:")
            appendLine()
            append("  • If you want a custom `$abilityName` for `$concreteReceiver` only: wrap it in a newtype")
            appendLine()
            append("      `newtype My$concreteReceiver = My$concreteReceiver $concreteReceiver`")
            appendLine()
            append("      `impl $abilityName for My$concreteReceiver where { ... }`")
            appendLine()
            append("  • If you want the same behavior everywhere: remove `$concreteSig` and keep the generic.")
            appendLine()
            append("  • If you want per-type behavior for all types: remove `$genericSig` and add concrete impls one-by-one.")
        }

        return TypeCheckError(msg, second.loc, code = ErrorCode.V0407_OVERLAPPING_INSTANCE)
    }

    private fun locString(loc: Loc): String = "${loc.file}:${loc.startLine}:${loc.startCol}"

    private fun isGenericReceiver(impl: ParsedImplAbilityDecl): Boolean {
        val targets = impl.targetTypes
        if (targets.size != 1) return false
        val target = targets.first()
        return target is ParsedNamedType && target.name.startsWith("'")
    }

    /** True if a parsed type annotation is a type variable (`'a`). */
    private fun isTypeVar(ann: ParsedTypeAnnotation): Boolean =
        ann is ParsedNamedType && ann.name.startsWith("'")

    /**
     * H3/#333: do two impl target-type annotations OVERLAP — i.e. does some
     * concrete type satisfy both? A blanket container impl (`['a]`, `Box 'a`)
     * overlaps a concrete one of the SAME shape (`[Int]`, `Box Int`) because
     * `[Int]` satisfies `['a]`. Overlap = structural unify-ability: a type
     * variable on either side unifies with anything; otherwise the two must
     * share the same constructor and every argument must pairwise-overlap.
     * (`['a]` vs `Box Int` do NOT overlap — Seq vs Box.) This closes the
     * coherence hole where `impl Sz for [Int]` + `impl Sz for ['a]` were
     * BOTH admitted (their exact structural keys differ) and dispatch then
     * silently picked the blanket for a `[Int]` receiver.
     */
    private fun targetsOverlap(a: ParsedTypeAnnotation, b: ParsedTypeAnnotation): Boolean {
        if (isTypeVar(a) || isTypeVar(b)) return true
        return when {
            a is ParsedTypeApp && b is ParsedTypeApp ->
                a.constructor == b.constructor && a.args.size == b.args.size &&
                    a.args.zip(b.args).all { (x, y) -> targetsOverlap(x, y) }
            a is ParsedQualifiedType && b is ParsedQualifiedType ->
                a.modulePath == b.modulePath && a.typeName == b.typeName &&
                    a.args.size == b.args.size &&
                    a.args.zip(b.args).all { (x, y) -> targetsOverlap(x, y) }
            a is ParsedSeqType && b is ParsedSeqType ->
                targetsOverlap(a.elementType, b.elementType)
            a is ParsedNamedType && b is ParsedNamedType -> a.name == b.name
            else -> structuralTypeKey(a) == structuralTypeKey(b)
        }
    }

    /** True when the two impls' full class-arg tuples pairwise-overlap (same
     *  arity, each position overlaps). The tuple is the ability's class type
     *  arguments (the co-operands of a class-param ability like `NumAdd 'r for
     *  'l`, held in `abilityTypeArgs`) PLUS the receiver target(s) (`targetTypes`).
     *  Both must be compared: `NumAdd Float for Float` and `NumAdd Int for Float`
     *  share the receiver `Float` but differ on the co-operand, so they do NOT
     *  overlap — only comparing `targetTypes` would wrongly flag them. Used for
     *  the same-ability same-module coherence check. */
    private fun implTargetsOverlap(a: ParsedImplAbilityDecl, b: ParsedImplAbilityDecl): Boolean {
        val aTuple = a.abilityTypeArgs + a.targetTypes
        val bTuple = b.abilityTypeArgs + b.targetTypes
        return aTuple.size == bTuple.size &&
            aTuple.zip(bTuple).all { (x, y) -> targetsOverlap(x, y) }
    }

    /**
     * An unambiguous, length-delimited rendering of a type annotation's STRUCTURE
     * (constructor + arg count + recursively each arg). Unlike
     * [parsedTypeAnnotationToString], the `(arity:...)` delimiters make the boundary
     * between distinct target types distinguishable from args inside one nested
     * application, so `Foo [Bar]` and `Foo Array Bar` get different keys.
     */
    /**
     * L-13: rewrite a type annotation through TRANSPARENT type aliases
     * (`type Meters = Int` → `Int`), recursively and into type-app args, so
     * coherence sees an alias and its underlying type as one. `newtype` is NOT in
     * `aliases` (it's a nominal wall), so newtypes are left as-is. `seen` guards
     * against a malformed cyclic alias (`type A = B; type B = A`) — on a cycle we
     * stop and return the annotation as-is rather than loop.
     */
    private fun resolveTransparentAlias(
        ann: ParsedTypeAnnotation,
        aliases: Map<String, ParsedTypeAnnotation>,
        seen: MutableSet<String>,
    ): ParsedTypeAnnotation = when (ann) {
        is ParsedNamedType -> {
            val target = aliases[ann.name]
            if (target != null && seen.add(ann.name)) resolveTransparentAlias(target, aliases, seen) else ann
        }
        is ParsedTypeApp -> {
            // A parameterized alias head resolves; args are normalized element-wise.
            val head = aliases[ann.constructor]
            val normArgs = ann.args.map { resolveTransparentAlias(it, aliases, seen) }
            if (head != null && seen.add(ann.constructor)) resolveTransparentAlias(head, aliases, seen)
            else ann.copy(args = normArgs)
        }
        is ParsedSeqType -> ann.copy(elementType = resolveTransparentAlias(ann.elementType, aliases, seen))
        else -> ann
    }

    private fun structuralTypeKey(ann: ParsedTypeAnnotation): String = when (ann) {
        is ParsedTypeApp -> "${ann.constructor}(${ann.args.size}:${ann.args.joinToString(",") { structuralTypeKey(it) }})"
        is ParsedQualifiedType -> "${ann.modulePath.joinToString("::")}::${ann.typeName}(${ann.args.size}:${ann.args.joinToString(",") { structuralTypeKey(it) }})"
        is ParsedNamedType -> "N:${ann.name}"
        is ParsedSeqType -> "Seq(${structuralTypeKey(ann.elementType)})"
        else -> "raw:${parsedTypeAnnotationToString(ann)}"
    }

        private fun validateDuplicateInherentMethods(module: ParsedModule) {
        val methodsByType = mutableMapOf<String, MutableMap<String, Loc?>>()

        for (impl in module.decls.filterIsInstance<ParsedImplAbilityDecl>()) {
            if (!impl.isInherent) continue

            // L-14: key on the LOSSLESS structuralTypeKey (already used for the
            // ability-impl overlap key), not the `_`-joined parsedTypeAnnotationToString.
            // The flat join renders both `impl [Bar]` and `impl Array Bar` as
            // `Array_Bar`, colliding two distinct inherent-method targets into one
            // key → a spurious "duplicate method". structuralTypeKey's arity
            // delimiters keep them distinct.
            val typeKey = impl.targetTypes.joinToString("|") { structuralTypeKey(it) }
            // Human-readable rendering for the error message only — the dedup KEY
            // above is the lossless structuralTypeKey.
            val targetTypeNames = impl.targetTypes.map { parsedTypeAnnotationToString(it) }

            val existingMethods = methodsByType.getOrPut(typeKey) { mutableMapOf() }

            for (op in impl.operations) {
                val existing = existingMethods[op.name]
                if (existing != null) {
                    throw TypeCheckError(
                        "Duplicate method '${op.name}' in inherent impl for type(s) ${targetTypeNames.joinToString(", ")}. " +
                        "Each method name must be unique across all inherent impls for a type.",
                        op.loc,
                        code = ErrorCode.V0701_DUPLICATE_DECLARATION,
                    )
                }
                existingMethods[op.name] = op.loc
            }
        }
    }

    /**
     * Validate no duplicate value-namespace declarations.
     *
     * Value namespace includes:
     * - `let x` bindings
     * - performer names (e.g. `impl Eff for Performer`) — they're invokable
     *   as handles in `perform Performer in ...` so they're value-level
     * - declared variant + newtype constructors are also in value namespace,
     *   but their cross-collision with let/performer is enforced via
     *   `validateDuplicateConstructors` (constructors globally unique) plus
     *   the type-namespace checks. We just need to make sure let and
     *   performer don't collide with each other or with constructors here.
     *
     * #311.
     */
    private fun validateDuplicateVariables(module: ParsedModule) {
        val performerNames = module.decls
            .filterIsInstance<ParsedPerformerDecl>()
            .map { it.performerName }
            .toSet()

        val constructorNames = mutableSetOf<String>()
        for (typeDecl in module.decls.filterIsInstance<ParsedTypeDecl>()) {
            when (val def = typeDecl.definition) {
                is ParsedVariantDef -> def.constructors.forEach { constructorNames.add(it.name) }
                is ParsedNewtypeDef -> constructorNames.add(def.constructor)
                else -> {}  // record defs have no constructor in value ns
            }
        }

        // Each name declared so far, and where: the name itself when the `let` binds it alone, else its value.
        val declaredVariables = mutableMapOf<String, Loc>()

        for (item in module.decls.filterIsInstance<ParsedLetDecl>()) {
            val boundNames = item.pattern.extractBindings()
            val at = (item.pattern as? ParsedVariablePattern)?.loc ?: item.value.loc

            for (name in boundNames) {
                rejectReservedName(name, item.value.loc)
                val first = declaredVariables[name]
                if (first != null) {
                    throw TypeCheckError(
                        "Duplicate variable declaration: '$name' is already defined in this scope",
                        at,
                        code = ErrorCode.V0701_DUPLICATE_DECLARATION,
                        labels = listOf(
                            com.mezze.language.parsedast.diagnostics.Label.primary(at, "`$name` declared again here"),
                            com.mezze.language.parsedast.diagnostics.Label.secondary(first, "`$name` is first declared here"),
                        ),
                    )
                }
                if (name in performerNames) {
                    throw TypeCheckError(
                        "Name '$name' collides with an effect performer of the same name. " +
                            "Performers and let bindings share the value namespace; rename one.",
                        item.value.loc,
                        code = ErrorCode.V0701_DUPLICATE_DECLARATION,
                    )
                }
                if (name in constructorNames) {
                    throw TypeCheckError(
                        "Name '$name' collides with a variant or newtype constructor of the same name. " +
                            "Constructors and let bindings share the value namespace; rename one.",
                        item.value.loc,
                        code = ErrorCode.V0701_DUPLICATE_DECLARATION,
                    )
                }
                declaredVariables[name] = at
            }
        }

        for (perfDecl in module.decls.filterIsInstance<ParsedPerformerDecl>()) {
            rejectReservedName(perfDecl.performerName, perfDecl.loc)
        }
    }

    private inline fun <T> validateNoDuplicates(
        items: List<T>,
        name: (T) -> String,
        loc: (T) -> Loc,
        code: ErrorCode,
        message: (String) -> String
    ) {
        val seen = mutableMapOf<String, Loc>()
        for (item in items) {
            val n = name(item)
            val first = seen.putIfAbsent(n, loc(item))
            if (first != null) throw TypeCheckError(
                message(n), loc(item), code = code,
                labels = listOf(com.mezze.language.parsedast.diagnostics.Label.secondary(first, "`$n` is first declared here")),
            )
        }
    }

    /**
     * The structural key a CLOSED record alias claims, or null for an open one.
     *
     * Records are structural, so two closed aliases with the same field-name +
     * field-type set are one type wearing two names. An OPEN record claims
     * nothing: `{ a, b, ... }` admits extra fields, so two open aliases with the
     * same declared fields really are different types.
     *
     * Shared with [ContextBuilder], which seeds this map from the module's
     * BY-NAME imports so that a claim arriving by `use` is the same claim as a
     * declared one (spec 11.5, the record counterpart of 8.3).
     */
    /**
     * Is [subject]'s shape an INSTANCE of [pattern]'s?
     *
     * Same field names, and every field type matched with the pattern's type
     * variables binding consistently -- so `type Pair 'a = { l: 'a, r: 'a }`
     * is instanced by `{ l: Int, r: Int }` but not by `{ l: Int, r: Str }`.
     *
     * One-way, and asked in both directions by the caller: only the pattern's
     * variables bind.
     *
     * A variable is any `'`-prefixed name, not a lookup in the declaration's
     * [ParsedTypeDecl.typeParams]. Inside a type declaration's body a
     * `'`-prefixed name can only BE one of its parameters, and the list is
     * stored with the apostrophe in some places and without it in others
     * (DerivedImplGenerator normalises it on read) -- so asking the spelling is
     * both sufficient and the one form that cannot be wrong.
     *
     * Returns false when the pattern has no variable at all: that degenerates
     * to plain structural equality, which the string key already catches with a
     * message that does not mention instantiation.
     */
    fun shapeInstanceOf(pattern: ParsedRecordDef, subject: ParsedRecordDef): Boolean {
        if (pattern.isOpen || subject.isOpen) return false
        if (pattern.fields.isEmpty() || subject.fields.isEmpty()) return false
        if (pattern.fields.none { hasTypeVar(it.type) }) return false
        val subjectFields = subject.fields.associate { it.name to it.type }
        if (pattern.fields.map { it.name }.toSet() != subjectFields.keys) return false
        val bound = mutableMapOf<String, String>()
        return pattern.fields.all { f ->
            val actual = subjectFields[f.name] ?: return@all false
            annotationInstanceOf(f.type, actual, bound)
        }
    }

    private fun hasTypeVar(annotation: ParsedTypeAnnotation): Boolean = when (annotation) {
        is ParsedNamedType -> annotation.name.startsWith("'")
        is ParsedTypeApp -> annotation.args.any { hasTypeVar(it) }
        is ParsedSeqType -> hasTypeVar(annotation.elementType)
        else -> false
    }

    /**
     * Deliberately conservative outside the variables: a non-variable part must
     * render identically. A loose match would refuse unrelated declarations, and
     * this rule's reach is already the longest of the record rules -- declaring
     * `type Wrapper 'a = { value: 'a }` forbids any `{ value: T }` record in the
     * module, for every T.
     */
    private fun annotationInstanceOf(
        pattern: ParsedTypeAnnotation,
        subject: ParsedTypeAnnotation,
        bound: MutableMap<String, String>,
    ): Boolean {
        if (pattern is ParsedNamedType && pattern.name.startsWith("'")) {
            val rendered = parsedTypeAnnotationToString(subject)
            val held = bound[pattern.name]
            if (held == null) {
                bound[pattern.name] = rendered
                return true
            }
            return held == rendered
        }
        if (pattern is ParsedTypeApp && subject is ParsedTypeApp) {
            return pattern.constructor == subject.constructor &&
                pattern.args.size == subject.args.size &&
                pattern.args.indices.all {
                    annotationInstanceOf(pattern.args[it], subject.args[it], bound)
                }
        }
        if (pattern is ParsedSeqType && subject is ParsedSeqType) {
            return annotationInstanceOf(pattern.elementType, subject.elementType, bound)
        }
        return parsedTypeAnnotationToString(pattern) == parsedTypeAnnotationToString(subject)
    }

    fun recordShapeKey(definition: ParsedRecordDef): String? {
        if (definition.isOpen) return null
        // The EMPTY shape claims nothing (spec 11.5). The claim exists to keep
        // adoption decidable -- at most one exact match for a bare literal -- and
        // `adoptRecordAlias` returns early on an empty field set, so `{}` is the
        // one shape adoption never considers. Claiming it would forbid something
        // to protect a property that cannot be threatened.
        //
        // And two unit types is a real pattern the other rules make safe:
        // `type Pending = {}` beside `type Done = {}` are nominal (11.6), so they
        // do not interchange and the markers mean something; their impls are
        // disjoint targets (11.18). A bare `{}` reaches neither impl, which is
        // 11.3's exactness behaving correctly -- write `let p: Done = {}` to pick.
        if (definition.fields.isEmpty()) return null
        return definition.fields
            .map { it.name to parsedTypeAnnotationToString(it.type) }
            .sortedBy { it.first }
            .joinToString(",") { "${it.first}:${it.second}" }
    }

    fun parsedTypeAnnotationToString(annotation: ParsedTypeAnnotation): String = when (annotation) {
        is ParsedNamedType -> annotation.name
        is ParsedFunctionType -> "Function"
        is ParsedTypeApp -> {
            val args = annotation.args.joinToString("_") { parsedTypeAnnotationToString(it) }
            if (args.isEmpty()) annotation.constructor else "${annotation.constructor}_$args"
        }
        is ParsedRecordType -> {
            val fieldNames = annotation.entries.map { it.name }.sorted().joinToString("_")
            if (fieldNames.isEmpty()) "Record" else "Record_$fieldNames"
        }
        is ParsedVariantType -> {
            val constructorNames = annotation.constructors.map { it.name }.sorted().joinToString("_")
            if (constructorNames.isEmpty()) "Variant" else "Variant_$constructorNames"
        }
        is ParsedSeqType -> "Array_${parsedTypeAnnotationToString(annotation.elementType)}"
        is ParsedQualifiedType -> {
            val modulePart = annotation.modulePath.joinToString("_")
            val args = annotation.args.joinToString("_") { parsedTypeAnnotationToString(it) }
            if (args.isEmpty()) "${modulePart}_${annotation.typeName}" else "${modulePart}_${annotation.typeName}_$args"
        }
    }
}

