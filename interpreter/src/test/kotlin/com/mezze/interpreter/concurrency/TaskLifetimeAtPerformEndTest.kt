package com.mezze.interpreter.concurrency

import com.mezze.interpreter.MezzeTestHelper
import com.mezze.interpreter.TimingSensitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode

/**
 * No task outlives the `perform` block that started it. What happens to one still running when the
 * block ends is the performer's choice, and each promises only what it can deliver:
 *
 *  - LoomAsync cancels it (CancelScopeTeardown) and waits until it has stopped: its tasks spend their
 *    time parked, where a cancel is noticed.
 *  - OSThreadAsync waits for it to finish: its tasks compute and would not notice a cancel.
 *  - CoopAsync cancels and drains (TaskMachine teardown), unchanged.
 *
 * Before this, Loom and OS-thread `finalize_scope` only forgot the tasks, which kept running after
 * the block (and its handlers) had ended. The promise is handed out of the block so the test can
 * look at it afterwards.
 */
@Execution(ExecutionMode.SAME_THREAD)
@TimingSensitive
class TaskLifetimeAtPerformEndTest {

    @BeforeEach
    fun setUp() {
        com.mezze.language.typechecker.ModuleResolver.clearCache()
    }

    private fun eval(source: String): Any = MezzeTestHelper.run(source)

    @Test
    fun `LoomAsync cancels a task still waiting when the block ends`() {
        val result = eval("""
            use std::effects::async::{ Async, LoomAsync, await, inspect, promise_from }

            let escaped = {} -> perform LoomAsync in do
              let never: Promise Int = promise_from { setup = { complete, fail, on_cancel } -> {} }
              Async.spawn { f = {} -> match await { p = never } is
                Ok { val } -> val
                Err { ... } -> 0 }

            match inspect { p = escaped {} } is
              PromiseFailed { err = AsyncCancelled { reason = CancelScopeTeardown } } -> "teardown"
              PromiseFailed { ... } -> "failed otherwise"
              PromiseCompleted { ... } -> "completed"
              PromisePending -> "still running"
        """)
        assertEquals("teardown", result)
    }

    @Test
    fun `OSThreadAsync waits for a task still running when the block ends`() {
        val result = eval("""
            use std::effects::async::{ Async, OSThreadAsync, inspect, park_until }

            let escaped = {} -> perform OSThreadAsync in
              Async.spawn { f = {} -> match park_until { predicate = {} -> False, ms = 200 } is
                True -> 6
                False -> 7 }

            match inspect { p = escaped {} } is
              PromiseCompleted { val } -> val
              PromiseFailed { ... } -> -1
              PromisePending -> -2
        """)
        assertEquals(7L, result)
    }
}
