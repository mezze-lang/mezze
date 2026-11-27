package com.mezze.language.typechecker.constraints

import com.mezze.language.ast.*
import com.mezze.language.parsedast.*
import com.mezze.language.typechecker.context.TypingContext
import com.mezze.language.ast.solving.Substitution
import com.mezze.language.typechecker.types.expandTypeApplicationToVariant
import com.mezze.language.typechecker.abilities.BuiltInAbilities
import com.mezze.language.typechecker.codec.CodecGenerator
import com.mezze.language.typechecker.hashing.ContentHashComputer
import com.mezze.language.typechecker.util.StringDistance
import com.mezze.language.typechecker.util.TypeAnnotationConverter
import com.mezze.language.typechecker.util.TypeAnnotationMatcher
import com.mezze.language.typechecker.WellKnownHashConstants
import com.mezze.language.typechecker.ModuleResolver
import com.mezze.language.typechecker.context.DeclarationRegistry
import com.mezze.language.typedast.Hash
import com.mezze.language.typedast.TypedModule
import com.mezze.language.typechecker.validation.TypeValidator
import com.mezze.language.typechecker.validation.ValidationError
import com.mezze.language.typechecker.validation.ValidationResult

/**
 * What the current core re-checks after its solve: each binding's ability
 * requirements against the impls in scope, and each constructor a constraint
 * named against the variant it was solved to. The new core decides both while
 * it infers.
 */
