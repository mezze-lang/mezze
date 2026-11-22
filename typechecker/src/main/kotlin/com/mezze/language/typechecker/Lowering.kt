package com.mezze.language.typechecker

/**
 * Whether checking a module also lowers it to IR.
 *
 * Lowering — monomorphising, compiling to IR — is for running code: `build`,
 * `dev`, `eval`. `check` and the editor only need the types, and lowering every
 * module they check made them pay for a compiler stage they never use. They
 * turn it off; everything else keeps it.
 *
 * Where it is on, only the program's entry is lowered: its lowering compiles
 * every module it imports, in its own context, and that is the code that runs.
 * A module checked as an import is checked as a build checks it ([builds]) and
 * not lowered.
 *
 * One exception survives: a macro runs while its caller is checked, so its own
 * module is lowered on demand, with [forced].
 */
object Lowering {
    @Volatile
    var enabled: Boolean = true

    private val force = ThreadLocal.withInitial { false }

    private val importing = ThreadLocal.withInitial { false }

    /** Whether to lower the module being checked now. */
    fun wanted(): Boolean = force.get() || (enabled && !importing.get())

    /** Whether modules are checked as a build checks them: for a program that is lowered. */
    fun builds(): Boolean = enabled || force.get()

    /** Whether a module checked now must carry its own IR: only a macro's, which runs. */
    fun isForced(): Boolean = force.get()

    /** Run [body] lowering whatever it checks, as running a macro requires. */
    fun <T> forced(body: () -> T): T {
        val outer = force.get()
        force.set(true)
        try {
            return body()
        } finally {
            force.set(outer)
        }
    }

    /** Run [body], which checks a module as an import: it is not lowered unless [forced]. */
    fun <T> asImport(body: () -> T): T {
        val outer = importing.get()
        importing.set(true)
        try {
            return body()
        } finally {
            importing.set(outer)
        }
    }
}
