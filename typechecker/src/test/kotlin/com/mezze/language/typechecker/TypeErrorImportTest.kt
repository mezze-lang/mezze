package com.mezze.language.typechecker

import com.mezze.language.parsedast.diagnostics.ErrorCode
import com.mezze.language.parsedast.diagnostics.WarningCode
import com.mezze.language.parsedast.diagnostics.display
import com.mezze.language.parser.MezzeParser
import com.mezze.language.store.InMemoryMezzeStore
import com.mezze.language.typechecker.module.CheckedModuleCache
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/**
 * A module with TYPE errors still exports the declarations that checked. An importer of one of
 * those gets it and nothing to say of it; of a name whose declaration failed to check (or uses one
 * that did), one error at the import that says where the type error is — never "undefined" at its
 * uses. The importer is told once, at its `use`, that the module is incomplete (W0601); the module's
 * type errors are its own, said once, so the check still fails. A real project (`Mezze.toml` + `src/`).
 *
 * What checked of a broken module is never kept as if it were the module: fixed, its importers check
 * against the whole of it; broken again, the errors come back — across runs and within one process.
 */
class TypeErrorImportTest {
    @TempDir lateinit var dir: Path

    @BeforeEach fun setUp() {
        ModuleResolver.cacheStore = lazyOf(InMemoryMezzeStore())
        ModuleResolver.compilerTag = "test-type-error-import"
        Lowering.enabled = false
        newProcess()
    }

    @AfterEach fun tearDown() {
        ModuleResolver.cacheStore = null
        ModuleResolver.compilerTag = ""
        Lowering.enabled = true
        newProcess()
    }

    /** What a new run sees: nothing in memory, the store as the last run left it. */
    private fun newProcess() {
        TypeChecker.clearCache()
        ModuleResolver.clearCache()
        ResolverStats.reset()
    }

    private val brokenLib = "pub let one = 1\n\npub let two = 1 + \"a\"\n\npub let three = two + 1\n\npub let four = one + 3\n"
    private val fixedLib = "pub let one = 1\n\npub let two = 1 + 2\n\npub let three = two + 1\n\npub let four = one + 3\n"

    private fun project(lib: String, vararg more: Pair<String, String>): Path {
        val root = Files.createDirectories(dir.resolve("proj"))
        Files.writeString(root.resolve("Mezze.toml"), "[package]\nname = \"proj\"\nversion = \"0.1.0\"\n")
        Files.createDirectories(root.resolve("src"))
        Files.writeString(root.resolve("src/lib.mz"), lib)
        for ((name, text) in more) Files.writeString(root.resolve("src/$name"), text)
        return root
    }

    private fun check(root: Path, app: String): TypeChecker.TypeCheckResult {
        val r = TypeChecker().checkParsedModule(MezzeParser().parseParsedModule(app, "app.mz"), root.resolve("src"), enablePrelude = true)
        CheckedModuleCache.flush()
        return r
    }

    private fun failure(r: TypeChecker.TypeCheckResult): TypeChecker.TypeCheckResult.Failure {
        assertTrue(r is TypeChecker.TypeCheckResult.Failure, "the check fails while lib has type errors: $r")
        return r as TypeChecker.TypeCheckResult.Failure
    }

    /** Each error as `file line:col: code`. */
    private fun said(r: TypeChecker.TypeCheckResult.Failure) = r.errors.map { e ->
        "${e.loc?.file?.substringAfterLast('/')} ${e.loc?.startLine}:${e.loc?.startCol}: ${if (e.code == ErrorCode.M0804_MODULE_HAS_ERRORS) e.message.lines().first() else e.code.display()}"
    }

    private fun warned(r: TypeChecker.TypeCheckResult.Failure) =
        r.warnings.filter { it.code == WarningCode.W0601_IMPORTED_MODULE_INCOMPLETE }.map { it.message }

    private val libError = "lib.mz 3:19: V0402"
    private val libWarning = "Module 'lib' has 1 type error (src/lib.mz:3:19): its declarations that failed to check are missing until it is fixed"

