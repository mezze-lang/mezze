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

/** How a call site dispatches, once resolved post-solve. */
sealed interface ResolutionKind {
    /** An inherent method (`impl T where { m }`). */
    data object Inherent : ResolutionKind
    /** A user- or prelude-declared ability op. */
    data object Ability : ResolutionKind
    /** A built-in operator ability (NumAdd, NumMul, …). */
    data object Builtin : ResolutionKind
}

/**
 * The single, post-solve dispatch decision for one call site — the SHAPE the
 * S2.2 pass populates and S2.3's emit/mono/compile read. [opHash] identifies the
 * chosen op (ability-method / inherent-method / builtin-op) by content hash;
 * [receiverTypeIdentity] is the SOLVED receiver's identity (the impl-selection
 * key — hash for `Declared`, reserved name for `Builtin`); [kind] records which
 * dispatch family was chosen. Not yet produced or consumed — additive foundation.
 */
data class Resolution(
    val opHash: Hash,
    val receiverTypeIdentity: TypeIdentity,
    val kind: ResolutionKind,
)
