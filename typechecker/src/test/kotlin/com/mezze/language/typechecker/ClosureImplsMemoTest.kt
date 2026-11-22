package com.mezze.language.typechecker

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.nio.file.Files

class ClosureImplsMemoTest {
    @Test
    fun `the impls reachable through a module are worked out once per view of the sources`() {
        val resolver = ModuleResolver(Files.createTempDirectory("closure-memo"))
        ModuleResolver.beginCheck()
        var worked = 0
        fun ask() = resolver.closureImplsOf("memo::m") { worked++; emptyMap() }

        ask(); ask()
        assertEquals(1, worked)

        ModuleResolver.beginCheck()
        ask()
        assertEquals(2, worked)
    }
}
