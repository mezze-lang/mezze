package com.mezze.language.typechecker.derive

import com.mezze.language.ast.*
import com.mezze.language.ast.hashing.MezzeHashBuilder
import com.mezze.language.parsedast.*
import com.mezze.language.typechecker.ModuleResolver
import com.mezze.language.typechecker.WellKnownHashConstants
import com.mezze.language.typechecker.codec.CodecGenerator
import com.mezze.language.typechecker.codec.Tier2Shape
import com.mezze.language.typechecker.context.DeclarationRegistry
import com.mezze.language.typechecker.context.TypingContext
import com.mezze.language.typechecker.types.expandTypeApplicationToRecord
import com.mezze.language.typechecker.types.expandTypeApplicationToVariant
import com.mezze.language.typechecker.util.TypeAnnotationMatcher
import com.mezze.language.typedast.Hash

/**
 * An impl the module's own uses had generated for them: a format's `Encode`/`Decode`, the `Eq` of a record shape holding a
 * newtype, or the `Arbitrary` of a record or variant no visible impl is written for ([UseSiteArbitrary]).
 */
data class GeneratedCodecImpl(
    val abilityName: String,
    val targetTypes: List<MezzeType>,
    val contentHash: Hash,
    /** The declaration a declared type's generated impl is written from; null for an anonymous shape's. */
    val decl: ParsedTypeDecl? = null,
)

/** Whether [type] holds a type variable anywhere. */
fun containsVarType(type: MezzeType): Boolean = type is MezzeType.VarType || type.anyChild { containsVarType(it) }

/**
 * Whether a use's ability has an impl: a written one, one its structure derives, or — a format's `Encode` and
 * `Decode`, and the `Eq` of a record shape holding a newtype — one generated for the use and recorded in
 * [generatedCodecImpls]. One rule.
 */
