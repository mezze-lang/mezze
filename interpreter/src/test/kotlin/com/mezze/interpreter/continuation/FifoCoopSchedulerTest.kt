package com.mezze.interpreter.continuation

/**
 * The whole `CoopAsync` scheduler suite, run under `FifoCoop`: the same operations with the
 * scheduling loop written in Mezze on fibers (`std::effects::async::fiber`) instead of the Java
 * task machine's dispatch. Every program must behave the same: order, wakes, teardown, deadlock.
 */
class FifoCoopSchedulerTest : CoopAsyncSchedulerTest() {
    override val performer: String get() = "FifoCoop"
    override val performerImport: String get() = "use std::effects::async::fiber::{ FifoCoop }"   // getters: the base builds its imports during construction
}
