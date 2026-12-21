package com.mezze.interpreter.continuation

import com.mezze.interpreter.MezzeTestHelper
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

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
