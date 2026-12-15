package com.mezze.interpreter.standalone

import com.mezze.language.ast.hashing.HashScheme
import com.mezze.language.store.StoreSerialization
import com.mezze.wire.Exited
import com.mezze.wire.Hello
import com.mezze.wire.Load
import com.mezze.wire.MessageType
import com.mezze.wire.Reject
import com.mezze.wire.Toolchain
import com.mezze.wire.Welcome
import com.mezze.wire.WireConnectBack
import com.mezze.wire.WireFrame
import com.mezze.wire.WireFrameCodec
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * A runtime refuses a client whose hashes are computed another way, and a LOAD
 * whose code was compiled under another encoding — code arrives by hash, and
 * running it under another encoding would run something other than what was named.
 */
class ToolchainHandshakeTest {

    @TempDir lateinit var dir: Path

    /** Feed [hello] to the server's handshake (as SocketTransportAuthTest does), returning what it sends back. */
    private fun handshakeWith(hello: Hello, requiredToken: String? = null): List<WireFrame> {
        val toServer = PipedOutputStream()
        val serverIn = PipedInputStream(toServer, 64 * 1024)
        WireFrameCodec.writeFlush(toServer, WireFrame.of(MessageType.HELLO, hello))
        val sent = mutableListOf<WireFrame>()
        val handshake = RuntimeServer::class.java.getDeclaredMethod(
            "handshake", java.io.InputStream::class.java, Function1::class.java, java.io.PrintStream::class.java, String::class.java,
        ).apply { isAccessible = true }
        val send: (WireFrame) -> Unit = { sent.add(it) }
        try {
            handshake.invoke(RuntimeServer, serverIn, send, java.io.PrintStream(ByteArrayOutputStream()), requiredToken)
        } catch (_: java.lang.reflect.InvocationTargetException) {
            // A refused handshake throws after its REJECT.
        }
        return sent
    }

    private fun reject(frames: List<WireFrame>): Reject {
        assertTrue(frames.none { it.type == MessageType.WELCOME }, "a refused client must never be welcomed: ${frames.map { it.type }}")
        return frames.first { it.type == MessageType.REJECT }.decode<Reject>()
    }

    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    @Test
    fun `a client of another hash encoding is refused, naming both builds`() {
        val r = reject(handshakeWith(Hello(client = "mez-dev", mezVersion = "nightly-other+0000000", hashScheme = HashScheme.VERSION + 1)))
        assertEquals(Toolchain.REJECT_REASON, r.reason)
        assertTrue(r.detail.startsWith(
            "the runtime was built by mez ${RuntimeBuild.version} with hash encoding ${HashScheme.VERSION}, " +
                "this mez is nightly-other+0000000 with hash encoding ${HashScheme.VERSION + 1}",
        ), r.detail)
        assertTrue("Reinstall mez" in r.detail, r.detail)
    }

    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    @Test
    fun `a client that reports no hash encoding is refused`() {
        val r = reject(handshakeWith(Hello(client = "mez-dev")))
        assertEquals(Toolchain.REJECT_REASON, r.reason)
        assertTrue("no hash encoding (it predates the check)" in r.detail, r.detail)
    }

    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    @Test
    fun `a client of this encoding is welcomed, and told the runtime's build and encoding`() {
        val frames = handshakeWith(Hello(client = "mez-dev", mezVersion = "nightly-other+0000000", hashScheme = HashScheme.VERSION))
        val info = frames.first { it.type == MessageType.WELCOME }.decode<Welcome>().runtimeInfo
        assertEquals(HashScheme.VERSION, info.hashScheme)
        assertEquals(RuntimeBuild.version, info.runtimeVersion)
        assertNotEquals("unknown", RuntimeBuild.version, "the build writes the runtime's version as a resource")
    }

    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    @Test
    fun `the token is still checked before anything else`() {
        val r = reject(handshakeWith(Hello(client = "attacker", hashScheme = HashScheme.VERSION + 1), requiredToken = "e".repeat(64)))
        assertEquals("unauthorized", r.reason, "an unauthenticated client must not learn the runtime's build")
    }

    // ── end to end: the runtime as `mez dev` spawns it ─────────────────────

    private fun runtimeJar(): File {
        val root = File(System.getProperty("mezze.project.root") ?: error("mezze.project.root not set"))
        return File(root, "interpreter/build/libs/mezze-runtime.jar").also {
            check(it.exists()) { "run :interpreter:runtimeShadowJar first: $it" }
        }
    }

