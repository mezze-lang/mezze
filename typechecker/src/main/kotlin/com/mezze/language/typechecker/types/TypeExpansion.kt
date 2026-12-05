package com.mezze.language.typechecker.types

import com.mezze.language.ast.*
import com.mezze.language.ast.solving.Substitution
import com.mezze.language.ast.solving.occursCheck
import com.mezze.language.parsedast.diagnostics.ErrorCode
import com.mezze.language.typechecker.WellKnownHashConstants
import com.mezze.language.typechecker.abilities.BuiltInAbilities
import com.mezze.language.typechecker.context.DeclarationRegistry
import com.mezze.language.typechecker.debug.DebugLogger
import com.mezze.language.typechecker.debug.DebugLogger.Category
import com.mezze.language.typechecker.util.StringDistance
import com.mezze.language.typechecker.util.TypeAnnotationConverter
import com.mezze.language.parsedast.*
import com.mezze.language.typedast.*
import com.mezze.language.typechecker.ModuleResolver
import com.mezze.language.typechecker.context.ContextBuilder

// Shared ContextBuilder for the type-application expand functions in this file. These
// call only convertParsedTypeAnnotation, which resets typeVarCache/sharedRowVar
// on each call and never touches the build()-populated decl maps (all empty
// here), so a single instance is safe to reuse and avoids allocating a fresh
// ContextBuilder on every expansion. Thread-local because ContextBuilder is not
// thread-safe and unification runs concurrently.
private val expandContextBuilder = ThreadLocal.withInitial { ContextBuilder() }

/**
 * THE type-parameter substitution (task F). There were two: this one, and a copy
 * in `ImplValidator` that differed in both directions — the copy rebuilt a
 * `TypeApplication` through [WellKnownTypeApp.of] so a well-known constructor
 * regains its identity hash when it has none, while this one tolerated the `'`
 * prefix on either side of the lookup. Each was right about the thing the other
 * missed, so the merged version does both and the copy is gone.
 *
 * PRECONDITION: every variable in [type] that shares a name with a key of
 * [subst] must BE that parameter. Replacement is by NAME, so two distinct
 * variables spelled the same are both rewritten.
 *
 * It holds for the callers that remain, and it holds for a REASON rather than by
 * luck: each keys on the DECLARED PARAMETER NAMES of an ability or type
 * declaration and applies them to a freshly converted annotation, where one
 * written name is one variable.
 *
 * It did NOT hold everywhere. A probe over both suites found the violation live
 * at `TypedAstBuilder.buildFunctionCall`, on `out` (the `having 'out` associated
 * type), with two distinct variables sharing the name while `out` was in the
 * substitution — the map there was harvested from SOLVED types, where a shared
 * spelling means nothing. That caller now keys on identity via
 * [substituteTypeVars], which is what any caller holding the variables should
 * do. Reach for this one only when a declaration's parameter names really are
 * the only handle you have.
 */
/**
 * The same substitution keyed by variable IDENTITY.
 *
 * [substituteTypeParamsByName] exists for callers whose keys are DECLARED
 * PARAMETER NAMES — an ability's `'a`, read off its declaration and applied to a
 * freshly converted annotation, where one written name is one variable and the
 * name is the only handle there is. Use this one wherever the caller HAS the
 * variables, because a name is not one: two distinct variables spelled alike are
 * both rewritten by the name-keyed version, and that is reachable. Measured at
 * `TypedAstBuilder.buildFunctionCall`, twice, both on `out`.
 */
internal fun substituteTypeVars(type: MezzeType, subst: Map<TypeVar, MezzeType>): MezzeType =
    if (subst.isEmpty()) type else substituteTypeVars(type, subst, com.mezze.language.ast.SharedWalk())

/**
 * Each part substituted once, however often the type holds it, and a part no
 * substitution reaches kept as the same object: a type built as a graph stays
 * one (see [com.mezze.language.ast.SharedWalk]).
 */
private fun substituteTypeVars(type: MezzeType, subst: Map<TypeVar, MezzeType>, walk: com.mezze.language.ast.SharedWalk<MezzeType>): MezzeType {
    if (type is MezzeType.VarType) return subst[type.variable] ?: type
    walk.get(type)?.let { return it }
    return walk.put(type, substituteTypeVarsOnce(type, subst, walk))
}

