package com.mezze.interpreter.standalone

import com.mezze.language.parser.MezzeParser
import com.mezze.language.store.StoreSerialization
import com.mezze.language.typechecker.ModuleResolver
import com.mezze.language.typechecker.TypeChecker
import com.mezze.language.typechecker.module.ModuleTypeChecker
import com.mezze.wire.Exited
import com.mezze.wire.Hello
import com.mezze.wire.Load
import com.mezze.wire.MessageType
import com.mezze.wire.Quit
import com.mezze.wire.StdoutData
import com.mezze.wire.WireConnectBack
import com.mezze.wire.WireFrame
import com.mezze.wire.WireFrameCodec
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * The runtime's control channel is a socket it dials back to, so whatever the
 * JVM prints on its own stdout cannot corrupt the protocol.
 *
 * `-XX:+PrintCommandLineFlags` writes to fd 1 before `main` runs. On the stdio
 * transport the parent read those bytes as a frame header and failed the
 * handshake with PROTO_TOO_LARGE. Here the child runs with exactly that option,
 * the way `mez dev` spawns it (`--connect=<port>`, token in the environment), and
 * a program still runs: its output arrives as frames, and the JVM's lands on the
 * child's plain stdout.
 */
class ConnectBackTransportTest {

    @TempDir lateinit var dir: Path

    private fun runtimeJar(): File {
        val root = File(System.getProperty("mezze.project.root") ?: error("mezze.project.root not set"))
        return File(root, "interpreter/build/libs/mezze-runtime.jar").also {
            check(it.exists()) { "run :interpreter:runtimeShadowJar first: $it" }
        }
    }

    /** `main` printing [msg], packed the way a build packs an app for LOAD. */
    private fun packedApp(msg: String): Load {
        ModuleResolver.clearCache(); TypeChecker.clearCache()
        ModuleTypeChecker.clearCache(); ModuleTypeChecker.clearTypeCheckingStack()
        val src = "use std::effects::log::{println, Console}\n\nlet main = {} -> perform Console in println { msg = \"$msg\" }\n"
        val file = dir.resolve("src/main.mz")
        Files.createDirectories(file.parent)
        Files.writeString(file, src)
        val checked = TypeChecker().typeCheck(MezzeParser().parseParsedModule(src, file.toString()), dir.resolve("src"), true, null)
        val main = checked.loweredFunctions.single { it.name == "main" }
        val fns = File(dir.toFile(), "fns.cbor").apply { writeBytes(StoreSerialization.serializeFunctionIRList(checked.loweredFunctions)) }
        val meta = File(dir.toFile(), "meta.cbor").apply {
            writeBytes(StoreSerialization.serializeEmbeddedAppMeta(StoreSerialization.EmbeddedAppMeta(
                appName = "t", entryHash = main.hash.hex, entryName = "main",
                performerRecords = checked.performerRecords.map { it.toList() }, resultPrintType = null,
                hashScheme = com.mezze.language.ast.hashing.HashScheme.VERSION,
            )))
        }
        return Load(fnsCborPath = fns.path, metaCborPath = meta.path, cwd = dir.toString())
    }

    @Test
    @Timeout(value = 120, unit = TimeUnit.SECONDS)
    fun `a JVM option that prints to stdout leaves the protocol intact`() {
        val load = packedApp("hello over the socket")
        val java = File(System.getProperty("java.home"), "bin/java").absolutePath
        WireConnectBack.Acceptor.open().use { acceptor ->
            val pb = ProcessBuilder(
                java, "-XX:+PrintCommandLineFlags",
                "--enable-native-access=ALL-UNNAMED",
                "--add-opens=java.base/java.lang=ALL-UNNAMED",
                "--add-modules=jdk.incubator.vector",
                "-cp", runtimeJar().absolutePath,
                "com.mezze.interpreter.standalone.RuntimeServer",
                acceptor.childArg(),
            ).redirectError(ProcessBuilder.Redirect.INHERIT)
            pb.environment()[WireConnectBack.TOKEN_ENV] = acceptor.token
            val proc = pb.start()
            val childStdout = ByteArrayOutputStream()
            val pump = thread { proc.inputStream.copyTo(childStdout) }
            try {
                val socket = acceptor.accept(proc::isAlive, 60_000)
                assertNotNull(socket, "the runtime dialled back")
                val out = socket!!.getOutputStream()
                val inp = socket.getInputStream()

                WireFrameCodec.writeFlush(out, WireFrame.of(MessageType.HELLO, Hello(
                    client = "connect-back-test", capabilities = listOf("core", "exit_code"),
                    hashScheme = com.mezze.language.ast.hashing.HashScheme.VERSION)))
                assertEquals(MessageType.WELCOME, WireFrameCodec.read(inp)?.type, "the handshake survives the JVM's own output")

                WireFrameCodec.writeFlush(out, WireFrame.of(MessageType.LOAD, load))
                val printed = StringBuilder()
                var exited: Exited? = null
                while (exited == null) {
                    val f = WireFrameCodec.read(inp) ?: break
                    when (f.type) {
                        MessageType.STDOUT_DATA -> printed.append(String(f.decode<StdoutData>().bytes))
                        MessageType.EXITED -> exited = f.decode<Exited>()
                        else -> {}
                    }
                }
                assertEquals(0, exited?.code, "the program ran: $exited")
                assertTrue("hello over the socket" in printed, "the program's stdout reaches the parent: $printed")

                WireFrameCodec.writeFlush(out, WireFrame.of(MessageType.QUIT, Quit(reason = "done")))
                assertEquals(MessageType.BYE, WireFrameCodec.read(inp)?.type)
                assertTrue(proc.waitFor(20, TimeUnit.SECONDS), "exits after BYE")
                pump.join(5_000)
                assertTrue("-XX:" in childStdout.toString(), "the JVM's output stays on stdout: $childStdout")
            } finally {
                if (proc.isAlive) proc.destroyForcibly()
            }
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    fun `a connection without the token is not taken for the runtime`() {
        WireConnectBack.Acceptor.open().use { acceptor ->
            val impostor = java.net.Socket(java.net.InetAddress.getLoopbackAddress(), acceptor.port)
            impostor.getOutputStream().apply { write("0".repeat(64).toByteArray()); flush() }
            val real = thread { WireConnectBack.dial(acceptor.port, acceptor.token).use { Thread.sleep(500) } }
            val got = acceptor.accept({ true }, 10_000)
            assertNotNull(got, "the real child is accepted after the impostor is dropped")
            assertEquals(-1, impostor.getInputStream().read(), "the impostor was closed")
            got!!.close(); impostor.close(); real.join()
        }
    }
}
