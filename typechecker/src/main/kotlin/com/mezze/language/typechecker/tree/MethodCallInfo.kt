package com.mezze.language.typechecker.tree

import com.mezze.language.typechecker.types.UndefinedVariable
import com.mezze.language.ast.MezzeType
import com.mezze.language.ast.ModulePath
import com.mezze.language.ast.RowVar
import com.mezze.language.ast.TypeIdentity
import com.mezze.language.parsedast.Loc
import com.mezze.language.ast.TypeVar
import com.mezze.language.parsedast.ParsedPerform
import com.mezze.language.typechecker.context.TypingContext
import com.mezze.language.typechecker.dependencies.DefinitionRef
import com.mezze.language.typedast.AbilityImplRef
import com.mezze.language.typedast.Hash
import com.mezze.language.parsedast.*
import com.mezze.language.typechecker.types.ErrorContext

data class MethodCallInfo(
    val abilityName: String?,        // null for inherent methods
    val methodName: String,
    val methodHash: Hash?,
    /** The argument field the receiver arrives in — `it` for every operation
     *  that declares one. NULL means the operation declares no receiver, and
     *  the impl is chosen by the type the call PRODUCES. */
    val receiverFieldName: String?,
    val isInherentMethod: Boolean = false,
    val implContentHash: Hash? = null,
    val implStartLine: Int = 0,
    val implStartCol: Int = 0,
    val implSourceFile: String = "",
    val methodFunctionType: MezzeType? = null,
    // #195 mono-fix #2: per-call-site resolved instantiation. When
    // populated, TypedAstBuilder stamps `TypedCall.instantiation` so the
    // monomorphizer's transitive worklist (TypeSubstitution.collectByHashRefs)
    // can enqueue this call's specializations instead of silently
    // dropping every nested generic. typeArgs is in callee's typeParam
    // declaration order; abilityImpls is one entry per ability constraint
    // on the callee's function type, in declaration order. Both default to
    // empty — call sites that don't populate keep null instantiation
    // downstream (no allocation, hash-stable). Field population is wired
    // incrementally — the infrastructure can carry data even when the
    // populating site hasn't been built yet.
    val typeArgs: List<MezzeType> = emptyList(),
    val abilityImpls: List<AbilityImplRef> = emptyList(),
    // #160: when an inherent method's receiver type is only known after
    // solving (e.g. `help {..}.to_str {}` where `help` is polymorphic and
    // the args pin it to Int), we can't pick the concrete `impl Int` /
    // `impl Str` / … at generation time. Instead we record every
    // homogeneous candidate here (each carries its `targetTypeName` +
    // `implContentHash`), and TypedAstBuilder picks the one whose target
    // matches the SOLVED receiver type. Empty for the common case where the
    // impl was resolved statically (implContentHash is authoritative then).
    val candidateImpls: List<InherentImplCandidate> = emptyList(),
)

/**
 * A deferred-resolution candidate for [MethodCallInfo.candidateImpls]:
 * enough to re-pick the impl by solved receiver type at emit time.
 */
data class InherentImplCandidate(
    val targetTypeName: String,
    val implContentHash: Hash,
    // #280/F1: target type's declaration content hash, so emit picks the impl
    // by the SOLVED receiver's hash (rename-safe, module-distinct) rather than
    // by bare `targetTypeName`. `null` for builtins — falls back to name.
    val targetTypeHash: Hash? = null,
    /** The impl's target as a type — decides between same-hash candidates. */
    val targetType: MezzeType? = null,
)
