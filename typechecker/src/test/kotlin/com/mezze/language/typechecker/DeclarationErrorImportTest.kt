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
 * A module whose error is in a declaration other than a `let` — a type, a variant, a newtype, an ability,
 * an effect, an impl, a performer, a top-level expression — still exports what checked, as one whose
 * `let`s failed does (TypeErrorImportTest). The failed declaration, and what uses it (a function whose
 * signature mentions a failed type, an impl for it, a performer of a failed effect, a `let` that needs a
 * failed impl), are missing: an importer of one gets one error at the import that says where the fault is,
 * and a use of a failed impl's operation is said as that impl's fault, never as an impl to write. Nothing
 * at the importer's uses is "undefined" or "unknown". An import cycle is said once, with its modules.
 * A real project (`Mezze.toml` + `src/`).
 */
class DeclarationErrorImportTest {
    @TempDir lateinit var dir: Path

    @BeforeEach fun setUp() {
        ModuleResolver.cacheStore = lazyOf(InMemoryMezzeStore())
        ModuleResolver.compilerTag = "test-declaration-error-import"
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
        assertTrue(r is TypeChecker.TypeCheckResult.Failure, "the check fails while lib has errors: $r")
        return r as TypeChecker.TypeCheckResult.Failure
    }

    /** Each error as `file line:col: code` (an M0804 as its first line). */
    private fun said(r: TypeChecker.TypeCheckResult.Failure) = r.errors.map { e ->
        "${e.loc?.file?.substringAfterLast('/')} ${e.loc?.startLine}:${e.loc?.startCol}: ${if (e.code == ErrorCode.M0804_MODULE_HAS_ERRORS || e.code == ErrorCode.M0802_CIRCULAR_DEPENDENCY) e.message.lines().first() else e.code.display()}"
    }

    private fun warned(r: TypeChecker.TypeCheckResult.Failure) =
        r.warnings.filter { it.code == WarningCode.W0601_IMPORTED_MODULE_INCOMPLETE }.map { it.message }

    /** No use in the importer says a name is undefined, or a type unknown, or that an impl is to be written. */
    private fun noCascade(r: TypeChecker.TypeCheckResult.Failure) {
        val app = r.errors.filter { it.loc?.file?.endsWith("lib.mz") != true }
        assertTrue(app.none { it.code == ErrorCode.V0702_UNDEFINED_VARIABLE || it.code == ErrorCode.T0213_UNKNOWN_TYPE ||
            it.code == ErrorCode.V0402_ABILITY_NOT_SATISFIED || it.code == ErrorCode.T0205_FIELD_NOT_FOUND }, said(r).toString())
    }

    private fun incomplete(at: String) = "Module 'lib' has 1 type error (src/lib.mz:$at): its declarations that failed to check are missing until it is fixed"

    @Test
    fun `a record type that fails - it and what mentions it are missing, the rest imports`() {
        val root = project("pub let one = 1\n\npub type Box = { v: Nope }\n\npub let unbox = {b: Box} -> b.v\n\npub let four = one + 3\n")
        val r = failure(check(root, "use lib::{ one, Box, unbox, four }\n\nlet total = {} -> one + four\nlet u = {b: Box} -> unbox { b = b }\n"))
        assertEquals(listOf(
            "lib.mz 3:21: T0213",
            "app.mz 1:17: 'Box' in module 'lib' has a type error (src/lib.mz:3:21) — fix it there",
            "app.mz 1:22: 'unbox' in module 'lib' uses 'Box', which has a type error (src/lib.mz:3:21) — fix it there",
        ), said(r))
        noCascade(r)
        assertEquals(listOf(incomplete("3:21")), warned(r), "said once, at the use")
    }

