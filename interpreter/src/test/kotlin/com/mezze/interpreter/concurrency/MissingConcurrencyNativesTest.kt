package com.mezze.interpreter.concurrency

import com.mezze.interpreter.MezzeTestHelper
import com.mezze.interpreter.values.MezzeRecord
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * FIVE natives the stdlib declared and the runtime never registered (found 2026-12-22 by comparing every
 * `__native_*` name in the stdlib sources against the registrations): any program calling one failed to compile with
 * "CallNativeIR:no-handler". `async::check_cancelled` / `throw_if_cancelled`, `on_cancel` / `on_cancellation`,
 * `remove_callback`, `agent::send_off`, `agent::set_error_handler`. Each is called here, with its answer.
 */
class MissingConcurrencyNativesTest {

    @BeforeEach
    fun setUp() {
        com.mezze.language.typechecker.ModuleResolver.clearCache()
    }

    private fun eval(source: String): Any = MezzeTestHelper.run(source.trimIndent())

    @Test
    fun `check_cancelled on a live token lets the work go on`() {
        assertEquals(42L, eval("""
            use std::effects::async::{ token, check_cancelled, throw_if_cancelled }
            use std::effects::async::{ Async, LoomAsync }

            perform LoomAsync in do

            let ct = token {}
            check_cancelled {token = ct}
            throw_if_cancelled {token = ct}
            42
        """))
    }

    @Test
    fun `check_cancelled on a cancelled token ends the task it runs in`() {
        val r = eval("""
            use std::effects::async::{ token, cancel_token, check_cancelled, await }
            use std::effects::async::{ Async, LoomAsync }
            use std::result

            perform LoomAsync in do

            let ct = token {}
            cancel_token {token = ct, reason = "stop"}
            let p = Async.spawn {f = {} -> do
              check_cancelled {token = ct}
              1}
            let r = await {p = p}
            {ok = result::is_ok {result = r}}
        """) as MezzeRecord
        assertEquals(false, r.getField("ok"))
    }

    // The callbacks are typed to perform nothing outward, so each installs its own LoomAsync to count.
    @Test
    fun `on_cancel runs its callback on cancel, and remove_callback stops one`() {
        assertEquals(1L, eval("""
            use std::effects::async::{ token, cancel_token, on_cancel, remove_callback }
            use std::effects::async::agent::{ agent, send, deref_agent, await_agent }
            use std::effects::async::{ Async, LoomAsync }

            perform LoomAsync in do

            let hits = agent {val = 0}
            let ct = token {}
            let kept = on_cancel {token = ct, callback = {} -> perform LoomAsync in send {agent = hits, f = {current} -> current + 1}}
            let gone = on_cancel {token = ct, callback = {} -> perform LoomAsync in send {agent = hits, f = {current} -> current + 100}}
            remove_callback {token = ct, id = gone}
            cancel_token {token = ct, reason = "stop"}
            await_agent {agent = hits}
            deref_agent {agent = hits}
        """))
    }

    @Test
    fun `send_off updates the agent like send`() {
        assertEquals(5L, eval("""
            use std::effects::async::agent::{ agent, send_off, deref_agent, await_agent }
            use std::effects::async::{ Async, LoomAsync }

            perform LoomAsync in do

            let a = agent {val = 2}
            send_off {agent = a, f = {current} -> current + 3}
            await_agent {agent = a}
            deref_agent {agent = a}
        """))
    }

    @Test
    fun `set_error_handler is called when an action fails`() {
        assertEquals(1L, eval("""
            use std::effects::async::agent::{ agent, send, set_error_handler, deref_agent, await_agent }
            use std::effects::async::{ Async, LoomAsync }

            perform LoomAsync in do

            let seen = agent {val = 0}
            let a = agent {val = 1}
            set_error_handler {agent = a, handler = {agent, error} -> perform LoomAsync in send {agent = seen, f = {current} -> current + 1}}
            send {agent = a, f = {current} -> current / 0}
            await_agent {agent = a}
            await_agent {agent = seen}
            deref_agent {agent = seen}
        """))
    }

    // scope_get_token answered a record `{ _scope_ref }` typed as a CancellationToken, so every token op on it
    // failed ("Expected CancellationToken, got: MezzeRecord"). Found 2026-12-22 by bench/cases/asynccancel k7.
    @Test
    fun `a scope's token reads the scope's cancellation`() {
        val r = eval("""
            use std::effects::async::{ scoped, scope_get_token, scope_cancel_all, is_token_cancelled }
            use std::effects::async::{ Async, LoomAsync }

            perform LoomAsync in scoped {f = {sc} -> do
              let t = scope_get_token {sc = sc}
              let before = is_token_cancelled {token = t}
              scope_cancel_all {sc = sc}
              let after = is_token_cancelled {token = t}
              let again = is_token_cancelled {token = scope_get_token {sc = sc}}
              {before = before, after = after, again = again}}
        """) as MezzeRecord
        assertEquals(false, r.getField("before"))
        assertEquals(true, r.getField("after"))
        assertEquals(true, r.getField("again"))
    }

    @Test
    fun `cancelling a scope's token cancels the scope`() {
        val r = eval("""
            use std::effects::async::{ scoped, scope_get_token, scope_is_cancelled, cancel_token }
            use std::effects::async::{ Async, LoomAsync }

            perform LoomAsync in scoped {f = {sc} -> do
              let before = scope_is_cancelled {sc = sc}
              cancel_token {token = scope_get_token {sc = sc}, reason = "stop"}
              {before = before, after = scope_is_cancelled {sc = sc}}}
        """) as MezzeRecord
        assertEquals(false, r.getField("before"))
        assertEquals(true, r.getField("after"))
    }
}
