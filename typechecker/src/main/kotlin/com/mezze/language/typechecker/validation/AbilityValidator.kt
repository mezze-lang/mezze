package com.mezze.language.typechecker.validation

import com.mezze.language.ast.*
import com.mezze.language.parsedast.*
import com.mezze.language.parsedast.diagnostics.ErrorCode
import com.mezze.language.typechecker.TypeCheckError
import com.mezze.language.typechecker.WellKnownHashConstants
import com.mezze.language.typechecker.abilities.BuiltInAbilities
import com.mezze.language.typechecker.context.DeclarationRegistry
import com.mezze.language.typechecker.context.TypingContext
import com.mezze.language.typechecker.printing.renderParsedAnnotation
import com.mezze.language.typechecker.util.TypeAnnotationConverter

object AbilityValidator {

    // ── #279/F4: built-in OPERATOR ability recognition ───────────────────
    // A method call `x.add {r=y}` on a primitive is folded to a hardware op by
    // the compiler (InlineOps) — bypassing impl dispatch entirely. So a USER
    // ability that reuses a built-in operator's method name (`add`/`eq`/`lt`/…)
    // and is impl'd for a type with that operator would be SILENTLY dead: the
    // built-in wins and the user's method never runs. We forbid the collision at
    // the impl site (below). The reserved names are DERIVED from the built-in
    // operator abilities' own declarations — not a hardcoded list — so they can
    // never drift from the abilities that actually own them.
    //
    // An operator ability is recognised by its content-hash identity (rename-safe,
    // never by name-string matching): NumAdd/NumSub/NumMul/NumDiv/NumMod/Eq/Ord/
    // LogicalAnd/LogicalOr. Note `neg`/`not` are NOT ability methods — they are
    // inherent methods on Int/Bool/Float/Frac — so those collisions are caught by
    // the inherent-method check, not here. See [[project_native_hof_scalar_abi_fusion]]
    // and [[feedback_no_name_string_dispatch_ever]].

    /** True iff [hash] IS a built-in operator ability — the ones whose methods the
     *  compiler inlines on primitives. Identity, never a name. */
    private fun isBuiltinOperatorHash(hash: com.mezze.language.typedast.Hash?): Boolean =
        WellKnownHashConstants.isNumAdd(hash) ||
            WellKnownHashConstants.isNumSub(hash) ||
            WellKnownHashConstants.isNumMul(hash) ||
            WellKnownHashConstants.isNumDiv(hash) ||
            WellKnownHashConstants.isNumMod(hash) ||
            WellKnownHashConstants.isEq(hash) ||
            WellKnownHashConstants.isOrd(hash) ||
            (hash != null && hash == WellKnownHashConstants.ABILITY_LOGICALAND) ||
            (hash != null && hash == WellKnownHashConstants.ABILITY_LOGICALOR)

    /**
     * True iff `abilityName` NAMES a built-in operator ability.
     *
     * A question about a NAME, and the right question in exactly one place: deriving
     * the reserved method names below from the built-in declarations, where names
     * are the input and the declarations are the built-in ones by construction.
     *
     * It is the WRONG question for deciding whether an impl is exempt from the
     * shadowing rule, because a module may declare its own `ability Eq` and this
     * answers for the stdlib's. Use [isBuiltinOperatorHash] with the impl's own
     * declaration there.
     */
    private fun isBuiltinOperatorAbility(abilityName: String): Boolean =
        isBuiltinOperatorHash(WellKnownHashConstants.resolveAbilityHash(abilityName))

    /** Method names owned by the built-in operator abilities, derived from those
     *  abilities' own parsed declarations (e.g. NumAdd→{add}, Eq→{eq,neq},
     *  Ord→{lt,le,gt,ge}). Computed once; the source is the stdlib ability files. */
    private val builtinOperatorMethodNames: Set<String> by lazy {
        BuiltInAbilities.getRawAbilityDeclarations()
            .filterKeys { isBuiltinOperatorAbility(it) }
            .values
            .flatMap { decl -> decl.operations.map { it.name } }
            .toSet()
    }

    /**
     * True iff an INHERENT method of [hash]'s op names would displace something
     * the language already provides.
     *
     * Four abilities, and the line between them and the rest was MEASURED:
     *
     *  - `Inspect` (`to_dbg`) and `Hash` (`hash`) are derived for EVERY type —
     *    `DerivabilityRules` returns true for both unconditionally. An inherent
     *    method of those names silently replaced the derived one.
     *  - `Eq` (`eq`/`neq`) and `Ord` (`lt`/`le`/`gt`/`ge`) are picked up by the
     *    OPERATOR. An inherent `eq` made `a == b` answer False for two equal
     *    records while a `Map` keyed on them still treated them as one key; an
     *    inherent `eq` on a NEWTYPE made `==` work at all, bypassing the rule
     *    that a newtype writing its own equality must write a matching `Hash`.
     *
     * The arithmetic abilities are NOT here, and that is measured too: an
     * inherent `add` does not make `+` work (`+` still demands the `NumAdd`
     * impl), so `add` is an ordinary method name — which the stdlib relies on in
     * `Seq`, `SortedSet` and `WaitGroup`, where `add` appends an element and has
     * nothing to do with arithmetic.
     *
     * Identity, never a name string: a module may declare its own `ability Eq`,
     * and this must answer for the stdlib's.
     */
    private fun isInherentReservedHash(hash: com.mezze.language.typedast.Hash?): Boolean =
        WellKnownHashConstants.isInspect(hash) ||
            WellKnownHashConstants.isHash(hash) ||
            WellKnownHashConstants.isEq(hash) ||
            WellKnownHashConstants.isOrd(hash)

    /**
     * Method names an inherent impl may not define, mapped to the ability that
     * owns each — derived from those abilities' own declarations for the same
     * reason [builtinOperatorMethodNames] is: a hardcoded list drifts from the
     * abilities that actually own the names.
     */
    private val inherentReservedMethodNames: Map<String, String> by lazy {
        BuiltInAbilities.getRawAbilityDeclarations()
            .filterKeys { isInherentReservedHash(WellKnownHashConstants.resolveAbilityHash(it)) }
            .flatMap { (abilityName, decl) -> decl.operations.map { it.name to abilityName } }
            .toMap()
    }

    /**
     * An INHERENT method may not take a name the language already answers —
     * `to_dbg`, `hash`, `eq`, `neq`, `lt`, `le`, `gt`, `ge`.
     *
     * All four abilities were accepted here before, and each produced a WRONG
     * ANSWER rather than an error, which is the family the derive rules exist to
     * prevent:
     *
     *   impl Secret where { to_dbg = … }     rendered `<hidden>`, silently
     *                                        replacing the derived `Inspect`
     *   impl P where { eq = … }              made `a == b` False for two equal
     *                                        records, while a `Map` keyed on
     *                                        them still treated them as one key
     *   impl M where { eq = … }  (newtype)   made `==` work with no `Eq` impl,
     *                                        bypassing the rule that writing
     *                                        equality obliges a matching `Hash`
     *   impl P where { lt = … }              made `a < b` answer the inherent
     *                                        method, bypassing `Ord`
     *
     * This is the mirror of V0420, which stops an ABILITY impl whose method an
     * inherent one would displace. That direction was checked; this one was not,
     * and it is the worse of the two — the ability spelling is refused loudly
     * (V0407 for a derived ability, V0420 for a clash) while the inherent
     * spelling went through in silence.
     */
    private fun validateInherentImplNoDerivedOpName(
        impl: ParsedImplAbilityDecl,
        sourceLocation: Loc,
    ) {
        if (!impl.isInherent) return
        for (op in impl.operations) {
            val ability = inherentReservedMethodNames[op.name] ?: continue
            throw TypeCheckError(
                "`${op.name}` is an operation of `$ability`, which the language answers for " +
                "you — either by deriving it or by folding the operator to it. An inherent " +
                "method of that name would not add one, it would silently take over: the " +
                "operator and the ability would stop agreeing. Choose another name.",
                sourceLocation,
                code = ErrorCode.V0422_INHERENT_METHOD_SHADOWS_DERIVED_OP,
                hints = listOf(
                    "rename the method — `${op.name}_of`, or whatever reads right for the type",
                    "to give the type its own behaviour, implement the ability: " +
                        "`impl $ability for …` (a newtype must; a derived type may not, " +
                        "because the derived impl already provides it)",
                ),
            )
        }
    }

