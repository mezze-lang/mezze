package com.mezze.interpreter.concurrency

import com.mezze.interpreter.MezzeTestHelper
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Two sync primitives that answered wrongly on a fiber (2026-12-24, syncmisc):
 *  - `await_agent_timeout` waited its WHOLE timeout every time — the worker's LockSupport.unpark never reaches
 *    a task parked on the scheduler — so 3 awaits of 3 s took 9 s;
 *  - `recv_any` returned the native's `Option` under a type promising `{ index, val }`.
 */
class AgentAwaitAndRecvAnyTest {

    @BeforeEach
    fun setUp() {
        com.mezze.language.typechecker.ModuleResolver.clearCache()
    }

    @Test
    fun `await_agent_timeout returns once the action ran`() {
        val t0 = System.nanoTime()
        val r = MezzeTestHelper.run("""
            use std::effects::async::{ Async, LoomAsync }
            use std::effects::async::agent::{ agent, send_off, await_agent_timeout, deref_agent }
            perform LoomAsync in do
              let ag = agent { val = 0 }
              send_off { agent = ag, f = { current } -> current + 1 }
              let a = await_agent_timeout { agent = ag, timeout_ms = 3000 }
              send_off { agent = ag, f = { current } -> current + 1 }
              let b = await_agent_timeout { agent = ag, timeout_ms = 3000 }
              send_off { agent = ag, f = { current } -> current + 1 }
              let c = await_agent_timeout { agent = ag, timeout_ms = 3000 }
              if a && b && c then deref_agent { agent = ag } else 0 - 1
        """.trimIndent())
        val s = (System.nanoTime() - t0) / 1e9
        assertEquals(3L, r)
        assertTrue(s < 6.0, "three awaits took ${s}s: each waited its whole 3 s timeout")
    }

    @Test
    fun `recv_any returns the index and the value`() = assertEquals(43L, MezzeTestHelper.run("""
        use std::effects::async::{ Async, LoomAsync }
        use std::effects::async::channel::{ chan, send, recv_any }
        perform LoomAsync in do
          let a = chan {}
          let b = chan {}
          send { ch = b, val = 42 }
          let r = recv_any { channels = [a, b] }
          r.val + r.index
    """.trimIndent()))
}