private fun substituteTypeVarsOnce(type: MezzeType, subst: Map<TypeVar, MezzeType>, walk: com.mezze.language.ast.SharedWalk<MezzeType>): MezzeType {
    // Same reason as the name-keyed version: rebuilding a well-known application
    // through transformChildren would lose an identity hash it should regain.
    if (type is MezzeType.TypeApplication) {
        return com.mezze.language.typechecker.util.WellKnownTypeApp.of(
            type.constructor,
            type.args.map { substituteTypeVars(it, subst, walk) },
            (type.identity as? TypeIdentity.Declared)?.hash,
        )
    }
    var changed = false
    val out = type.transformChildren { c -> substituteTypeVars(c, subst, walk).also { if (it !== c) changed = true } }
    return if (changed) out else type
}

internal fun substituteTypeParamsByName(type: MezzeType, subst: Map<String, MezzeType>): MezzeType =
    substituteTypeParamsByName(type, subst, com.mezze.language.ast.SharedWalk())

private fun substituteTypeParamsByName(type: MezzeType, subst: Map<String, MezzeType>, walk: com.mezze.language.ast.SharedWalk<MezzeType>): MezzeType {
    if (type !is MezzeType.VarType) walk.get(type)?.let { return it }
    return substituteTypeParamsByNameOnce(type, subst, walk).also { if (type !is MezzeType.VarType) walk.put(type, it) }
}

private fun substituteTypeParamsByNameOnce(type: MezzeType, subst: Map<String, MezzeType>, walk: com.mezze.language.ast.SharedWalk<MezzeType>): MezzeType {
    // Only a type var is replaced (by name, tolerating the `'` prefix either
    // way); every other node just recurses via transformChildren, which
    // rebuilds it with copy() and so preserves typeName/typeHash/rowVar/effects.
    if (type is MezzeType.VarType) {
        val name = type.variable.name
        return subst[name] ?: subst["'$name"] ?: subst[name.removePrefix("'")] ?: type
    }
    // TypeApplication keeps its own case so a well-known constructor that arrived
    // WITHOUT an identity hash regains one — transformChildren would rebuild it
    // hashless, and a hashless application is the shape dispatch cannot key on.
    // An application that already carries a Declared hash keeps it: `of` only
    // fills in what is absent.
    if (type is MezzeType.TypeApplication) {
        return com.mezze.language.typechecker.util.WellKnownTypeApp.of(
            type.constructor,
            type.args.map { substituteTypeParamsByName(it, subst, walk) },
            (type.identity as? TypeIdentity.Declared)?.hash,
        )
    }
    return type.transformChildren { substituteTypeParamsByName(it, subst, walk) }
}

internal fun expandTypeApplicationToRecord(typeApp: MezzeType.TypeApplication, registry: DeclarationRegistry): MezzeType.RecordType? {
    // Registry lookup first (import-scoped + transitive-by-hash); fall back to the
    // module cache when a Declared TypeApplication references a type from a module
    // that wasn't directly imported by the current file. Without this fallback, an
    // annotation whose alias-inline leaves a nested `TypeApplication(SharedConfig)`
    // fails to unify against a fully-expanded RecordType(SharedConfig, …) reached
    // through a same-hash imported alias (e.g. `let c: JsonC = json_default`) —
    // `expandTypeApplication` returns NotFound and the RecordType-vs-TypeApp arm
    // reports "SharedConfig is not compatible with SharedConfig". Mirrors the
    // ModuleResolver fallback already used by expandTypeApplicationToVariant.
    val typeDecl = declarationFor(typeApp, registry)
        ?: return null

    val recordDef = typeDecl.definition as? ParsedRecordDef ?: return null

    val typeParamSubst = typeDecl.typeParams.zip(typeApp.args).associate { (paramName, argType) ->
        paramName to argType
    }

    val contextBuilder = expandContextBuilder.get()

    val fields = recordDef.fields.associate { field ->
        val convertedType = contextBuilder.convertParsedTypeAnnotation(field.type)
        val substitutedType = substituteTypeParamsByName(convertedType, typeParamSubst)
        field.name to substitutedType
    }

    return MezzeType.RecordType(
        fields = fields,
        // #260: expanding an OPEN record alias (`type Foo = { a, ... }`) at a use
        // site must produce a USER-open row (like the inline annotation path), so
        // solveHasField (ConstraintSolver.kt:1029) rejects reading an unlisted field
        // (`f.zzz`) instead of inventing it. A plain fresh row read as solver-inferred.
        rowVar = if (recordDef.isOpen) RowVar.userOpen() else null
    )
}