    fun validateAbilityDeclaration(ability: ParsedAbilityDecl) {
        val sourceLocation = ability.loc
        // Ability-level constraints caught at parse time (P0119) since #212
        for (operation in ability.operations) {
            val effects = operation.effects ?: continue
            if (effects.isPerformed) {
                throw TypeCheckError(
                    "Ability operation '${operation.name}' in '${ability.name}' cannot have performed marker (<*>). " +
                    "Ability operations declare what effects they perform, not that effects are handled. " +
                    "The <*> marker is only valid at call sites where effects are handled with 'perform'.",
                    sourceLocation,
                    code = ErrorCode.V0412_PERFORMED_MARKER_IN_ABILITY_OP,
                )
            }
        }
    }

    /**
     * Spec 10.1: an ability impl targets a NAMED type — a `type` alias, a
     * `newtype`, or a builtin name, optionally applied to type arguments. The
     * arguments are ordinary types, so `[{ k: Str, v: Str }]` stays fine; it is
     * the target's own spelling that must be a name.
     *
     * A declaration-site restriction in the spirit of an orphan rule: an impl
     * must be attributable to a declared thing, so an inline record shape or an
     * inline group cannot carry one.
     *
     * Measured before adding this: anonymous records, anonymous and open variant
     * groups and open records were all accepted, and a bare record dispatched to
     * an anonymous-record impl. No user-written `.mz` in the repo uses any of
     * them — the only uses were test scaffolding. The restriction is on SOURCE:
     * `DerivedImplGenerator` synthesizes `impl Eq for { f1: T1, … }` for an
     * anonymous shape holding a newtype, and that path builds the decl directly.
     */
    /**
     * Is [name] a transparent alias whose target has a NAME OF ITS OWN, and so
     * cannot carry an impl under the alias's name?
     *
     * Returns how to spell that target, or null when an impl here is fine.
     *
     * The dividing line is whether the type NODE keeps an identity:
     * `RecordType` and `VariantType` do, which is why `impl Norm for Point2`
     * dispatches — a bare record literal adopts `Point2` and finds it. A
     * primitive, a seq and a function type keep none, so the alias name is lost
     * between the impl and the call.
     *
     * Resolved transitively, because `type A = Int; type B = A` hides the
     * primitive one link further out. Bounded by [seen] so a cyclic alias asks
     * this question once rather than forever.
     */
    private fun aliasOfUnnameableTarget(
        name: String,
        registry: DeclarationRegistry,
        seen: MutableSet<String> = mutableSetOf(),
    ): String? {
        if (!seen.add(name)) return null
        val def = registry.lookupType(name)?.definition as? ParsedTypeAliasDef ?: return null
        return when (val aliased = def.aliasedType) {
            is ParsedNamedType ->
                if (PrimitiveTypes.fromName(aliased.name) != null) aliased.name
                else aliasOfUnnameableTarget(aliased.name, registry, seen)
            // RENDERED, not described. Saying "a seq type" produced hints that
            // were not code — `newtype Ids = a seq type` — which is worse than
            // no hint: it reads as a fix and cannot be pasted. The author needs
            // `[Int]`, which is what they would have written themselves.
            is ParsedSeqType -> renderParsedAnnotation(aliased)
            is ParsedFunctionType -> renderParsedAnnotation(aliased)
            else -> null
        }
    }

    private fun validateTargetIsNamed(
        impl: ParsedImplAbilityDecl,
        loc: Loc,
        registry: DeclarationRegistry,
    ) {
        if (impl.isInherent) return
        for (target in impl.targetTypes) {
            val what = when (target) {
                is ParsedVariantType -> "an inline variant group"
                is ParsedRecordType -> "an inline record shape"
                is ParsedNamedType -> {
                    // A bare TAG parses as a named type, so the inline-shape
                    // check above never saw it. A tag is a MEMBER of a group,
                    // not a type of its own: `impl Describe for Red` says
                    // nothing `impl Describe for Color` does not say better, and
                    // there is no type for the ability to attach to.
                    //
                    // A type VARIABLE is a blanket impl and stays legal; a
                    // builtin name and anything the registry knows as a type are
                    // names (spec 10.1). Everything else is either a tag or a
                    // typo, and both want the same answer.
                    //
                    // Effect performers are unaffected: `impl Log for Console`
                    // is a ParsedPerformerDecl and never reaches here.
                    val n = target.name
                    // An impl goes on a type's OWN name. For a record or variant
                    // the `type` name IS its only name, so an impl there is right
                    // and stays. For a primitive, a seq or a function type the
                    // thing already HAS a name — `Int`, `[Int]`, the signature —
                    // and the alias is a second spelling of it.
                    //
                    // Declaring the impl on the spelling is SILENTLY DEAD: those
                    // type nodes carry no identity, so the alias name never
                    // reaches dispatch and a use site is told the underlying type
                    // does not implement the ability. It is also unnecessary — a
                    // transparent alias INHERITS the aliased type's impls, which
                    // is what TypeAliasTransparencyTest pins (`type MyInt = Int`
                    // already has `Eq` and arithmetic, with no impl written).
                    aliasOfUnnameableTarget(n, registry)?.let { underlying ->
                        throw transparentAliasImplError(n, underlying, loc)
                    }
                    if (n.isTypeVarName() ||
                        BuiltinTypes.isBuiltinTypeName(n) ||
                        registry.lookupType(n) != null ||
                        registry.typeHashFor(n) != null
                    ) {
                        continue
                    }
                    // A misspelt type name is the likelier mistake than an impl on a tag: say the name.
                    val meant = com.mezze.language.typechecker.util.StringDistance
                        .closeNames(n, registry.typeNames.filter { !it.contains("::") }, 1).firstOrNull()
                    if (meant != null) throw TypeCheckError(
                        "There is no type '$n' to implement '${((impl.target as? ParsedImplTarget.Named)?.ability?.localName ?: "it")}' for — did you mean '$meant'?",
                        target.loc,
                        code = ErrorCode.V0715_IMPL_TARGET_NOT_A_TYPE,
                        fixHints = listOf(com.mezze.language.parsedast.diagnostics.FixHint.Suggestion(target.loc, meant, "did you mean `$meant`?")),
                    )
                    "'$n', which is not a declared type — a tag is a member of a group"
                }
                else -> continue
            }
            throw TypeCheckError(
                "An ability impl must target a named type, but this one targets " + what +
                    ". Give the type a name with `type` or `newtype` and implement the " +
                    "ability for that name — an impl has to be attributable to a declared " +
                    "type.",
                loc,
                code = ErrorCode.V0715_IMPL_TARGET_NOT_A_TYPE,
            )
        }
    }