    @Test
    fun `a variant that fails - its constructors and what matches on it are missing`() {
        val root = project("pub let one = 1\n\npub type Shape = | Circle { r: Nope }, Square { n: Int } |\n\npub let area = {s: Shape} -> match s is\n  Circle { r } -> 1\n  Square { n } -> n\n")
        val r = failure(check(root, "use lib::{ one, Shape, area }\n\nlet total = {} -> one + 1\nlet a = {} -> area { s = Square { n = 2 } }\n"))
        assertEquals(listOf(
            "lib.mz 3:32: T0213",
            "app.mz 1:17: 'Shape' in module 'lib' has a type error (src/lib.mz:3:32) — fix it there",
            "app.mz 1:24: 'area' in module 'lib' uses 'Shape', which has a type error (src/lib.mz:3:32) — fix it there",
        ), said(r))
        noCascade(r)
    }

    @Test
    fun `a newtype that fails - what wraps a value in it is missing`() {
        val root = project("pub let one = 1\n\nnewtype Id = Nope\n\npub let mkId = {n: Int} -> Id.(n)\n")
        val r = failure(check(root, "use lib::{ one, mkId }\n\nlet total = {} -> one + 1\nlet i = {} -> mkId { n = 1 }\n"))
        assertEquals(listOf(
            "lib.mz 3:14: T0213",
            "app.mz 1:17: 'mkId' in module 'lib' uses 'Id', which has a type error (src/lib.mz:3:14) — fix it there",
        ), said(r))
        noCascade(r)
    }

    @Test
    fun `an ability that fails - it is missing, and what calls its operation`() {
        val root = project("pub let one = 1\n\nability Measure for 'a where {\n  measure: {it: 'a} -> Nope\n}\n\npub let twice = {n: Int} -> n * 2\n\npub let m = {n: Int} -> n.measure {}\n")
        val r = failure(check(root, "use lib::{ one, Measure, twice, m }\n\nlet total = {} -> one + twice { n = 2 }\n"))
        assertEquals(listOf(
            "lib.mz 4:24: T0213",
            "app.mz 1:17: 'Measure' in module 'lib' has a type error (src/lib.mz:4:24) — fix it there",
            "app.mz 1:33: 'm' in module 'lib' uses 'Measure', which has a type error (src/lib.mz:4:24) — fix it there",
        ), said(r))
        noCascade(r)
    }

    @Test
    fun `an effect that fails - it is missing, and its performers`() {
        val root = project("pub let one = 1\n\neffect Log where {\n  log: {msg: Nope} -> {}\n}\n\nimpl Log for Quiet where {\n  log = {msg} -> {}\n}\n\npub let twice = {n: Int} -> n * 2\n")
        val r = failure(check(root, "use lib::{ one, Log, Quiet, twice }\n\nlet total = {} -> one + twice { n = 2 }\n"))
        assertEquals(listOf(
            "lib.mz 4:14: T0213",
            "app.mz 1:17: 'Log' in module 'lib' has a type error (src/lib.mz:4:14) — fix it there",
            "app.mz 1:22: 'Quiet' in module 'lib' uses 'Log', which has a type error (src/lib.mz:4:14) — fix it there",
        ), said(r))
        noCascade(r)
    }

    @Test
    fun `a performer that fails - it is missing, the effect it performs is not`() {
        val root = project("pub let one = 1\n\neffect Log where {\n  log: {msg: Str} -> {}\n}\n\nimpl Log for Console where {\n  log = {msg} -> 1 + \"a\"\n}\n\npub let twice = {n: Int} -> n * 2\n")
        val r = failure(check(root, "use lib::{ one, Log, Console, twice }\n\nlet total = {} -> one + twice { n = 2 }\n"))
        assertEquals(listOf(
            "lib.mz 8:22: V0402",
            "app.mz 1:22: 'Console' in module 'lib' has a type error (src/lib.mz:8:22) — fix it there",
        ), said(r))
        noCascade(r)
    }

    private val brokenImpl = "pub let one = 1\n\npub type Box = { v: Int }\n\nability Measure for 'a where {\n  measure: {it: 'a} -> Int\n}\n\n" +
        "impl Measure for Box where {\n  measure = {it} -> it.v + \"a\"\n}\n\npub let sized = {b: Box} -> b.measure {}\n\npub let twice = {n: Int} -> n * 2\n"
    private val fixedImpl = brokenImpl.replace("it.v + \"a\"", "it.v + 1")

