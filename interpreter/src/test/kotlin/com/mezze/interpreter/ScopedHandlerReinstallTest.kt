package com.mezze.interpreter

import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * A SCOPED handler (one with initialize_scope / finalize_scope) re-installed per use keeps its perform sites'
 * cached dispatch when the effect still resolves to the same handler record (2026-12-22 — as simple handlers
 * since 2026-12-21). Soundness: a DIFFERENT scoped handler for the same effect installed in between must still
 * be the one that answers. Each body calls a helper so the install is not elided.
 */
class ScopedHandlerReinstallTest {

    @BeforeEach
    fun setUp() {
        com.mezze.language.typechecker.ModuleResolver.clearCache()
    }

    private fun run(src: String): Any = MezzeTestHelper.run(src.trimIndent() + "\n")

    @Test fun `two scoped handlers interleaved per call each answer for their own installs`() =
        assertEquals(10300L, run("""
            effect Tag where {
              tag: {} -> Int <Tag>
            }
            impl Tag for TagA where {
              initialize_scope = {} -> {},
              finalize_scope = {} -> {},
              tag = {} -> 1,
            }
            impl Tag for TagB where {
              initialize_scope = {} -> {},
              finalize_scope = {} -> {},
              tag = {} -> 100,
            }
            let ask = {} -> Tag.tag {}
            let use_a = {} -> perform TagA in ask {}
            let use_b = {} -> perform TagB in ask {}
            let go = { i, acc } -> if i <= 0 then acc
              else go { i = i - 1, acc = acc + use_a {} + (if i % 3 == 0 then use_b {} else 0) }
            go { i = 300, acc = 0 }
        """))

    @Test fun `a scoped handler nested inside another of the same effect answers inside, the outer after`() =
        assertEquals(1101L, run("""
            effect Tag where {
              tag: {} -> Int <Tag>
            }
            impl Tag for TagA where {
              initialize_scope = {} -> {},
              finalize_scope = {} -> {},
              tag = {} -> 1,
            }
            impl Tag for TagB where {
              initialize_scope = {} -> {},
              finalize_scope = {} -> {},
              tag = {} -> 100,
            }
            let ask = {} -> Tag.tag {}
            let f = {} -> perform TagA in do
              let before = ask {}
              let inner = perform TagB in ask {}
              let after = ask {}
              before + inner * 11 + after - 1
            f {}
        """))
}