    fun validateAbilityImplementation(
        impl: ParsedImplAbilityDecl,
        registry: DeclarationRegistry,
        context: TypingContext? = null,
    ) {
        val abilityDeclarations = registry.abilityDeclarations
        val typeDeclarations = registry.typeDeclarations
        val sourceLocation = impl.loc

        validateTargetIsNamed(impl, sourceLocation, registry)
        validateNoFieldMethodConflict(impl, typeDeclarations, sourceLocation)
        if (impl.isInherent) {
            validateInherentImplTargetType(impl, typeDeclarations, sourceLocation)
            // The mirror of the shadowing check below: that one stops an ABILITY
            // impl whose method an inherent one would displace, and this one
            // stops an INHERENT method from displacing a DERIVED ability op.
            // Only the inherent path reaches here, which is why it sits inside
            // this branch rather than beside validateNoBuiltinShadowing.
            validateInherentImplNoDerivedOpName(impl, sourceLocation)
            return
        }

        // #279/F4: a user ability's impl must not shadow a name the target type
        // already resolves through a MORE-AUTHORITATIVE provider — otherwise the
        // method is silently dead (dispatch picks the other one). Two cases:
        //   (a) built-in OPERATOR method name (add/eq/lt/…): the compiler inlines
        //       it on primitives, so the user's method never runs.
        //   (b) an INHERENT-impl method of the target type (fields are already
        //       covered by validateNoFieldMethodConflict / V0419).
        // Exempt the built-in operator abilities THEMSELVES — impl'ing NumAdd/Eq/Ord
        // for your type is the intended way to get `+`/`==`/`<`.
        // A generated impl is of the built-in ability itself, named in this module or not.
        if (!impl.derived) validateNoBuiltinShadowing(impl, sourceLocation, context, registry)

        val abilityName = impl.abilityName!!
        val abilityQualifier = impl.abilityRef?.qualifier
        val qualifiedAbilityName = abilityQualifier?.let { "$it::$abilityName" } ?: abilityName
        val abilityDeclaration = abilityDeclarations[abilityName]
            ?: abilityDeclarations[qualifiedAbilityName]
            // A generated impl is of an ability every module has, imported by name or not.
            ?: (if (impl.derived) com.mezze.language.typechecker.abilities.BuiltInAbilities.getRawAbilityDeclarations()[abilityName] else null)
            ?: throw TypeCheckError(
                "Ability '$qualifiedAbilityName' is not defined or not imported. " +
                "Did you forget to import it with 'use'?",
                sourceLocation,
                code = ErrorCode.V0401_ABILITY_NOT_DEFINED,
            )

        // Every ability type arg fills one slot — whether concrete (`Str`) or
        // tyvar (`'e`). A tyvar arg is a forall introduction that fills its
        // slot with a fresh unknown, which the impl body typechecks against.
        // Previously this only counted concrete args, which prevented fully
        // generic multi-param impls like `impl Okable 'e for 'a` from
        // validating against `ability Okable 'e for 'a`.
        val totalTypeParams = impl.abilityTypeArgs.size + impl.targetTypes.size
        if (totalTypeParams != abilityDeclaration.typeParams.size) {
            throw TypeCheckError(
                "Type parameter count mismatch in ability implementation for '${abilityName}': " +
                "ability expects ${abilityDeclaration.typeParams.size} type parameters, " +
                "but implementation provides ${totalTypeParams}",
                sourceLocation,
                code = ErrorCode.V0705_TYPE_ARITY_MISMATCH,
            )
        }

        val abilityAssociatedTypes = abilityDeclaration.associatedTypes
        val implAssociatedTypeBindings = impl.associatedTypeBindings

        // Conformance is SEVERAL independent questions about one impl, so answer
        // all of them before reporting. Throwing at the first made a user with
        // three mistakes fix them one compile at a time — and the effect-side twin
        // of this check (EffectValidator.validateEffectImpl) already accumulated,
        // so the two halves of the same rule behaved differently.
        val problems = mutableListOf<TypeCheckError>()

        // The two "none at all" checks are better-worded special cases of the
        // missing/extra checks below, not extra findings. Reporting both would
        // describe ONE mistake twice, so each suppresses its general form.
        val noBindingsAtAll = abilityAssociatedTypes.isNotEmpty() && implAssociatedTypeBindings.isEmpty()
        val bindingsButNoneDeclared = abilityAssociatedTypes.isEmpty() && implAssociatedTypeBindings.isNotEmpty()

        if (noBindingsAtAll) {
            val typesList = abilityAssociatedTypes.joinToString(", ")
            problems.add(TypeCheckError(
                "Ability '${abilityName}' declares associated types [$typesList] " +
                "but implementation does not provide bindings. " +
                "Use: impl ${abilityName} ${impl.targetTypes.joinToString(" ") { parsedTypeAnnotationToString(it) }} " +
                "having ${abilityAssociatedTypes.joinToString(", ") { "$it = <Type>" }} where { ... }",
                sourceLocation,
                code = ErrorCode.V0413_MISSING_ASSOCIATED_TYPE_BINDING,
            ))
        }

        if (bindingsButNoneDeclared) {
            val bindingsList = implAssociatedTypeBindings.keys.joinToString(", ")
            problems.add(TypeCheckError(
                "Implementation provides associated type bindings [$bindingsList] " +
                "but ability '${abilityName}' does not declare associated types. " +
                "Remove the 'having' clause or add it to the ability declaration.",
                sourceLocation,
                code = ErrorCode.V0414_EXTRA_ASSOCIATED_TYPE_BINDING,
            ))
        }

        val missingBindings = abilityAssociatedTypes.filter { it !in implAssociatedTypeBindings.keys }
        if (missingBindings.isNotEmpty() && !noBindingsAtAll) {
            problems.add(TypeCheckError(
                "Ability '${abilityName}' declares associated types ${abilityAssociatedTypes.joinToString(", ")} " +
                "but implementation is missing bindings for: ${missingBindings.joinToString(", ")}. " +
                "All associated types must be bound in the implementation.",
                sourceLocation,
                code = ErrorCode.V0413_MISSING_ASSOCIATED_TYPE_BINDING,
            ))
        }

        val extraBindings = implAssociatedTypeBindings.keys.filter { it !in abilityAssociatedTypes }
        if (extraBindings.isNotEmpty() && !bindingsButNoneDeclared) {
            problems.add(TypeCheckError(
                "Implementation provides bindings for ${extraBindings.joinToString(", ")} " +
                "but ability '${abilityName}' only declares: ${abilityAssociatedTypes.joinToString(", ")}. " +
                "Remove the extra bindings or add them to the ability declaration.",
                sourceLocation,
                code = ErrorCode.V0414_EXTRA_ASSOCIATED_TYPE_BINDING,
            ))
        }

        val spelling = ImplOpSpelling(abilityDeclaration.operations.map { it.name }, impl.operations.map { it.name })
        for ((written, meant) in spelling.misspelt) {
            val at = impl.operations.first { it.name == written }.loc
            problems.add(TypeCheckError(
                "Ability '${abilityName}' has no method '$written' — did you mean '$meant'?",
                at,
                code = ErrorCode.V0405_IMPL_EXTRA_METHOD,
                fixHints = listOf(com.mezze.language.parsedast.diagnostics.FixHint.Suggestion(
                    Loc(at.file, at.startLine, at.startCol, at.startLine, at.startCol + written.length - 1), meant,
                    "name it as the ability does",
                )),
            ))
        }

        val missingOps = spelling.missing

        if (missingOps.isNotEmpty()) {
            val missing = missingOps.joinToString(", ")
            val example = missingOps.first()
            problems.add(TypeCheckError(
                "Implementation of '${abilityName}' is missing required ${if (missingOps.size == 1) "method" else "methods"}: $missing. " +
                "Add: ${ImplOpSpelling.template(example, abilityDeclaration.operations.first { it.name == example }.paramType)}",
                sourceLocation,
                code = ErrorCode.V0404_IMPL_MISSING_METHOD,
                fixHints = listOfNotNull(ImplOpSpelling.suggestion(
                    missingOps.map { m -> m to abilityDeclaration.operations.first { it.name == m }.paramType },
                    impl.operations.lastOrNull()?.loc,
                )),
            ))
        }

        val extraOps = spelling.extra
        if (extraOps.isNotEmpty()) {
            val extra = extraOps.joinToString(", ")
            val extraOpLoc = impl.operations.find { it.name in extraOps }?.loc
            problems.add(TypeCheckError(
                "Implementation of '${abilityName}' has extra ${if (extraOps.size == 1) "method" else "methods"} not in ability: $extra. " +
                "Remove ${if (extraOps.size == 1) "it" else "them"} or add to the ability declaration.",
                extraOpLoc,
                code = ErrorCode.V0405_IMPL_EXTRA_METHOD,
            ))
        }

        // Report everything found, first problem first. The remaining checks are
        // NOT independent of these — signature checking assumes the two op sets
        // line up — so they only run on a conforming shape, exactly as they did
        // when the first mismatch threw.
        if (problems.isNotEmpty()) {
            throw problems.first().let { first ->
                TypeCheckError(
                    first.message, first.loc, first.errorType, first.metadata,
                    first.code, first.hints, first.fixHints,
                    additional = problems.drop(1),
                )
            }
        }

        validateOperationSignatures(impl, abilityDeclaration, sourceLocation, registry)
    }

