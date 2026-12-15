package com.mezze.language.typechecker

import com.mezze.language.typechecker.module.ModuleTypeChecker
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * Every stdlib effect and ability is known by name whatever has been checked — in a JVM with no precompiled
 * stdlib (every `:typechecker` test) as under `mez check`, whose snapshot carries them all.
 *
 * From source, only the modules something had checked were known: the prelude's, and whatever earlier tests in
 * the same JVM had imported. What a program was told then depended on the JVM it ran in and on the tests before
 * it. (`CheckScopeParityTest` in `:cli` holds whole diagnostics of the two to agreement.)
 */
class StdlibHeaderScopeTest {
    /** The effects and abilities the stdlib's sources declare, by name, as read from the files themselves. */
    private fun declared(kind: String): Set<String> {
        val loader = javaClass.classLoader
        val manifest = loader.getResourceAsStream("std/MANIFEST.txt")!!.bufferedReader().use { it.readLines() }
        val decl = Regex("""^(?:pub )?$kind ([A-Z][A-Za-z0-9_]*)""", RegexOption.MULTILINE)
        return manifest.filter { it.isNotBlank() && !it.substringAfterLast('/').startsWith("_") }.flatMap { file ->
            val text = loader.getResourceAsStream("std/$file".replace("std/std/", "std/"))!!.bufferedReader().use { it.readText() }
            decl.findAll(text).map { it.groupValues[1] }.toList()
        }.toSet()
    }

    @Test
    fun `every stdlib effect and ability is known with nothing checked`() {
        TypeChecker.clearCache()
        ModuleResolver.clearCache()
        val (effects, abilities) = ModuleTypeChecker.cachedEffectsAndAbilities()
        val effectsDeclared = declared("effect")
        val abilitiesDeclared = declared("ability")
        assertEquals(emptySet<String>(), effectsDeclared - effects.keys, "stdlib effects not known")
        assertEquals(emptySet<String>(), abilitiesDeclared - abilities.keys, "stdlib abilities not known")
    }
}