class ImplDerivation(
    private val context: TypingContext,
    private val registry: DeclarationRegistry,
    /** Where a generated impl is recorded: shared by every checker of one module, so none is lost with its checker. */
    private val generatedCodecImpls: MutableMap<Hash, GeneratedCodecImpl> = mutableMapOf(),
) {
    private val codecGenerator = CodecGenerator()

    /** Each impl generated so far, in the order the uses arose. */
    fun generated(): Collection<GeneratedCodecImpl> = generatedCodecImpls.values

    private fun typeHeadName(type: MezzeType): String = TypeNames.head(type)

    private fun abilityImpls(abilityName: String, abilityHash: Hash? = null): List<TypingContext.AbilityImplInfo> =
        com.mezze.language.typechecker.printing.abilityImplsFor(context, registry, abilityName, abilityHash)

    /** Delegates to the one converter, with FRESH type variables: a written `'a` unifies with whatever the use has. */
    private fun typeAnnotationToMezzeType(annotation: ParsedTypeAnnotation): MezzeType =
        com.mezze.language.typechecker.util.TypeAnnotationConverter.convertWith(
            annotation,
            config = com.mezze.language.typechecker.util.TypeAnnotationConverter.registryConfig(registry),
        )

    /**
      * @param loc where the obligation was written, threaded purely so the
      *   auto-derivation failure below can be squiggled. An error the editor
      *   cannot place is an error the user has to go looking for.
      */
    /**
     * (ability, ground type arguments) already proved implemented. Impls are only
     * ever added while a checker lives, so a "yes" stays true; asking again
     * re-matched the type against every impl of the ability — one more per
     * module checked, so the cost of `==` grew with the size of the project.
     */
    private val provedImplemented = HashSet<List<Any?>>()

    fun checkAbilityImplementation(
        abilityName: String,
        typeArgs: List<MezzeType>,
        abilityHash: Hash? = null,
        loc: com.mezze.language.parsedast.Loc? = null,
        /** Types already on the derivation path — see [canDeriveOrHasImpl]. */
        seen: MutableSet<Any> = mutableSetOf(),
        /**
         * The same arguments BEFORE [closeOpenRecords] ran, when the caller
         * closed them.
         *
         * Impl matching wants the CLOSED shape: an open record unifies by
         * absorbing fields into its tail, so `{ x: Int, ... }` would match an
         * impl written for `{ x: Int, y: Str }`. DERIVATION wants the open one,
         * because whether a record is complete is the whole question for a
         * structural ability — see [DerivabilityRules.isOpenShape]. Closing
         * served both and could only answer one.
         */
        preCloseArgs: List<MezzeType>? = null,
        /**
         * Whether an impl written for a type may answer. False for an open record: an impl for `{ name: Str }` is not one
         * for a record that has a `name` and may have more — the record's whole shape chooses its impl, where it is known.
         */
        byImpl: Boolean = true,
    ): Boolean {
        val effectiveHash = abilityHash ?: registry.resolveAbilityHash(abilityName)
        val deriveArgs = preCloseArgs ?: typeArgs
        // Only ground arguments: a type variable may yet be bound to anything.
        //
        // The key carries the DERIVE args, not the closed ones. `{ x: Int }` and
        // `{ x: Int, ... }` close to the same shape, so a shared key would let
        // the closed record's `true` answer be replayed for the open one — the
        // cache would reintroduce exactly what this parameter exists to stop.
        val key = if (typeArgs.all { it.isGround } && deriveArgs.all { it.isGround }) {
            listOf(abilityName, effectiveHash, typeArgs, deriveArgs, byImpl)
        } else null
        if (key != null && key in provedImplemented) return true
        val implemented = checkAbilityImplementationUncached(
            abilityName, typeArgs, effectiveHash, abilityHash, loc, seen, deriveArgs, byImpl,
        )
        if (implemented && key != null) provedImplemented += key
        return implemented
    }

    private fun checkAbilityImplementationUncached(
        abilityName: String,
        typeArgs: List<MezzeType>,
        effectiveHash: Hash?,
        abilityHash: Hash?,
        loc: com.mezze.language.parsedast.Loc?,
        seen: MutableSet<Any>,
        deriveArgs: List<MezzeType> = typeArgs,
        byImpl: Boolean = true,
    ): Boolean {
        if (typeArgs.size == 1) {
            // Derivation is asked of the PRE-CLOSE argument, so an open record
            // is still open when the structural rule looks at it. The DERIVED
            // shape impl is registered against the closed one, which is what
            // runtime dispatch matches on.
            if (canDeriveAbility(abilityName, deriveArgs.first(), effectiveHash, seen)) {
                registerDerivedShapeImpl(effectiveHash, typeArgs.first())
                registerUseSiteArbitrary(abilityName, effectiveHash, typeArgs.first())
                return true
            }
        }

        if (isCodecAbility(abilityName, abilityHash)) {
            // New codec ability shape (`docs/codec/redesign-2026-09.md`):
            //   Encode 'config for 'a          — 2 positional slots [config, data]
            //   Decode 'config 'a for 'in      — 3 positional slots [config, data, in]
            //   Format for 'config having 'out — 1 positional slot  [config]
            // We only auto-derive the Encode / Decode pair; Format impls come
            // from format modules and never need synthesis.
            if (effectiveHash == WellKnownHashConstants.ABILITY_ENCODE && typeArgs.size == 2) {
                val formatType = typeArgs[0]
                val dataType = typeArgs[1]
                if (checkCodecAbilityImplementation(abilityName, listOf(formatType, dataType), dataType, loc)) {
                    return true
                }
            } else if (effectiveHash == WellKnownHashConstants.ABILITY_DECODE && typeArgs.size == 3) {
                val formatType = typeArgs[0]
                val dataType = typeArgs[1]
                val inType = typeArgs[2]
                if (checkCodecAbilityImplementation(abilityName, listOf(formatType, dataType, inType), dataType, loc)) {
                    return true
                }
            }
        }

        // One lookup, not a second copy of it. This was an inline duplicate of
        // `abilityImpls` that had drifted: it consulted the hash index and then fell
        // back to the NAME with no check that the impls it got back were impls of
        // THIS ability. That is the path a cross-module same-name collision took —
        // `show_b`'s impl for `B` discharged a demand for `show_a::Show`, because the
        // fix applied to `abilityImpls` never ran here.
        if (!byImpl) return false
        return hasWrittenImpl(abilityName, typeArgs, effectiveHash)
    }

    /**
     * `Arbitrary` for a record or variant that derives it and has no impl visible here: generated for this use, in this
     * module ([UseSiteArbitrary]). A visible impl — the declaring module's derived one, or one an author wrote — is used
     * as it is; none is made beside it.
     */
    private fun registerUseSiteArbitrary(abilityName: String, abilityHash: Hash?, type: MezzeType) {
        if (!WellKnownHashConstants.isArbitrary(abilityHash)) return
        val subject = UseSiteArbitrary.subject(type, registry) ?: return
        if (!generatedCodecImpls.containsKey(subject.key)) {
            if (hasWrittenImpl(abilityName, listOf(type), abilityHash)) return
            generatedCodecImpls[subject.key] = GeneratedCodecImpl(
                abilityName = abilityName,
                targetTypes = listOf(subject.shape),
                contentHash = subject.key,
                decl = subject.decl,
            )
        }
        // A declared type's instance is over its parameters and asks `Arbitrary` of each (`with Arbitrary 'a`): what
        // this use applies it to needs its own instance too — `Pair Shape` the one for `Shape`. The generic body names
        // no `Shape` for that need to arise from.
        if (subject.decl == null) return
        for (arg in (type as? MezzeType.RecordType)?.typeArgs ?: appliedArgsOf(type)) {
            if (arg.isGround) checkAbilityImplementation(abilityName, listOf(arg), abilityHash)
        }
    }

    /** Whether an impl written for [typeArgs] — by an author, or derived in its type's module — is visible here. */
    private fun hasWrittenImpl(abilityName: String, typeArgs: List<MezzeType>, effectiveHash: Hash?): Boolean {
        val impls = abilityImpls(abilityName, effectiveHash)

        val unwrappedTypeArgs = typeArgs

        val hasImpl = impls.any { implInfo ->
            val annotations = implInfo.targetTypeAnnotations ?: return@any false

            if (annotations.size != unwrappedTypeArgs.size) return@any false

            val typeVarBindings = mutableMapOf<String, MezzeType>()

            // IDENTITY first, because the annotation path cannot answer this one.
            // It matches the impl's SOURCE SPELLING against `registry.typeDeclarations`
            // — the CONSUMER's — and a `use … as` alias lives only in the module that
            // WROTE the impl. So `impl Describe for Widget` looked up "Widget" in a
            // registry that only knows "Thing", found nothing, and fell to comparing
            // display names: "Thing" != "Widget".
            //
            //     "Thing does not implement 'Describe'.
            //      Available impls: impl Describe for Widget"
            //
            // naming the very impl it refused. `targetTypeHashes` was resolved at
            // REGISTRATION, in the module where that spelling means something, so it
            // travels. One declaration, one content hash, any number of local names.
            val identityMatches = run {
                val hashes = implInfo.targetTypeHashes
                if (hashes.size != unwrappedTypeArgs.size || hashes.any { it == null }) return@run false
                // BARE nominals only. A declaration hash names the DECLARATION,
                // not the application: `Wrap 'a` and `Wrap Color` are both the
                // `Wrap` declaration, so matching on it alone let an impl for
                // `Wrap 'a with Ord 'a` serve `Wrap Color` with no `Ord Color`
                // anywhere — OrdDerivationSoundness and DerivedEqRequiresFieldEq
                // stopped rejecting. Anything applied to arguments, on either
                // side, is left to the annotation matcher, which compares them.
                if (annotations.any { it !is ParsedNamedType }) return@run false
                if (unwrappedTypeArgs.any { appliedArgsOf(it).isNotEmpty() }) return@run false
                val wanted = unwrappedTypeArgs.map { declaredHashOf(it) }
                wanted.none { it == null } && wanted == hashes
            }

            // B-13: the impl's TARGET is a type the impl's OWN module declares, but
            // the consumer may not have imported it. `registry.typeDeclarations` is
            // the consumer's, so a target like `StatusBody` is absent and the
            // annotation cannot resolve — an anonymous `{ status, body }` then fails
            // to match `impl IntoResponse for StatusBody` purely for lack of an
            // import. Records are transparent: a bare record and a transparent record
            // alias are the same shape, so the match must not hinge on whether the
            // alias name is in scope. Resolve any unresolved target name GLOBALLY (it
            // is declared SOMEWHERE — in the impl's module) and hand that augmented
            // map to the matcher. `typeMatchesDeclaration` already keeps the
            // distinction: a record decl matches a record by its fields (structural),
            // while a newtype/variant decl matches only by hash/name (nominal), so a
            // bare record still never satisfies a nominal target.
            val matchDecls = run {
                // A target the impl's module resolved is THAT declaration, whatever its name means here:
                // this module may declare a type of the same name.
                val own = annotations.withIndex().mapNotNull { (i, a) ->
                    val name = (a as? ParsedNamedType)?.name ?: (a as? com.mezze.language.parsedast.ParsedTypeApp)?.constructor ?: return@mapNotNull null
                    val h = implInfo.targetTypeHashes.getOrNull(i - (annotations.size - implInfo.targetTypeHashes.size)) ?: return@mapNotNull null
                    registry.lookupType(name, h)?.let { name to it }
                }.toMap()
                val unresolved = annotations
                    .filterIsInstance<ParsedNamedType>()
                    .map { it.name }
                    .filter { it !in registry.typeDeclarations && it !in own }
                    .distinct()
                if (unresolved.isEmpty() && own.isEmpty()) {
                    registry.typeDeclarations
                } else {
                    val augmented = registry.typeDeclarations.toMutableMap()
                    for (name in unresolved) {
                        ModuleResolver.lookupTypeDeclaration(name)?.let { augmented[name] = it }
                    }
                    augmented.putAll(own)
                    augmented
                }
            }

            val matches = identityMatches || unwrappedTypeArgs.zip(annotations).all { (actualType, annotation) ->
                TypeAnnotationMatcher.typeMatchesAnnotation(actualType, annotation, matchDecls, implInfo.typeVars, typeVarBindings)
            }

            if (!matches) return@any false

            if (typeVarBindings.isNotEmpty() && implInfo.operationConstraints.isNotEmpty()) {
                implInfo.operationConstraints.all { constraint ->
                    val resolvedTypeArgs = constraint.typeArgs.map { typeArg ->
                        when (typeArg) {
                            is ParsedNamedType -> {
                                val bound = typeVarBindings[typeArg.name]
                                if (bound != null) bound
                                else typeAnnotationToMezzeType(typeArg)
                            }
                            else -> typeAnnotationToMezzeType(typeArg)
                        }
                    }
                    // #86 sub-gap 2: when the with-clause has fewer args than the
                    // constrained ability's arity (e.g. `with Decode JsonC 'a`
                    // supplies 2 of Decode's 3 typeParams — 'config/'a but not
                    // 'in), the missing tail-slots correspond positionally to the
                    // OUTER impl's own receiver-type ('in). For an outer impl
                    // `FromJson 'a for Json`, the outer targets end with `Json`
                    // — that's the same `'in` the op body's `it` binds. Pad
                    // resolvedTypeArgs with the outer impl's trailing target
                    // types so the recursive check gets a full class-arg tuple.
                    // Without this, `Decode JsonC 'a` recursed with only
                    // [JsonC, Point] (2 args) and missed the codec-derive path
                    // which requires size 3 [config, data, in] — auto-derived
                    // decode was never triggered by `Type.from_json`.
                    val depAbility = registry.lookupAbility(constraint.abilityName)
                    val depArity = depAbility?.typeParams?.size ?: resolvedTypeArgs.size
                    val paddedTypeArgs = if (resolvedTypeArgs.size < depArity && annotations.size >= depArity - resolvedTypeArgs.size) {
                        val padCount = depArity - resolvedTypeArgs.size
                        val trailing = annotations.takeLast(padCount).map { ann ->
                            when (ann) {
                                is ParsedNamedType -> {
                                    val bound = typeVarBindings[ann.name]
                                    bound ?: typeAnnotationToMezzeType(ann)
                                }
                                else -> typeAnnotationToMezzeType(ann)
                            }
                        }
                        resolvedTypeArgs + trailing
                    } else {
                        resolvedTypeArgs
                    }
                    // A PARSED constraint: it carries a name and nothing else, so the
                    // registry is the only thing that can turn it into an identity.
                    checkAbilityImplementation(constraint.abilityName, paddedTypeArgs, registry.resolveAbilityHash(constraint.abilityName))
                }
            } else {
                true
            }
        }

        return hasImpl
    }

    private fun isCodecAbility(abilityName: String, abilityHash: Hash? = null): Boolean =
        WellKnownHashConstants.isCodecAbility(abilityHash ?: registry.resolveAbilityHash(abilityName))

    /**
     * Register an auto-derived codec impl. [allTypes] is the full positional
     * type tuple of the ability at the constraint site (Encode → [config,
     * data], Decode → [config, data, in]); [dataType] is the value shape the
     * emitter walks when it synthesizes the impl body.
     *
     * DP-10 (docs/codec/redesign-2026-09.md §Design principles): a missing
     * Tier-2 capability for the target format is a **compile-time error at
     * the offending field path**, never a runtime "field 'encode_variant'
     * not found". Before registering, walk the value shape and verify every
     * Tier-2 impl the emit would call is available for this config. If any
     * are missing, THROW with the path — the ability system's usual
     * "no impl" error surfaces the encode/decode site rather than a
     * cryptic runtime crash inside the auto-derived body.
     */
    private fun checkCodecAbilityImplementation(
        abilityName: String,
        allTypes: List<MezzeType>,
        dataType: MezzeType,
        loc: com.mezze.language.parsedast.Loc? = null,
    ): Boolean {
        if (!codecGenerator.isSerializable(dataType)) {
            return false
        }

        if (allTypes.any { containsVarType(it) }) {
            return false
        }

        val effectiveHash = registry.resolveAbilityHash(abilityName)
        val isEncode = effectiveHash == WellKnownHashConstants.ABILITY_ENCODE
        val isDecode = effectiveHash == WellKnownHashConstants.ABILITY_DECODE
        if (isEncode || isDecode) {
            val configType = allTypes[0]
            val missing = walkTier2Capabilities(dataType, configType, isEncode, path = emptyList())
            if (missing != null) {
                throw com.mezze.language.typechecker.TypeCheckError(
                    message = "Cannot auto-derive ${if (isEncode) "Encode" else "Decode"} " +
                        "${typeHeadName(configType)} for ${typeHeadName(dataType)}: " +
                        "format lacks ${missing.abilityName} " +
                        (if (missing.path.isEmpty()) "(at root)"
                         else "at field path .${missing.path.joinToString(".")}"),
                    loc = loc,
                    errorType = com.mezze.language.typechecker.ErrorType.ABILITY_ERROR,
                    code = com.mezze.language.parsedast.diagnostics.ErrorCode.V0408_NO_IMPLEMENTATION,
                )
            }
        }

        val hashBuilder = MezzeHashBuilder()
        hashBuilder.append("codec_impl")
        hashBuilder.append(abilityName)
        // #317: canonical MezzeTypeHasher, not lossy mezzeTypeToString (see the
        // single-param codec site above for why the field-name-only string collides).
        for (t in allTypes) com.mezze.language.ast.hashing.appendType(hashBuilder, t)
        val implKey = Hash(hashBuilder.build().toFullHexString())

        if (generatedCodecImpls.containsKey(implKey)) {
            return true
        }

        generatedCodecImpls[implKey] = GeneratedCodecImpl(
            abilityName = abilityName,
            targetTypes = allTypes,
            contentHash = implKey
        )
        return true
    }

    /**
     * Derived `Eq` for an ANONYMOUS record shape. Declared records / variants get
     * their derived instance generated once, in their declaring module
     * (ContextBuilder.deriveAbilityImpls); an anonymous `{ p: P }` has no declaring
     * module, so — like a codec impl — the module that compares it synthesizes the
     * instance (TypedModuleEmitter → DerivedImplGenerator). Only shapes holding a
     * DECLARED-impl leaf (a newtype somewhere inside) need one: for an all-structural
     * shape the runtime's structural equality is already the derived instance, and
     * generating an impl per record literal would only slow that path down.
     */
    /**
     * The impl for a shape over variables its function's annotation writes, each with the ability declared for it
     * (`with Eq 'a`): generated over those variables, as a declared type's over its parameters. True when one is recorded.
     */
    fun registerShapeOverVariables(abilityHash: Hash?, type: MezzeType): Boolean =
        registerDerivedShapeImpl(abilityHash, type, overVariables = true)

    /** True when the shape has its generated impl: recorded now, or already — two functions may compare one shape. */
    private fun registerDerivedShapeImpl(abilityHash: Hash?, type: MezzeType, overVariables: Boolean = false): Boolean {
        val hash = WellKnownHashConstants.isHash(abilityHash)
        if (!hash && !WellKnownHashConstants.isEq(abilityHash)) return false
        val anonymous = when (type) {
            is MezzeType.RecordType -> type.identity is TypeIdentity.Anonymous && !type.isOpen
            is MezzeType.VariantType -> type.identity is TypeIdentity.Anonymous && type.rowVar == null && type.constructors.isNotEmpty() &&
                !com.mezze.language.typechecker.abilities.BuiltInAbilities.isBoolVariant(type)
            else -> false
        }
        if (!anonymous || (!overVariables && (containsVarType(type) || !hasDeclaredImplLeaf(type)))) return false
        val hashBuilder = MezzeHashBuilder()
        hashBuilder.append(if (hash) "derived_hash_shape" else "derived_eq_shape")
        com.mezze.language.ast.hashing.appendType(hashBuilder, type)
        val implKey = Hash(hashBuilder.build().toFullHexString())
        if (generatedCodecImpls.containsKey(implKey)) return true
        generatedCodecImpls[implKey] = GeneratedCodecImpl(
            abilityName = if (hash) "Hash" else "Eq",
            targetTypes = listOf(type),
            contentHash = implKey,
        )
        return true
    }

    /** Does [type] contain, at any depth, a component whose `Eq` is a DECLARED
     *  impl rather than structural — i.e. a newtype? Declared records / variants
     *  are opened through the registry; a recursive type is cut at its back-edge. */
    fun hasDeclaredImplLeaf(type: MezzeType, seen: MutableSet<String> = mutableSetOf()): Boolean {
        if (type is MezzeType.NewtypeType) return true
        if (type is MezzeType.TypeApplication) {
            val decl = registry.declOfWide(type.constructor, type.identity)
            if (decl?.definition is ParsedNewtypeDef) return true
            if (!seen.add(type.constructor)) return false
            val expanded = expandTypeApplicationToRecord(type, registry) ?: expandTypeApplicationToVariant(type, registry)
            if (expanded != null) return hasDeclaredImplLeaf(expanded, seen)
        }
        return type.anyChild { hasDeclaredImplLeaf(it, seen) }
    }

    /** Missing-Tier-2 report used by [walkTier2Capabilities]. */
    private data class MissingTier2(val abilityName: String, val path: List<String>)

    /**
     * Walk the value shape and, for each shape that requires a Tier-2 impl
     * from the format, verify the impl exists. Returns the first missing
     * requirement (with field path) or null if every shape is covered.
     *
     * Mirrors [CodecGenerator]'s emit walk so the check is exactly what
     * gets called at runtime — no false positives (asking for an impl the
     * emitter wouldn't call) or false negatives (letting emit reach an
     * unregistered `.encode_*` method).
     */
    private fun walkTier2Capabilities(
        dataType: MezzeType,
        configType: MezzeType,
        isEncode: Boolean,
        path: List<String>,
    ): MissingTier2? {
        val prefix = if (isEncode) "Encode" else "Decode"

        fun require(abilityName: String): MissingTier2? {
            // Tier-2 codec abilities (EncodeScalar, EncodeRecord, …) are stdlib
            // (std::codec::core). Resolve them by IDENTITY, not by the name in the
            // consumer's scope: a project using `x.to_js {}` need not import
            // std::codec::core, so resolveAbilityHash(name) can be null — and a
            // null hash drops abilityImpls' by-hash channel, so a dependency
            // package's `impl EncodeScalar for JsC` (tagged by that very hash) is
            // never found and the derivation wrongly reports "format lacks
            // EncodeScalar" (B-10). The identity is available whether or not the
            // name is in scope.
            val hash = com.mezze.language.typechecker.StdlibIdentities.ability(abilityName)
                ?: registry.resolveAbilityHash(abilityName)
            val impls = abilityImpls(abilityName, hash)
            val hit = impls.any { impl ->
                val ann = impl.targetTypeAnnotations?.firstOrNull() ?: return@any false
                val bindings = mutableMapOf<String, MezzeType>()
                TypeAnnotationMatcher.typeMatchesAnnotation(configType, ann, registry.typeDeclarations, impl.typeVars, bindings)
            }
            return if (hit) null else MissingTier2(abilityName, path)
        }

        // The top-level shape → Tier-2 family decision is the ONE place that
        // must agree with CodecGenerator's emit; it lives in Tier2Classifier
        // (see Tier2Shape.kt). A null family is a type with no Tier-2 call at
        // this level — VarType / FunctionType / EffectRow / a non-Nat newtype
        // (not auto-derivable; the missing user impl surfaces as a normal
        // unresolved-ability error) / a user Declared app expanded elsewhere.
        val shape = com.mezze.language.typechecker.codec.Tier2Classifier.of(dataType)
            ?: return null

        return when (shape) {
            Tier2Shape.SCALAR -> require("${prefix}Scalar")

            Tier2Shape.OPTION -> require("${prefix}Option") ?: run {
                // Inner element: structural `| Some { val }, None |` reads it off
                // the Some payload; the `Option 'a` type-application off its arg.
                val inner = when (dataType) {
                    is MezzeType.VariantType -> dataType.typeArgs.firstOrNull()
                        ?: (dataType.constructors[BuiltinTypes.SOME] as? MezzeType.RecordType)
                            ?.fields?.get(BuiltinTypes.VAL_FIELD)
                    is MezzeType.TypeApplication -> dataType.args.firstOrNull()
                    else -> null
                } ?: return@run null
                walkTier2Capabilities(inner, configType, isEncode, path + "?")
            }

            Tier2Shape.RECORD -> require("${prefix}Record") ?: run {
                val rec = dataType as? MezzeType.RecordType ?: return@run null
                for ((fieldName, fieldType) in rec.fields) {
                    val nested = walkTier2Capabilities(fieldType, configType, isEncode, path + fieldName)
                    if (nested != null) return nested
                }
                null
            }

            Tier2Shape.VARIANT -> require("${prefix}Variant") ?: run {
                val v = dataType as? MezzeType.VariantType ?: return@run null
                for ((ctorName, payload) in v.constructors) {
                    if (payload != null) {
                        val nested = walkTier2Capabilities(payload, configType, isEncode, path + ctorName)
                        if (nested != null) return nested
                    }
                }
                null
            }

            Tier2Shape.SEQUENCE -> require("${prefix}Sequence") ?: run {
                val app = dataType as? MezzeType.TypeApplication ?: return@run null
                // Set/SortedSet use the `{}` path label; List/Seq use `[]`.
                val label = if (app.constructor == BuiltinTypes.SET ||
                    app.constructor == BuiltinTypes.SORTED_SET) "{}" else "[]"
                app.args.firstOrNull()?.let {
                    walkTier2Capabilities(it, configType, isEncode, path + label)
                }
            }

            Tier2Shape.MAPPING -> require("${prefix}Mapping") ?: run {
                val app = dataType as? MezzeType.TypeApplication ?: return@run null
                val k = app.args.getOrNull(0)?.let {
                    walkTier2Capabilities(it, configType, isEncode, path + "key")
                }
                if (k != null) return k
                app.args.getOrNull(1)?.let {
                    walkTier2Capabilities(it, configType, isEncode, path + "value")
                }
            }
        }
    }

    /** Structural derivability ONLY — never consults a declared impl for [type]
     *  itself (fields/constructors recurse through [canDeriveOrHasImpl]). Internal so
     *  ImplValidator can reject a hand-written impl on a type the compiler already
     *  derives the ability for (coherence: one instance per type). */
    fun canDeriveAbility(
        abilityName: String,
        type: MezzeType,
        abilityHash: Hash? = null,
        seen: MutableSet<Any> = mutableSetOf(),
    ): Boolean = com.mezze.language.typechecker.derive.canDeriveAbilityStructurally(
        abilityName, type, abilityHash, registry, seen,
    ) { name, componentType, hash, seenSoFar -> canDeriveOrHasImpl(name, componentType, hash, seenSoFar) }

    private fun canDeriveOrHasImpl(
        abilityName: String,
        type: MezzeType,
        abilityHash: Hash? = null,
        seen: MutableSet<Any> = mutableSetOf(),
    ): Boolean {
        // The ANCESTORS of this type, before the attempt below adds its own visits.
        val onPath = HashSet(seen)
        if (canDeriveAbility(abilityName, type, abilityHash, seen)) return true
        // The retry WITHOUT the hash is load-bearing and must stay until the demand
        // side is fixed. Making the hash answer final was tried and reverted: it
        // broke `Default.default` at Int and at Bool (StaticAbilityOpTest), because
        // the hash a demand arrives with is not always the one its ability is
        // registered under, and the by-name retry is what currently repairs that.
        // The hash is only trustworthy once `DeclarationRegistry` stops keying
        // abilities by name — see AbilityIdentityCrossModuleTest.
        // The fallback continues the SAME path. Restarting it with an empty set forgot
        // which types were already being derived: a recursive variant whose payload
        // holds a component with no instance (`Node { left: Tree, age: Age }`) failed,
        // fell back, re-entered `Tree` as if new, reached the same payload, and
        // recursed until the stack overflowed — T0214 on plain
        // `Node { left = Leaf, age = Age.(3), right = Leaf }`.
        //
        // The ancestors only — not what the failed attempt added. `seen` is a visit
        // set that is never unwound, so after trying `Age` it contains `Age`, and
        // handing THAT to the fallback answered "already on the path, so derivable"
        // for the very type that just failed.
        if (abilityHash != null && checkAbilityImplementation(abilityName, listOf(type), abilityHash, seen = HashSet(onPath))) return true
        return checkAbilityImplementation(abilityName, listOf(type), seen = HashSet(onPath))
    }

    /** The type arguments a nominal type was applied to, empty when none. */
    private fun appliedArgsOf(type: MezzeType): List<MezzeType> = when (type) {
        is MezzeType.TypeApplication -> type.args
        is MezzeType.VariantType -> type.typeArgs
        else -> emptyList()
    }

    /** A type's declaration hash, for the nominal shapes that carry one. */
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
}
