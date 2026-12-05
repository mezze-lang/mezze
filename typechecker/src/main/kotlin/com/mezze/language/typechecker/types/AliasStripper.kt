package com.mezze.language.typechecker.types

import com.mezze.language.ast.MezzeType
import com.mezze.language.ast.TypeIdentity
import com.mezze.language.parsedast.ParsedTypeDecl
import com.mezze.language.parsedast.ParsedVariantDef
import com.mezze.language.parsedast.identity
import com.mezze.language.typechecker.ModuleResolver
import com.mezze.language.typechecker.context.DeclarationRegistry

/**
 * Strip variant-alias labels from a type when the alias name isn't in scope
 * at the current use site (#148).
 *
 * Background
 * ----------
 * A `pub type` variant alias is just a label that bundles arms together. In
 * Mezze's model, the alias name only acts as a nominal barrier in the module
 * that declares it OR in modules that explicitly `use foo::{Alias}`. Other
 * callers — which see the type only because they imported some function
 * returning it — should treat the value structurally (as its arm set).
 *
 * What this function does
 * -----------------------
 * Given a [MezzeType] and an [inScope] set (locally-declared type names plus
 * explicit `use foo::{TypeName}` imports plus built-ins), walks the type
 * recursively. For every label found on a `TypeApplication`, `VariantType`, or
 * `RecordType` that isn't in `inScope`:
 *   - If the alias is a `ParsedVariantDef`, expand it to its underlying
 *     `VariantType` with `typeName = null` and `typeHash = null`. The arms
 *     remain (recursively stripped); only the nominal label is dropped.
 *   - If the alias is a `ParsedNewtypeDef`, leave the `TypeApplication` alone.
 *     Newtypes are intentionally nominal — they hide implementation behind a
 *     constructor; stripping their label would erase the boundary they exist
 *     to draw.
 *   - If the alias is a `ParsedRecordDef`, also leave alone (records are
 *     nominal too).
 *
 * What this function does NOT do
 * -------------------------------
 * - Does not touch built-in type applications (Option, Result, Seq, Map, etc.) —
 *   those are universally in scope via the prelude.
 * - Does not modify the original [MezzeType] (returns a new value).
 * - Does not consult any thread-local state — pure transformation.
 *
 * Intended call site
 * ------------------
 * Called from `TypeChecker.typeCheck` after import resolution, before constraint
 * generation. The result is applied to each imported binding's type so that the
 * value flowing into the current module has no nominal identity for aliases
 * the user didn't import. Downstream unification then unifies arms structurally
 * without hitting nominal walls.
 */
object AliasStripper {

        fun strip(
        type: MezzeType,
        inScope: Set<String>,
        registry: DeclarationRegistry
    ): MezzeType {
        val outer = walks.get()
        walks.set(com.mezze.language.ast.SharedWalk())
        try { return stripImpl(type, inScope, registry, mutableSetOf()) } finally { walks.set(outer) }
    }

    /** This [strip]'s parts already stripped: a type built as a graph holds a part at many places (see [com.mezze.language.ast.SharedWalk]). */
    private val walks = ThreadLocal<com.mezze.language.ast.SharedWalk<MezzeType>?>()

    private fun stripImpl(
        type: MezzeType,
        inScope: Set<String>,
        registry: DeclarationRegistry,
        recursionGuard: MutableSet<String>
    ): MezzeType {
        // Only outside an alias being expanded: inside one, what a part strips to depends on the expansion.
        val walk = if (recursionGuard.isEmpty() && type !is MezzeType.VarType) walks.get() else null
        walk?.get(type)?.let { return it }
        val out = stripOnce(type, inScope, registry, recursionGuard)
        walk?.put(type, out)
        return out
    }

    private fun stripOnce(
        type: MezzeType,
        inScope: Set<String>,
        registry: DeclarationRegistry,
        recursionGuard: MutableSet<String>
    ): MezzeType = when (type) {
        is MezzeType.TypeApplication -> stripTypeApplication(type, inScope, registry, recursionGuard)
        is MezzeType.VariantType -> stripVariantType(type, inScope, registry, recursionGuard)
        is MezzeType.RecordType -> stripRecordType(type, inScope, registry, recursionGuard)
        is MezzeType.FunctionType -> MezzeType.FunctionType(
            paramType = stripImpl(type.paramType, inScope, registry, recursionGuard),
            returnType = stripImpl(type.returnType, inScope, registry, recursionGuard),
            effects = type.effects?.let { stripEffectRow(it, inScope, registry, recursionGuard) },
            abilityConstraints = stripAbilityConstraints(type.abilityConstraints, inScope, registry, recursionGuard)
        )
        is MezzeType.NewtypeType -> type.copy(
            wrappedType = stripImpl(type.wrappedType, inScope, registry, recursionGuard)
        )
        is MezzeType.VarType, is MezzeType.IntType, is MezzeType.FloatType,
        is MezzeType.StringType,
        is MezzeType.FracType, is MezzeType.BytesType,
        is MezzeType.CharType, is MezzeType.EffectRow -> type
    }