/**
 * The declaration a [MezzeType.TypeApplication] names, resolved by its IDENTITY.
 *
 * This file's registry answers first. `ModuleResolver`'s module cache is the wider
 * net for a type the registry never loaded — a nested application reached through
 * an alias-inline of an imported type, e.g. `JsonC` inlining to a record with a
 * `TypeApplication(SharedConfig)` field where `SharedConfig` was never imported
 * directly.
 *
 * That wider lookup is BY NAME, and for an application carrying a Declared identity
 * it has to agree with it. Letting it answer regardless substitutes a different
 * type that merely shares the name: a module declaring `type Option = | Yes, No |`
 * expanded the stdlib's `Option Int` with ITS constructors, the two unified, the
 * program type-checked, and the match died at runtime with "no variant tag matched
 * — typechecker exhaustiveness guarantee violated".
 *
 * Null means no declaration THIS application could be; each caller turns that into
 * its own not-found result, which unification reports as incompatible types.
 */
private fun declarationFor(
    typeApp: MezzeType.TypeApplication,
    registry: DeclarationRegistry,
): ParsedTypeDecl? {
    val declaredHash = (typeApp.identity as? TypeIdentity.Declared)?.hash
    return registry.lookupType(typeApp.constructor, declaredHash)
        ?: ModuleResolver.lookupTypeDeclaration(typeApp.constructor)?.takeIf { d ->
            // With no identity to agree with, a name two declarations here share names neither.
            if (declaredHash == null) registry.ambiguousType(typeApp.constructor) == null else d.identity == declaredHash
        }
}

/**
 * `Option`/`Result` as variant shapes when the registry cannot supply them.
 *
 * Both are DECLARED in the stdlib, so every caller with a real registry keeps
 * using the declaration and nothing changes for them. A caller without one —
 * `unify(a, b)` at its default `DeclarationRegistry.EMPTY` — used to get null and
 * report `Option 'a is not compatible with Option 'b` for two spellings of one
 * type. Their constructors are reserved and not in doubt; this is the same
 * answer `List` already gets one line below.
 */
private fun builtinVariantShape(typeApp: MezzeType.TypeApplication): MezzeType.VariantType? = when (typeApp.constructor) {
    BuiltinTypes.OPTION -> typeApp.args.singleOrNull()?.let { BuiltinTypes.optionVariantShape(it) }
    BuiltinTypes.RESULT ->
        if (typeApp.args.size == 2) BuiltinTypes.resultVariantShape(typeApp.args[0], typeApp.args[1]) else null
    else -> null
}

internal fun expandTypeApplicationToVariant(typeApp: MezzeType.TypeApplication, registry: DeclarationRegistry): MezzeType.VariantType? {
    // `List` has no `ParsedTypeDecl` — it is a compiler builtin with a dedicated
    // `MezzeType.ListType` — so there was nothing to expand it against, and
    // `let f: { l: List Int } -> Int` with `match l is Nil -> …` failed as "Cannot
    // resolve type 'List' to check for constructor 'Nil'" while the same program in
    // `Option`/`Result` worked. Its constructors are not in doubt: `Cons`/`Nil` are
    // RESERVED to `List` (BuiltinTypes.reservedConstructorOwner), and matching them
    // already works at runtime.
    //
    // Synthesised HERE rather than registered as a declaration on purpose. A decl
    // would give `List 'a` a Declared identity, `canDeriveAbility("Eq", …)` would
    // answer true, and the coherence rule would reject `std/collections/list.mz`'s
    // hand-written `Eq`/`Hash` — which are load-bearing, because a List is NATIVE at
    // runtime rather than an actual Cons/Nil chain. This gives the type checker the
    // constructors without telling the derive machinery anything new. Deleting it is
    // part of making a container's derived Eq element-aware (#34/T1.4).
    BuiltinTypes.listElementType(typeApp)?.let { return BuiltinTypes.listVariantShape(it) }

    // Bool, answered here for the same reason as List directly above. It DOES have
    // a declaration — `ContextBuilder` injects one so `True` and `False` resolve as
    // constructors — but expanding through it would stamp the result with that
    // declaration's content hash, i.e. a DECLARED identity, and put a second Bool
    // back into circulation for unification to bridge by name. There is one Bool,
    // and this is it.
    if (typeApp.constructor == PrimitiveTypes.BOOL && typeApp.args.isEmpty()) {
        return PrimitiveTypes.BOOL_TYPE
    }

    val typeDecl = declarationFor(typeApp, registry)
        ?: return builtinVariantShape(typeApp)

    val variantDef = when (val def = typeDecl.definition) {
        is ParsedVariantDef -> def
        is ParsedNewtypeDef -> {
            val payloadType = if (def.wrappedType is ParsedRecordType) {
                def.wrappedType
            } else {
                val synLoc = Loc("<expand>", 0, 0, 0, 0)
                ParsedRecordType(
                    entries = listOf(ParsedRecordTypeEntry("val", def.wrappedType, synLoc)),
                    loc = synLoc
                )
            }
            val synLoc = Loc("<expand>", 0, 0, 0, 0)
            ParsedVariantDef(listOf(ParsedVariantCtorDef(def.constructor, payloadType, loc = synLoc)), loc = synLoc)
        }
        else -> return null
    }

    DebugLogger.debugSection(Category.Unification, "expandTypeApplication") {
        listOf(
            "Expanding ${typeApp.constructor}",
            "Variant has ${variantDef.constructors.size} constructors: ${variantDef.constructors.map { it.name }}"
        )
    }

    val typeParamSubst = typeDecl.typeParams.zip(typeApp.args).associate { (paramName, argType) ->
        paramName to argType
    }

    // Convert the constructor payload annotations with a config that resolves
    // declared-type hashes from the registry — so a recursive self-reference (the
    // inner `Tree` in `Node { l: Tree 'a }`) carries real nominal identity
    // (Declared), never Named. The shared expandContextBuilder has an empty decl
    // map and would leave the inner reference hashless.
    val expandConfig = TypeAnnotationConverter.ConversionConfig(
        resolveTypeHash = { name -> registry.lookupType(name)?.let { d -> d.identity } },
    )
    val constructors = variantDef.constructors.associate { constructor ->
        val dataType = constructor.dataType?.let { annotation ->
            val convertedType = TypeAnnotationConverter.convertWith(annotation, expandConfig)
            substituteTypeParamsByName(convertedType, typeParamSubst)
        }
        constructor.name to dataType
    }

    DebugLogger.debugSection(Category.Unification, "expandTypeApplicationToVariant") {
        listOf(
            "Expanding ${typeApp.constructor}",
            "VariantDef has ${variantDef.constructors.size} constructors: ${variantDef.constructors.map { it.name }}",
            "Built ${constructors.size} constructors: ${constructors.keys}"
        )
    }

    return MezzeType.VariantType(
        constructors = constructors,
        // A declared `...` is user-specified; see VariantSolver's note.
        rowVar = if (variantDef.isOpen) RowVar.userOpen() else null,
        typeArgs = typeApp.args,   // #194: carry the application's args so the printer can render `Tree Int`
        identity = TypeIdentity.declared(
            typeDecl.name,
            typeDecl.identity
        )
    )
}

