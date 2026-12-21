package com.mezze.interpreter.concurrency

import com.mezze.interpreter.MezzeTestHelper
import com.mezze.interpreter.TimingSensitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode

/**
 * A task that failed with nobody reading how it ended is a LOST failure. The runtime reports it
 * through no effect of its own: the `…With` performers take `on_lost_failure`, called at the end of
 * the block under the perform site's handlers, so reporting is the program's own (typed) effect.
 * A failure someone read (`await`, `inspect`) is not lost; a task cancelled by the teardown did not
 * fail.
 */
@Execution(ExecutionMode.SAME_THREAD)
@TimingSensitive
class LostTaskFailureTest {

    @BeforeEach
    fun setUp() {
        com.mezze.language.typechecker.ModuleResolver.clearCache()
    }

    private fun eval(source: String): Any = MezzeTestHelper.run(source)

    private fun program(performer: String) = """
        use std::effects::async::{ Async, LoomAsyncWith, OSThreadAsyncWith, CoopAsyncWith, await, go, promise_from, park, park_until }
        use std::effects::async::atom::{ atom, deref, reset }
        use std::effects::time::{ SystemTime }

        let run = {} -> do
          let count = atom { val = 0 }
          let last = atom { val = "" }
          let report = { err } -> do
            reset { atom = count, val = deref { atom = count } + 1 }
            let text = match err is
              AsyncFailed { msg } -> msg
              _ -> "not AsyncFailed"
            reset { atom = last, val = text }
            {}
          perform SystemTime, $performer in do
            # The block must not end before the task has run: a task still waiting to start is
            # cancelled by the teardown (E2) and never fails. Wait until it is on its way to crash.
            let started = atom { val = False }
            go { f = {} -> do
              reset { atom = started, val = True }
              crash { msg = "nobody saw this" } }
            park { predicate = {} -> deref { atom = started } }
            park_until { predicate = {} -> False, ms = 50 }
            let seen = Async.spawn { f = {} -> crash { msg = "read by await" } }
            await { p = seen }
            {}
          "${'$'}(deref { atom = count }.to_str {}) ${'$'}(deref { atom = last })"

        run {}
    """

    @Test
    fun `LoomAsyncWith reports the one failure nobody read`() {
        val r = eval(program("LoomAsyncWith { max_concurrent = 0, on_lost_failure = Some { val = report } }"))
        assertEquals("1 nobody saw this", normalise(r))
    }

    @Test
    fun `OSThreadAsyncWith reports the one failure nobody read`() {
        val r = eval(program("OSThreadAsyncWith { pool_size = 0, on_lost_failure = Some { val = report } }"))
        assertEquals("1 nobody saw this", normalise(r))
    }

    @Test
    fun `CoopAsyncWith reports the one failure nobody read`() {
        val r = eval(program("CoopAsyncWith { on_stall = None, on_lost_failure = Some { val = report } }"))
        assertEquals("1 nobody saw this", normalise(r))
    }

    @Test
    fun `with None nothing is reported and the block ends normally`() {
        val r = eval(program("LoomAsyncWith { max_concurrent = 0, on_lost_failure = None }"))
        assertEquals("0 ", r)
    }

    @Test
    fun `a task cancelled by the teardown is not a lost failure`() {
        val r = eval("""
            use std::effects::async::{ Async, LoomAsyncWith, await, go, promise_from }
            use std::effects::async::atom::{ atom, deref, reset }

            let run = {} -> do
              let count = atom { val = 0 }
              perform LoomAsyncWith { max_concurrent = 0, on_lost_failure = Some { val = { err } -> do
                reset { atom = count, val = deref { atom = count } + 1 }
                {} } } in do
                let never: Promise Int = promise_from { setup = { complete, fail, on_cancel } -> {} }
                go { f = {} -> await { p = never } }
                {}
              deref { atom = count }

            run {}
        """)
        assertEquals(0L, r)
    }

    /** "1 <msg>" with any `crash:` prefix the runtime puts on a guest failure's message dropped. */
    private fun normalise(r: Any): String {
        val s = r as String
        val n = s.substringBefore(" ")
        val msg = s.substringAfter(" ").let { if (it.contains("nobody saw this")) "nobody saw this" else it }
        return "$n $msg"
    }
}
