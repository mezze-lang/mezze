package com.mezze.language.cli.commands

import com.mezze.language.ast.hashing.HashScheme
import com.mezze.wire.Reject
import com.mezze.wire.Toolchain
import com.mezze.wire.Welcome

/**
 * This mez's half of the toolchain check in the wire handshake — see [Toolchain].
 * Every client that opens a runtime connection says these in HELLO and checks the
 * WELCOME it gets with [refusal].
 */
internal object RuntimeHandshake {
    /** `VERSION+GIT_SHA`, the identity the project store is keyed against too. */
    val mezVersion: String get() = ProjectStore.binaryIdentity

    /** The hash encoding this mez's compiler names code by. */
    val hashScheme: Int get() = HashScheme.VERSION

    /** Null when the runtime that sent [welcome] reads code as this mez writes it; else why it is refused. */
    fun refusal(welcome: Welcome): String? =
        Toolchain.refusal(welcome.runtimeInfo.runtimeVersion, welcome.runtimeInfo.hashScheme, mezVersion, hashScheme)

    /** What to print for a REJECT of the handshake. */
    fun rejected(r: Reject): String =
        if (r.reason == Toolchain.REJECT_REASON) withRuntimePath(r.detail)
        else "the runtime rejected the handshake (${r.reason}): ${r.detail}"

    /** [why], with where the runtime this mez started was found — the file a reinstall replaces. */
    fun withRuntimePath(why: String): String {
        val jar = try { com.mezze.language.cli.JvmLauncher.findRuntimeJar() } catch (_: Exception) { null }
        return if (jar == null) why else "$why\n    runtime: ${jar.absolutePath}"
    }
}
