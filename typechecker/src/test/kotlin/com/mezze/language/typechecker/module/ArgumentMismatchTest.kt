package com.mezze.language.typechecker.module

import com.mezze.language.parsedast.diagnostics.ErrorCode
import com.mezze.language.parser.MezzeParser
import com.mezze.language.store.InMemoryMezzeStore
import com.mezze.language.typechecker.ModuleResolver
import com.mezze.language.typechecker.TypeChecker
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.junit.jupiter.api.Test
import java.nio.file.Path
import kotlin.io.path.writeText

/**
 * A call whose argument does not fit names the INNERMOST wrong field and why, at that place in the call — never the
 * two whole function types (USER, 2026-12-12). Each case is checked with the function beside the call and imported
 * (cold and from the store warm): the words and the place are the same.
 */
class ArgumentMismatchTest {

    @TempDir
    lateinit var project: Path

    private val store = InMemoryMezzeStore()

    private val functions = """
        pub let update_name = { r, new_name } -> { ...r, name = new_name }
        pub let get_b = { r } -> r.a.b
        pub let closed_u = { u: { name: Str } } -> u.name
        pub let num = { n: Int } -> n
        pub let pick = { a: 'a, b: 'a } -> a
    """.trimIndent()

    private val importLine = "use fns::{ update_name, get_b, closed_u, num, pick }"

    @BeforeEach
    fun setUp() {
        TypeChecker.clearCache()
        ModuleResolver.clearCache()
        ModuleResolver.cacheStore = lazyOf(store)
        project.resolve("fns.mz").writeText(functions)
    }

    @AfterEach
    fun tearDown() {
        ModuleResolver.cacheStore = null
        TypeChecker.clearCache()
    }

    /** The one error [call] is reported with — message, hints, and where — in the module [where] says. */
    private fun error(call: String, where: String): Triple<TypeChecker.TypeCheckError, String, Int> {
        val (header, offset) = when (where) {
            "same" -> functions to functions.lines().size
            else -> importLine to 1
        }
        val src = "$header\nlet x = $call"
        val parse = { TypeChecker().checkParsedModule(MezzeParser().parseParsedModule(src, "app.mz"), project, enablePrelude = true) }
        if (where == "warm") { parse(); CheckedModuleCache.flush(); TypeChecker.clearCache(); ModuleResolver.clearCache() }
        val r = parse()
        CheckedModuleCache.flush()
        val f = r as? TypeChecker.TypeCheckResult.Failure ?: error("expected a rejection of $call, got $r")
        assertEquals(1, f.errors.size, "one error: ${f.errors.map { it.message }}")
        return Triple(f.errors.single(), src.lines()[offset], offset + 1)
    }

    /** [e] is at [line], over the first [snippet] on it (columns from 1, the end inclusive). */
    private fun assertAt(e: TypeChecker.TypeCheckError, line: Int, text: String, snippet: String) {
        val loc = e.loc!!
        val col = text.indexOf(snippet) + 1
        assertEquals(listOf(line, col, line, col + snippet.length - 1), listOf(loc.startLine, loc.startCol, loc.endLine, loc.endCol), "the place of: ${e.message}")
    }

    @ParameterizedTest @ValueSource(strings = ["same", "imported", "warm"])
    fun `a record without the field the function reads`(where: String) {
        val (e, text, line) = error("update_name { r = { age = 3 }, new_name = \"Bo\" }", where)
        assertEquals(ErrorCode.T0201_TYPE_MISMATCH, e.code)
        assertEquals("`r` has no field `name`", e.message)
        assertEquals(listOf("the record given for `r` has only `age`", "`update_name` needs `r` to have `name`"), e.hints)
        assertAt(e, line, text, "{ age = 3 }")
    }

    @ParameterizedTest @ValueSource(strings = ["same", "imported", "warm"])
    fun `a type a shared variable fixed from another argument`(where: String) {
        val (e, text, line) = error("update_name { r = { name = \"Al\" }, new_name = 1 }", where)
        assertEquals(ErrorCode.T0201_TYPE_MISMATCH, e.code)
        assertEquals("`new_name` must have the same type as `r.name` (Str), but this is Int", e.message)
        assertEquals(listOf("`update_name` takes `new_name` and `r.name` as one type, so a call cannot make them differ"), e.hints)
        assertAt(e, line, text, "1")
    }

    @ParameterizedTest @ValueSource(strings = ["same", "imported", "warm"])
    fun `a nested record without the field`(where: String) {
        val (e, text, line) = error("get_b { r = { a = { c = 1 } } }", where)
        assertEquals("`r.a` has no field `b`", e.message)
        // A function of the same module says where it reads the field: that read may be the misspelling, not the record.
        assertEquals(listOf("the record given for `r.a` has only `c`", "`get_b` needs `r.a` to have `b`"), e.hints)
        val reads = if (where == "same") listOf(2 to "`get_b` reads `r.a.b` here") else emptyList()
        assertEquals(reads, e.labels.map { it.loc.startLine to it.message })
        assertAt(e, line, text, "{ c = 1 }")
    }

    @ParameterizedTest @ValueSource(strings = ["same", "imported", "warm"])
    fun `an extra field passed to a closed parameter`(where: String) {
        val (e, text, line) = error("closed_u { u = { name = \"x\", age = 3 } }", where)
        assertEquals("`u` has a field `age` that `closed_u` does not take", e.message)
        assertEquals(listOf("`closed_u` takes `u` as exactly { name: Str }"), e.hints)
        assertAt(e, line, text, "age = 3")
    }

    @ParameterizedTest @ValueSource(strings = ["same", "imported", "warm"])
    fun `a plain argument of the wrong type`(where: String) {
        val (e, text, line) = error("num { n = \"x\" }", where)
        assertEquals("`n` must be Int, but this is Str", e.message)
        assertEquals(listOf("`num` takes `n` as Int"), e.hints)
        assertAt(e, line, text, "\"x\"")
    }

    @ParameterizedTest @ValueSource(strings = ["same", "imported", "warm"])
    fun `two arguments a written variable makes one type`(where: String) {
        val (e, text, line) = error("pick { a = 1, b = \"two\" }", where)
        assertEquals("`b` must have the same type as `a` (Int), but this is Str", e.message)
        assertAt(e, line, text, "\"two\"")
    }

    @Test
    fun `no whole function type is printed`() {
        val (e, _, _) = error("update_name { r = { age = 3 }, new_name = \"Bo\" }", "imported")
        assertTrue("->" !in e.message && e.hints.none { "->" in it }, "${e.message} / ${e.hints}")
    }
}
