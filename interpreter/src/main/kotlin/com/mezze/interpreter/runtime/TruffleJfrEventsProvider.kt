package com.mezze.interpreter.runtime

import com.oracle.truffle.runtime.jfr.EventFactory

/**
 * Truffle's JFR events (compilations, deoptimizations, invalidations), only when
 * the JVM is recording.
 *
 * Truffle takes the FIRST `EventFactory.Provider` the service loader finds and
 * calls it when its runtime starts. Its own provider registers the event types
 * with Flight Recorder whether or not anything records, and that brings up the
 * JFR machinery — about 55 ms of every built app's start (measured: a hello world
 * 580 → 525 ms with JFR off). This provider, listed ahead of Truffle's in the
 * runtime jar, hands over Truffle's factory only when a recording was started
 * with the JVM (`-XX:StartFlightRecording`) or `MEZZE_TRUFFLE_JFR=1` asks for it;
 * otherwise Truffle runs without JFR events, as it does where JFR is absent.
 * A recording started later (jcmd) gets the JVM's events but not Truffle's.
 */
class TruffleJfrEventsProvider : EventFactory.Provider {
    override fun getEventFactory(): EventFactory? {
        if (!wanted()) return null
        return com.oracle.truffle.runtime.jfr.impl.ProviderImpl().eventFactory
    }

    private fun wanted(): Boolean {
        if (System.getenv("MEZZE_TRUFFLE_JFR") == "1") return true
        if (ModuleLayer.boot().findModule("jdk.jfr").isEmpty) return false
        // Reads a static flag: set when a recording started with the JVM. Does not initialise JFR.
        return try { jdk.jfr.FlightRecorder.isInitialized() } catch (_: Throwable) { false }
    }
}