    /** Run the real runtime, dialled back on a socket, and hand [talk] its streams. */
    private fun withRuntime(talk: (out: java.io.OutputStream, inp: java.io.InputStream, proc: Process) -> Unit) {
        val java = File(System.getProperty("java.home"), "bin/java").absolutePath
        WireConnectBack.Acceptor.open().use { acceptor ->
            val pb = ProcessBuilder(
                java, "--enable-native-access=ALL-UNNAMED", "--add-opens=java.base/java.lang=ALL-UNNAMED",
                "--add-modules=jdk.incubator.vector", "-cp", runtimeJar().absolutePath,
                "com.mezze.interpreter.standalone.RuntimeServer", acceptor.childArg(),
            ).redirectError(ProcessBuilder.Redirect.DISCARD).redirectOutput(ProcessBuilder.Redirect.DISCARD)
            pb.environment()[WireConnectBack.TOKEN_ENV] = acceptor.token
            val proc = pb.start()
            try {
                val socket = acceptor.accept(proc::isAlive, 60_000)
                assertNotNull(socket, "the runtime dialled back")
                socket!!.use { talk(it.getOutputStream(), it.getInputStream(), proc) }
            } finally {
                if (proc.isAlive) proc.destroyForcibly()
            }
        }
    }

    @Test
    @Timeout(value = 120, unit = TimeUnit.SECONDS)
    fun `the runtime refuses a mez of another hash encoding and exits`() {
        withRuntime { out, inp, proc ->
            WireFrameCodec.writeFlush(out, WireFrame.of(MessageType.HELLO, Hello(
                client = "mez-dev", mezVersion = "nightly-other+0000000", hashScheme = HashScheme.VERSION + 1,
            )))
            val reply = WireFrameCodec.read(inp)
            assertEquals(MessageType.REJECT, reply?.type, "a mismatched mez is refused, not welcomed")
            val r = reply!!.decode<Reject>()
            assertEquals(Toolchain.REJECT_REASON, r.reason)
            assertTrue("this mez is nightly-other+0000000 with hash encoding ${HashScheme.VERSION + 1}" in r.detail, r.detail)
            assertTrue("with hash encoding ${HashScheme.VERSION}," in r.detail, r.detail)
            assertTrue(proc.waitFor(30, TimeUnit.SECONDS), "the refused runtime does not stay up")
        }
    }

    @Test
    @Timeout(value = 120, unit = TimeUnit.SECONDS)
    fun `the runtime refuses to LOAD code compiled under another hash encoding`() {
        val meta = File(dir.toFile(), "meta.cbor").apply {
            writeBytes(StoreSerialization.serializeEmbeddedAppMeta(StoreSerialization.EmbeddedAppMeta(
                appName = "t", entryHash = "ab".repeat(32), entryName = "main", performerRecords = emptyList(),
                hashScheme = HashScheme.VERSION + 1, mezVersion = "nightly-other+0000000",
            )))
        }
        // Not IR: refused on the metadata before the functions are read.
        val fns = File(dir.toFile(), "fns.cbor").apply { writeBytes(byteArrayOf(0x9F.toByte(), 0xFF.toByte())) }
        withRuntime { out, inp, _ ->
            WireFrameCodec.writeFlush(out, WireFrame.of(MessageType.HELLO, Hello(
                client = "mez-dev", capabilities = listOf("core", "exit_code"), hashScheme = HashScheme.VERSION,
            )))
            assertEquals(MessageType.WELCOME, WireFrameCodec.read(inp)?.type)
            WireFrameCodec.writeFlush(out, WireFrame.of(MessageType.LOAD, Load(fnsCborPath = fns.path, metaCborPath = meta.path)))
            var exited: Exited? = null
            while (exited == null) {
                val f = WireFrameCodec.read(inp) ?: break
                if (f.type == MessageType.EXITED) exited = f.decode<Exited>()
            }
            assertNotNull(exited, "the LOAD ends")
            val msg = exited!!.detail?.message.orEmpty()
            assertEquals(1, exited.code, msg)
            assertTrue(msg.startsWith("this app was compiled by mez nightly-other+0000000 with hash encoding ${HashScheme.VERSION + 1}"), msg)
            assertTrue("reads hash encoding ${HashScheme.VERSION}" in msg, msg)
        }
    }
}