sealed class TypeExpansionResult {
    data class Record(val recordType: MezzeType.RecordType) : TypeExpansionResult()

    data class Variant(val variantType: MezzeType.VariantType) : TypeExpansionResult()

    data class Newtype(
        val variantType: MezzeType.VariantType,
        val constructorName: String,
        val payloadType: MezzeType?
    ) : TypeExpansionResult()

    object NotFound : TypeExpansionResult()
}

internal fun expandTypeApplication(
    typeApp: MezzeType.TypeApplication,
    registry: DeclarationRegistry
): TypeExpansionResult {
    // Fall back to the module cache when the current file's registry doesn't
    // carry this type — a nested TypeApplication reached through an alias-inline
    // of an imported type (e.g. `JsonC` inlining to a record with a
    // `TypeApplication(SharedConfig)` field, where `SharedConfig` isn't directly
    // imported). Mirrors the fallback already used by expandTypeApplicationToVariant.
    val typeDecl = declarationFor(typeApp, registry)
        ?: return TypeExpansionResult.NotFound

    return when (val definition = typeDecl.definition) {
        is ParsedRecordDef -> {
            val expanded = expandTypeApplicationToRecord(typeApp, registry)
            if (expanded != null) {
                TypeExpansionResult.Record(expanded)
            } else {
                TypeExpansionResult.NotFound
            }
        }
        is ParsedVariantDef -> {
            val expanded = expandTypeApplicationToVariant(typeApp, registry)
            if (expanded != null) {
                TypeExpansionResult.Variant(expanded)
            } else {
                TypeExpansionResult.NotFound
            }
        }
        is ParsedNewtypeDef -> {
            val expanded = expandTypeApplicationToVariant(typeApp, registry)
            if (expanded != null && expanded.constructors.size == 1) {
                val (constructorName, payloadType) = expanded.constructors.entries.first()
                TypeExpansionResult.Newtype(expanded, constructorName, payloadType)
            } else {
                TypeExpansionResult.NotFound
            }
        }
        is ParsedTypeAliasDef -> {
            // Transparent aliases are inlined at the annotation converter, so
            // a TypeApplication of an alias name should never reach here in
            // normal flow. If one leaks through (e.g. via a code path that
            // hasn't been ported yet) treat it as NotFound rather than
            // hallucinating record/variant/newtype shape.
            TypeExpansionResult.NotFound
        }
    }
}
