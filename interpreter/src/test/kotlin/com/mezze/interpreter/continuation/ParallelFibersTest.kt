package com.mezze.interpreter.continuation

import com.mezze.interpreter.MezzeTestHelper
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout

/**
 * The `Threads` effect (std::effects::threads) and `ParallelFibers`, a fiber scheduler whose FIFO
 * loop runs on several threads at once. The order tasks run in is no longer one order, so these
 * check what must hold whatever the interleaving: every task runs once, values arrive, teardown
 * cancels what is left.
 */
class ParallelFibersTest {

    @BeforeEach
    fun setUp() {
        com.mezze.language.typechecker.ModuleResolver.clearCache()
        com.mezze.language.typechecker.TypeChecker.clearCache()
    }

    private fun eval(source: String): Any = MezzeTestHelper.run(source.trimIndent())
    private fun lines(source: String): List<String> =
        MezzeTestHelper.runWithOutput(source.trimIndent()).output().trim().lines()

    private val imports = """
        use std::effects::async::{ Async, await, yield_now, park }
        use std::effects::async::fiber::{ ParallelFibers }
        use std::effects::threads::{ Threads, Thread, VirtualThreads, OSThreads }
        use std::effects::log::{ Console, println }
        use std::effects::time::{ SystemTime }
        use std::collections::seq
        use std::result
    """.trimIndent()

    @Test
    fun `a started thread runs under the handlers where it was started, and join waits for it`() = assertEquals(
        listOf("from the thread", "after join"),
        lines("""
            $imports
            perform Console, VirtualThreads in do
              let t = Threads.start { f = {} -> println { msg = "from the thread" } }
              Threads.join { t = t }
              println { msg = "after join" }
        """),
    )

    @Test
    fun `what a thread throws is rethrown at join`() {
        val e = org.junit.jupiter.api.Assertions.assertThrows(Exception::class.java) {
            eval("""
                $imports
                perform OSThreads in do
                  let t = Threads.start { f = {} -> crash { msg = "thread blew up" } }
                  Threads.join { t = t }
            """)
        }
        assertTrue(generateSequence<Throwable>(e) { it.cause }.any { (it.message ?: "").contains("thread blew up") }, "got: $e")
    }

    @Test
    fun `a thousand tasks on four workers each run once and their values all arrive`() = assertEquals(
        500500L,
        eval("""
            $imports
            let task = { i } -> do
              yield_now {}
              i
            perform SystemTime, VirtualThreads, ParallelFibers { workers = 4 } in do
              let ps = seq::map { xs = seq::range { start = 1, end = 1001 }, f = { x } -> Async.spawn { f = {} -> task { i = x } } }
              seq::fold { xs = ps, init = 0, f = { acc, x } -> acc + result::get_or { result = await { p = x }, def = 0 } }
        """),
    )

    /** E10: a scheduler written entirely in Mezze can run fibers on N threads ("N batons").
     *  `TwoLoops` runs a `take_one` loop on two threads (the second started through `Threads`): no
     *  native loop of its own. With `take_ready` each thread took every ready fiber, and one that
     *  spun held the rest (False under two `fifo` loops too). `b` runs first (FIFO) and yields; `a` then spins WITHOUT yielding until
     *  `b` settles, so `b` can only finish on the other loop's thread; with one loop the spin sees its deadline and returns False. */
    @Test
    fun `a scheduler written in Mezze runs fibers on two threads at once`() = assertEquals(
        true,
        eval("""
            use std::effects::async::{ Async, await, yield_now, inspect, promise_id, settled_result, ParkOn, ParkOutcome, PromiseState, AsyncError }
            use std::effects::async::fiber::{ FiberWait, take_one, step, wait_for_ready, run_fibers, new_fiber, cancel_promise }
            use std::effects::threads::{ Threads, Thread, VirtualThreads }
            use std::effects::time::{ SystemTime, now }
            use std::datetime::{ duration_millis, add, after }
            use std::result

            let shared = {} -> match take_one {} is
              Some { val } -> do
                let stepped = step { fiber = val }
                shared {}
              None -> match wait_for_ready {} is
                FiberWoke -> shared {}
                FiberFinished -> {}

            let two_loops = {} -> do
              let t = Threads.start { f = shared }
              shared {}
              Threads.join { t = t }

            impl Async for TwoLoops where {
              run_body = { body } -> run_fibers { body = body, schedule = two_loops },
              spawn = { f } -> new_fiber { f = f },
              await = { p } -> match inspect { p = p } is
                PromiseCompleted { val } -> Ok { val = val }
                PromiseFailed { err } -> Err { error = err }
                PromisePending -> match cont.park { on = OnPromises { ids = [promise_id { p = p }] } } is
                  ParkReady { which } -> settled_result { p = p }
                  ParkCancelled { reason } -> Err { error = AsyncCancelled { reason = reason } },
              cancel = { p, reason } -> cancel_promise { p = p, reason = reason },
              park = { predicate } -> match cont.park { on = OnPredicates { fs = [predicate] } } is
                ParkReady { which } -> {}
                ParkCancelled { reason } -> {},
              park_until = { predicate, ms } -> match cont.park { on = OnPredicates { fs = [predicate] } } is
                ParkReady { which } -> True
                ParkCancelled { reason } -> False,
            }

            let spin = { p, deadline } -> match inspect { p = p } is
              PromiseCompleted { val } -> True
              PromiseFailed { err } -> False
              PromisePending -> match after { a = now {}, b = deadline } is
                True -> False
                False -> spin { p = p, deadline = deadline }

            perform SystemTime, VirtualThreads, TwoLoops in do
              let b = Async.spawn { f = {} -> do
                yield_now {}
                7 }
              let a = Async.spawn { f = {} -> spin { p = b, deadline = add { i = now {}, d = duration_millis { n = 5000 } } } }
              result::get_or { result = await { p = a }, def = False }
        """),
    )

