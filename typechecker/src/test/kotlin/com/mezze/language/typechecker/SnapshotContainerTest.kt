package com.mezze.language.typechecker

import com.mezze.language.ast.MezzeType
import com.mezze.language.ast.MezzeTypeSerializer
import com.mezze.language.stdlib.FunctionChunk
import com.mezze.language.stdlib.LazyFunctionMap
import com.mezze.language.stdlib.SnapshotContainer
import com.mezze.language.stdlib.SnapshotLayoutException
import com.mezze.language.stdlib.StdlibRuntimeSnapshot
import com.mezze.language.truffleir.FunctionIR
import com.mezze.language.truffleir.LongLitIR
import com.mezze.language.truffleir.SourceInfo
import com.mezze.language.typedast.Hash
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.cbor.Cbor
import kotlinx.serialization.encodeToByteArray
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The snapshot file is sections behind an index, each decodable alone — the property that lets a
 * run read the modules it touches and none of the rest — and a file in any other layout is refused.
 */
class SnapshotContainerTest {

    private val SRC = SourceInfo(0, 0, 0, 0, 0)

    private fun fn(i: Int, file: String): FunctionIR = FunctionIR(
        hash = Hash("%064x".format(i)), name = "f$i", qualifiedName = "m::f$i",
        paramSlots = emptyList(), paramNames = emptyList(), localSlots = emptyList(), localNames = emptyList(),
        captureSlots = emptyList(), captureNames = emptyList(),
        body = LongLitIR(i.toLong(), SRC), sourceFile = file, sourceSection = SRC,
    )

    private val functions = (0 until 12).associate { i -> Hash("%064x".format(i)) to fn(i, "std/m${i % 3}.mz") }

    private fun container(): SnapshotContainer {
        val sections = StdlibRuntimeSnapshot.sections(functions, listOf(listOf("p")), emptyMap())
        return SnapshotContainer.parse(SnapshotContainer.assemble("test-schema", sections))
    }

    @Test
    fun `a section decodes alone, whatever the others hold, in any order`() {
        // The same large type recurs across sections: written shared, a later section
        // refers to the number an EARLIER one gave it unless each section numbers its own.
        val big = MezzeType.FunctionType(MezzeType.IntType, MezzeType.FunctionType(MezzeType.IntType, MezzeType.IntType))
        val ser = ListSerializer(MezzeTypeSerializer)
        val a = SnapshotContainer.encode(ser, listOf(big, big, MezzeType.StringType))
        val b = SnapshotContainer.encode(ser, listOf(MezzeType.StringType, big))
        val c = SnapshotContainer.parse(SnapshotContainer.assemble("s", linkedMapOf("a" to a, "b" to b)))
        assertEquals(listOf(MezzeType.StringType, big), c.decode("b", ser), "b read first, without a")
        assertEquals(listOf(big, big, MezzeType.StringType), c.decode("a", ser))
        assertEquals(listOf(MezzeType.StringType, big), c.decode("b", ser), "b read again")
    }

    @Test
    fun `lowered functions are read a source file at a time`() {
        val c = container()
        val core = c.decode(StdlibRuntimeSnapshot.CORE_SECTION, StdlibRuntimeSnapshot.coreSerializer)
        val map = LazyFunctionMap(c, core.functionChunks)
        SnapshotContainer.resetDecodeLog()
        assertEquals(12, map.size)
        assertEquals(12, map.keys.size)
        assertTrue(Hash("%064x".format(4)) in map)
        assertTrue(SnapshotContainer.decodeLog().keys.none { it.startsWith("functions/") }, "size, keys and containsKey read no function")
        assertEquals(functions.getValue(Hash("%064x".format(4))), map[Hash("%064x".format(4))])
        assertEquals(1, SnapshotContainer.decodeLog().keys.count { it.startsWith("functions/") }, "one get reads one chunk")
        assertEquals(functions, map.toMap(), "iterating reads the rest, and what it reads is what was written")
        assertEquals(3, SnapshotContainer.decodeLog().keys.count { it.startsWith("functions/") })
    }

    @Test
    fun `concurrent first access decodes a section once and every thread gets that one`() {
        val c = container()
        val core = c.decode(StdlibRuntimeSnapshot.CORE_SECTION, StdlibRuntimeSnapshot.coreSerializer)
        val map = LazyFunctionMap(c, core.functionChunks)
        SnapshotContainer.resetDecodeLog()
        val h = Hash("%064x".format(7))
        val threads = 16
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(threads)
        try {
            val results = (1..threads).map { pool.submit<FunctionIR?> { start.await(); map[h] } }
            start.countDown()
            val got = results.map { it.get(30, TimeUnit.SECONDS) }
            assertTrue(got.all { it === got[0] }, "one decoded object, not one per thread")
        } finally { pool.shutdownNow() }
        val chunk = core.functionChunks.indexOfFirst { h in it.hashes }
        assertEquals(1, SnapshotContainer.decodeLog()[StdlibRuntimeSnapshot.functionSection(chunk)])
    }

