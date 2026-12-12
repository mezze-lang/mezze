package com.mezze.interpreter.standalone

import com.mezze.wire.CloseSession
import com.mezze.wire.Eval
import com.mezze.wire.MessageType
import com.mezze.wire.Quit
import com.mezze.wire.WireFrame
import com.mezze.wire.WireFrameCodec
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.io.ByteArrayOutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.TimeUnit

/**
 * An editor's sample, REPL or inline eval carries its own code and runs in its own context on the sampling engine; it has nothing to
 * do with the program a runtime is running. But every request used to queue on the ONE worker that runs the program, so an app
 * that never returns, a web server waiting for Ctrl-C, held it for good and every sample waited behind it forever. The editor
 * showed "Could not sample this function: Broken pipe" once the connection gave up.
 *
 * The routing is checked where it is decided, in the dispatch loop, with executors that only RECORD: one standing for the
 * worker the program has occupied for good, one for the sample worker. No runtime or Truffle context is needed to ask which
 * queue a request went to.
 */
class EvalNotBehindProgramTest {

    /** Runs nothing; remembers what it was handed. A worker a program has taken and will never give back. */
    private class Recording : AbstractExecutorService() {
        val tasks = mutableListOf<Runnable>()
        override fun execute(command: Runnable) { synchronized(tasks) { tasks.add(command) } }
        override fun shutdown() {}
        override fun shutdownNow(): MutableList<Runnable> = mutableListOf()
        override fun isShutdown() = false
        override fun isTerminated() = false
        override fun awaitTermination(timeout: Long, unit: TimeUnit) = true
        fun count() = synchronized(tasks) { tasks.size }
    }

    private fun dispatch(vararg frames: WireFrame, program: Recording, samples: Recording) {
        val toServer = PipedOutputStream()
        val serverIn = PipedInputStream(toServer, 256 * 1024)
        for (f in frames) WireFrameCodec.writeFlush(toServer, f)
        val loop = RuntimeServer::class.java.declaredMethods.first { it.name == "dispatchLoop" }.apply { isAccessible = true }
        val send: (WireFrame) -> Unit = { }
        // `state` is private and heavy, and EVAL / CLOSE_SESSION / QUIT never reach it: a private function takes null without a check.
        loop.invoke(RuntimeServer, serverIn, send, null, java.io.PrintStream(ByteArrayOutputStream()), program, samples)
    }

    private val eval = WireFrame.of(MessageType.EVAL, Eval(requestId = 1, fnsCborPath = "fns.cbor", metaCborPath = "meta.cbor"))
    private val close = WireFrame.of(MessageType.CLOSE_SESSION, CloseSession(session = "s"))
    private val quit = WireFrame.of(MessageType.QUIT, Quit())

    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    @Test
    fun `an eval goes to the sample worker, not the one the program holds`() {
        val program = Recording(); val samples = Recording()
        dispatch(eval, quit, program = program, samples = samples)
        assertEquals(0, program.count(), "an eval must never queue behind the program")
        assertEquals(1, samples.count())
    }

    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    @Test
    fun `closing an eval session goes with the evals, so it still follows the evals already queued`() {
        val program = Recording(); val samples = Recording()
        dispatch(eval, close, quit, program = program, samples = samples)
        assertEquals(0, program.count())
        assertEquals(2, samples.count(), "the eval, then the close that must run after it")
    }
}