    /** The native loop's twin: each worker took every ready fiber into its own queue, so `b`, queued
     *  behind the spinning `a`, waited while the other worker idled. Idle workers now steal (Go, tokio). */
    @Test
    fun `an idle worker takes a fiber queued behind one that never yields`() = assertEquals(
        true,
        eval("""
            $imports
            use std::effects::async::{ inspect, PromiseState }
            use std::effects::time::{ now }
            use std::datetime::{ duration_millis, add, after }

            let spin = { p, deadline } -> match inspect { p = p } is
              PromiseCompleted { val } -> True
              PromiseFailed { err } -> False
              PromisePending -> match after { a = now {}, b = deadline } is
                True -> False
                False -> spin { p = p, deadline = deadline }

            perform SystemTime, VirtualThreads, ParallelFibers { workers = 2 } in do
              let b = Async.spawn { f = {} -> do
                yield_now {}
                7 }
              let a = Async.spawn { f = {} -> spin { p = b, deadline = add { i = now {}, d = duration_millis { n = 5000 } } } }
              result::get_or { result = await { p = a }, def = False }
        """),
    )

    /** A `recv` check TAKES the item (into the receiver's slot). The park's late re-check ran it
     *  outside the scheduler lock while a scheduler thread, woken by a `send`, ran it too: both took
     *  an item, the slot kept one, and a later `recv` waited for ever (CrossEffectCompositionTest
     *  hung ~1 run in 4 on the carrier path). Many rounds of senders racing the receiver. */
    @Test
    fun `no value is lost when senders race a parked receiver`() = assertEquals(
        24000L,
        eval("""
            $imports
            use std::effects::async::channel::{ chan_bounded, send, recv }

            let round = { i } -> do
              let ch = chan_bounded { cap = 64 }
              let ps = seq::map { xs = seq::range { start = 0, end = 16 }, f = { x } -> Async.spawn { f = {} -> send { ch = ch, val = x } } }
              let got = seq::fold { xs = seq::range { start = 0, end = 16 }, init = 0, f = { acc, x } -> acc + recv { ch = ch } }
              seq::fold { xs = ps, init = got, f = { acc, x } -> do
                let r = await { p = x }
                acc }

            perform SystemTime, VirtualThreads, ParallelFibers { workers = 4 } in
              seq::fold { xs = seq::range { start = 0, end = 200 }, init = 0, f = { acc, x } -> acc + round { i = x } }
        """),
    )

    /** A park's condition is Mezze code and may itself wait (here on a mutex another fiber holds
     *  across a yield). The scheduler re-checks conditions; if it did so holding its own lock, the
     *  condition's wait would hold that lock too, the holder could never be scheduled to release the
     *  mutex, and every worker would stop. */
    @Test
    @Timeout(60)
    fun `a park condition that waits on a mutex does not stop the scheduler`() = assertEquals(
        3L,
        eval("""
            $imports
            use std::effects::async::mutex::{ mutex, with_lock }
            use std::effects::async::atom::{ atom, deref, reset }

            # b parks first, on a condition that is false without touching the mutex. a then takes the
            # mutex, makes the condition worth checking, and yields holding it: the scheduler's re-check
            # of b's condition now waits on the mutex, and only a running again releases it.
            perform SystemTime, VirtualThreads, ParallelFibers { workers = 2 } in do
              let m = mutex {}
              let go = atom { val = False }
              let b = Async.spawn { f = {} -> do
                park { predicate = {} -> match deref { atom = go } is
                  True -> with_lock { mutex = m, f = {} -> True }
                  False -> False }
                2 }
              yield_now {}
              let a = Async.spawn { f = {} -> with_lock { mutex = m, f = {} -> do
                reset { atom = go, val = True }
                yield_now {}
                yield_now {}
                1 } }
              result::get_or { result = await { p = a }, def = 0 } + result::get_or { result = await { p = b }, def = 0 }
        """),
    )

