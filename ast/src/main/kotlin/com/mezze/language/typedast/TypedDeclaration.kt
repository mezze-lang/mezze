package com.mezze.language.typedast

import com.mezze.language.ast.MezzeType
import com.mezze.language.ast.MezzeType.*
import com.mezze.language.parsedast.Loc
import com.mezze.language.parsedast.Visibility
import kotlinx.serialization.Serializable

/**
 * TypedAST — output of the typechecker.
 *
 * Every expression has a concrete MezzeType (required, not null).
 * Every declaration has a content Hash (required, not null).
 * All cross-references use Hash, never name strings.
 * Abilities and effects are still present (consumed by later stages).
 */


@Serializable
data class TypedModule(
    val path: String,                                // For error messages only — NOT for lookup
    val hash: Hash,                                  // Module identity (hash of all decl hashes)
    val imports: List<TypedImport>,                   // What this module imports
    val exports: Map<String, ExportEntry>,            // name → export (for import resolution by other modules)
    val decls: List<TypedDecl>,
    val abilityDecls: List<TypedAbilityDecl>,         // Consumed by monomorphizer
    val abilityImpls: List<TypedAbilityImpl>,         // Consumed by monomorphizer
    val effectDecls: List<TypedEffectDecl>,            // Passed through to interpreter
    val performerDecls: List<TypedPerformerDecl>,      // Passed through to interpreter
    val dependencies: List<ModuleDependency>,          // Which modules we depend on
    /**
     * The module resolver's fingerprint of the stamped source this was checked
     * from. Persisted with the module, so a typed module read back from a store
     * can be reused only while its source module still has those identities — a
     * dependency's change re-stamps a module without touching its text.
     */
    val sourceIdentity: Hash? = null,
)

/**
 * An import — maps a local name to a hash.
 *
 * `use std::int::{add as plus}` produces:
 * TypedImport(localName="plus", originalName="add", declHash=Hash("ab12..."), ...)
 *
 * The localName is used only for scope resolution within THIS module.
 * The declHash is the definition's identity — used for all subsequent lookups.
 */
@Serializable
data class TypedImport(
    val localName: String,          // How it's referred to in THIS module
    val originalName: String,       // Name in the source module (for error messages)
    val moduleHash: Hash,           // Identity of the source module
    val declHash: Hash,             // Identity of the imported definition
    val type: MezzeType,
    val kind: ExportKind
)

/**
 * An export — what this module makes available to others.
 */
@Serializable
data class ExportEntry(
    val name: String,               // Public name
    val hash: Hash,                 // Content hash (identity)
    val type: MezzeType,
    val kind: ExportKind
)

@Serializable
enum class ExportKind {
    FUNCTION,
    TYPE,
    ABILITY,
    EFFECT,
    PERFORMER
}

/**
 * Module dependency — tracked by hash, not path.
 */
@Serializable
data class ModuleDependency(
    val moduleHash: Hash,                // Which module we depend on
    val importedHashes: Set<Hash>        // Which specific definitions we use from it
)


@Serializable
sealed interface TypedDecl {
    val hash: Hash
    val loc: Loc
    val isPublic: Boolean
}

/**
 * A `let`. Its [value] is read when first asked for: one read back from the store
 * is decoded then ([DeferredExpr]), so reading a module's declarations for their
 * heads never decodes their bodies.
 */
@Serializable
class TypedLetDecl private constructor(
    override val hash: Hash,
    @Serializable(with = com.mezze.language.ast.DeclNameSerializer::class)
    val name: String,
    val typeParams: List<TypeParam>,
    @kotlinx.serialization.SerialName("value")
    @Serializable(with = DeferredExprSerializer::class)
    private val body: DeferredExpr,
    val scheme: TypeScheme,
    override val isPublic: Boolean,
    override val loc: Loc
) : TypedDecl {
    constructor(
        hash: Hash,
        name: String,
        typeParams: List<TypeParam>,
        value: TypedExpr,
        scheme: TypeScheme,
        isPublic: Boolean,
        loc: Loc,
    ) : this(hash, name, typeParams, DeferredExpr(value), scheme, isPublic, loc)

    val value: TypedExpr get() = body.get()

    /** Whether [value] is a lambda: known without decoding it. */
    val isLambda: Boolean get() = body.isLambda

    /** [value]'s parameter names when it is a lambda, else null: known without decoding it. */
    val lambdaParamNames: List<String>? get() = body.paramNames

    /** Whether [value] is in memory (made so, or decoded): for tests and measurement. */
    val valueDecoded: Boolean get() = body.decoded

    /** A copy; its value is this one's, not decoded, unless [value] is given. */
    fun copy(
        hash: Hash = this.hash,
        name: String = this.name,
        typeParams: List<TypeParam> = this.typeParams,
        value: TypedExpr? = null,
        scheme: TypeScheme = this.scheme,
        isPublic: Boolean = this.isPublic,
        loc: Loc = this.loc,
    ) = TypedLetDecl(hash, name, typeParams, if (value == null) body else DeferredExpr(value), scheme, isPublic, loc)

    operator fun component1() = hash
    operator fun component2() = name
    operator fun component3() = typeParams
    operator fun component4() = value
    operator fun component5() = scheme
    operator fun component6() = isPublic
    operator fun component7() = loc

    override fun equals(other: Any?): Boolean =
        this === other || (other is TypedLetDecl && hash == other.hash && name == other.name && typeParams == other.typeParams &&
            scheme == other.scheme && isPublic == other.isPublic && loc == other.loc && value == other.value)

    override fun hashCode(): Int = ((hash.hashCode() * 31 + name.hashCode()) * 31 + loc.hashCode()) * 31 + isPublic.hashCode()

    override fun toString(): String =
        "TypedLetDecl(hash=$hash, name=$name, typeParams=$typeParams, value=$value, scheme=$scheme, isPublic=$isPublic, loc=$loc)"
}