    @Test
    fun `a section map reads each key once under concurrent first access`() {
        val reads = java.util.concurrent.atomic.AtomicInteger()
        val m = SectionMap<String, String>(listOf("a", "b")) { reads.incrementAndGet(); Thread.sleep(20); it.uppercase() }
        val pool = Executors.newFixedThreadPool(8)
        try {
            val start = CountDownLatch(1)
            val fs = (1..8).map { pool.submit<String?> { start.await(); m["a"] } }
            start.countDown()
            assertTrue(fs.all { it.get(30, TimeUnit.SECONDS) == "A" })
        } finally { pool.shutdownNow() }
        assertEquals(1, reads.get())
        assertNull(m["c"])
        assertEquals(1, reads.get(), "an absent key reads nothing")
        assertEquals(mapOf("a" to "A", "b" to "B"), m.toMap())
        assertEquals(2, reads.get())
    }

    @OptIn(ExperimentalSerializationApi::class)
    @Test
    fun `a snapshot in the old single-document layout is refused, not misread`() {
        // The old file was one CBOR map of the whole snapshot.
        val old = Cbor { }.encodeToByteArray(mapOf("version" to 1, "functions" to 2))
        val e = assertThrows(SnapshotLayoutException::class.java) { SnapshotContainer.parse(old) }
        assertTrue("older single-document" in e.message!!, e.message)
        assertThrows(SnapshotLayoutException::class.java) { SnapshotContainer.parse(ByteArray(3)) }
        assertThrows(SnapshotLayoutException::class.java) { SnapshotContainer.open(old.inputStream()) }
    }

    @Test
    fun `a snapshot of another layout version is refused`() {
        val good = SnapshotContainer.assemble("s", linkedMapOf("x" to byteArrayOf(1)))
        SnapshotContainer.parse(good)
        // The index is CBOR; its `format` is the only 0x02 right after the first key. Rewrite it as 3.
        val idx = good.copyOfRange(12, 12 + (((good[8].toInt() and 0xff) shl 24) or ((good[9].toInt() and 0xff) shl 16) or ((good[10].toInt() and 0xff) shl 8) or (good[11].toInt() and 0xff)))
        val at = (0 until idx.size - 1).first { idx[it] == 0x02.toByte() && idx[it - 1] == 't'.code.toByte() }
        val other = good.copyOf().also { it[12 + at] = 0x03 }
        val e = assertThrows(SnapshotLayoutException::class.java) { SnapshotContainer.parse(other) }
        assertTrue("layout 3" in e.message!!, e.message)
    }

    @Test
    fun `reading a stream returns at the index and each section waits for its own bytes`() {
        val file = SnapshotContainer.assemble("s", linkedMapOf("first" to ByteArray(1000) { 1 }, "second" to ByteArray(5000) { 2 }))
        val slow = object : java.io.InputStream() {
            private val base = file.inputStream()
            override fun read(): Int = base.read()
            override fun read(b: ByteArray, off: Int, len: Int): Int { Thread.sleep(2); return base.read(b, off, minOf(len, 700)) }
        }
        val c = SnapshotContainer.open(slow)
        assertEquals(setOf("first", "second"), c.names)
        assertTrue(c.bytesOf("first").all { it == 1.toByte() })
        assertTrue(c.bytesOf("second").all { it == 2.toByte() } && c.bytesOf("second").size == 5000)
    }

    @Test
    fun `a file already in memory is read a section at a time, never copied whole`() {
        val file = SnapshotContainer.assemble("s", linkedMapOf(
            "first" to ByteArray(1000) { 1 }, "second" to ByteArray(5000) { 2 }, "big" to ByteArray(200_000) { 3 },
        ))
        var read = 0L
        fun counting() = object : java.io.ByteArrayInputStream(file) {
            override fun read(): Int = super.read().also { if (it >= 0) read++ }
            override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it > 0) read += it }
        }
        val c = SnapshotContainer.openSeekable(counting()) { counting() }
        assertEquals(setOf("first", "second", "big"), c.names)
        assertTrue(c.bytesOf("second").let { b -> b.size == 5000 && b.all { it == 2.toByte() } })
        assertTrue(c.bytesOf("first").let { b -> b.size == 1000 && b.all { it == 1.toByte() } })
        c.awaitAll()
        assertTrue(read < 20_000, "only the index and the sections asked for are read: $read of ${file.size} bytes")
    }
}
