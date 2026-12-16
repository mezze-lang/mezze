package com.mezze.language.typechecker

import com.mezze.language.parsedast.diagnostics.ErrorCode
import com.mezze.language.parsedast.diagnostics.WarningCode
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
 * A module with syntax errors still exports what parsed. An importer of a name that parsed gets
 * it and nothing to say of it; of a name whose declaration did not parse (or uses one that did
 * not), one error at the import that says where the syntax error is — never "undefined" at its
 * uses. The importer is told once, at its `use`, that the module is incomplete; the module's
 * syntax errors are its errors, so the check still fails. A real project (`Mezze.toml` + `src/`).
 *
 * What parsed of a broken module is never kept as if it were the module: fixed, its importers
 * check against the whole of it; broken again, the errors come back — across runs, with checked
 * modules kept in a store.
 */
class IncompleteImportTest {
    @TempDir lateinit var dir: Path

    @BeforeEach fun setUp() {
        ModuleResolver.cacheStore = lazyOf(InMemoryMezzeStore())
        ModuleResolver.compilerTag = "test-incomplete"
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

    private val brokenLib = "pub let one = 1\n\npub let two = (1 +\n\npub let three = two + 1\n\npub let four = one + 3\n"
    private val fixedLib = "pub let one = 1\n\npub let two = (1 + 1)\n\npub let three = two + 1\n\npub let four = one + 3\n"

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
        assertTrue(r is TypeChecker.TypeCheckResult.Failure, "the check fails while lib has syntax errors: $r")
        return r as TypeChecker.TypeCheckResult.Failure
    }

    /** Each error as `file line:col: first line of its message`. */
    private fun said(r: TypeChecker.TypeCheckResult.Failure) = r.errors.map { e ->
        "${e.loc?.file?.substringAfterLast('/')} ${e.loc?.startLine}:${e.loc?.startCol}: ${e.message.lines().first()}"
    }

    private val libError = "lib.mz 3:18: Expected expression after '+' operator"

    @Test
    fun `importing names that parsed - the importer's code is clean, the module's syntax error is its own, and a warning at the use says so`() {
        val root = project(brokenLib)
        val r = failure(check(root, "use lib::{ one, four }\n\nlet total = {} -> one + four\n"))
        assertEquals(listOf(libError), said(r))
        val w = r.warnings.single { it.code == WarningCode.W0601_IMPORTED_MODULE_INCOMPLETE }
        assertEquals("Module 'lib' has 1 syntax error (src/lib.mz:3:18): what does not parse there is missing from it until it is fixed", w.message)
        assertEquals(1, w.loc?.startLine)
    }

    @Test
    fun `importing a name that did not parse, or uses one that did not - one error at the import, none at its uses`() {
        val root = project(brokenLib)
        val r = failure(check(root, "use lib::{ one, two, three }\n\nlet total = {} -> one + two + three\nlet again = {} -> two\n"))
        assertEquals(listOf(
            libError,
            "app.mz 1:17: 'two' in module 'lib' has a syntax error (src/lib.mz:3:18) — fix it there",
            "app.mz 1:22: 'three' in module 'lib' uses 'two', which has a syntax error (src/lib.mz:3:18) — fix it there",
        ), said(r))
        assertTrue(r.errors.none { it.code == ErrorCode.V0702_UNDEFINED_VARIABLE }, said(r).toString())
        assertEquals(1, r.warnings.count { it.code == WarningCode.W0601_IMPORTED_MODULE_INCOMPLETE }, "said once")
    }

    @Test
    fun `a whole-module use reaches what parsed, and a broken name is said where it is used`() {
        val root = project(brokenLib)
        val r = failure(check(root, "use lib\n\nlet total = {} -> lib::one + lib::two + lib::four\n"))
        assertEquals(listOf(
            libError,
            "app.mz 3:30: 'two' in module 'lib' has a syntax error (src/lib.mz:3:18) — fix it there",
        ), said(r))
    }

    @Test
    fun `a clean module between - its importer gets it as checked, and is told why it is incomplete`() {
        val root = project(brokenLib, "mid.mz" to "use lib::{ one }\n\npub let more = one + 1\n")
        val r = failure(check(root, "use mid::{ more }\n\nlet total = {} -> more + 1\n"))
        assertEquals(listOf(libError), said(r))
        assertEquals(
            "Module 'mid' imports 'lib', which has 1 syntax error (src/lib.mz:3:18): it was checked against what parsed there",
            r.warnings.single { it.code == WarningCode.W0601_IMPORTED_MODULE_INCOMPLETE }.message,
        )
    }

    @Test
    fun `importing the broken module both directly and through another, each error is said once and each use counts it`() {
        val root = project(brokenLib, "mid.mz" to "use lib::{ one }\n\npub let more = one + 1\n")
        val r = failure(check(root, "use mid::{ more }\nuse lib::{ four }\n\nlet total = {} -> more + four\n"))
        assertEquals(listOf(libError), said(r))
        assertEquals(
            listOf(
                "Module 'mid' imports 'lib', which has 1 syntax error (src/lib.mz:3:18): it was checked against what parsed there",
                "Module 'lib' has 1 syntax error (src/lib.mz:3:18): what does not parse there is missing from it until it is fixed",
            ),
            r.warnings.filter { it.code == WarningCode.W0601_IMPORTED_MODULE_INCOMPLETE }.map { it.message },
        )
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
        lib("pub let one = 1\n\npub let two = (1 + 1)\n\nlet x = (1 +\n")
        newProcess()
        assertEquals(listOf("lib.mz 5:12: Expected expression after '+' operator"), said(failure(check(root, app))))
        newProcess()
        assertEquals(listOf("lib.mz 5:12: Expected expression after '+' operator"), said(failure(check(root, app))), "a second run is not served what parsed")

        lib(brokenLib)
        newProcess()
        assertEquals(listOf(libError, "app.mz 2:12: 'two' in module 'lib' has a syntax error (src/lib.mz:3:18) — fix it there"), said(failure(check(root, app))))

        lib(fixedLib)
        newProcess()
        assertTrue(check(root, app) is TypeChecker.TypeCheckResult.Success, "fixed, it checks")

        lib(brokenLib)
        newProcess()
        assertEquals(listOf(libError, "app.mz 2:12: 'two' in module 'lib' has a syntax error (src/lib.mz:3:18) — fix it there"), said(failure(check(root, app))))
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
    }
}
