package com.mezze.interpreter

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * Single operations of their modules that no other test ran, each with its
 * answer checked — `:interpreter:nativeContract` listed their natives as never
 * called (`native-uncalled.txt`).
 */
class MiscNativeCoverageTest {
    @BeforeEach
    fun setUp() { com.mezze.language.typechecker.ModuleResolver.clearCache() }

    @Test fun `json parses from utf-8 bytes as from a string`() {
        assertEquals(2L, MezzeTestHelper.run("""
            use std::codec::json
            use std::collections::bytes
            use std::collections::seq
            match json::parse { bytes = bytes::from_str { s = "[1, 2]" } } is
              Ok { val = JArray { items } } -> seq::size { xs = items }
              _ -> 0 - 1
        """.trimIndent()))
    }

    @Test fun `the real OS reports a version`() {
        assertEquals(true, MezzeTestHelper.run("""
            use std::effects::os::{ Os, SystemOs }
            use std::str
            perform SystemOs in str::size { s = Os.version {} } > 0
        """.trimIndent()))
    }
}
