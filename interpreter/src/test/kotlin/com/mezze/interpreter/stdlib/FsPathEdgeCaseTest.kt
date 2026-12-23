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

    // As Rust's Path::extension (USER 2026-12-23: "when in doubt behave like rust"). It answered Some "bashrc" for
    // ".bashrc": a dotfile's leading dot is not an extension separator.
    private fun ext(path: String): Any = str("""
        match fs::extension { path = "$path" } is
          Some { val } -> "Some($(val))"
          None -> "None"
    """.trimIndent())

    @Test fun `a dotfile has no extension`() = assertEquals("None", ext(".bashrc"))
    @Test fun `a dotfile can still have one after a second dot`() = assertEquals("Some(json)", ext(".config.json"))
    @Test fun `the last dot wins`() = assertEquals("Some(gz)", ext("a.tar.gz"))
    @Test fun `a trailing dot is the empty extension`() = assertEquals("Some()", ext("a."))
    @Test fun `no dot no extension`() = assertEquals("None", ext("/a/b"))
    @Test fun `dot dot has no extension`() = assertEquals("None", ext(".."))
    @Test fun `the extension is the file name's, not a directory's`() = assertEquals("None", ext("a.d/b"))
    @Test fun `has_extension is false for a dotfile`() =
        assertEquals(false, str("fs::has_extension { path = \".env\", ext = \"env\" }"))

    // As Rust's PathBuf::join: an absolute part replaces what came before; no doubled separator. It answered
    // "a//b" for ["a", "/b"].
    @Test fun `an absolute part replaces the path so far`() =
        assertEquals("/b/c", str("fs::path_join { parts = [\"a\", \"/b\", \"c\"] }"))
    @Test fun `no doubled separator after a trailing slash`() =
        assertEquals("a/b", str("fs::path_join { parts = [\"a/\", \"b\"] }"))
    @Test fun `plain parts are joined with a slash`() =
        assertEquals("a/b/c", str("fs::path_join { parts = [\"a\", \"b\", \"c\"] }"))
    @Test fun `an empty part leaves a trailing slash`() =
        assertEquals("a/", str("fs::path_join { parts = [\"a\", \"\"] }"))

    // file_name / parent are computed by index since 2026-12-23 (they split the whole path): the answers of the
    // split version, pinned at the edges a hand-written index walk gets wrong.
    private fun fname(p: String): Any = str("fs::file_name { path = \"$p\" }")
    private fun par(p: String): Any = str("fs::parent { path = \"$p\" }")
    @Test fun `file_name ignores trailing slashes`() = assertEquals("b", fname("/a/b/"))
    @Test fun `file_name after a doubled slash`() = assertEquals("b", fname("a//b"))
    @Test fun `file_name of a bare name`() = assertEquals("foo", fname("foo"))
    @Test fun `file_name of the root is empty`() = assertEquals("", fname("/"))
    @Test fun `file_name of slashes only is empty`() = assertEquals("", fname("//"))
    @Test fun `file_name of the empty path is empty`() = assertEquals("", fname(""))
    @Test fun `parent keeps a doubled slash`() = assertEquals("a/", par("a//b"))
    @Test fun `parent of a name under two leading slashes`() = assertEquals("/", par("//a"))
    @Test fun `parent of the root is the root`() = assertEquals("/", par("/"))
    @Test fun `parent of slashes only is the root`() = assertEquals("/", par("//"))
    @Test fun `parent of the empty path is empty`() = assertEquals("", par(""))
    @Test fun `parent of a deep path`() = assertEquals("/usr/local/lib", par("/usr/local/lib/libfoo.so.1"))
}
