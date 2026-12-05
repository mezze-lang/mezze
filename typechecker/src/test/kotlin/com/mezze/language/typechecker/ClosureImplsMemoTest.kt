package com.mezze.language.typechecker

import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.util.BitSet

class ClosureImplsMemoTest {
    @Test
    fun `the closures of the modules walked for impls are worked out once per view of the sources`() {
        val resolver = ModuleResolver(Files.createTempDirectory("closure-memo"))
        ModuleResolver.beginCheck()
        val universe = resolver.implUniverse()
        val bits = BitSet().apply { set(3) }
        universe.keep("memo::m", bits)

        // Asked again in the same view: the same universe, and the closure kept in it.
        assertSame(universe, resolver.implUniverse())
        assertSame(bits, resolver.implUniverse().closureOf("memo::m"))

        // A new view of the sources: nothing worked out for the old one is kept.
        ModuleResolver.beginCheck()
        assertNotSame(universe, resolver.implUniverse())
        assertNull(resolver.implUniverse().closureOf("memo::m"))
    }
}
