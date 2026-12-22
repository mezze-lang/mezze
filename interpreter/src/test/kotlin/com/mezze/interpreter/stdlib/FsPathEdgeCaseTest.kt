package com.mezze.interpreter.stdlib

import com.mezze.interpreter.MezzeTestHelper
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * `std::fs` path edge cases found 2026-12-22 by calling each unmeasured fs operation: `parent("foo")` answered
 * "/" — a bare relative name's parent claimed to be the root — and `is_absolute("")` answered True.
 */
class FsPathEdgeCaseTest {

    @BeforeEach
    fun setUp() {
        com.mezze.language.typechecker.ModuleResolver.clearCache()
    }

    private fun str(expr: String): Any = MezzeTestHelper.run("use std::fs\n$expr\n")

    @Test fun `parent of a bare relative name is empty`() = assertEquals("", str("fs::parent { path = \"foo\" }"))
    @Test fun `parent of a relative path`() = assertEquals("a", str("fs::parent { path = \"a/b\" }"))
    @Test fun `parent of a top-level absolute name is the root`() = assertEquals("/", str("fs::parent { path = \"/a\" }"))
    @Test fun `parent ignores a trailing slash`() = assertEquals("/a", str("fs::parent { path = \"/a/b/\" }"))

    @Test fun `the empty path is not absolute`() = assertEquals(false, str("fs::is_absolute { path = \"\" }"))
    @Test fun `a relative path is not absolute`() = assertEquals(false, str("fs::is_absolute { path = \"a/b\" }"))
    @Test fun `a rooted path is absolute`() = assertEquals(true, str("fs::is_absolute { path = \"/a\" }"))
}
