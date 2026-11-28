package com.mezze.interpreter.concurrency

import com.mezze.interpreter.MezzeTestHelper
import com.mezze.interpreter.values.MezzeRecord
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode

/**
 * Tests for Semaphore implementation using actual Mezze code.
 * Migrated from V1 to V2 with unboxed values.
 */
@Execution(ExecutionMode.SAME_THREAD)
class SemaphoreTest {

    @BeforeEach
    fun setUp() {
        com.mezze.language.typechecker.ModuleResolver.clearCache()
    }

    private fun eval(source: String): Any = MezzeTestHelper.run(source)

    // Post-#170: all primitive ops are <Async>; tests use stdlib imports
    // and open a `perform LoomAsync in do` block (`…WithClock` adds `SystemTime`, for the tests that sleep).
    private val semaphoreSetup = """
        use std::effects::async::semaphore::{
            semaphore, acquire, acquire_n, release, release_n,
            try_acquire, try_acquire_n, available, with_permit
        }
        use std::effects::async::atom::{
            atom, deref, reset, swap, compare_and_set, swap_with, get_and_swap,
            add_watch, remove_watch, atom_validated
        }
        use std::effects::async::{ Async, LoomAsync, await, sleep }
        use std::effects::exception::{ Exception, CrashException, unwrap }

        perform LoomAsync in do
    """.trimIndent()

    // For the tests that sleep or time out: those perform `Time`.
    private val semaphoreSetupWithClock = """
        use std::effects::async::semaphore::{
            semaphore, acquire, acquire_n, release, release_n,
            try_acquire, try_acquire_n, available, with_permit
        }
        use std::effects::async::atom::{
            atom, deref, reset, swap, compare_and_set, swap_with, get_and_swap,
            add_watch, remove_watch, atom_validated
        }
        use std::effects::async::{ Async, LoomAsync, await, sleep }
        use std::effects::time::{ Time, SystemTime }
        use std::effects::exception::{ Exception, CrashException, unwrap }

        perform SystemTime in perform LoomAsync in do
    """.trimIndent()

    private val atomSetup = ""
    private val loomSetup = ""

    // =============================================================================
    // Basic Semaphore Operations
    // =============================================================================

    @Test
    fun `test semaphore creation`() {
        val code = """
            $semaphoreSetup

            let sem = semaphore {permits = 3}
            available {sem = sem}
        """
        val result = eval(code)
        assertEquals(3L, result)
    }

    @Test
    fun `test acquire decreases available permits`() {
        val code = """
            $semaphoreSetup

            let sem = semaphore {permits = 3}
            acquire {sem = sem}
            available {sem = sem}
        """
        val result = eval(code)
        assertEquals(2L, result)
    }

    @Test
    fun `test release increases available permits`() {
        val code = """
            $semaphoreSetup

            let sem = semaphore {permits = 1}
            acquire {sem = sem}
            release {sem = sem}
            available {sem = sem}
        """
        val result = eval(code)
        assertEquals(1L, result)
    }

    @Test
    fun `test acquire_n and release_n`() {
        val code = """
            $semaphoreSetup

            let sem = semaphore {permits = 5}
            acquire_n {sem = sem, permits = 3}
            let after_acquire = available {sem = sem}
            release_n {sem = sem, permits = 2}
            let after_release = available {sem = sem}
            {acquired = after_acquire, released = after_release}
        """
        val result = eval(code) as MezzeRecord
        assertEquals(2L, result.getField("acquired"))
        assertEquals(4L, result.getField("released"))
    }

    @Test
    fun `test try_acquire succeeds when permits available`() {
        val code = """
            $semaphoreSetup

            let sem = semaphore {permits = 1}
            let acquired = try_acquire {sem = sem}
            if acquired then release {sem = sem} else {}
            acquired
        """
        val result = eval(code)
        assertEquals(true, result)
    }

    @Test
    fun `test try_acquire fails when no permits`() {
        val code = """
            $semaphoreSetup

            let sem = semaphore {permits = 0}
            try_acquire {sem = sem}
        """
        val result = eval(code)
        assertEquals(false, result)
    }

    @Test
    fun `test with_permit executes and releases`() {
        val code = """
            $semaphoreSetup

            let sem = semaphore {permits = 1}
            let result = with_permit {sem = sem, f = {} -> 42}
            let after = available {sem = sem}
            {result = result, available = after}
        """
        val result = eval(code) as MezzeRecord
        assertEquals(42L, result.getField("result"))
        assertEquals(1L, result.getField("available"))
    }

    // =============================================================================
    // Concurrent Tests with Loom
    // =============================================================================

    @Test
    fun `test semaphore limits concurrency`() {
        val code = """
            $semaphoreSetupWithClock
            $atomSetup
            $loomSetup

            # Semaphore with 2 permits - max 2 concurrent
            let sem = semaphore {permits = 2}
            let max_concurrent = atom {val = 0}
            let current = atom {val = 0}

            # Function that tracks concurrent execution
            let work = {} -> do
                acquire {sem = sem}
                # Increment current count
                let now = swap {atom = current, f = {current} -> current + 1}
                # Update max if needed
                swap {atom = max_concurrent, f = {current} ->
                    if now > current then now else current
                }
                # Small delay to overlap with other threads
                sleep {ms = 20}
                # Decrement current count
                swap {atom = current, f = {current} -> current - 1}
                release {sem = sem}

            # Spawn 5 threads
            let p1 = Async.spawn {f = work}
            let p2 = Async.spawn {f = work}
            let p3 = Async.spawn {f = work}
            let p4 = Async.spawn {f = work}
            let p5 = Async.spawn {f = work}

            unwrap { result = await {p = p1} }
            unwrap { result = await {p = p2} }
            unwrap { result = await {p = p3} }
            unwrap { result = await {p = p4} }
            unwrap { result = await {p = p5} }

            # Max concurrent should be <= 2
            deref {atom = max_concurrent}
        """
        val result = eval(code) as Long
        assertTrue(result <= 2, "Max concurrent should be <= 2, was $result")
    }

    @Test
    fun `test semaphore with zero permits blocks until released`() {
        val code = """
            $semaphoreSetupWithClock
            $atomSetup
            $loomSetup

            let sem = semaphore {permits = 0}
            let result = atom {val = 0}

            # Thread 1: Wait for permit, then set result
            let p1 = Async.spawn {f = {} -> do
                acquire {sem = sem}
                swap {atom = result, f = {current} -> 42}
            }

            # Give thread 1 time to start waiting
            sleep {ms = 20}

            # Result should still be 0 (thread 1 is blocked)
            let before_release = deref {atom = result}

            # Release a permit to unblock thread 1
            release {sem = sem}

            unwrap { result = await {p = p1} }

            {before = before_release, after = deref {atom = result}}
        """
        val result = eval(code) as MezzeRecord
        assertEquals(0L, result.getField("before"))
        assertEquals(42L, result.getField("after"))
    }
}
