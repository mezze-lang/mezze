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
        CLOSED_WORLD_ROOTS,
    )

    /**
     * Not an environment flag in the ordinary sense: the names a program may be
     * entered through from OUTSIDE, comma-separated — set by `mez build` from the
     * `[[app]] entry` of Mezze.toml (the user's rule: the entry is always declared
     * there and is `{} -> {} <*>`). When it is known, a top-level function that is
     * not a root can have its record parameter split into scalars exactly as a local
     * lambda's is (`ParamScalarizer`); when it is not — `mez dev`, the LSP, a test
     * harness, anything that may call a function by name — nothing top-level is split.
     *
     * It is in [NAMES] because it changes what lowering produces, so every kept
     * lowered unit and both build caches are keyed on it; and it is read through
     * [read] because a process cannot set its own environment.
     */
    const val CLOSED_WORLD_ROOTS = "MEZZE_CLOSED_WORLD_ROOTS"

    /** Set by the producer that knows the program's roots; null = unknown. */
    @Volatile var closedWorldRoots: String? = null

    init {
        // The pass that uses the roots lives in `ast`, which cannot see this object.
        com.mezze.language.truffleir.ParamScalarizer.rootsSource = { read(CLOSED_WORLD_ROOTS) }
        // B-26: never split a function the runtime runs from the precompiled stdlib.
        com.mezze.language.truffleir.ParamScalarizer.frozenSource = { h ->
            com.mezze.language.typechecker.PrecompiledStdlib.preloweredFunctions.containsKey(h)
        }
    }

    /** The value of a lowering flag: the environment's, except for the roots. */
    fun read(name: String): String? =
        if (name == CLOSED_WORLD_ROOTS) closedWorldRoots ?: System.getenv(name) else System.getenv(name)
}
