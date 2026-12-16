package com.mezze.language.cli.commands

import com.mezze.language.ast.hashing.HashScheme
import com.mezze.wire.Hello
import com.mezze.wire.MessageType
import com.mezze.wire.Reject
import com.mezze.wire.RuntimeInfo
import com.mezze.wire.Toolchain
import com.mezze.wire.Welcome
import com.mezze.wire.WireFrame
import com.mezze.wire.WireFrameCodec
import com.mezze.wire.WireListener
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * This mez says its build and hash encoding in HELLO, and refuses a runtime of
 * another encoding — one too old to refuse it first says WELCOME to anything.
 *
 * Driven over a real socket against a runtime stand-in that answers as an
 * older runtime would, since this build cannot produce an older runtime.
 */
class RuntimeHandshakeTest {

    private fun welcome(scheme: Int?, version: String = "0.1.0") = Welcome(
        versionMajor = 1, versionMinor = 1, agreedVersionMajor = 1, agreedVersionMinor = 1,
        runtimeInfo = RuntimeInfo(runtimeVersion = version, jvmVendor = "test", jvmVersion = "25", hashScheme = scheme),
    )

    /** A runtime that reads one HELLO and answers [reply]; returns the HELLO it read and what the client printed. */
    private fun connectTo(reply: WireFrame): Pair<Hello?, Pair<Boolean, String>> {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            var hello: Hello? = null
            val fake = thread {
                server.accept().use { s ->
                    hello = WireFrameCodec.read(s.getInputStream())?.decode<Hello>()
                    WireFrameCodec.writeFlush(s.getOutputStream(), reply)
                    // Hold the socket until the client is done with it.
                    try { s.getInputStream().read() } catch (_: Exception) {}
                }
            }
            val err = ByteArrayOutputStream()
            val saved = System.err
            System.setErr(PrintStream(err, true))
            val session = try {
                RuntimeSession.connect(WireListener.Session(server.localPort, "ab".repeat(32)))
            } finally {
                System.setErr(saved)
            }
            session?.close()
            fake.join(10_000)
            return hello to ((session != null) to err.toString())
        }
    }

    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    @Test
    fun `HELLO says this mez's build and hash encoding`() {
        val (hello, result) = connectTo(WireFrame.of(MessageType.WELCOME, welcome(HashScheme.VERSION)))
        assertNotNull(hello)
        assertEquals(HashScheme.VERSION, hello!!.hashScheme)
        assertEquals(ProjectStore.binaryIdentity, hello.mezVersion)
        assertTrue(result.first, "a runtime of the same encoding is used: ${result.second}")
    }

    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    @Test
    fun `a runtime of another hash encoding is refused even when it welcomes`() {
        val (_, result) = connectTo(WireFrame.of(MessageType.WELCOME, welcome(HashScheme.VERSION + 1, version = "nightly-old+1234567")))
        assertTrue(!result.first, "the connection must not be used")
        assertTrue(
            "the runtime was built by mez nightly-old+1234567 with hash encoding ${HashScheme.VERSION + 1}, " +
                "this mez is ${ProjectStore.binaryIdentity} with hash encoding ${HashScheme.VERSION}" in result.second,
            result.second,
        )
    }

    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    @Test
    fun `a runtime older than the check is refused`() {
        val (_, result) = connectTo(WireFrame.of(MessageType.WELCOME, welcome(null)))
        assertTrue(!result.first)
        assertTrue("the runtime was built by mez 0.1.0 with no hash encoding (it predates the check)" in result.second, result.second)
    }

    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    @Test
    fun `a runtime's own refusal is shown in full`() {
        val why = Toolchain.refusal("nightly-new+7654321", HashScheme.VERSION + 1, ProjectStore.binaryIdentity, HashScheme.VERSION)!!
        val (_, result) = connectTo(WireFrame.of(MessageType.REJECT, Reject(reason = Toolchain.REJECT_REASON, detail = why)))
        assertTrue(!result.first)
        assertTrue(why in result.second, result.second)
    }

    /**
     * `mez dev`'s own runtime, refused for its encoding: the refusal is all that is said. It used to be followed by
     * "the runtime failed to start" — the runtime started fine, and the line sent the reader looking for a crash.
     */
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    @Test
    fun `a dev runtime refused for its encoding says only the refusal`() {
        for (reply in listOf(
            WireFrame.of(MessageType.WELCOME, welcome(HashScheme.VERSION + 1, version = "nightly-old+1234567")),
            WireFrame.of(MessageType.REJECT, Reject(reason = Toolchain.REJECT_REASON,
                detail = Toolchain.refusal("nightly-new+7654321", HashScheme.VERSION + 1, ProjectStore.binaryIdentity, HashScheme.VERSION)!!)),
        )) {
            val printed = devSessionAgainst(reply)
            assertTrue(!printed.first, "no session is opened")
            assertTrue("hash encoding ${HashScheme.VERSION + 1}" in printed.second, printed.second)
            assertTrue("failed to start" !in printed.second, "only the refusal:\n${printed.second}")
        }
    }

    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    @Test
    fun `a dev runtime that dies before WELCOME still says it failed to start`() {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            val fake = thread { server.accept().use { s -> WireFrameCodec.read(s.getInputStream()) } }
            val (opened, err) = openDev(server)
            fake.join(10_000)
            assertTrue(!opened)
            assertTrue("the runtime failed to start" in err, err)
        }
    }

    /** `mez dev`'s session opened against a runtime that answers HELLO with [reply]: whether it opened, and what was printed. */
    private fun devSessionAgainst(reply: WireFrame): Pair<Boolean, String> =
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            val fake = thread {
                server.accept().use { s ->
                    WireFrameCodec.read(s.getInputStream())
                    WireFrameCodec.writeFlush(s.getOutputStream(), reply)
                    try { s.getInputStream().read() } catch (_: Exception) {}
                }
            }
            openDev(server).also { fake.join(10_000) }
        }

    private fun openDev(server: ServerSocket): Pair<Boolean, String> {
        // A child that lives through the handshake and is gone soon after, as a refused runtime is.
        val child = ProcessBuilder("sleep", "2").start()
        val socket = java.net.Socket(InetAddress.getLoopbackAddress(), server.localPort)
        val err = ByteArrayOutputStream()
        val saved = System.err
        System.setErr(PrintStream(err, true))
        val session = try {
            WireSession.open(child, socket.getOutputStream(), socket.getInputStream(), Thread {}, timing = false, stderrTail = null)
        } finally {
            System.setErr(saved)
            socket.close()
            child.destroyForcibly()
        }
        return (session != null) to err.toString()
    }

    @Test
    fun `a WELCOME of this encoding is no refusal`() {
        assertNull(RuntimeHandshake.refusal(welcome(HashScheme.VERSION, version = "anything")), "only the encoding decides")
    }
}
