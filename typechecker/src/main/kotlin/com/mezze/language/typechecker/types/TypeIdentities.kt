package com.mezze.language.typechecker.types

import com.mezze.language.ast.*

/**
 * Describe a variant type for a user-facing error message. Gives both the
 * alias name (when the variant carries one — anchors the error to the decl
 * the user reads in their code) AND the arm set (concrete info to reason
 * about). Anonymous variants render as their arm set alone.
 */
internal fun describeVariant(v: MezzeType.VariantType): String {
    val arms = v.constructors.keys.sorted().joinToString(", ")
    val armsStr = if (v.rowVar != null) "| $arms, ... |" else "| $arms |"
    val name = v.identity.displayNameOrNull()
    return if (name != null) "$armsStr ($name)" else armsStr
}

/**
 * The verdict of comparing two nominal [TypeIdentity]s. Identity alone can give
 * one of three answers; what a caller does with [UNDETERMINED] depends on whether
 * the type is a TRANSPARENT alias (fall through to structural) or an OPAQUE wall
 * (reject the mismatch). See [identityVerdict].
 */
internal enum class IdentityVerdict { SAME, DISTINCT, UNDETERMINED }

/**
 * Compare two nominal identities. This is the single, exhaustive identity `when`
 * that replaces the scattered `if (hash != null && hash != null) … else name …`
 * guesses — no null ambiguity, and a name string NEVER decides here.
 *
 *  - both [TypeIdentity.Declared] → SAME iff hashes equal, else DISTINCT
 *  - both [TypeIdentity.Builtin]  → SAME iff names equal, else DISTINCT
 *  - both [TypeIdentity.Anonymous] → SAME (two anonymous shapes are decided purely
 *    structurally by the caller; identity imposes no veto)
 *  - any mixed pair (Declared/Builtin/Anonymous in any combination) → UNDETERMINED:
 *    identity can't prove sameness OR distinctness. The caller decides:
 *      · transparent types (records, non-walled variant aliases) → structural unify
 *      · opaque walls (newtype, ascriptionWall variants) → reject
 *
 * (Stage B derives `.identity` from the legacy name/hash, so this reproduces
 * exactly today's behaviour; Stage C/E make it authoritative.)
 */
internal fun identityVerdict(id1: TypeIdentity, id2: TypeIdentity): IdentityVerdict = when {
    id1 is TypeIdentity.Declared && id2 is TypeIdentity.Declared ->
        if (id1.hash == id2.hash) IdentityVerdict.SAME else IdentityVerdict.DISTINCT
    id1 is TypeIdentity.Builtin && id2 is TypeIdentity.Builtin -> {
        // ALLOWED: a Builtin's reserved name IS its identity (List/Map/Bool have no
        // content hash). Comparing the reserved kind name is the identity decision,
        // not a name-fallback. See project no_name_string_dispatch_ever.
        if (id1.name == id2.name) IdentityVerdict.SAME else IdentityVerdict.DISTINCT
    }
    id1 is TypeIdentity.Anonymous && id2 is TypeIdentity.Anonymous ->
        IdentityVerdict.SAME
    else -> IdentityVerdict.UNDETERMINED
}

/**
 * True iff two identities are the SAME *concrete declaration* — both [TypeIdentity.Declared]
 * with equal hash, or both [TypeIdentity.Builtin] with equal name. Unlike [identityVerdict]'s
 * SAME verdict this does NOT include two [TypeIdentity.Anonymous] (two anonymous shapes are
 * NOT the same nominal declaration — their sameness is decided structurally, not by identity).
 * Used where identity is an ADDITIVE match (e.g. a rename-safe alias whose name differs but
 * declaration is the same); it must never turn two distinct-named anonymous applications into
 * a match.
 */
internal fun sameDeclaredIdentity(id1: TypeIdentity, id2: TypeIdentity): Boolean = when {
    id1 is TypeIdentity.Declared && id2 is TypeIdentity.Declared -> id1.hash == id2.hash
    id1 is TypeIdentity.Builtin && id2 is TypeIdentity.Builtin -> id1.name == id2.name
    else -> false
}

internal val inScopeAliasNamesOverride: ThreadLocal<Set<String>?> = ThreadLocal.withInitial { null }

/**
 * Bind both scope sets for [block].
 *
 * [names] is every type LOADED anywhere; [namedHere] is what this module NAMES —
 * declared here, imported by name, or builtin. They are separate because their
 * readers want opposite things, and one set could not serve both:
 *
 *  - deciding whether a group's IDENTITY is trustworthy wants LOADED. A group
 *    arriving through an imported function's signature is not named here, and
 *    treating it as unnamed loses its identity and switches coverage off.
 *
 *  - choosing which group CLAIMS a bare tag wants NAMED-HERE. With the loaded
 *    set, a module importing only `db`'s and `http`'s functions still had both
 *    their error groups in scope, so `Timeout` resolved against both and could
 *    not be written at all — `db` and `http` could not be used together, and
 *    four stdlib tags are in that position.
 *
 * [namedHere] defaults to [names] so a caller that does not distinguish them
 * keeps the previous behaviour.
 */
fun <T> withInScopeAliasNames(
    names: Set<String>,
    namedHere: Set<String> = names,
    block: () -> T,
): T {
    val prevIn = inScopeAliasNamesOverride.get()
    val prevNamed = namedHereOverride.get()
    inScopeAliasNamesOverride.set(names)
    namedHereOverride.set(namedHere)
    try {
        return block()
    } finally {
        inScopeAliasNamesOverride.set(prevIn)
        namedHereOverride.set(prevNamed)
    }
}

internal val namedHereOverride: ThreadLocal<Set<String>?> = ThreadLocal.withInitial { null }

/** See [withInScopeAliasNames]. Null when scope is not known at this point. */
fun namedHereTypeNamesOrNull(): Set<String>? = namedHereOverride.get()

fun inScopeAliasNamesForSolverOrNull(): Set<String>? = inScopeAliasNamesOverride.get()