    /** Every type-variable name a parsed annotation mentions, apostrophes kept. */
    private fun collectAnnotationTypeVars(annotation: ParsedTypeAnnotation?): Set<String> {
        annotation ?: return emptySet()
        val here = if (annotation is ParsedNamedType && annotation.name.startsWith("'"))
            setOf(annotation.name) else emptySet()
        return here + annotation.children().flatMap { collectAnnotationTypeVars(it) }
    }

    private fun validateOperationSignatures(
        impl: ParsedImplAbilityDecl,
        abilityDeclaration: ParsedAbilityDecl,
        implSourceLocation: Loc,
        registry: DeclarationRegistry,
    ) {
        val substitution = abilityDeclaration.typeParams.zip(impl.allTypeArgs).toMap()

        for (implOp in impl.operations) {
            val declOp = abilityDeclaration.operations.find { it.name == implOp.name }
                ?: continue

            val opSourceLocation = implOp.loc

            if (implOp.implementation !is ParsedLambda) {
                throw TypeCheckError(
                    "Operation '${implOp.name}' in impl ${impl.abilityName} must be a function (lambda), " +
                    "but it is written as ${com.mezze.language.typechecker.printing.Shown.expression(implOp.implementation)}. " +
                    "Use: ${implOp.name} = {${if (declOp.paramType is ParsedRecordType) (declOp.paramType as ParsedRecordType).entries.joinToString(", ") { it.name } else "it"}} -> ...",
                    opSourceLocation,
                    code = ErrorCode.V0415_IMPL_OP_MUST_BE_LAMBDA,
                )
            }

            if (declOp.paramType !is ParsedRecordType) {
                throw TypeCheckError(
                    "Ability operation '${declOp.name}' in '${abilityDeclaration.name}' must declare parameters " +
                    "using record syntax: {it: ${parsedTypeAnnotationToString(declOp.paramType)}} -> ${parsedTypeAnnotationToString(declOp.returnType)}. " +
                    "Bare type '${parsedTypeAnnotationToString(declOp.paramType)} -> ...' is not supported — " +
                    "Mezze uses record-based calling convention.",
                    declOp.loc,
                    code = ErrorCode.V0416_ABILITY_OP_RECORD_PARAM_REQUIRED,
                    hints = listOf("declare the param as a record: `{ ... } -> ReturnType`"),
                )
            }

            // An un-annotated impl op adopts the DECLARATION's param type three
            // lines below (`implOp.paramType ?: expectedParamType`), so the names
            // it actually BINDS were never compared against it. Mezze matches
            // record fields by name, so a name the declaration does not list can
            // never be supplied — the body binds a field that will not arrive.
            //
            // Measured, not supposed: `impl Eq for P where { eq = { it, other }
            // -> ... }` against `eq: { it: 'a, r: 'a } -> Bool` passed `mez
            // check` and built. At runtime the op was handed `{it, r}`, the
            // unsatisfied `other` left it a PARTIAL APPLICATION instead of a
            // Bool, and a `set` of two P values that `eq` calls equal kept both
            // (`size=2`). An explicit `Eq.eq { it, other }` call was rejected at
            // the same time, so the impl was being held to a signature nothing
            // could call. The one shape that reported anything at all was a
            // `ClassCastException: MezzeFunction cannot be cast to Boolean`.
            //
            // Only UNKNOWN names are an error. Binding FEWER than declared is
            // fine — ignoring a parameter is legitimate — and `{ it, ... }` keeps
            // its spread; the explicitly named part is still checked.
            //
            // `it` is exempt, because the DECLARATION is not what supplies it:
            // `Keywords.IT` is the implicit receiver and `x.method {…}` desugars
            // into `method({it = x, …})`, so it arrives whether or not the op's
            // record lists it. `ability Into2 'b for 'a where { conv2: {} -> 'b }`
            // with `impl … { conv2 = { it } -> … }` is the shape, and
            // UndeterminedClassArgTest is five tests over it.
            val declaredParamNames = (declOp.paramType as ParsedRecordType).entries.map { it.name }.toSet()
            val boundParamNames: List<Pair<String, Loc?>> =
                when (val ps = (implOp.implementation as ParsedLambda).params) {
                    is ParsedLambdaParams.Untyped -> ps.names.mapIndexed { i, n ->
                        n to ps.nameLocs.getOrNull(i)
                    }
                    is ParsedLambdaParams.Typed -> ps.fields.map { it.name to it.loc }
                }
            val unknownParams = boundParamNames.filter { (n, _) ->
                n !in declaredParamNames && n != Keywords.IT
            }
            if (unknownParams.isNotEmpty()) {
                val names = unknownParams.joinToString(", ") { (n, _) -> "'$n'" }
                val declared = declaredParamNames.joinToString(", ")
                throw TypeCheckError(
                    "Operation '${implOp.name}' in impl ${impl.abilityName} binds " +
                        "${if (unknownParams.size == 1) "parameter" else "parameters"} $names, " +
                        "which '${abilityDeclaration.name}.${declOp.name}' does not declare. " +
                        "It declares: ${if (declared.isEmpty()) "no parameters" else declared}. " +
                        "Arguments are matched by NAME, so a parameter the ability does not " +
                        "declare is never supplied.",
                    unknownParams.first().second ?: opSourceLocation,
                    code = ErrorCode.V0423_IMPL_OP_UNKNOWN_PARAM,
                    hints = listOf(
                        "rename it to one of: ${if (declared.isEmpty()) "(none)" else declared}"
                    ),
                )
            }

            val expectedParamType = substituteTypeParameters(declOp.paramType, substitution)
            val expectedReturnType = substituteTypeParameters(declOp.returnType, substitution)

            val actualParamType = implOp.paramType ?: expectedParamType
            val actualReturnType = implOp.returnType ?: expectedReturnType

            val sourceLocation = implOp.loc

            // Tyvars in scope for the impl's op signatures: every tyvar that
            // appears in the impl header (both `abilityTypeArgs` and
            // `targetTypes`). The parser flattens both into `forallVars`, so
            // we can just use that. Previously this only pulled from
            // `abilityTypeArgs`, which forced the redundant leading-tyvar
            // form (`impl Ord 'a for Option 'a`) as the only working syntax.
            // BUG 42: an operation may carry its OWN type variables, and an impl
            // is allowed to use them.
            //
            // `allowedTypeVars` was `impl.forallVars` alone — every variable the
            // impl HEADER binds — so an operation declaring one of its own
            //
            //     ability Wrap for 'w where { wrap: { it: 'w, x: 'a } with Show 'a -> Int }
            //
            // could be DECLARED and never implemented: every impl of it was
            // V0417. The ability was uninhabitable. This is Rust's
            // `fn wrap<A: Show>(&self, x: A)`, and Mezze spells the quantifier
            // implicitly: a variable in the operation's signature that neither
            // the ability nor the impl head binds belongs to the OPERATION.
            //
            // Read off the ABILITY's declaration of the operation, not the
            // impl's, so the impl cannot invent one the contract never offered —
            // a name the ability does not mention is still refused, which is
            // what keeps a typo from silently becoming a new parameter.
            val abilityBoundNames = (abilityDeclaration.typeParams + abilityDeclaration.associatedTypes)
                .map { it.removePrefix("'") }.toSet()
            val opOwnTypeVars = (
                collectAnnotationTypeVars(declOp.paramType) + collectAnnotationTypeVars(declOp.returnType)
                ).filterNot { it.removePrefix("'") in abilityBoundNames }
            val allowedTypeVars = impl.forallVars.toSet() + opOwnTypeVars

            if (implOp.paramType != null && hasTypeVariables(actualParamType, allowedTypeVars)) {
                throw TypeCheckError(
                    "Type variables not allowed in ability implementation: " +
                    "operation '${implOp.name}' parameter type contains type variables. " +
                    "All type variables must be replaced with concrete types.",
                    sourceLocation,
                    code = ErrorCode.V0417_TYPE_VAR_FORBIDDEN_IN_CONCRETE_IMPL,
                )
            }
            if (implOp.returnType != null && hasTypeVariables(actualReturnType, allowedTypeVars)) {
                throw TypeCheckError(
                    "Type variables not allowed in ability implementation: " +
                    "operation '${implOp.name}' return type contains type variables. " +
                    "All type variables must be replaced with concrete types.",
                    sourceLocation,
                    code = ErrorCode.V0417_TYPE_VAR_FORBIDDEN_IN_CONCRETE_IMPL,
                )
            }

            if (!typeAnnotationsMatchPublic(actualParamType, expectedParamType, registry)) {
                throw TypeCheckError(
                    "Wrong parameter type for '${implOp.name}' in impl ${impl.abilityName}: " +
                    "expected ${parsedTypeAnnotationToString(expectedParamType)}, " +
                    "but got ${parsedTypeAnnotationToString(actualParamType)}.",
                    sourceLocation,
                    code = ErrorCode.T0201_TYPE_MISMATCH,
                )
            }

            if (!typeAnnotationsMatchPublic(actualReturnType, expectedReturnType, registry)) {
                throw TypeCheckError(
                    "Wrong return type for '${implOp.name}' in impl ${impl.abilityName}: " +
                    "expected ${parsedTypeAnnotationToString(expectedReturnType)}, " +
                    "but got ${parsedTypeAnnotationToString(actualReturnType)}.",
                    sourceLocation,
                    code = ErrorCode.T0201_TYPE_MISMATCH,
                )
            }
        }
    }