class ConstraintValidator(
    private val context: TypingContext,
    private val registry: DeclarationRegistry = DeclarationRegistry.EMPTY,
) {
    private val typeDeclarations: Map<String, ParsedTypeDecl> get() = registry.typeDeclarations
    private val codecGenerator = CodecGenerator()
    private val typeValidator = TypeValidator(context, registry)
    private val typeNameCache = mutableMapOf<MezzeType, String>()

    fun validateConstraints(
        constraints: List<Constraint>,
        substitution: Substitution
    ): ValidationResult {
        val errors = mutableListOf<ValidationError>()

        for (constraint in constraints) {
            when (constraint) {
                // An ability constraint is NOT re-checked here. It used to be, by
                // `AbilityResolver` — a second implementation of the same question
                // that had drifted from the solver's: it knew nothing about
                // auto-derived codec impls and nothing about the arity padding a
                // multi-slot codec ability needs, so once a `from_json` target
                // resolved to a concrete record it reported `{ nums: [Int] }
                // doesn't support FromJson` for a program the solver had already
                // accepted. The solver discharges these (V0402) and reports what
                // fails; one answer, from the checker that has the derivation
                // machinery. `AbilityResolver` had no other caller and is deleted.
                is Constraint.AbilityRequired -> {}

                is Constraint.HasConstructor -> {
                    val appliedType = substitution.apply(constraint.variantType)
                    val variantType = when (appliedType) {
                        is MezzeType.VariantType -> appliedType
                        is MezzeType.TypeApplication -> {
                            val definition = typeDeclarations[appliedType.constructor]?.definition
                            if (definition is ParsedVariantDef) {
                                MezzeType.VariantType(
                                    constructors = definition.constructors.associate { it.name to it.dataType?.let { dt -> TypeAnnotationConverter.convert(dt, resolveTypeHash = { name -> registry.lookupType(name)?.let { d -> d.identity } }) } },
                                    rowVar = if (definition.isOpen) RowVar.userOpen() else null
                                )
                            } else null
                        }
                        else -> null
                    } ?: continue

                    if (!variantType.constructors.containsKey(constraint.constructorName) && variantType.rowVar == null) {
                        errors.add(ValidationError.ConstructorNotFound(
                            variantType = variantType, constructorName = constraint.constructorName,
                            availableConstructors = variantType.constructors.keys.sorted(), loc = constraint.loc
                        ))
                    }
                }

                is Constraint.HasField,
                is Constraint.Equality, is Constraint.Subsumes,
                is Constraint.MustBeOpen, is Constraint.RecordPatternExhaustive,
                is Constraint.AssociatedTypeResolution,
                // #160: fully resolved by the solver (solveInherentMethodResolve);
                // a mismatch there is already an error, so no re-validation here.
                is Constraint.InherentMethodResolve,
                // Best-effort defaulting handled in the solver; never a validation error.
                is Constraint.DefaultAssociatedType -> {}
            }
        }

        return if (errors.isEmpty()) ValidationResult.Success() else ValidationResult.Failure(errors)
    }

    fun validateAbilityConstraints(
        constraints: List<Constraint.AbilityRequired>,
        type: MezzeType,
        bindingContext: String,
        substitution: Substitution
    ): List<ValidationError> {
        val errors = mutableListOf<ValidationError>()

        for (constraint in constraints) {
            val concreteType = substitution.apply(MezzeType.VarType(constraint.typeVar))
            if (concreteType is MezzeType.VarType) continue

            val typeName = getTypeNameForAbility(concreteType)

            val abilityName = constraint.abilityName
            val effectiveHash = constraint.abilityHash ?: registry.resolveAbilityHash(abilityName)

            if (BuiltInAbilities.isBuiltInAbility(abilityName)) continue
            if (canDeriveAbility(abilityName, concreteType, effectiveHash)) continue

            val implTypeParts = mutableListOf<String>()
            var hasPolymorphicTypeArg = false
            var hasConstrainedTypeInArgs = false
            for (typeArg in constraint.typeArgs) {
                val argType = substitution.apply(typeArg)
                // A bare type variable — ordinary polymorphism, or the compiler's
                // "could not determine a type" placeholder. Either way there is no
                // type here to choose an impl by, so refuse rather than guess (see
                // TypeVar.isPlaceholder).
                //
                // This used to ask the RENDERED name: `startsWith("'")` for the
                // first case and `== "Unknown"` for the second. The placeholder is
                // named "unknown", lowercase, so that second test never matched the
                // thing it was written for and a placeholder reached the impl-key
                // build below.
                if (argType is MezzeType.VarType) { hasPolymorphicTypeArg = true; break }
                // Structural equality, not equal RENDERINGS. getTypeNameForAbility
                // collapses a record to `Record_<fieldnames>` and a variant to
                // `Variant_<ctornames>`, so `{ x: Int }` and `{ x: Str }` render
                // identically and used to count as "the constrained type appears in
                // the args".
                if (argType == concreteType) hasConstrainedTypeInArgs = true
                implTypeParts.add(getTypeNameForAbility(argType))
            }
            if (hasPolymorphicTypeArg) continue
            if (!hasConstrainedTypeInArgs) implTypeParts.add(0, typeName)

            val resolvedTypeArgs = constraint.typeArgs.map { substitution.apply(it) }
            // Determine if the primary typeVar ALSO appears among typeArgs by
            // variable identity (not by substituted value). Some constraints
            // (e.g. `with Sized 'a` — 1-param ability, typeArg is same tyvar
            // as receiver) duplicate the receiver in typeArgs and should
            // dedup. Real multi-param constraints (e.g. Okable's `[e]` +
            // primary `a` where 'e ≠ 'a) must NOT dedup even if both happen
            // to unify to the same concrete type — the impl stores separate
            // slots and we need to match each.
            val primaryAlreadyInTypeArgs = constraint.typeArgs.any { arg ->
                arg is MezzeType.VarType && arg.variable == constraint.typeVar
            }
            val concreteTypes = if (primaryAlreadyInTypeArgs) {
                resolvedTypeArgs
            } else {
                listOf(concreteType) + resolvedTypeArgs
            }

            val abilityImpls = context.getAbilityImpls(abilityName)

            if (hasStructuralMatch(abilityImpls, concreteTypes)) continue
            if (hasIdentityMatch(abilityImpls, concreteTypes)) continue
            if (abilityImpls.any { it.targetTypes == implTypeParts }) continue
            if (hasAliasMatch(implTypeParts, concreteType, abilityImpls)) continue
            if (implTypeParts.size == 1 && constraint.typeArgs.isNotEmpty() &&
                abilityImpls.any { it.targetTypes.size >= 1 && it.targetTypes.take(1) == implTypeParts }) continue
            if (WellKnownHashConstants.isCodecAbility(effectiveHash) && codecGenerator.isSerializable(concreteType)) continue

            errors.add(ValidationError.MissingAbilityImplementation(
                abilityName = abilityName,
                typeName = implTypeParts.joinToString(", "),
                context = constraint.context ?: bindingContext,
                loc = constraint.loc,
            ))
        }

        return errors
    }

    private fun hasStructuralMatch(
        impls: List<TypingContext.AbilityImplInfo>,
        concreteTypes: List<MezzeType>
    ): Boolean = impls.any { implInfo ->
        val annotations = implInfo.targetTypeAnnotations ?: return@any false
        if (annotations.size != concreteTypes.size) return@any false
        val bindings = mutableMapOf<String, MezzeType>()
        // B-13: the impl's target is a type its OWN module declares, which the
        // consumer need not have imported. `typeDeclarations` is the consumer's,
        // so a target like `StatusBody` is absent and the annotation cannot
        // resolve — a bare `{ status, body }` then fails to match
        // `impl IntoResponse for StatusBody` purely for want of an import. A record
        // alias is transparent, so the shape is what matters, not whether the
        // alias is in scope. Resolve any unresolved target name GLOBALLY and hand
        // that augmented map to the matcher; `typeMatchesAnnotation` /
        // `typeMatchesDeclaration` still keep a record structural and a
        // newtype/variant nominal, so a bare record never satisfies a nominal
        // target. (Sibling fix in AbilityChecker.checkAbilityImplementationUncached.)
        val matchDecls = augmentTargetDeclarations(annotations)
        concreteTypes.zip(annotations).all { (t, a) ->
            TypeAnnotationMatcher.typeMatchesAnnotation(t, a, matchDecls, implInfo.typeVars, bindings)
        }
    }

    /**
     * B-13. The consumer's `typeDeclarations` plus any impl-target name it lacks,
     * resolved globally from the module that declares it. An impl target is always
     * declared SOMEWHERE; whether the consumer imported it must not decide a match.
     */
    private fun augmentTargetDeclarations(
        annotations: List<ParsedTypeAnnotation>
    ): Map<String, ParsedTypeDecl> {
        val unresolved = annotations
            .filterIsInstance<ParsedNamedType>()
            .map { it.name }
            .filter { it !in typeDeclarations }
            .distinct()
        if (unresolved.isEmpty()) return typeDeclarations
        val augmented = typeDeclarations.toMutableMap()
        for (name in unresolved) {
            ModuleResolver.lookupTypeDeclaration(name)?.let { augmented[name] = it }
        }
        return augmented
    }

    /**
     * The impl's targets and the demanded types are the same DECLARATIONS.
     *
     * Every other rung of this ladder compares spellings, and `use … as` makes
     * the spelling local: an `impl IntoErrorResponse for CodecDecodeError`
     * registered under that alias while a demand for the same declaration
     * arrived as `DecodeError`, so the impl was unfindable and the diagnostic
     * listed it in the same breath — "DecodeError does not implement
     * 'IntoErrorResponse' … Available impls: … for CodecDecodeError".
     *
     * One declaration has one content hash whatever it is called locally.
     *
     * Only ADDS a match: a target or a demanded type with no declared identity
     * (a type variable, a structural record, a declaration absent from the
     * registry when the impl was registered) answers false and leaves the
     * name-based rungs to decide exactly as before.
     */
    private fun hasIdentityMatch(
        impls: List<TypingContext.AbilityImplInfo>,
        concreteTypes: List<MezzeType>
    ): Boolean {
        val wanted = concreteTypes.map { declaredHashOf(it) }
        if (wanted.isEmpty() || wanted.any { it == null }) return false
        // BARE nominals only — a declaration hash names the declaration, not the
        // application, so `Wrap Color` must not be served by `Wrap 'a`'s impl on
        // the strength of both being `Wrap`. See the sibling note in
        // AbilityChecker.
        if (concreteTypes.any { appliedArgsOf(it).isNotEmpty() }) return false
        return impls.any { impl ->
            impl.targetTypeAnnotations?.all { it is ParsedNamedType } == true &&
                impl.targetTypeHashes.size == wanted.size &&
                impl.targetTypeHashes.none { it == null } &&
                impl.targetTypeHashes == wanted
        }
    }

    /** The type arguments a nominal type was applied to, empty when none. */
    private fun appliedArgsOf(type: MezzeType): List<MezzeType> = when (type) {
        is MezzeType.TypeApplication -> type.args
        is MezzeType.VariantType -> type.typeArgs
        else -> emptyList()
    }

    /** A type's declaration hash, when it has one. */
    private fun declaredHashOf(type: MezzeType): Hash? {
        val identity = when (type) {
            is MezzeType.RecordType -> type.identity
            is MezzeType.VariantType -> type.identity
            is MezzeType.TypeApplication -> type.identity
            is MezzeType.NewtypeType -> type.identity
            else -> null
        }
        return (identity as? TypeIdentity.Declared)?.hash
    }

    private fun hasAliasMatch(
        implTypeParts: List<String>,
        concreteType: MezzeType,
        impls: List<TypingContext.AbilityImplInfo>
    ): Boolean {
        if (implTypeParts.size != 1) return false
        val aliases = when {
            concreteType is MezzeType.RecordType && concreteType.identity.displayNameOrNull() == null -> findMatchingRecordTypeAliases(concreteType)
            concreteType is MezzeType.VariantType && concreteType.identity.displayNameOrNull() == null -> findMatchingVariantTypeAliases(concreteType)
            else -> return false
        }
        return impls.any { it.targetTypes.size == 1 && it.targetTypes[0] in aliases }
    }

    private fun findMatchingRecordTypeAliases(recordType: MezzeType.RecordType): List<String> =
        typeDeclarations.mapNotNull { (aliasName, typeDecl) ->
            val def = typeDecl.definition as? ParsedRecordDef ?: return@mapNotNull null
            val aliasFields = def.fields.associate { it.name to it.type }
            if (aliasFields.size != recordType.fields.size || aliasFields.keys != recordType.fields.keys) return@mapNotNull null
            val compatible = aliasFields.all { (name, parsedType) ->
                val aliasFieldType = TypeAnnotationConverter.convert(parsedType, resolveTypeHash = { name -> registry.lookupType(name)?.let { d -> d.identity } })
                val recordFieldType = recordType.fields[name]
                recordFieldType != null && typeValidator.alphaEquivalent(aliasFieldType, recordFieldType, mutableMapOf())
            }
            if (compatible) aliasName else null
        }

    private fun findMatchingVariantTypeAliases(variantType: MezzeType.VariantType): List<String> =
        buildList {
            for ((aliasName, typeDecl) in typeDeclarations) {
                val def = typeDecl.definition as? ParsedVariantDef ?: continue
                if (def.constructors.map { it.name }.toSet() != variantType.constructors.keys) continue
                if (typeDecl.typeParams.isNotEmpty()) {
                    val inferred = TypeAnnotationMatcher.inferTypeArgsFromVariant(variantType, typeDecl, def)
                    if (inferred != null && inferred.size == typeDecl.typeParams.size) {
                        add("${aliasName}_${inferred.joinToString("_") { getTypeNameForAbility(it) }}")
                    }
                }
                add(aliasName)
            }
        }

    // Task F: was a weaker copy of AbilityChecker's rule — same arms, but no cycle
    // guard, no record expansion, and crucially NO NEWTYPE RULE, so this believed a
    // newtype derives Eq while the checker that actually decides says it does not.
    // Both now call the one rule; only the component test stays local, because this
    // decides a component by matching target annotations in scope while
    // AbilityChecker consults registered impls.
    private fun canDeriveAbility(
        abilityName: String,
        type: MezzeType,
        abilityHash: Hash? = null,
        seen: MutableSet<Any> = mutableSetOf(),
    ): Boolean = com.mezze.language.typechecker.derive.canDeriveAbilityStructurally(
        abilityName, type, abilityHash, registry, seen,
    ) { name, componentType, hash, seenSoFar ->
        canDeriveAbility(name, componentType, hash, seenSoFar) || hasImplInContext(name, componentType)
    }

    private fun canDeriveOrHasImpl(abilityName: String, type: MezzeType, abilityHash: Hash? = null): Boolean =
        canDeriveAbility(abilityName, type, abilityHash) || hasImplInContext(abilityName, type)

    private fun hasImplInContext(abilityName: String, type: MezzeType): Boolean =
        context.getAbilityImpls(abilityName).any { implInfo ->
            val annotations = implInfo.targetTypeAnnotations ?: return@any false
            annotations.size == 1 && TypeAnnotationMatcher.typeMatchesAnnotation(type, annotations[0], typeDeclarations, implInfo.typeVars, mutableMapOf())
        }

    /**
     * A DISPLAY name for an impl key. Lossy on purpose — a record becomes
     * `Record_<fieldnames>`, a variant `Variant_<ctornames>` — so it must never
     * decide whether two types are the same. Compare the types.
     */
    private fun getTypeNameForAbility(type: MezzeType): String {
        // Keyed on the TYPE, not System.identityHashCode(type). The result is a
        // function of the type's structure, so two equal types should share an
        // entry; identity hashes collide between distinct objects and are reused
        // after collection, which is a stale name for an unrelated type.
        typeNameCache[type]?.let { return it }
        val result = when (type) {
            is MezzeType.VariantType -> type.identity.displayNameOrNull() ?: when {
                type.constructors.keys == setOf(BuiltinTypes.TRUE, BuiltinTypes.FALSE) -> BuiltinTypes.BOOL
                type.constructors.size == 1 -> type.constructors.keys.first()
                else -> ContentHashComputer.mezzeTypeToString(type)
            }
            is MezzeType.RecordType -> type.identity.displayNameOrNull() ?: ContentHashComputer.mezzeTypeToString(type)
            else -> ContentHashComputer.mezzeTypeToString(type)
        }
        typeNameCache[type] = result
        return result
    }
}