    private fun stripTypeApplication(
        type: MezzeType.TypeApplication,
        inScope: Set<String>,
        registry: DeclarationRegistry,
        recursionGuard: MutableSet<String>
    ): MezzeType {
        val strippedArgs = type.args.map { stripImpl(it, inScope, registry, recursionGuard) }

        if (type.constructor in inScope) {
            return type.copy(args = strippedArgs)
        }

        val declared = (type.identity as? TypeIdentity.Declared)?.hash
        val decl = registry.declOf(type)
            ?: ModuleResolver.lookupTypeDeclaration(type.constructor)?.takeIf { declared == null || it.identity == declared }
            ?: return type.copy(args = strippedArgs)

        if (decl.definition !is ParsedVariantDef) {
            return type.copy(args = strippedArgs)
        }

        if (!recursionGuard.add(type.constructor)) {
            return type.copy(args = strippedArgs)
        }
        try {
            val expanded = expandTypeApplicationToVariant(type.copy(args = strippedArgs), registry)
                ?: return type.copy(args = strippedArgs)
            return MezzeType.VariantType(
                constructors = expanded.constructors.mapValues { (_, payload) ->
                    payload?.let { stripImpl(it, inScope, registry, recursionGuard) }
                },
                rowVar = expanded.rowVar,
                // Keep the identity the expansion came from. Stripping is about
                // not PRINTING a name the reader cannot see; it is not about
                // forgetting which declaration a value belongs to.
                //
                // Setting Anonymous here made `Json` — declared in
                // std::codec::json and expanded here because the name is not in
                // the user's scope — unrecognisable at dispatch: the impl target
                // is `TypeApplication(Json)` and the receiver arrived as a bare
                // seven-constructor VariantType with nothing to match on. So
                // `j.from_json {}` failed with `Field not found: from_json`
                // while the same call through an annotated binding worked.
                identity = expanded.identity
            )
        } finally {
            recursionGuard.remove(type.constructor)
        }
    }

    private fun stripVariantType(
        type: MezzeType.VariantType,
        inScope: Set<String>,
        registry: DeclarationRegistry,
        recursionGuard: MutableSet<String>
    ): MezzeType.VariantType {
        val newCtors = type.constructors.mapValues { (_, payload) ->
            payload?.let { stripImpl(it, inScope, registry, recursionGuard) }
        }
        val name = type.identity.displayNameOrNull()
        val keepName = type.ascriptionWall ||
            name == null ||
            name in inScope ||
            (registry.lookupType(name)?.definition !is ParsedVariantDef &&
                ModuleResolver.lookupTypeDeclaration(name)?.definition !is ParsedVariantDef)
        return if (keepName) {
            type.copy(constructors = newCtors)
        } else {
            type.copy(constructors = newCtors, identity = TypeIdentity.Anonymous)
        }
    }

    private fun stripEffectRow(
        effectRow: MezzeType.EffectRow,
        inScope: Set<String>,
        registry: DeclarationRegistry,
        recursionGuard: MutableSet<String>
    ): MezzeType.EffectRow {
        if (effectRow.effectInstances.isEmpty()) return effectRow
        val strippedInstances = effectRow.effectInstances.map { instance ->
            if (instance.associatedTypes.isEmpty()) instance
            else MezzeType.EffectInstance(
                name = instance.name,
                associatedTypes = instance.associatedTypes.mapValues { (_, ty) ->
                    stripImpl(ty, inScope, registry, recursionGuard)
                }
            )
        }.toSet()
        return effectRow.copy(effectInstances = strippedInstances)
    }

    private fun stripAbilityConstraints(
        constraints: List<MezzeType.FunctionAbilityConstraint>,
        inScope: Set<String>,
        registry: DeclarationRegistry,
        recursionGuard: MutableSet<String>
    ): List<MezzeType.FunctionAbilityConstraint> {
        if (constraints.isEmpty()) return constraints
        return constraints.map { constraint ->
            val strippedArgs = constraint.typeArgs.map { stripImpl(it, inScope, registry, recursionGuard) }
            val strippedBindings = constraint.associatedTypeBindings.mapValues { (_, ty) ->
                stripImpl(ty, inScope, registry, recursionGuard)
            }
            if (strippedArgs === constraint.typeArgs && strippedBindings === constraint.associatedTypeBindings) constraint
            else constraint.copy(typeArgs = strippedArgs, associatedTypeBindings = strippedBindings)
        }
    }

    private fun stripRecordType(
        type: MezzeType.RecordType,
        inScope: Set<String>,
        registry: DeclarationRegistry,
        recursionGuard: MutableSet<String>
    ): MezzeType.RecordType {
        val newFields = type.fields.mapValues { (_, fieldType) ->
            stripImpl(fieldType, inScope, registry, recursionGuard)
        }
        return type.copy(fields = newFields)
    }
}
