package com.mezze.language.langservice.diagnostics

import com.mezze.language.parser.MezzeParser
import com.mezze.language.typechecker.ModuleResolver
import com.mezze.language.typechecker.TypeChecker
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.nio.file.Paths
import kotlin.test.assertEquals

/**
 * A declaration with a syntax error is reported by its syntax error alone, as `mez check` and the editor read a file
 * ([ParseCascades]): nothing the checker says of the part of it recovery kept, nor of an impl's absence when the impl is
 * what did not parse. Each of these said a type error beside the syntax error (agent Q's syntax-damage sweep, 2026-12-17).
 */
class ParseCascadesTest {
    @BeforeEach
    fun setup() {
        ModuleResolver.clearCache()
        TypeChecker.clearCache()
    }

    /** What is said of [source] besides its syntax errors, as `CODE@line`. */
    private fun besides(source: String): List<String> {
        val text = source.trimIndent()
        val parsed = MezzeParser().parseWithRecovery(text, "test.mz")
        check(parsed.errors.isNotEmpty()) { "the source has a syntax error" }
        val result = ParseCascades.result(parsed, TypeChecker().checkParsedModule(parsed.module, Paths.get("."), enablePrelude = true), text)
        return (result as? TypeChecker.TypeCheckResult.Failure)?.errors.orEmpty().map { "${it.code.name.substringBefore('_')}@${it.loc?.startLine}" }
    }

    @Test
    fun `a match arm that does not parse says nothing of the match it is in`() = assertEquals(
        emptyList(),
        besides(
            """
            type Event = | Added { n: Int }, Removed { name: Str }, Cleared |

            let describe = { event: Event } -> match event is
              Added { n } -> "added"
              Removed { name } - "removed $(name)"
              Cleared -> "cleared"

            let other = 1
            """,
        ),
    )

    @Test
    fun `a constructor pattern cut short is not a bare constructor`() = assertEquals(
        emptyList(),
        besides(
            """
            type Shape = | Circle { r: Int }, Rect { w: Int, h: Int } |

            let area = { s: Shape } -> match s is
              Circle { r } -> r * r
              Rect { w, h -> w * h
            """,
        ),
    )

    @Test
    fun `a performer whose impl does not parse is not unknown where it is performed`() = assertEquals(
        emptyList(),
        besides(
            """
            effect Audit where {
              record: { msg: Str } -> {} <Audit>
            }

            impl Audit for Quiet where {
              record = { msg } -> {
            }

            let main = {} -> perform Quiet in Audit.record { msg = "m" }
            """,
        ),
    )

    @Test
    fun `an impl that does not parse is not missing where its ability is used`() = assertEquals(
        emptyList(),
        besides(
            """
            ability Area for 'a where { area: { it: 'a } -> Int }

            type Sq = { side: Int }

            impl Area for Sq where {
              area = { it } -> it.side * it.side +
            }

            let main = {} -> { side = 2 }.area {}
            """,
        ),
    )

    @Test
    fun `a declaration that uses a broken one inside an interpolation says nothing of it`() = assertEquals(
        emptyList(),
        besides(
            """
            let total = { xs: [Int]  -> xs.sum {}

            let show = {} -> "total: $(total { xs = [1] }.to_str {})"
            """,
        ),
    )

    @Test
    fun `a type error in a declaration that parsed is still said`() = assertEquals(
        listOf("T0210@6"),
        besides(
            """
            let broken = { x } -> do
              let g = x +
              g

            let fine: Int = 1
            let wrong: Int = "no"
            """,
        ),
    )
}