    /** The native loop runs an awaited, not-yet-started fiber INLINE when it is the only ready one
     *  (no park of the awaiter). The child may itself park: it is then an ordinary parked fiber, and
     *  every value still arrives. */
    @Test
    fun `an awaited fresh fiber that parks inside still delivers`() = assertEquals(
        5050L,
        eval("""
            $imports
            perform SystemTime, VirtualThreads, ParallelFibers { workers = 1 } in
              seq::fold { xs = seq::range { start = 1, end = 101 }, init = 0, f = { acc, x } -> do
                let p = Async.spawn { f = {} -> do
                  yield_now {}
                  x }
                acc + result::get_or { result = await { p = p }, def = 0 } }
        """),
    )

    /** Inline children nest on the stack (a child awaiting its own fresh child runs inside it): a
     *  deep spawn-await chain must not overflow it — past a depth the awaiter parks the ordinary way. */
    @Test
    fun `a deep spawn-await chain does not overflow the stack`() = assertEquals(
        5000L,
        eval("""
            $imports
            let chain = { n } -> match n == 0 is
              True -> 0
              False -> do
                let p = Async.spawn { f = {} -> chain { n = n - 1 } }
                1 + result::get_or { result = await { p = p }, def = 0 }
            perform SystemTime, VirtualThreads, ParallelFibers { workers = 2 } in chain { n = 5000 }
        """),
    )

    @Test
    fun `nested spawn and await across workers`() = assertEquals(
        42L,
        eval("""
            $imports
            perform SystemTime, VirtualThreads, ParallelFibers { workers = 3 } in do
              let outer = Async.spawn { f = {} -> do
                let inner = Async.spawn { f = {} -> 40 }
                result::get_or { result = await { p = inner }, def = 0 } + 2 }
              result::get_or { result = await { p = outer }, def = 0 }
        """),
    )

    @Test
    fun `a task parked forever is cancelled at teardown`() = assertEquals(
        listOf("end", "cancelled"),
        lines("""
            $imports
            perform Console, SystemTime, VirtualThreads, ParallelFibers { workers = 2 } in do
              let never = Async.spawn { f = {} -> do
                park { predicate = {} -> False }
                1 }
              let w = Async.spawn { f = {} -> match await { p = never } is
                Ok { val } -> println { msg = "ok" }
                Err { error } -> println { msg = "cancelled" } }
              println { msg = "end" }
        """),
    )

    /**
     * A fiber blocked in a call that holds its thread (a real `accept`) must not hold the scheduler's:
     * with ONE worker, the body can only connect if the worker came back while the acceptor waits.
     * Without `blocking` in the socket performers this hangs.
     */
    @Test
    @org.junit.jupiter.api.Timeout(value = 60, unit = java.util.concurrent.TimeUnit.SECONDS, threadMode = org.junit.jupiter.api.Timeout.ThreadMode.SEPARATE_THREAD)
    fun `a fiber blocked in a real accept does not hold the only worker`() = assertEquals(
        "accepted",
        eval("""
            $imports
            use std::effects::net::{ Tcp, NativeTcp, TcpServer, NativeTcpServer, local, listener_port, default_tcp_config }
            perform SystemTime, NativeTcp, NativeTcpServer, VirtualThreads, ParallelFibers { workers = 1 } in
              match TcpServer.bind { addr = local { port = 0 }, config = default_tcp_config } is
                Err { error } -> "bind failed"
                Ok { val = l } -> do
                  let acceptor = Async.spawn { f = {} -> match TcpServer.accept { listener = l } is
                    Ok { val } -> "accepted"
                    Err { error } -> "accept failed" }
                  yield_now {}
                  match Tcp.connect { addr = local { port = listener_port { listener = l } }, config = default_tcp_config } is
                    Err { error } -> "connect failed"
                    Ok { val } -> result::get_or { result = await { p = acceptor }, def = "await failed" }
        """),
    )

    @Test
    fun `blocking outside any scheduler just runs its function`() = assertEquals(
        42L,
        eval("""
            use std::effects::async::{ blocking }
            blocking { f = {} -> 41 } + 1
        """),
    )
}
