package com.mezze.interpreter.continuation

/**
 * The whole `CoopAsync` scheduler suite under `ParallelFibers { workers = 1 }`: the NATIVE FIFO loop
 * must behave as the Java machine and the Mezze loop `FifoCoop` — wakes, teardown, deadlock. One
 * worker bounds the fibers RUNNING Mezze code, not those blocked in a call that holds their thread
 * (Go-style hand-off), so where a fiber hands off the exact interleaving is not promised.
 */
class ParallelFibersOneWorkerSchedulerTest : CoopAsyncSchedulerTest() {
    override val performer: String get() = "VirtualThreads, ParallelFibers { workers = 1 }"
    override val performerImport: String get() =
        "use std::effects::async::fiber::{ ParallelFibers }\nuse std::effects::threads::{ VirtualThreads }"
    override val fixedOrder: Boolean get() = false
}