    @Test
    fun `an impl that fails - a call of its operation on that type, here or in the module, says where the impl fails`() {
        val root = project(brokenImpl)
        val r = failure(check(root, "use lib::{ one, Box, Measure, twice, sized }\n\nlet total = {} -> one + twice { n = 2 }\nlet s = {b: Box} -> b.measure {}\n"))
        assertEquals(listOf(
            "lib.mz 10:28: V0402",
            "app.mz 1:38: 'sized' in module 'lib' uses 'impl Measure for Box', which has a type error (src/lib.mz:10:28) — fix it there",
            "app.mz 4:21: 'impl Measure for Box' in module 'lib' has a type error (src/lib.mz:10:28) — fix it there",
        ), said(r))
        noCascade(r)
        assertEquals(listOf(incomplete("10:28")), warned(r))
    }

    @Test
    fun `a type and an impl that fail - the impl's fault, found once the type is left out, is said as well`() {
        // An unknown type stops the first check before its impls are checked: the one without it finds the impl's.
        val root = project(brokenImpl.replace("pub let one = 1\n", "pub let one = 1\n\npub type Bad = { w: Nope }\n"))
        val r = failure(check(root, "use lib::{ one, Bad, Box, Measure }\n\nlet s = {b: Box} -> b.measure {} + one\n"))
        assertEquals(listOf(
            "lib.mz 3:21: T0213",
            "lib.mz 12:28: V0402",
            "app.mz 1:17: 'Bad' in module 'lib' has a type error (src/lib.mz:3:21) — fix it there",
            "app.mz 3:21: 'impl Measure for Box' in module 'lib' has a type error (src/lib.mz:12:28) — fix it there",
        ), said(r))
        noCascade(r)
        assertEquals(listOf("Module 'lib' has 2 type errors (src/lib.mz:3:21, and more): its declarations that failed to check are missing until it is fixed"), warned(r))
    }

    @Test
    fun `an inherent impl that fails - a call of its method says where the impl fails`() {
        val root = project("pub let one = 1\n\npub type Box = { v: Int }\n\nimpl Box where {\n  grow = {it} -> it.v + \"a\"\n}\n\npub let twice = {n: Int} -> n * 2\n")
        val r = failure(check(root, "use lib::{ one, Box, twice }\n\nlet total = {} -> one + twice { n = 2 }\nlet s = {b: Box} -> b.grow {}\n"))
        assertEquals(listOf(
            "lib.mz 6:25: V0402",
            "app.mz 4:21: 'impl Box' in module 'lib' has a type error (src/lib.mz:6:25) — fix it there",
        ), said(r))
        noCascade(r)
    }

    @Test
    fun `a top-level expression that fails - every declaration imports`() {
        val root = project("pub let one = 1\n\n1 + \"a\"\n\npub let twice = {n: Int} -> n * 2\n")
        val r = failure(check(root, "use lib::{ one, twice }\n\nlet total = {} -> one + twice { n = 2 }\n"))
        assertEquals(listOf("lib.mz 3:5: V0402"), said(r))
        assertEquals(listOf(incomplete("3:5")), warned(r))
    }

    @Test
    fun `a whole-module use reaches what checked, and a failed type named through it is said where it is`() {
        val root = project("pub let one = 1\n\npub type Box = { v: Nope }\n")
        val r = failure(check(root, "use lib\n\nlet total = {} -> lib::one + 1\nlet u = {b: lib::Box} -> b\n"))
        assertEquals(listOf(
            "lib.mz 3:21: T0213",
            "app.mz 4:13: 'Box' in module 'lib' has a type error (src/lib.mz:3:21) — fix it there",
        ), said(r))
        noCascade(r)
    }