@Serializable
data class TypedTypeDecl(
    override val hash: Hash,
    val name: String,
    val typeParams: List<TypeParam>,
    val definition: TypedTypeDef,
    override val isPublic: Boolean,
    override val loc: Loc
) : TypedDecl


@Serializable
data class TypeScheme(
    val typeParams: List<TypeParam>,
    val abilityConstraints: List<TypedAbilityConstraint>,
    val type: MezzeType
)

@Serializable
data class TypeParam(
    @Serializable(with = com.mezze.language.ast.TypeVarNameSerializer::class)
    val name: String,
    val kind: TypeKind
)

@Serializable
sealed interface TypeKind {
    @Serializable data object Star : TypeKind
    @Serializable data class Arrow(val from: TypeKind, val to: TypeKind) : TypeKind
}

@Serializable
data class TypedAbilityConstraint(
    val abilityHash: Hash,
    val typeArgs: List<MezzeType>
)


@Serializable
data class TypedAbilityDecl(
    val hash: Hash,
    val name: String,
    val typeParams: List<TypeParam>,
    val receiverTypeParam: String?,
    val associatedTypes: List<String>,
    val dependencies: List<TypedAbilityDepRef>,
    val operations: List<TypedAbilityOp>,
    val loc: Loc
)

@Serializable
data class TypedAbilityDepRef(
    val abilityHash: Hash,
    val typeArgs: List<MezzeType>
)

@Serializable
data class TypedAbilityOp(
    val name: String,
    val operationIndex: Int,
    val paramType: MezzeType,
    val returnType: MezzeType,
    val loc: Loc,
    /**
     * The op's DECLARED effect row (`send: { it: 'a } -> … <HttpClient>`), or
     * null for a pure op. The declaration is the authority on an ability op's
     * effects — the row is exact, and a call site's solved method type may
     * reach a tool with the row still unbound — so it travels with the op
     * instead of being re-derived. Defaults to null so snapshots written before
     * it existed still decode.
     */
    val effects: MezzeType.EffectRow? = null,
)

@Serializable
data class TypedAbilityImpl(
    val hash: Hash,
    val abilityHash: Hash,
    val targetTypes: List<MezzeType>,
    val forallVars: List<TypeParam>,
    val associatedTypeBindings: Map<String, MezzeType>,
    val operations: Map<String, TypedExpr>,
    val loc: Loc,
    /** True when the COMPILER wrote this instance, false when the author did.
     *  Survives into the typed AST because the container-evidence decision needs
     *  it and cannot re-derive it. */
    val derived: Boolean = false
)


@Serializable
data class TypedEffectDecl(
    val hash: Hash,
    val name: String,
    val operations: List<TypedEffectOp>,
    val associatedTypes: List<String>,
    val loc: Loc
)

@Serializable
data class TypedEffectOp(
    val name: String,
    val operationIndex: Int,
    val paramType: MezzeType,
    val returnType: MezzeType,
    val loc: Loc
)

@Serializable
data class TypedPerformerDecl(
    val hash: Hash,
    val effectHash: Hash,
    val name: String,
    val params: List<TypedPerformerParam>,
    val associatedTypeBindings: Map<String, MezzeType>,
    val operations: Map<String, TypedExpr>,
    /** Content hashes for each operation, keyed by operation name.
     *  Computed from the operation body via TypedASTHasher. */
    val operationHashes: Map<String, Hash> = emptyMap(),
    val loc: Loc
)

@Serializable
data class TypedPerformerParam(
    val name: String,
    val type: MezzeType,
    val loc: Loc
)


@Serializable
sealed interface TypedTypeDef

@Serializable
data class TypedRecordDef(
    val fields: Map<String, MezzeType>,
    val isOpen: Boolean
) : TypedTypeDef

@Serializable
data class TypedVariantDef(
    val constructors: Map<String, MezzeType?>,
    val isOpen: Boolean
) : TypedTypeDef

@Serializable
data class TypedNewtypeDef(
    val constructor: String,
    val wrappedType: MezzeType,
    val derivedAbilities: List<String>
) : TypedTypeDef

/**
 * Transparent type alias: `type MyInt = Int`.
 *
 * Aliases are inlined at every use site by the typechecker — the aliased
 * type is what unification sees. This node exists so downstream consumers
 * (LSP hover, docs, serialization) can still show the alias name; it
 * carries no runtime semantics of its own.
 */
@Serializable
data class TypedAliasDef(
    val aliasedType: MezzeType
) : TypedTypeDef
