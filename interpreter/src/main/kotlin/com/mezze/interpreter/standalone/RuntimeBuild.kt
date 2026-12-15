package com.mezze.interpreter.standalone

/**
 * Which build this runtime is: the mez version that built it and the hash
 * encoding it reads code by. Reported in WELCOME and checked against the
 * client's in the handshake — see [com.mezze.wire.Toolchain].
 */
object RuntimeBuild {
    /** `VERSION+GIT_SHA`, from the resource the build writes; "unknown" where it is missing (an unpackaged build). */
    val version: String by lazy {
        try {
            RuntimeBuild::class.java.getResourceAsStream("/META-INF/mezze/runtime-build.properties")?.use { s ->
                java.util.Properties().apply { load(s) }.getProperty("version")
            } ?: "unknown"
        } catch (_: Exception) {
            "unknown"
        }
    }

    /** The hash encoding this runtime's code was compiled under. */
    val hashScheme: Int get() = com.mezze.language.ast.hashing.HashScheme.VERSION
}
