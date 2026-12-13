package com.mezze.interpreter.standalone

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.assertTimeoutPreemptively
import java.io.File
import java.time.Duration
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/**
 * An app out of heap ends, with its one-line error, instead of hanging.
 *
 * A `-Xmx6m` start hung about one run in twenty (and once a whole CLI gate, for an
 * hour) after printing its out-of-memory line, two ways at once: `halt` itself threw
 * OutOfMemoryError (`java.lang.Shutdown` was not loaded yet, and loading it
 * allocates; in every captured hang it had never been loaded), and the engine's
 * thread died before its task was complete, leaving `main` waiting on it forever.
 */
class OutOfMemoryExitTest {

    @Test
    fun `waiting on the engine ends when its thread dies without a result`() {
        val never = FutureTask<String> { "never run" }
        val dead = Thread {}.apply { start(); join() }
        assertTimeoutPreemptively(Duration.ofSeconds(10)) {
            assertThrows<EmbeddedExec.EngineThreadDied> { EmbeddedExec.EngineAhead(never, dead).get() }
        }
    }

    @Test
    fun `waiting on the engine returns what its thread built`() {
        val task = FutureTask { "built" }
        val t = Thread(task).apply { start(); join() }
        assertEquals("built", EmbeddedExec.EngineAhead(task, t).get())
    }

    @Test
    fun `arming loads what the halt needs before the heap can run out`() {
        val java = File(System.getProperty("java.home"), "bin/java").path
        val p = ProcessBuilder(java, "-Xlog:class+load=info:stdout", "-cp", System.getProperty("java.class.path"), ArmThenSayChild::class.java.name)
            .redirectErrorStream(true).start()
        val out = com.mezze.testing.ChildOutput.within(p, 60, TimeUnit.SECONDS, "the armed JVM did not finish").lines()
        assertEquals(0, p.exitValue(), out.takeLast(20).joinToString("\n"))
        val armed = out.indexOf(ArmThenSayChild.ARMED)
        assertTrue(armed >= 0, "the child must have armed")
        assertTrue(out.subList(0, armed).any { " java.lang.Shutdown " in it },
            "java.lang.Shutdown must be loaded by the time arm() returns, not by the out-of-memory halt")
    }
}

/** Arms the out-of-memory reporter and says so; nothing before it would load the halt's classes. */
object ArmThenSayChild {
    const val ARMED = "-- armed --"

    @JvmStatic
    fun main(args: Array<String>) {
        MezzeAppMain.OutOfMemory.arm(arrayOf())
        println(ARMED)
        System.out.flush()
    }
}
