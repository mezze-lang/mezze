package com.mezze.language.cli

import com.mezze.testing.ChildOutput
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.TimeUnit

/**
 * A test that runs a child process fails within its limit, whatever the child does.
 *
 * The tests used to read the child's output to its end and only then call
 * `waitFor(limit)`; the read waits for the stream to close, so the limit never
 * applied and a stalled child hung the whole test JVM silently (a CLI gate sat for
 * an hour). Each case here is one way the stream stays open.
 */
class ChildOutputTest {

    private fun sh(script: String): Process = ProcessBuilder("sh", "-c", script).redirectErrorStream(true).start()

    @Test
    fun `a child that exits gives its output`() {
        assertEquals("hi\n", ChildOutput.within(sh("echo hi"), 30, TimeUnit.SECONDS, "echo did not finish"))
    }

    @Test
    fun `a child that never exits is killed and fails the test with what it printed`() {
        val p = sh("echo partial; exec sleep 600")
        val start = System.nanoTime()
        val e = assertThrows<AssertionError> { ChildOutput.within(p, 2, TimeUnit.SECONDS, "the sleeper did not finish") }
        assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(20), "it must fail near its limit")
        assertTrue("the sleeper did not finish" in e.message!! && "partial" in e.message!!, e.message)
        assertTrue(p.waitFor(10, TimeUnit.SECONDS), "the child must have been killed")
    }

    @Test
    fun `a child that exits while a process it started holds its output fails instead of hanging`() {
        // The shell exits at once; the background sleep keeps the shell's stdout open.
        val pidFile = kotlin.io.path.createTempFile("holder", ".pid").toFile()
        val witness = sh("sleep 30 & echo pid=\$! > '${pidFile.absolutePath}'")
        // Read to the end, as the tests did: that read does not return while the sleep lives.
        val reader = Thread { witness.inputStream.readBytes() }.apply { isDaemon = true; start() }
        reader.join(3_000)
        try {
            assertTrue(reader.isAlive, "reading to the end must still be blocked — that is the hang this guards")
        } finally {
            killHolder(pidFile.readText()); pidFile.delete()
        }

        val p = sh("sleep 30 & echo pid=\$!")
        val start = System.nanoTime()
        val e = assertThrows<AssertionError> { ChildOutput.within(p, 30, TimeUnit.SECONDS, 1_000, "the shell did not finish") }
        assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(15), "it must fail soon after the exit")
        assertTrue("holds its output open" in e.message!!, e.message)
        killHolder(e.message!!)
        assertFalse(p.isAlive)
    }

    /** Kills the background `sleep` whose pid the shell printed, so no process outlives the test. */
    private fun killHolder(text: String) {
        Regex("""pid=(\d+)""").find(text)?.let { ProcessHandle.of(it.groupValues[1].toLong()).ifPresent { h -> h.destroyForcibly() } }
    }
}
