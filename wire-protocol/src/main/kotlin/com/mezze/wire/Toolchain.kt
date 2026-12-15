package com.mezze.wire

/**
 * Whether a mez and a runtime mean the same code by the same hash.
 *
 * The protocol ships code BY HASH: a LOAD names functions by their hashes, and
 * a delta LOAD keeps every function whose hash the runtime already holds. A
 * hash names a function only to someone who computes hashes the same way — the
 * hash encoding, `HashScheme.VERSION` in the compiler. A runtime installed by an
 * older mez beside a newer one would otherwise run the new mez's code under the
 * old one's meaning without either noticing.
 *
 * So both ends say their encoding in the handshake — the client in [Hello], the
 * runtime in [RuntimeInfo] — and each refuses the other on a difference: the
 * runtime with a REJECT whose reason is [REJECT_REASON], the client on reading a
 * WELCOME from a runtime too old to have refused. A peer that reports no
 * encoding predates the check and is refused too: it cannot say what its hashes
 * mean. The versions are carried for the message; only the encoding decides.
 *
 * This module does not depend on the compiler, so each side passes its own
 * encoding and version in.
 */
object Toolchain {
    /** The [Reject.reason] of a runtime refusing a client of another hash encoding. */
    const val REJECT_REASON = "hash_encoding_mismatch"

    /**
     * Null when a runtime and a client agree; otherwise what to tell the user —
     * both versions, both encodings, and what to do.
     */
    fun refusal(runtimeVersion: String?, runtimeScheme: Int?, mezVersion: String?, mezScheme: Int?): String? {
        if (runtimeScheme != null && runtimeScheme == mezScheme) return null
        fun encoding(scheme: Int?) = if (scheme == null) "no hash encoding (it predates the check)" else "hash encoding $scheme"
        return "the runtime was built by mez ${runtimeVersion.orUnknown()} with ${encoding(runtimeScheme)}, " +
            "this mez is ${mezVersion.orUnknown()} with ${encoding(mezScheme)} — code is shipped by hash, and a hash " +
            "names different code under a different encoding, so it will not run. Reinstall mez so its runtime comes " +
            "from the same build (from a checkout: `./gradlew :cli:installDist`), or rebuild the app with this mez."
    }

    private fun String?.orUnknown() = if (isNullOrBlank()) "(unknown version)" else this
}