    private fun substituteTypeParameters(
        annotation: ParsedTypeAnnotation,
        substitution: Map<String, ParsedTypeAnnotation>
    ): ParsedTypeAnnotation = annotation.substituteTypeVarNames(substitution)

    private fun hasTypeVariables(annotation: ParsedTypeAnnotation, allowedVars: Set<String> = emptySet()): Boolean =
        annotation.hasTypeVarsOutside(allowedVars)

    fun typeAnnotationsMatchPublic(
        a: ParsedTypeAnnotation,
        b: ParsedTypeAnnotation,
        registry: DeclarationRegistry? = null,
    ): Boolean {
        val cache = mutableMapOf<String, TypeVar>()
        val resolveTypeHash: (String) -> com.mezze.language.typedast.Hash? = { name ->
            registry?.lookupType(name)?.let { d ->
                d.identity
            }
        }
        // Both conversions used to be wrapped in `catch (_: Exception) { return false }`
        // — a failure to READ an annotation answering "these two impls do not
        // overlap", which admits the overlapping pair. Measured at ZERO firings
        // across both suites, so there is nothing to answer for.
        val typeA = TypeAnnotationConverter.convert(a, typeVarCache = cache, resolveTypeHash = resolveTypeHash)
        val typeB = TypeAnnotationConverter.convert(b, typeVarCache = cache, resolveTypeHash = resolveTypeHash)
        return com.mezze.language.typechecker.types.writtenTypesUnify(typeA, typeB)
    }

    fun validateOrphanRules(
        impl: ParsedImplAbilityDecl,
        localAbilityNames: Set<String>,
        localTypeNames: Set<String>,
        importedAbilityNames: Set<String>,
        importedTypeNames: Set<String>,
        currentModulePath: ModulePath?,
        registry: DeclarationRegistry,
    ) {
        val sourceLocation = impl.loc

        if (impl.isInherent) {
            validateInherentImplLocality(
                impl, localTypeNames, currentModulePath, registry, sourceLocation,
            )
            return
        }

        val abilityName = impl.abilityName!!  // safe: not inherent

        val isAbilityLocal = localAbilityNames.contains(abilityName)
        val isAbilityImported = importedAbilityNames.contains(abilityName)

        if (!isAbilityLocal && !isAbilityImported) {
            return
        }

        if (isAbilityLocal) {
            return
        }

        val concreteAbilityTypeArgs = impl.abilityTypeArgs
            .filter { it !is ParsedNamedType || !it.name.startsWith("'") }
        val targetTypeNames = (concreteAbilityTypeArgs + impl.targetTypes).map { getTypeNameFromParsedAnnotation(it) }

        val hasLocalTargetType = targetTypeNames.any { typeName ->
            localTypeNames.contains(typeName)
        }

        if (hasLocalTargetType) {
            return
        }

        val typesList = targetTypeNames.joinToString(", ")
        throw TypeCheckError(
            "Orphan impl: cannot implement imported ability '$abilityName' for types [$typesList] " +
            "in this module. An impl must be in the same module as either the ability declaration " +
            "or at least one of the target types. Move this impl to the module where '$abilityName' " +
            "or one of [$typesList] is defined.",
            sourceLocation,
            code = ErrorCode.V0406_ORPHAN_INSTANCE,
            hints = listOf("define the impl in the same module as either the ability or the type"),
        )
    }

    private fun getTypeNameFromParsedAnnotation(annotation: ParsedTypeAnnotation): String {
        return when (annotation) {
            is ParsedNamedType -> annotation.name.removePrefix("'")
            is ParsedTypeApp -> annotation.constructor
            is ParsedQualifiedType -> annotation.typeName
            is ParsedRecordType -> "Record"
            is ParsedVariantType -> "Variant"
            is ParsedFunctionType -> "Function"
            is ParsedSeqType -> "Seq"
        }
    }

    // #212 removed that field — the parser now rejects ability-level
    // `with` clauses with P0119_ABILITY_LEVEL_CONSTRAINT — the
    // dependency cycle check is no longer reachable. Removed.

    /**
     * Two abilities in one scope may not declare the same operation name.
     *
     * `Weigh.rank` and `Price.rank` side by side made every `x.rank {}` ambiguous
     * and every generic `with Weigh 'a, Price 'a` body depend on which dictionary a
     * method name resolved to. That ambiguity was patched site by site (BUG 9);
     * the rule removes it at the source: an operation name means one ability in a
     * scope. The same ability reached twice — imported and re-exported, say — is
     * one declaration (same hash), not a clash.
     */
    fun validateNoSharedOperationNames(
        local: Map<String, ParsedAbilityDecl>,
        imported: Map<String, ParsedAbilityDecl>,
        importedAt: (String) -> Loc? = { null },
    ) {
        val byOp = LinkedHashMap<String, MutableList<ParsedAbilityDecl>>()
        val seen = HashSet<Any>()
        for (decl in imported.values + local.values) {
            if (!seen.add(decl.contentHash ?: decl)) continue
            for (op in decl.operations) byOp.getOrPut(op.name) { mutableListOf() }.add(decl)
        }
        for ((op, decls) in byOp) {
            if (decls.size < 2) continue
            // Report where the user can act: a declaration in this module.
            val at = decls.lastOrNull { it in local.values } ?: decls.last()
            val others = decls.filter { it !== at }
            // One ability declaring the operation twice: the second is the duplicate.
            if (others.isEmpty()) throw TypeCheckError(
                "Ability `${at.name}` declares operation `$op` twice. An ability's operations must have different names.",
                loc = at.operations.lastOrNull { it.name == op }?.loc?.let { Loc(it.file, it.startLine, it.startCol, it.startLine, it.startCol + op.length - 1) } ?: at.loc,
                code = ErrorCode.V0701_DUPLICATE_DECLARATION,
                hints = listOf("remove one of the two, or rename it"),
            )
            // Two imports: placed where this module names the later one, not in the module that declares it.
            val atUse = imported.entries.firstOrNull { it.value === at }?.key?.let(importedAt)
            throw sharedOperation(op, at, at in local.values, others, local.values, atUse)
        }
    }