    @Test
    fun `importing names that checked - the importer's code is clean, the module's type error is its own, and a warning at the use says so`() {
        val root = project(brokenLib)
        val r = failure(check(root, "use lib::{ one, four }\n\nlet total = {} -> one + four\n"))
        assertEquals(listOf(libError), said(r))
        assertEquals(listOf(libWarning), warned(r))
        assertEquals(1, r.warnings.single { it.code == WarningCode.W0601_IMPORTED_MODULE_INCOMPLETE }.loc?.startLine)
    }

    @Test
    fun `importing a name that failed to check, or uses one that did - one error at the import, none at its uses`() {
        val root = project(brokenLib)
        val r = failure(check(root, "use lib::{ one, two, three }\n\nlet total = {} -> one + two + three\nlet again = {} -> two\n"))
        assertEquals(listOf(
            libError,
            "app.mz 1:17: 'two' in module 'lib' has a type error (src/lib.mz:3:19) — fix it there",
            "app.mz 1:22: 'three' in module 'lib' uses 'two', which has a type error (src/lib.mz:3:19) — fix it there",
        ), said(r))
        assertTrue(r.errors.none { it.code == ErrorCode.V0702_UNDEFINED_VARIABLE }, said(r).toString())
        assertEquals(listOf(libWarning), warned(r), "said once")
    }

    @Test
    fun `a whole-module use reaches what checked, and a failed name is said where it is used`() {
        val root = project(brokenLib)
        val r = failure(check(root, "use lib\n\nlet total = {} -> lib::one + lib::two + lib::four\n"))
        assertEquals(listOf(
            libError,
            "app.mz 3:30: 'two' in module 'lib' has a type error (src/lib.mz:3:19) — fix it there",
        ), said(r))
    }

    @Test
    fun `the importer's own type errors are still its own`() {
        val root = project(brokenLib)
        val r = failure(check(root, "use lib::{ one }\n\nlet total = {} -> one + \"b\"\n"))
        assertEquals(listOf(libError, "app.mz 3:25: V0402"), said(r))
    }

    @Test
    fun `a clean module between - its importer gets it as checked, and is told why it is incomplete`() {
        val root = project(brokenLib, "mid.mz" to "use lib::{ one }\n\npub let more = one + 1\n")
        val r = failure(check(root, "use mid::{ more }\nuse lib::{ four }\n\nlet total = {} -> more + four\n"))
        assertEquals(listOf(libError), said(r), "lib's error, once, through either import")
        assertEquals(
            listOf("Module 'mid' imports 'lib', which has 1 type error (src/lib.mz:3:19): it was checked against what checked there", libWarning),
            warned(r),
        )
    }

    @Test
    fun `a module between that uses a failed name - what uses it is missing in turn, and says where the fault is`() {
        val root = project(brokenLib, "mid.mz" to "use lib\n\npub let more = lib::two + 1\n\npub let fine = lib::one + 1\n")
        val r = failure(check(root, "use mid::{ more, fine }\n\nlet total = {} -> more + fine\nlet again = {} -> more\n"))
        assertEquals(listOf(
            libError,
            "mid.mz 3:16: 'two' in module 'lib' has a type error (src/lib.mz:3:19) — fix it there",
            "app.mz 1:12: 'more' in module 'mid' uses 'lib::two', which has a type error (src/lib.mz:3:19) — fix it there",
        ), said(r))
        assertTrue(r.errors.none { it.code == ErrorCode.V0702_UNDEFINED_VARIABLE }, said(r).toString())
    }

    @Test
    fun `a module between that imports a failed name by name - what uses it is missing in turn`() {
        val root = project(brokenLib, "mid.mz" to "use lib::{ one, two }\n\npub let more = two + 1\n\npub let fine = one + 1\n")
        val r = failure(check(root, "use mid::{ more, fine }\n\nlet total = {} -> more + fine\n"))
        assertEquals(listOf(
            libError,
            "mid.mz 1:17: 'two' in module 'lib' has a type error (src/lib.mz:3:19) — fix it there",
            "app.mz 1:12: 'more' in module 'mid' uses 'lib::two', which has a type error (src/lib.mz:3:19) — fix it there",
        ), said(r))
        assertTrue(r.errors.none { it.code == ErrorCode.V0702_UNDEFINED_VARIABLE }, said(r).toString())
    }

