package com.mezze.language.typechecker.derive

import com.mezze.language.ast.MezzeType
import com.mezze.language.ast.TypeIdentity
import com.mezze.language.ast.hashing.MezzeHashBuilder
import com.mezze.language.parsedast.ParsedRecordDef
import com.mezze.language.parsedast.ParsedTypeDecl
import com.mezze.language.parsedast.ParsedVariantDef
import com.mezze.language.parsedast.identity
import com.mezze.language.typechecker.abilities.BuiltInAbilities
import com.mezze.language.typechecker.context.DeclarationRegistry
import com.mezze.language.typedast.Hash

/**
 * `Arbitrary` for a record or variant, made in the module that needs it.
 *
 * A record is a record and a variant is a variant — declared or anonymous, in this module, another project module or
 * the stdlib — so how a value of one is assembled is known wherever it is wanted. The instance used to exist only
 * when the module DECLARING the type could name `Arbitrary`: a type from a project module that does not import it,
 * every stdlib type (`FsError`, `HttpError`), and every anonymous record checked as derivable and then had no impl.
 *
 * Its key is CANONICAL: made from the declaration's identity (a declared type: one generic instance, `impl
 * Arbitrary for Box 'a`, serves every `Box X`) or from the shape itself (an anonymous one), never from the module
 * it is made in — so the use that records it and the call that dispatches to it name the same instance.
 */
object UseSiteArbitrary {
    /** What an instance is made for: a declaration, or an anonymous shape. */
    class Subject(val key: Hash, val decl: ParsedTypeDecl?, val shape: MezzeType)

    /** The subject [type] derives an instance for here, or null when it is not a record or variant this can make one of. */
    fun subject(type: MezzeType, registry: DeclarationRegistry): Subject? {
        if (BuiltInAbilities.isBoolVariant(type)) return null
        val declared: Pair<String, TypeIdentity>? = when (type) {
            is MezzeType.TypeApplication -> type.constructor to type.identity
            is MezzeType.RecordType -> type.identity.takeIf { it is TypeIdentity.Declared }?.let { id -> id.displayNameOrNull()?.let { it to id } }
            is MezzeType.VariantType -> type.identity.takeIf { it is TypeIdentity.Declared }?.let { id -> id.displayNameOrNull()?.let { it to id } }
            else -> return null
        }
        if (declared != null) {
            val decl = registry.declOfWide(declared.first, declared.second) ?: return null
            val whole = when (val def = decl.definition) {
                is ParsedRecordDef -> !def.isOpen
                is ParsedVariantDef -> !def.isOpen
                else -> false
            }
            if (!whole) return null
            return Subject(key("derived_arbitrary", decl.identity, null), decl, type)
        }
        val whole = when (type) {
            is MezzeType.RecordType -> !type.isOpen
            is MezzeType.VariantType -> type.rowVar == null && type.constructors.isNotEmpty()
            else -> false
        }
        if (!whole || containsVarType(type)) return null
        return Subject(key("derived_arbitrary_shape", null, type), null, type)
    }

    private fun key(tag: String, identity: Hash?, shape: MezzeType?): Hash {
        val b = MezzeHashBuilder()
        b.append(tag)
        identity?.let { b.append(it.hex) }
        shape?.let { com.mezze.language.ast.hashing.appendType(b, it) }
        return Hash(b.build().toFullHexString())
    }
}