    @Test
    fun `an import cycle is said once, with its modules, and nothing it names is undefined`() {
        val root = project("use mid::{ x }\n\npub let one = 1\n", "mid.mz" to "use lib::{ one }\n\npub let x = 2\nlet y = {} -> one + 1\n")
        val r = failure(check(root, "use lib::{ one }\nuse mid\n\nlet total = {} -> one + mid::x\n"))
        assertEquals(listOf(
            "lib.mz 1:1: Circular dependency detected: lib -> mid -> lib",
            "app.mz 1:1: Module 'lib' is in an import cycle (lib -> mid -> lib): nothing of it is imported until the cycle is broken",
            "app.mz 2:1: Module 'mid' is in an import cycle (lib -> mid -> lib): nothing of it is imported until the cycle is broken",
        ), said(r))
        noCascade(r)
    }

    @Test
    fun `a module whose fault is no one declaration's fails as a whole, and says so - nothing undefined at its uses`() {
        // Its fault is in a `use`: no declaration of it can be left out for that.
        val root = project("use nowhere::{ thing }\n\npub let one = 1\n")
        val r = failure(check(root, "use lib::{ one }\n\nlet total = {} -> one + 1\n"))
        val atUse = said(r).filter { it.startsWith("app.mz") }
        assertEquals(listOf("app.mz 1:1: Module 'lib' has 1 error (src/lib.mz:1:5) that no one declaration of it can be left out for: nothing of it is imported until it is fixed"), atUse)
        noCascade(r)
    }

    @Test
    fun `fixed, its importers check against all of it, and broken again, its errors come back - run after run`() {
        val app = "use lib::{ Box, Measure, sized }\n\nlet s = {b: Box} -> b.measure {} + sized { b = b }\n"
        val root = project(fixedImpl)
        fun lib(text: String) = Files.writeString(root.resolve("src/lib.mz"), text)
        val broken = listOf(
            "lib.mz 10:28: V0402",
            "app.mz 1:26: 'sized' in module 'lib' uses 'impl Measure for Box', which has a type error (src/lib.mz:10:28) — fix it there",
            "app.mz 3:21: 'impl Measure for Box' in module 'lib' has a type error (src/lib.mz:10:28) — fix it there",
        )

        assertTrue(check(root, app) is TypeChecker.TypeCheckResult.Success, "whole, it checks")
        newProcess()
        assertTrue(check(root, app) is TypeChecker.TypeCheckResult.Success, "and again, from what was kept")

        lib(brokenImpl)
        newProcess()
        assertEquals(broken, said(failure(check(root, app))))
        newProcess()
        assertEquals(broken, said(failure(check(root, app))), "a second run is not served what checked")

        lib(fixedImpl)
        newProcess()
        assertTrue(check(root, app) is TypeChecker.TypeCheckResult.Success, "fixed, it checks")

        lib(brokenImpl)
        newProcess()
        assertEquals(broken, said(failure(check(root, app))))
    }

    @Test
    fun `in one process, an edit that fixes or breaks a type is seen`() {
        val app = "use lib::{ Box, unbox }\n\nlet u = {b: Box} -> unbox { b = b }\n"
        val brokenLib = "pub type Box = { v: Nope }\n\npub let unbox = {b: Box} -> b.v\n"
        val fixedLib = "pub type Box = { v: Int }\n\npub let unbox = {b: Box} -> b.v\n"
        val root = project(brokenLib)
        fun lib(text: String) = Files.writeString(root.resolve("src/lib.mz"), text)
        val broken = listOf(
            "lib.mz 1:21: T0213",
            "app.mz 1:12: 'Box' in module 'lib' has a type error (src/lib.mz:1:21) — fix it there",
            "app.mz 1:17: 'unbox' in module 'lib' uses 'Box', which has a type error (src/lib.mz:1:21) — fix it there",
        )
        assertEquals(broken, said(failure(check(root, app))))
        lib(fixedLib)
        assertTrue(check(root, app) is TypeChecker.TypeCheckResult.Success, "fixed, it checks")
        lib(brokenLib)
        assertEquals(broken, said(failure(check(root, app))))
        lib(fixedLib)
        assertTrue(check(root, app) is TypeChecker.TypeCheckResult.Success, "fixed again, it checks")
    }
}
