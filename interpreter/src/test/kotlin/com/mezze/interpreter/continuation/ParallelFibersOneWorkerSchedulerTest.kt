package com.mezze.interpreter.continuation

/**
 * The whole `CoopAsync` scheduler suite under `ParallelFibers { workers = 1 }`: one worker makes the
 * order deterministic, so the NATIVE FIFO loop (`fifo_native`, its faster path) must behave exactly
 * as the Java machine and as the Mezze loop `FifoCoop` runs — order, wakes, teardown, deadlock.
 */
class ParallelFibersOneWorkerSchedulerTest : CoopAsyncSchedulerTest() {
    override val performer: String get() = "VirtualThreads, ParallelFibers { workers = 1 }"
    override val performerImport: String get() =
        "use std::effects::async::fiber::{ ParallelFibers }\nuse std::effects::threads::{ VirtualThreads }"
}
