package com.mezze.wire

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The handshake carries each end's hash encoding and mez version, and [Toolchain]
 * decides from them — the frames' half of the check RuntimeServer and the CLI apply.
 */
@OptIn(ExperimentalSerializationApi::class)
class ToolchainTest {

    /** HELLO as a peer older than the check writes it. */
    @Serializable
    private data class OldHello(
        @SerialName("version_major") val versionMajor: Int = 1,
        @SerialName("version_minor") val versionMinor: Int = 1,
        val client: String,
    )

    @Test
    fun `HELLO carries the client's version and hash encoding`() {
        val h = Hello(client = "mez-dev", mezVersion = "nightly-202612150101+abc1234", hashScheme = 7)
        val back = WireFrame.of(MessageType.HELLO, h).decode<Hello>()
        assertEquals("nightly-202612150101+abc1234", back.mezVersion)
        assertEquals(7, back.hashScheme)
    }

    @Test
    fun `WELCOME carries the runtime's hash encoding beside its version`() {
        val info = RuntimeInfo(runtimeVersion = "nightly-1+def", jvmVendor = "v", jvmVersion = "25", hashScheme = 7)
        val w = Welcome(1, 1, emptyList(), 1, 1, emptyList(), info)
        val back = WireFrame.of(MessageType.WELCOME, w).decode<Welcome>().runtimeInfo
        assertEquals(7, back.hashScheme)
        assertEquals("nightly-1+def", back.runtimeVersion)
    }

    @Test
    fun `an older peer's HELLO still decodes, saying no encoding`() {
        val old = WireFrame(MessageType.HELLO, WireProtocol.cbor.encodeToByteArray(OldHello.serializer(), OldHello(client = "mez-dev")))
        val h = old.decode<Hello>()
        assertEquals("mez-dev", h.client)
        assertNull(h.hashScheme)
        assertNull(h.mezVersion)
    }

    @Test
    fun `an older peer reads a new HELLO, skipping the fields it does not know`() {
        val new = WireFrame.of(MessageType.HELLO, Hello(client = "mez-dev", mezVersion = "x", hashScheme = 3))
        assertEquals("mez-dev", WireProtocol.cbor.decodeFromByteArray(OldHello.serializer(), new.payload).client)
    }

    @Test
    fun `the same encoding is no refusal, whatever the versions`() {
        assertNull(Toolchain.refusal("nightly-1+aaa", 2, "nightly-2+bbb", 2), "only the encoding decides")
    }

    @Test
    fun `another encoding is refused naming both builds, both encodings and what to do`() {
        val why = Toolchain.refusal("nightly-1+aaa", 2, "nightly-2+bbb", 3)!!
        assertTrue(why.startsWith("the runtime was built by mez nightly-1+aaa with hash encoding 2, this mez is nightly-2+bbb with hash encoding 3"), why)
        assertTrue("Reinstall mez" in why && "rebuild the app" in why, why)
    }

    @Test
    fun `a peer that reports no encoding is refused as predating the check`() {
        val oldClient = Toolchain.refusal("nightly-1+aaa", 2, null, null)!!
        assertTrue("this mez is (unknown version) with no hash encoding (it predates the check)" in oldClient, oldClient)
        val oldRuntime = Toolchain.refusal("0.1.0", null, "nightly-2+bbb", 2)!!
        assertTrue("the runtime was built by mez 0.1.0 with no hash encoding (it predates the check)" in oldRuntime, oldRuntime)
    }
}
