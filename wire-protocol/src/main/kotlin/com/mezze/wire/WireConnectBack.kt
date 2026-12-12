package com.mezze.wire

import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.SecureRandom

/**
 * The control channel between `mez` and the runtime JVM it spawns: a loopback
 * socket the CHILD dials back to, instead of the child's stdin/stdout.
 *
 * Stdout cannot carry the protocol. The JVM writes to fd 1 before any Mezze code
 * runs (`-XX:+PrintCommandLineFlags`, `-Xlog:…:stdout`, a native library's
 * `printf`), and a frame stream with stray bytes in it is unrecoverable — the
 * parent read the flags as a frame length and failed the handshake with
 * PROTO_TOO_LARGE. On its own socket the protocol shares nothing with anything
 * that prints, and the child's stdout is left a plain stream for the parent to
 * pass through to the user.
 *
 * ## Who may connect
 *
 * The parent listens; any local process can reach a loopback port, and whoever
 * connects first would be handed the program, its stdin and its output. So the
 * dialler proves it is the child this parent started: its first bytes are a
 * 256-bit token the parent generated and passed in the child's ENVIRONMENT
 * ([TOKEN_ENV]) — not argv, which every user on the machine can read in `ps`.
 * The parent compares with [WireListener.tokenMatches] (constant time) and drops
 * a connection that does not present it, then keeps waiting for the real child.
 * A connection that presents the token gets nothing back until the parent sends
 * HELLO, exactly as on the stdio transport.
 *
 * The other direction needs no proof: the port reaches the child in its own argv
 * from the parent that is listening on it, and a bound port cannot be taken over.
 */
object WireConnectBack {

    /** The runtime argument naming the port to dial: `--connect=<port>`. */
    const val ARG = "--connect"

    /** The child-environment variable carrying the token. */
    const val TOKEN_ENV = "MEZZE_WIRE_TOKEN"

    private const val TOKEN_BYTES = 32
    private const val TOKEN_CHARS = TOKEN_BYTES * 2

    /** The port a runtime's args ask it to dial, or null for the stdio transport. */
    fun portFromArgs(args: Array<String>): Int? =
        args.firstOrNull { it.startsWith("$ARG=") }?.substringAfter("=")?.toIntOrNull()

    /**
     * The child side: connect to the parent and present [token]. The returned
     * socket carries frames in both directions from here on.
     */
    fun dial(port: Int, token: String): Socket {
        val socket = Socket(InetAddress.getLoopbackAddress(), port)
        socket.tcpNoDelay = true
        val out = socket.getOutputStream()
        out.write(token.toByteArray(Charsets.US_ASCII))
        out.flush()
        return socket
    }

    /**
     * The parent side: a listening loopback port and the token the child must
     * present. [childArg] goes on the child's command line and [token] into its
     * environment as [TOKEN_ENV].
     */
    class Acceptor private constructor(private val server: ServerSocket, val token: String) : AutoCloseable {

        val port: Int get() = server.localPort

        fun childArg(): String = "$ARG=$port"

        /**
         * Wait for the child to dial in and present the token, while [alive] says
         * it is still running and until [timeoutMs] has passed. Connections that do
         * not present the token are closed and waiting continues. Null when the
         * child exited (or never connected in time) — the caller reports why from
         * the child's stderr.
         */
        fun accept(alive: () -> Boolean, timeoutMs: Long): Socket? {
            val deadline = System.nanoTime() + timeoutMs * 1_000_000
            server.soTimeout = POLL_MS
            while (System.nanoTime() < deadline) {
                val socket = try {
                    server.accept()
                } catch (_: SocketTimeoutException) {
                    if (!alive()) return null
                    continue
                }
                if (authenticated(socket)) {
                    socket.soTimeout = 0
                    socket.tcpNoDelay = true
                    return socket
                }
                try { socket.close() } catch (_: IOException) {}
            }
            return null
        }

        /** Read exactly the token's length — a peer that sends less, or stalls, is not the child. */
        private fun authenticated(socket: Socket): Boolean = try {
            socket.soTimeout = AUTH_TIMEOUT_MS
            val presented = ByteArray(TOKEN_CHARS)
            DataInputStream(socket.getInputStream()).readFully(presented)
            WireListener.tokenMatches(token, String(presented, Charsets.US_ASCII))
        } catch (_: SocketTimeoutException) {
            false
        } catch (_: EOFException) {
            false
        } catch (_: IOException) {
            false
        }

        /** Stop listening. The accepted connection, if any, is the caller's and stays open. */
        override fun close() {
            try { server.close() } catch (_: IOException) {}
        }

        companion object {
            private const val POLL_MS = 200
            private const val AUTH_TIMEOUT_MS = 5_000

            fun open(): Acceptor {
                // Loopback ADDRESS explicitly and port 0 — see WireListener.bind.
                val server = ServerSocket(0, 4, InetAddress.getLoopbackAddress())
                val bytes = ByteArray(TOKEN_BYTES).also { SecureRandom().nextBytes(it) }
                return Acceptor(server, bytes.joinToString("") { "%02x".format(it) })
            }
        }
    }
}
