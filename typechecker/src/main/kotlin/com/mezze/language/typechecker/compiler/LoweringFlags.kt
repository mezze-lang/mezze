package com.mezze.language.typechecker.compiler

/**
 * The `System.getenv` flags read under lowering that change what it produces —
 * the `getenv` reads under `typechecker/.../mono/`, `typechecker/.../compiler/`
 * and `ast/.../truffleir/`. ONE list: the build's lowering key and the key of every
 * kept lowered unit both cover it, and a flag missing here makes lowering done
 * under it reusable without it. Trace-only flags (`MEZZE_DEBUG`,
 * `MEZZE_TRACE_FUSION`, `MEZZE_TRACE_WRAPPER`) print and change nothing, and are
 * deliberately absent.
 */
object LoweringFlags {
    val NAMES: List<String> = listOf(
        "MEZZE_CHAIN_CANONICALIZE",
        "MEZZE_DEAD_LET_ELIMINATION",
        "MEZZE_DISABLE_INLINE",
        "MEZZE_DISABLE_SCALAR",
        "MEZZE_INLINE_WRAPPERS",
        "MEZZE_MONO_CLOSURES",
        "MEZZE_MONO_SEED_STDLIB",
        "MEZZE_MONO_STRIP",
    )
}