    /**
     * Where an ability declaration [d] comes from, as a reader of this module sees it: declared here, the standard
     * library's (and whether the prelude puts it in every scope), or another module's.
     */
    private class Origin(val module: String?, val prelude: Boolean, val local: Boolean, val at: String? = null) {
        /** ` (src/price.mz:3)`: where a project module's declaration is, after the module it is named by. */
        val where: String get() = at?.let { " ($it)" }.orEmpty()

        /** `the standard library's `Eq` (std::abilities::compare, always in scope through the prelude)`, and so on. */
        fun describe(name: String): String = when {
            local -> "`$name`, declared in this module,"
            prelude -> "the standard library's `$name` ($module, always in scope through the prelude)"
            module != null && module.startsWith("std::") -> "the standard library's `$name` (imported from $module)"
            module != null -> "`$name` (imported from `$module`${at?.let { ", $it" }.orEmpty()})"
            else -> "`$name`"
        }
    }

    private fun originOf(d: ParsedAbilityDecl, locals: Collection<ParsedAbilityDecl>): Origin =
        if (locals.any { it === d }) Origin(null, prelude = false, local = true)
        else originOf(d.name, com.mezze.language.typechecker.module.ExportedItemType.ABILITY, d.loc)

    /**
     * Where a declaration [name] of [kind], written at [loc], comes from: the standard library module that exports it,
     * or the project module read from its file — named by its module path, the file and line being where it is.
     */
    private fun originOf(name: String, kind: com.mezze.language.typechecker.module.ExportedItemType, loc: Loc): Origin {
        val f = loc.file.replace('\\', '/')
        val std = com.mezze.language.typechecker.module.ImportHints.stdlibExporters(name, kind)
            .firstOrNull { m -> val rel = m.replace("::", "/") + ".mz"; f == rel || f.endsWith("/$rel") }
        if (std != null) return Origin(std, com.mezze.language.typechecker.ModuleResolver.isPreludeModule(std), local = false)
        if (f.isEmpty() || f.startsWith("<")) return Origin(null, prelude = false, local = false)
        val module = com.mezze.language.typechecker.ModuleResolver.modulePathOfFile(f)
        return if (module == null) Origin(f, prelude = false, local = false)
        else Origin(module, prelude = false, local = false, at = "$f:${loc.startLine}")
    }

    /** `the standard library's ability `Eq` (std::abilities::compare, always in scope through the prelude)`, for a [what] not declared here. */
    private fun elsewhere(what: String, name: String, o: Origin, builtIn: Boolean): String = when {
        o.prelude -> "the standard library's $what `$name` (${o.module}, always in scope through the prelude)"
        o.module?.startsWith("std::") == true -> "the standard library's $what `$name` (${o.module})"
        o.module != null -> "the $what `$name` imported from `${o.module}`${o.where}"
        builtIn -> "the built-in $what `$name`, always in scope"
        else -> "the $what `$name` in scope"
    }

    private fun builtInAbility(name: String): String {
        val d = BuiltInAbilities.getRawAbilityDeclarations()[name]
        return elsewhere("ability", name, d?.let { originOf(it, emptyList()) } ?: Origin(null, false, false), builtIn = true)
    }

    private fun typeElsewhere(name: String, d: ParsedTypeDecl): String =
        elsewhere("type", name, originOf(name, com.mezze.language.typechecker.module.ExportedItemType.TYPE, d.loc), builtIn = d.loc.file.startsWith("<"))

    /** [op] as [d] declares it, its parameters named: `eq = { it, r } -> …`. */
    private fun opShape(d: ParsedAbilityDecl, op: String): String {
        val params = (d.operations.firstOrNull { it.name == op }?.paramType as? ParsedRecordType)?.entries?.map { it.name }
        return "$op = ${params?.let { "{ ${it.joinToString(", ")} }" } ?: "{ … }"} -> …"
    }

    /** The name of operation [op] in [d], where [d] declares it: what the diagnostic points at. */
    private fun opNameLoc(d: ParsedAbilityDecl, op: String): Loc? = d.operations.firstOrNull { it.name == op }?.loc?.let {
        Loc(it.file, it.startLine, it.startCol, it.startLine, it.startCol + op.length - 1)
    }

    /**
     * Ability [at] (declared in this module where [atIsLocal]) declares [op], which each of [others] declares too: worded
     * by where the others come from — the standard library, through the prelude, being in scope though nothing was
     * imported — and by whether [at] means to BE the standard ability of its name.
     */
    private fun sharedOperation(
        op: String, at: ParsedAbilityDecl, atIsLocal: Boolean, others: List<ParsedAbilityDecl>, locals: Collection<ParsedAbilityDecl>,
        atUse: Loc? = null,
    ): TypeCheckError {
        val other = others.first()
        val o = originOf(other, locals)
        val loc = if (atIsLocal) opNameLoc(at, op) ?: at.loc else atUse ?: at.loc
        if (!atIsLocal) {
            // Neither is this module's: two imports bring the one name.
            val a = originOf(at, locals)
            return TypeCheckError(
                "${a.describe(at.name).replaceFirstChar { it.uppercase() }} and ${o.describe(other.name)} both declare operation `$op`. " +
                    "An operation name must mean one ability in a scope.",
                loc = loc,
                code = ErrorCode.V0701_DUPLICATE_DECLARATION,
                hints = listOf("import only one of the two abilities into this module, or rename the operation in the module you own"),
            )
        }
        val std = o.module?.startsWith("std::") == true
        val sameName = other.name == at.name
        val message = when {
            sameName && std ->
                "`${at.name}` is the standard library's ability (${o.module}${if (o.prelude) ", always in scope through the prelude" else ""}), " +
                    "and it already declares `$op`: this `ability ${at.name}` would be a second ability whose `$op` means something else. " +
                    "An operation name must mean one ability in a scope."
            else ->
                "Ability `${at.name}` declares operation `$op`, which ${o.describe(other.name)} already declares. " +
                    "An operation name must mean one ability in a scope."
        }
        val hints = buildList {
            if (std) add("to give your type the standard `${other.name}`, implement it instead of declaring it: `impl ${other.name} for T where { ${opShape(other, op)} }`")
            val rename = if (sameName) "name your ability something else, such as `My${at.name}`, and its operation too (`my_$op`)"
                else "rename the operation `$op` in `${at.name}`"
            add(if (std) "to declare an ability of your own, $rename" else if (o.local) "rename the operation in one of the two abilities" else "$rename, or do not import `${other.name}` into this module")
        }
        return TypeCheckError(message, loc = loc, code = ErrorCode.V0701_DUPLICATE_DECLARATION, hints = hints)
    }

