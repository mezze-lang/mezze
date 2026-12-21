package com.mezze.interpreter.continuation

import com.mezze.interpreter.MezzeTestHelper
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout

/**
 * A thread the task machine does not drive (a `scope_spawn` thread, a `Threads.start` thread) that
 * parks under a fiber `LoomAsync` waits through the boundary's inbox; a thread left waiting would make
 * the program's context close wait for ever. These pin the ordinary paths (teardown cancels a drained
 * park; a thread starting after its perform ended fails instead of waiting). The race that hung a gate
 * run — a park posted after the scheduler's last drain, released by `endForeignParks` — and an
 * interrupted foreign park (it spun on the flag) have no deterministic trigger from Mezze code.
 */
@Timeout(60)
class ForeignParkLifetimeTest {

    /** The perform ends with the thread started and possibly parked: nothing keeps the program alive. */
    @Test
    fun `a thread still parked when its perform ends does not keep the program alive`() = assertEquals(1L,
        MezzeTestHelper.run("""
            use std::effects::async::{ Async, LoomAsync, park }
            use std::effects::threads::{ Threads, VirtualThreads }

            perform VirtualThreads in perform LoomAsync in do
              let t = Threads.start { f = {} -> park { predicate = {} -> False } }
              1
        """.trimIndent()))

    /** Its promise is cancelled and the scope ends: the child's park does not outlive the perform. */
    @Test
    fun `cancelling a scope child parked on a predicate that never holds ends it`() = assertEquals(2L,
        MezzeTestHelper.run("""
            use std::effects::async::{ Async, LoomAsync, park, scoped, scope_spawn, scope_cancel_all }
            use std::effects::async::atom::{ atom, deref, reset }

            let main = {} -> scoped { f = { sc } -> do
                let started = atom { val = False }
                scope_spawn { sc = sc, f = {} -> do
                  reset { atom = started, val = True }
                  park { predicate = {} -> False }
                  0
                }
                park { predicate = {} -> deref { atom = started } }
                scope_cancel_all { sc = sc }
                2
              }

            perform LoomAsync in main {}
        """.trimIndent()))
}
