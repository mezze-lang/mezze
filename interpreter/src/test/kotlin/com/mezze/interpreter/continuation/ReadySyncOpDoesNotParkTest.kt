package com.mezze.interpreter.continuation

import com.mezze.interpreter.MezzeTestHelper
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import kotlin.test.assertEquals

/**
 * The ready fast path changes no interleaving. An uncontended channel send + recv, `lock_async`, `acquire_async`,
 * `acquire_n_async`, `wait_async` and `await_latch_async` now test once before parking (as Rust's and Go's do):
 * the park cost 0.7–1.8 µs even when its test held, the fast path 30–90 ns (syncmisc A/B, 2026-12-24 — a
 * perf change, evidenced by that A/B; the interpreter harness cannot time it). A ready park already did not
 * yield under the FIFO `CoopAsync`, so worker `a`'s two lines stay together, with or without the fast path.
 */
class ReadySyncOpDoesNotParkTest {

    @BeforeEach
    fun setUp() {
        com.mezze.language.typechecker.ModuleResolver.clearCache()
        com.mezze.language.typechecker.TypeChecker.clearCache()
    }

    private val ops = mapOf(
        "channel" to ("use std::effects::async::channel::{ chan, send, recv }" to
            "let c = chan {}\n  send { ch = c, val = 1 }\n  let v = recv { ch = c }"),
        "mutex" to ("use std::effects::async::mutex::{ mutex, lock_async, unlock }" to
            "let m = mutex {}\n  lock_async { mutex = m }\n  unlock { mutex = m }"),
        "semaphore" to ("use std::effects::async::semaphore::{ semaphore, acquire_async, acquire_n_async, release_n }" to
            "let s = semaphore { permits = 3 }\n  acquire_async { sem = s }\n  acquire_n_async { sem = s, permits = 2 }\n  release_n { sem = s, permits = 3 }"),
        "waitgroup" to ("use std::effects::async::waitgroup::{ wait_group, wait_async }" to
            "let w = wait_group {}\n  wait_async { wg = w }"),
        "latch" to ("use std::effects::async::latch::{ latch, count_down, await_latch_async }" to
            "let l = latch { count = 1 }\n  count_down { latch = l }\n  await_latch_async { latch = l }"),
    )

    @ParameterizedTest
    @ValueSource(strings = ["channel", "mutex", "semaphore", "waitgroup", "latch"])
    fun `a ready wait does not yield, before or after the fast path`(op: String) {
        val (imp, body) = ops.getValue(op)
        val out = MezzeTestHelper.runWithOutput("""
use std::effects::async::{ Async, CoopAsync, await }
use std::effects::log::{ Console, println }
$imp
let a = {} -> do
  println { msg = "a1" }
  $body
  println { msg = "a2" }
  {}
let b = {} -> do
  println { msg = "b1" }
  {}
let program = {} -> do
  let pa = Async.spawn { f = a }
  let pb = Async.spawn { f = b }
  await { p = pa }
  await { p = pb }
  println { msg = "end" }
perform Console, CoopAsync in program {}
""").output().trim().lines()
        assertEquals(listOf("a1", "a2", "b1", "end"), out, op)
    }
}
