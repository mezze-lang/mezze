package com.mezze.language.typechecker

import com.mezze.language.parser.MezzeParser
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/**
 * B-28: an `otherwise { routes, fallback }` whose fallback answered the wrong type — `not_found {}`
 * leaves `body` out, which is a curried function, not a Response — was reported as
 * "`routes.sockets` must be [{ … }], but it is [{ … }]" with TWO IDENTICAL printed types: the field
 * walk stopped at the first field unequal as data (a row variable the printer does not show) and never
 * reached `fallback`. Found writing `bench/cases/httpio`, 2026-12-21.
 */
class FieldMismatchBlameTest {
    @TempDir lateinit var dir: Path

    @BeforeEach fun setUp() { TypeChecker.clearCache(); ModuleResolver.clearCache() }
    @AfterEach fun tearDown() { TypeChecker.clearCache(); ModuleResolver.clearCache() }

    private fun message(fallback: String): String {
        val src = """
            use std::effects::http::{ route, otherwise, response_status, not_found }

            pub let app = otherwise {
              routes = route { method = Get, path = "/plain", handler = { m } -> response_status { code = 200, body = "ok" } },
              fallback = $fallback,
            }
        """.trimIndent() + "\n"
        val r = TypeChecker().checkParsedModule(MezzeParser().parseParsedModule(src, "app.mz"), dir, enablePrelude = true)
        val errors = (r as? TypeChecker.TypeCheckResult.Failure)?.errors ?: emptyList()
        assertTrue(errors.isNotEmpty(), "the wrong fallback must be an error")
        return errors.joinToString("\n") { it.message }
    }

    @Test
    fun `a curried fallback is blamed on fallback, not on routes`() {
        val m = message("{ req } -> not_found {}")
        assertTrue("routes.sockets" !in m, "blamed a field that does not differ: $m")
        assertTrue("fallback" in m, "should name the field that differs: $m")
    }

    @Test
    fun `a fallback of the wrong value type is blamed on fallback`() {
        val m = message("{ req } -> 3")
        assertTrue("routes.sockets" !in m, "blamed a field that does not differ: $m")
    }
}