    /**
     * A type, an ability, an effect and a variant constructor in one scope may not share a name. Where one of the two
     * is not this module's — the prelude's, a built-in, an import — the diagnostic says where it comes from and is
     * placed at the one this module declares; [localTypeNames] are the types this module declares.
     */
    fun validateNameCollisions(
        registry: DeclarationRegistry,
        localTypeNames: Set<String>? = null,
    ) {
        val abilityDeclarations = registry.abilityDeclarations
        val typeDeclarations = registry.typeDeclarations
        val effectDeclarations = registry.effectDeclarations
        fun isLocal(typeName: String) = localTypeNames?.contains(typeName) ?: !typeDeclarations[typeName]!!.loc.file.startsWith("<")
        val rename = { what: String, name: String -> "give the $what another name, such as `My$name`" }
        for ((typeName, typeDecl) in typeDeclarations) {
            if (BuiltInAbilities.isBuiltInAbility(typeName)) {
                throw TypeCheckError(
                    "Cannot define type `$typeName`: `$typeName` is already ${builtInAbility(typeName)}. " +
                        "A type and an ability in one scope must have different names.",
                    loc = typeDecl.loc,
                    code = ErrorCode.V0701_DUPLICATE_DECLARATION,
                    hints = listOf(rename("type", typeName), "to give your type the standard `$typeName`, implement it: `impl $typeName for YourType where { … }`"),
                )
            }
        }
        for ((abilityName, abilityDecl) in abilityDeclarations) {
            val typeDecl = typeDeclarations[abilityName] ?: continue
            // The type is not this module's: the ability this module declares is what takes a name already taken.
            if (!isLocal(abilityName)) throw TypeCheckError(
                "Cannot define ability `$abilityName`: `$abilityName` is already ${typeElsewhere(abilityName, typeDecl)}. " +
                    "An ability and a type in one scope must have different names.",
                loc = abilityDecl.loc,
                code = ErrorCode.V0701_DUPLICATE_DECLARATION,
                hints = listOf(rename("ability", abilityName)),
            )
            throw TypeCheckError(
                "Cannot define type `$abilityName`: this module also declares ability `$abilityName`. " +
                    "An ability and a type in one scope must have different names.",
                loc = typeDecl.loc,
                code = ErrorCode.V0701_DUPLICATE_DECLARATION,
                hints = listOf("rename the type or the ability"),
            )
        }
        for ((abilityName, abilityDecl) in abilityDeclarations) {
            if (effectDeclarations.containsKey(abilityName)) {
                throw TypeCheckError(
                    "Cannot define effect `$abilityName`: this module also declares ability `$abilityName`. " +
                        "An ability and an effect in one scope must have different names.",
                    loc = effectDeclarations[abilityName]?.loc ?: abilityDecl.loc,
                    code = ErrorCode.V0701_DUPLICATE_DECLARATION,
                    hints = listOf("rename the effect or the ability"),
                )
            }
        }
        for ((typeName, typeDecl) in typeDeclarations) {
            val effectDecl = effectDeclarations[typeName] ?: continue
            if (!isLocal(typeName)) throw TypeCheckError(
                "Cannot define effect `$typeName`: `$typeName` is already ${typeElsewhere(typeName, typeDecl)}. " +
                    "An effect and a type in one scope must have different names.",
                loc = effectDecl.loc,
                code = ErrorCode.V0701_DUPLICATE_DECLARATION,
                hints = listOf(rename("effect", typeName)),
            )
            throw TypeCheckError(
                "Cannot define type `$typeName`: this module also declares effect `$typeName`. " +
                    "A type and an effect in one scope must have different names.",
                loc = typeDecl.loc,
                code = ErrorCode.V0701_DUPLICATE_DECLARATION,
                hints = listOf("rename the type or the effect"),
            )
        }
        for ((typeName, typeDecl) in typeDeclarations) {
            val definition = typeDecl.definition
            if (definition is ParsedVariantDef) {
                for (constructor in definition.constructors) {
                    val constructorName = constructor.name
                    val clash = when {
                        BuiltInAbilities.isBuiltInAbility(constructorName) -> builtInAbility(constructorName)
                        abilityDeclarations.containsKey(constructorName) -> "the ability `$constructorName` this module declares"
                        effectDeclarations.containsKey(constructorName) -> "the effect `$constructorName` this module declares"
                        else -> continue
                    }
                    throw TypeCheckError(
                        "Cannot define variant constructor `$constructorName` in type `$typeName`: `$constructorName` is already $clash. " +
                            "A variant constructor must not share its name with an ability or an effect.",
                        loc = constructor.loc,
                        code = ErrorCode.V0701_DUPLICATE_DECLARATION,
                        hints = listOf("rename the constructor"),
                    )
                }
            }
        }
    }

    private fun validateInherentImplTargetType(
        impl: ParsedImplAbilityDecl,
        typeDeclarations: Map<String, ParsedTypeDecl>,
        sourceLocation: Loc
    ) {
        for (targetType in impl.targetTypes) {
            val typeName = getTypeNameFromParsedAnnotation(targetType)

            if (PrimitiveTypes.isPrimitiveName(typeName)) continue

            if (typeName in BuiltinTypes.coreTypeNames) continue

            if (!typeDeclarations.containsKey(typeName)) {
                throw TypeCheckError(
                    "Cannot define inherent impl for unknown type '$typeName'. " +
                    "The type must be declared before implementing methods on it.",
                    sourceLocation,
                    code = ErrorCode.V0418_INHERENT_IMPL_ON_UNDEFINED_TYPE,
                )
            }
        }
    }

    /**
     * Locality rule for inherent impls — Rust's, at our granularity.
     *
     * An inherent method may only be added by the OWNER of the receiver's
     * outermost constructor. A type argument confers nothing: `[MyT]` is a
     * `Seq`, and `Seq` belongs to whoever declares it, exactly as
     * `impl Vec<MyType> { … }` is E0116 in Rust however local `MyType` is.
     * The rule used to ask whether ANY name mentioned anywhere in the receiver
     * tree was local, which let a module attach methods to a container it does
     * not own as long as it owned something inside it.
     *
     * Ownership is asked at two granularities, and the applied case is why:
     *
     *  - NULLARY target (`impl Int`): the owning MODULE. Our home table is
     *    finer than Rust's crate rule and there is no reason to give that up —
     *    `impl Int where` belongs in `std::int` and nowhere else.
     *  - APPLIED target (`impl [Promise 'a]`, `impl Result Response HttpError`):
     *    the owning PACKAGE, which is Rust's unit of coherence. `Seq` is at
     *    home in `std::collections::seq` and `Promise` is declared in
     *    `std::effects::async`, but both are `std`, and inside one crate Rust
     *    does not care which module an inherent impl sits in.
     *
     * An alias is resolved FIRST, so `type Id = Int; impl Id where` is judged
     * as `impl Int where` — Rust resolves aliases before coherence too, which
     * is why `type V = Vec<i32>; impl V { }` is still E0116. Without this the
     * impl was accepted and then unreachable: the alias name does not survive
     * to a call site, so every use was told `Int` has no such method while the
     * declaration looked fine.
     */
    private fun validateInherentImplLocality(
        impl: ParsedImplAbilityDecl,
        localTypeNames: Set<String>,
        currentModulePath: ModulePath?,
        registry: DeclarationRegistry,
        sourceLocation: Loc
    ) {
        for (targetType in impl.targetTypes) {
            if (targetType is ParsedNamedType) {
                aliasOfUnnameableTarget(targetType.name, registry)?.let { underlying ->
                    throw transparentAliasImplError(targetType.name, underlying, sourceLocation)
                }
            }

            val outerName = getTypeNameFromParsedAnnotation(targetType)
            if (localTypeNames.contains(outerName)) continue

            val isApplied = targetType is ParsedTypeApp ||
                targetType is ParsedSeqType ||
                (targetType is ParsedQualifiedType && targetType.args.isNotEmpty())
            val ownerPackage = BuiltinTypeRegistry.homeModuleFor(outerName)
                ?.segments?.firstOrNull()
            val myPackage = currentModulePath?.segments?.firstOrNull()
            if (isApplied && ownerPackage != null && ownerPackage == myPackage) continue

            val owner = BuiltinTypeRegistry.homeModuleFor(outerName)?.fullPath
            throw TypeCheckError(
                "Cannot define an inherent impl for '$outerName' in this module: an inherent " +
                "method can only be added by the module that owns the receiver's type. " +
                (owner?.let { "'$outerName' is owned by `$it`. " } ?: "") +
                // Only worth saying when there ARE arguments — and then it is the
                // whole point, because owning one is what used to be accepted.
                if (isApplied) {
                    "A type argument does not make the receiver local — " +
                        "`${renderParsedAnnotation(targetType)}` is a '$outerName', whoever its " +
                        "arguments belong to."
                } else "",
                sourceLocation,
                code = ErrorCode.V0406_ORPHAN_INSTANCE,
                hints = listOfNotNull(
                    owner?.let { "move this impl to `$it`" },
                    "or declare an ability here and implement it for the receiver: " +
                        "an ability you own may be implemented for any type",
                ),
            )
        }
    }