    @Test
    fun `a module whose every declaration failed exports none of them`() {
        val root = project("pub let two = 1 + \"a\"\n")
        val r = failure(check(root, "use lib\n\nlet total = {} -> lib::two + 1\n"))
        assertEquals(listOf("lib.mz 1:19: V0402", "app.mz 3:19: 'two' in module 'lib' has a type error (src/lib.mz:1:19) — fix it there"), said(r))
        assertEquals(listOf("Module 'lib' has 1 type error (src/lib.mz:1:19): its declarations that failed to check are missing until it is fixed"), warned(r))
    }

    @Test
    fun `a module whose type error is in an impl - the rest of it imports (DeclarationErrorImportTest has each kind)`() {
        // It used to fail as a whole: `one` was "undefined" in the importer. The impl is left out, and only it.
        val root = project("pub let one = 1\n\npub type Box = { v: Int }\n\nimpl Box where {\n  size = {it} -> it.v + \"a\"\n}\n")
        val r = failure(check(root, "use lib::{ one }\n\nlet total = {} -> one + 1\n"))
        assertEquals(listOf("lib.mz 6:25: V0402"), said(r))
        assertEquals(listOf("Module 'lib' has 1 type error (src/lib.mz:6:25): its declarations that failed to check are missing until it is fixed"), warned(r))
    }

    @Test
    fun `fixed, its importers check against all of it, and broken again, its errors come back - run after run`() {
        val app = "use mid::{ more }\nuse lib::{ two }\n\nlet total = {} -> more + two\n"
        val root = project(fixedLib, "mid.mz" to "use lib::{ one }\n\npub let more = one + 1\n")
        fun lib(text: String) = Files.writeString(root.resolve("src/lib.mz"), text)

        assertTrue(check(root, app) is TypeChecker.TypeCheckResult.Success, "whole, it checks")
        newProcess()
        assertTrue(check(root, app) is TypeChecker.TypeCheckResult.Success, "and again, from what was kept")

        // Only a private declaration breaks: what lib exports is the same, and still the check fails.
        lib("pub let one = 1\n\npub let two = 1 + 2\n\nlet x = 1 + \"a\"\n")
        newProcess()
        assertEquals(listOf("lib.mz 5:13: V0402"), said(failure(check(root, app))))
        newProcess()
        assertEquals(listOf("lib.mz 5:13: V0402"), said(failure(check(root, app))), "a second run is not served what checked")

        lib(brokenLib)
        newProcess()
        assertEquals(listOf(libError, "app.mz 2:12: 'two' in module 'lib' has a type error (src/lib.mz:3:19) — fix it there"), said(failure(check(root, app))))

        lib(fixedLib)
        newProcess()
        assertTrue(check(root, app) is TypeChecker.TypeCheckResult.Success, "fixed, it checks")

        lib(brokenLib)
        newProcess()
        assertEquals(listOf(libError, "app.mz 2:12: 'two' in module 'lib' has a type error (src/lib.mz:3:19) — fix it there"), said(failure(check(root, app))))
    }

    @Test
    fun `in one process, an edit that fixes or breaks the module is seen`() {
        val app = "use lib::{ one, two }\n\nlet total = {} -> one + two\n"
        val root = project(brokenLib)
        fun lib(text: String) = Files.writeString(root.resolve("src/lib.mz"), text)
        assertEquals(2, said(failure(check(root, app))).size)
        lib(fixedLib)
        assertTrue(check(root, app) is TypeChecker.TypeCheckResult.Success, "fixed, it checks")
        lib(brokenLib)
        assertEquals(2, said(failure(check(root, app))).size)
        lib(fixedLib)
        assertTrue(check(root, app) is TypeChecker.TypeCheckResult.Success, "fixed again, it checks")
    }
}
