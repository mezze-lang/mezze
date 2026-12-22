package com.mezze.interpreter

import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * An argument is evaluated exactly once, whatever the lambda it is passed to does with it.
 *
 * Mono specialises a higher-order function on a lambda passed to it and SPLICES the lambda's body
 * in (TypeSubstitution.betaReduce), substituting each argument expression for its parameter. That
 * evaluates an argument once per use of its parameter: never, for a parameter the body ignores,
 * twice for one it reads twice. Sound for `acc`, `x`, `__native_seq_get_unchecked { xs, i }`; wrong
 * for an argument with an effect. It dropped the `await` that `fold_concurrent_ordered` passes its
 * `step` as `r` whenever `step` ignored `r`, so the fold never waited for its tasks — IterCursorTest's
 * "bounded work" test then saw 0 files about half the time on the carrier path, which looked like a
 * timing flake. The splice now keeps the plain call when any argument is effectful.
 */
class ClosureSpliceArgumentEffectsTest {

    @BeforeEach
    fun setUp() {
        com.mezze.language.typechecker.ModuleResolver.clearCache()
        com.mezze.language.typechecker.TypeChecker.clearCache()
    }

    private fun output(src: String): String = MezzeTestHelper.runWithOutput(src.trimIndent()).output().trim()

    @Test
    fun `an effectful argument the lambda ignores still runs`() = assertEquals(
        "SIDE",
        output("""
            use std::effects::log::{ Console, println }
            let h = { k } -> k { a = 1, r = println { msg = "SIDE" } }
            perform Console in h { k = { a, r } -> a }
        """),
    )

    @Test
    fun `an effectful argument the lambda reads twice runs once`() = assertEquals(
        2L,
        MezzeTestHelper.asLong(MezzeTestHelper.run("""
            use std::effects::async::{ LoomAsync }
            use std::effects::async::atom::{ atom, swap }
            let h = { k, c } -> k { r = swap { atom = c, f = { current } -> current + 1 } }
            perform LoomAsync in do
              let c = atom { val = 0 }
              h { k = { r } -> r + r, c = c }
        """.trimIndent())),
    )

    @Test
    fun `fold_concurrent_ordered awaits every result even when step ignores it`() = assertEquals(
        4L,
        MezzeTestHelper.asLong(MezzeTestHelper.run("""
            use std::collections::{ iter, seq }
            use std::int
            use std::effects::async::{ Async, LoomAsync, fold_concurrent_ordered, sleep }
            use std::effects::time::{ SystemTime }
            use std::effects::early_return::{ EarlyReturn, return }
            use std::effects::filesystem::{ MemoryDisk, FileSystem, MemoryFileSystem, write_text, WriteMode }
            perform SystemTime in perform MemoryDisk in perform MemoryFileSystem in perform LoomAsync in do
              FileSystem.create_directory { path = "/seen" }
              perform EarlyReturn in do
                fold_concurrent_ordered {
                  it = iter::unfold { state = 0, step = { s } -> Yield { val = s, next = s + 1 } },
                  f = { x } -> do
                    sleep { ms = 30 }
                    write_text { path = "/seen/$(int::to_str { n = x })", text = "1" },
                  max_in_flight = 2,
                  init = 0,
                  step = { acc, r } -> if acc + 1 == 4 then return { val = {} } else acc + 1,
                }
                {}
              match FileSystem.list { path = "/seen" } is
                Ok { val = names } -> seq::size { xs = names }
                Err { ... } -> 0 - 1
        """.trimIndent())),
    )

    @Test
    fun `pure arguments are still spliced and give the same answer`() = assertEquals(
        "7",
        output("""
            use std::effects::log::{ Console, println }
            use std::int
            let h = { k, x, y } -> k { a = x, b = y }
            perform Console in println { msg = int::to_str { n = h { k = { a, b } -> a - b, x = 10, y = 3 } } }
        """),
    )
}