    /** Shared by the ability path and the inherent path: both resolve aliases. */
    private fun transparentAliasImplError(name: String, underlying: String, loc: Loc) =
        TypeCheckError(
            "`$name` is a transparent alias of $underlying, so an impl declared for " +
            "it can never be found: the alias name does not survive to the use " +
            "site. A transparent alias already inherits the impls of the type it " +
            "aliases.",
            loc,
            code = ErrorCode.V0706_TRANSPARENT_ALIAS_IMPL,
            hints = listOf(
                "to implement for the underlying type: `impl … for $underlying`",
                "for a DISTINCT type that carries its own impls: " +
                    "`newtype $name = $underlying`",
            ),
        )

    /**
     * #279/F4: reject an ability impl whose method name is silently shadowed by a
     * more-authoritative provider on the target type — so the method can never run.
     *
     * Two shadow sources (fields are handled separately by [validateNoFieldMethodConflict]):
     *   (a) a built-in OPERATOR method name (add/sub/mul/div/mod/eq/neq/lt/le/gt/ge/
     *       and/or): the compiler folds `x.<op> {r=y}` on a primitive to a hardware
     *       op, bypassing dispatch — so `impl UserAbility for Int { add = … }` never
     *       runs. Only checked when the impl's OWN ability is not itself a built-in
     *       operator ability (impl'ing NumAdd/Eq/Ord for your type is the intended way).
     *   (b) an INHERENT-impl method of the target type (incl. imported/prelude ones,
     *       e.g. `neg`/`not` on Int/Bool): the inherent method wins, so the ability's
     *       same-named method is dead. Looked up through the parent-walking context
     *       so cross-module inherent impls are seen (impls are globally coherent).
     */
    private fun validateNoBuiltinShadowing(
        impl: ParsedImplAbilityDecl,
        sourceLocation: Loc,
        context: TypingContext?,
        registry: DeclarationRegistry,
    ) {
        val abilityName = impl.abilityName ?: return
        val implMethodNames = impl.operations.map { it.name }

        // (a) built-in operator collision — skip when the impl IS a builtin operator
        // ability. Asked of the ability THIS impl names in THIS module, by content
        // hash: looking the name up in the well-known table instead answered for the
        // stdlib's `Eq` whenever a module declared an `Eq` of its own, so a locally
        // declared `ability Eq for 'a where { eq: {it:'a, r:'a} -> Str }` was waved
        // through — and then captured every `==` in the module, which returned a
        // `Str`. The exemption exists for the built-in operator abilities; a
        // same-named ability that is not one of them is exactly what the rule is
        // here to catch.
        if (!isBuiltinOperatorHash(registry.resolveAbilityHash(abilityName))) {
            val opClash = implMethodNames.firstOrNull { it in builtinOperatorMethodNames }
            if (opClash != null) {
                // Two different mistakes reach here, and they need different advice.
                // An ability under an unrelated name has simply picked a reserved
                // method name. An ability under a BUILT-IN OPERATOR'S name has
                // redeclared that ability with a different signature — renaming the
                // method is not the fix, matching the built-in (or picking another
                // ability name) is.
                val shadowsBuiltinName = isBuiltinOperatorAbility(abilityName)
                throw TypeCheckError(
                    if (shadowsBuiltinName)
                        "Ability '$abilityName' is declared here with a different signature than the " +
                            "built-in '$abilityName', so it is a DIFFERENT ability that happens to share " +
                            "the name — but `$opClash` is the built-in's operator method, and a `$opClash` " +
                            "call still compiles to the built-in operator. This impl's '$opClash' would " +
                            "never run. Either declare '$abilityName' to match the built-in, or give this " +
                            "ability a name of its own."
                    else
                        "Ability '$abilityName' declares method '$opClash', which is a built-in " +
                            "operator method. A `$opClash` call is compiled to the built-in operator, so " +
                            "this impl's '$opClash' would never run (it is silently shadowed). Rename the " +
                            "method to a name that is not a built-in operator.",
                    sourceLocation,
                    code = ErrorCode.V0420_ABILITY_METHOD_SHADOWS_BUILTIN_OPERATOR,
                )
            }
        }

        // (b) inherent-method collision on the target type (global, via parent chain).
        if (context != null) {
            for (targetType in impl.targetTypes) {
                val typeName = getTypeNameFromParsedAnnotation(targetType)
                val clash = implMethodNames.firstOrNull { name ->
                    context.hasAnonymousMethod(typeName, name)
                }
                if (clash != null) {
                    throw TypeCheckError(
                        "Ability '$abilityName' declares method '$clash' for type '$typeName', but " +
                            "'$typeName' already has an inherent method '$clash'. The inherent method " +
                            "takes precedence, so this impl's '$clash' would never run. Rename the " +
                            "ability method or the inherent method.",
                        sourceLocation,
                        code = ErrorCode.V0420_ABILITY_METHOD_SHADOWS_BUILTIN_OPERATOR,
                    )
                }
            }
        }
    }

    private fun validateNoFieldMethodConflict(
        impl: ParsedImplAbilityDecl,
        typeDeclarations: Map<String, ParsedTypeDecl>,
        sourceLocation: Loc
    ) {
        if (typeDeclarations.isEmpty()) return

        val implMethodNames = impl.operations.map { it.name }.toSet()
        if (implMethodNames.isEmpty()) return

        for (targetType in impl.targetTypes) {
            val typeName = getTypeNameFromParsedAnnotation(targetType)
            val typeDecl = typeDeclarations[typeName] ?: continue
            val definition = typeDecl.definition

            if (definition is ParsedRecordDef) {
                val fieldNames = definition.fields.map { it.name }.toSet()
                val conflicts = implMethodNames.intersect(fieldNames)
                if (conflicts.isNotEmpty()) {
                    val conflictList = conflicts.joinToString(", ") { "'$it'" }
                    throw TypeCheckError(
                        "Cannot implement ${if (impl.isInherent) "methods" else "ability '${impl.abilityName}'"} " +
                            "for type '$typeName': method names $conflictList conflict with fields " +
                            "already defined on '$typeName'. Rename the fields or the ability methods to avoid ambiguity.",
                        sourceLocation,
                        code = ErrorCode.V0419_IMPL_METHOD_FIELD_CONFLICT,
                    )
                }
            }
        }
    }

    private fun parsedTypeAnnotationToString(annotation: ParsedTypeAnnotation): String {
        return when (annotation) {
            is ParsedNamedType -> annotation.name
            is ParsedFunctionType -> {
                "${parsedTypeAnnotationToString(annotation.paramType)} -> ${parsedTypeAnnotationToString(annotation.returnType)}"
            }
            is ParsedRecordType -> {
                val fields = annotation.entries.joinToString(", ") { "${it.name}: ${parsedTypeAnnotationToString(it.type)}" }
                "{$fields}"
            }
            is ParsedVariantType -> {
                val ctors = annotation.constructors.joinToString(", ") {
                    val dataType = it.dataType
                    if (dataType != null) "${it.name} ${parsedTypeAnnotationToString(dataType)}"
                    else it.name
                }
                "| $ctors |"
            }
            is ParsedTypeApp -> {
                if (annotation.args.isEmpty()) annotation.constructor
                else "${annotation.constructor} ${annotation.args.joinToString(" ") { parsedTypeAnnotationToString(it) }}"
            }
            is ParsedSeqType -> "[${parsedTypeAnnotationToString(annotation.elementType)}]"
            is ParsedQualifiedType -> {
                val qualifiedName = annotation.modulePath.joinToString("::") + "::" + annotation.typeName
                if (annotation.args.isEmpty()) qualifiedName
                else "$qualifiedName ${annotation.args.joinToString(" ") { parsedTypeAnnotationToString(it) }}"
            }
        }
    }
}
