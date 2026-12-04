package com.mezze.interpreter

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * A spawned task runs under the handlers its parent had installed. `cont.abort` in one of those ends the `perform`
 * block that installed the handler — the parent's — whether or not the task has a `perform` block of its own around
 * the call: an abort belongs to the handler that owns it. The task's own block is passed, as any other frame is.
 */
class InheritedHandlerAbortTest {
    private fun run(src: String): Any? = MezzeTestHelper.run(src.trimIndent())

    private val effects = """
        use std::effects::async::{ Async, LoomAsync, await }
        use std::effects::exception::{ Exception, ExceptionToResult }
        effect Stop where { stop: {} -> Int <Stop> }
        effect Count where { count: {} -> Int <Count> }
        impl Stop for Seven where { stop = {} -> cont.abort { val = 7 } }
        impl Count for Five where { count = {} -> cont.resume { val = 5 } }
    """.trimIndent()

    private fun awaited(task: String) = """
        perform LoomAsync in do
          let t = Async.spawn { f = {} -> $task }
          match await { p = t } is
            Ok { val } -> val + 1000
            Err { error } -> 0 - 1
    """.trimIndent()

    @Test
    fun `an inherited handler's abort ends the parent's block when the task has no block of its own`() =
        assertEquals(7L, run("$effects\nperform Seven in ${awaited("Stop.stop {} + 100")}"))

    @Test
    fun `an inherited handler's abort passes a block the task installed for another effect`() =
        assertEquals(7L, run("$effects\nperform Seven in ${awaited("(perform Five in (Stop.stop {} + Count.count {})) + 100")}"))

    @Test
    fun `a block the task installs for the same effect takes its own abort, and the inherited one still ends the parent's`() {
        assertEquals(1107L, run("$effects\n${awaited("(perform Seven in Stop.stop {}) + 100")}"))
        assertEquals(7L, run("$effects\nperform Seven in ${awaited("(perform Five in (Count.count {} + (perform Seven in Stop.stop {}) + Stop.stop {})) + 100")}"))
    }

    @Test
    fun `an exception thrown inside a task's own block reaches the handler the task inherited`() = assertEquals(
        "boom",
        run("""
            $effects
            let main = {} -> do
              let r = perform ExceptionToResult in perform LoomAsync in do
                let t = Async.spawn { f = {} -> perform Five in do
                  Exception.throw { error = "boom" }
                  Count.count {} }
                let v = match await { p = t } is
                  Ok { val } -> val + 1000
                  Err { error } -> 0 - 1
                Ok { val = v }
              match r is
                Ok { val } -> val.to_str {}
                Err { error } -> error
            main {}
        """),
    )
}
