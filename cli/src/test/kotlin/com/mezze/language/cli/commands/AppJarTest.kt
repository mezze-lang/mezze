package com.mezze.language.cli.commands

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.jar.JarFile
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * The app jar written from a template holds what the entry-by-entry writer put
 * in it: the runtime's entries bar its manifest and signatures, in order, then
 * the app's — and a JVM reads it as a jar with the app's manifest.
 */
class AppJarTest {

    @TempDir
    lateinit var dir: File

    private fun runtimeJar(): File = File(dir, "mezze-runtime.jar").apply {
        ZipOutputStream(outputStream()).use { z ->
            fun put(name: String, text: String, stored: Boolean = false) {
                val e = ZipEntry(name)
                if (stored) {
                    val b = text.toByteArray()
                    e.method = ZipEntry.STORED; e.size = b.size.toLong(); e.compressedSize = b.size.toLong()
                    e.crc = java.util.zip.CRC32().apply { update(b) }.value
                }
                z.putNextEntry(e); z.write(text.toByteArray()); z.closeEntry()
            }
            put("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\nMulti-Release: true\n\n")
            put("META-INF/SIGNER.SF", "signature")
            put("com/example/A.class", "class A ".repeat(500))
            put("com/example/B.class", "class B", stored = true)
            put("META-INF/services/x", "svc")
            put("META-INF/mezze/stdlib-snapshot.cbor", "snapshot ".repeat(1000))
            put("META-INF/mezze/stdlib-snapshot.fp", "fingerprint")
        }
    }

    private val app = listOf(
        "META-INF/mezze/embedded-app.cbor" to ByteArray(200_000) { (it % 251).toByte() },
        "META-INF/mezze/embedded-app.meta" to "meta".toByteArray(),
        "META-INF/MANIFEST.MF" to "Manifest-Version: 1.0\nMain-Class: Main\nMulti-Release: true\n\n".toByteArray(),
    )

    private fun contents(jar: File): List<Pair<String, String>> = ZipFile(jar).use { z ->
        z.entries().toList().map { e -> e.name to z.getInputStream(e).readBytes().contentHashCode().toString() }
    }

    /**
     * [jar] with the directory record of [name] taken out: its local entry stays where it was, named by
     * nothing — what a shadow jar merged from many holds (each merged jar's own META-INF/LICENSE.txt).
     */
    private fun orphan(jar: File, name: String) {
        val b = jar.readBytes()
        val bb = java.nio.ByteBuffer.wrap(b).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val endAt = b.size - 22
        val count = bb.getShort(endAt + 10).toInt()
        val cdOffset = bb.getInt(endAt + 16)
        val kept = java.io.ByteArrayOutputStream()
        var p = cdOffset; var n = 0
        repeat(count) {
            val len = 46 + bb.getShort(p + 28) + bb.getShort(p + 30) + bb.getShort(p + 32)
            if (String(b, p + 46, bb.getShort(p + 28).toInt()) != name) { kept.write(b, p, len); n++ }
            p += len
        }
        val cd = kept.toByteArray()
        val end = java.nio.ByteBuffer.allocate(22).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            .putInt(0x06054b50).putShort(0).putShort(0).putShort(n.toShort()).putShort(n.toShort())
            .putInt(cd.size).putInt(cdOffset).putShort(0).array()
        jar.writeBytes(b.copyOfRange(0, cdOffset) + cd + end)
    }

    /** Every entry a reader walking the jar's local entries in order meets (JarInputStream: the native build's). */
    private fun streamed(jar: File): List<String> = java.util.zip.ZipInputStream(jar.inputStream().buffered()).use { z ->
        generateSequence { z.nextEntry }.map { it.name }.toList()
    }

    @Test
    fun `a local entry the runtime's directory does not name is not copied`() {
        val rt = File(dir, "merged-runtime.jar")
        ZipOutputStream(rt.outputStream()).use { z ->
            for ((name, text) in listOf("com/example/A.class" to "class A", "orphan/LICENSE.txt" to "a merged jar's licence", "com/example/B.class" to "class B")) {
                z.putNextEntry(ZipEntry(name)); z.write(text.toByteArray()); z.closeEntry()
            }
        }
        orphan(rt, "orphan/LICENSE.txt")
        assertTrue("orphan/LICENSE.txt" in streamed(rt), "the runtime jar does not hold the orphan entry the test needs")
        val out = File(dir, "app.jar")
        assertTrue(AppJar.write(out, rt, File(dir, "templates"), app))
        val named = ZipFile(out).use { z -> z.entries().toList().map { it.name } }
        assertEquals(named, streamed(out), "a reader walking the jar's entries meets entries its directory does not name")
        ZipFile(out).use { z -> assertEquals("class B", String(z.getInputStream(z.getEntry("com/example/B.class")).readBytes())) }
    }

    @Test
    fun `the jar has the runtime's entries then the app's, and is a jar`() {
        val rt = runtimeJar()
        val out = File(dir, "app.jar")
        val templates = File(dir, "templates")
        assertTrue(AppJar.write(out, rt, templates, app), "a plain runtime jar is copied as it is")

        val names = contents(out).map { it.first }
        assertEquals(
            listOf("com/example/A.class", "com/example/B.class", "META-INF/services/x") + app.map { it.first },
            names,
            "manifest, signatures and the stdlib snapshot dropped, order kept, the app's last",
        )
        ZipFile(out).use { z ->
            for ((name, bytes) in app) assertTrue(bytes.contentEquals(z.getInputStream(z.getEntry(name)).readBytes()), name)
            assertEquals("class B", String(z.getInputStream(z.getEntry("com/example/B.class")).readBytes()))
        }
        JarFile(out).use { j -> assertEquals("Main", j.manifest.mainAttributes.getValue("Main-Class")) }

        // Again: the same entries and data, and the same bytes. No copy of the runtime is kept.
        val again = File(dir, "again.jar")
        assertTrue(AppJar.write(again, rt, templates, app))
        assertEquals(contents(out), contents(again))
        assertTrue(out.readBytes().contentEquals(again.readBytes()))
        assertEquals(0, templates.listFiles().orEmpty().count { it.name.startsWith("runtime-") })
    }

    @Test
    fun `a changed runtime jar is what the next jar holds, and a template an older mez kept is removed`() {
        val rt = runtimeJar()
        val templates = File(dir, "templates")
        templates.mkdirs(); File(templates, "runtime-0123.zip").writeText("an older mez's copy")
        assertTrue(AppJar.write(File(dir, "a.jar"), rt, templates, app))
        assertEquals(0, templates.listFiles()!!.count { it.name.startsWith("runtime-") })
        ZipOutputStream(rt.outputStream()).use { z -> z.putNextEntry(ZipEntry("com/example/C.class")); z.write("c".toByteArray()); z.closeEntry() }
        rt.setLastModified(rt.lastModified() + 5_000)
        val out = File(dir, "b.jar")
        assertTrue(AppJar.write(out, rt, templates, app))
        assertEquals(listOf("com/example/C.class") + app.map { it.first }, contents(out).map { it.first })
    }

    /** [name] in [jar] read through ZipInputStream, which checks a stored entry's CRC as it reads: its method and bytes. */
    private fun local(jar: File, name: String): Pair<Int, ByteArray> =
        java.util.zip.ZipInputStream(jar.inputStream().buffered()).use { zin ->
            val e = generateSequence { zin.nextEntry }.firstOrNull { it.name == name } ?: error("no $name")
            e.method to zin.readBytes()
        }

    private fun assertStored(jar: File, name: String, data: ByteArray) {
        ZipFile(jar).use { z ->
            val e = z.getEntry(name)
            assertEquals(ZipEntry.STORED, e.method, "$name is stored")
            assertEquals(data.size.toLong(), e.size); assertEquals(data.size.toLong(), e.compressedSize)
            assertEquals(java.util.zip.CRC32().apply { update(data) }.value, e.crc, "the central directory's CRC")
            assertTrue(data.contentEquals(z.getInputStream(e).readBytes()))
        }
        val (method, bytes) = local(jar, name)
        assertEquals(ZipEntry.STORED, method)
        assertTrue(data.contentEquals(bytes), "the local header's CRC and size read back the bytes")
    }

    private fun bigData(seed: Long): ByteArray {
        val rnd = java.util.Random(seed)
        return ByteArray(3_500_000) { i -> if (i % 97 < 60) (i % 251).toByte() else rnd.nextInt().toByte() }
    }

    /**
     * The app's IR is STORED, written from the slices it is spliced from (kept
     * elements, fresh ones), never joined; its CRC worked out as it is written and
     * put in both headers. Slices of every size, some past the writer's buffer.
     */
    @Test
    fun `a stored entry written from slices is its bytes, with their CRC`() {
        val rnd = java.util.Random(11)
        val data = bigData(11)
        val parts = ArrayList<AppJar.Data.Part>()
        var at = 0
        while (at < data.size) {
            val len = minOf(data.size - at, 1 + rnd.nextInt(if (rnd.nextBoolean()) 40 else 900_000))
            parts.add(AppJar.Data.Part(data, at, len)); at += len
        }
        val rt = runtimeJar()
        val out = File(dir, "sliced.jar")
        assertTrue(AppJar.writeData(out, rt, File(dir, "tpl"), listOf(
            "META-INF/mezze/embedded-app.cbor" to AppJar.Data(parts, stored = true),
            "META-INF/mezze/embedded-app.meta" to AppJar.Data.of("meta".toByteArray()),
        )))
        assertStored(out, "META-INF/mezze/embedded-app.cbor", data)
        // The entry after it is where the stored one's sizes say: read back through the local headers too.
        assertEquals("meta", String(local(out, "META-INF/mezze/embedded-app.meta").second))
        JarFile(out).use { j -> assertTrue(j.getEntry("com/example/A.class") != null) }
    }

    /** A stored entry streamed from a source as it is read (the store's elements): the same entry; a source short of its size is no jar. */
    @Test
    fun `a stored entry streamed as it is read is its bytes, and a wrong size is refused`() {
        val data = bigData(5)
        val rt = runtimeJar()
        val streamed = AppJar.Data.stored(data.size.toLong()) { sink ->
            var at = 0
            while (at < data.size) { val n = minOf(data.size - at, 70_001); sink(data.copyOfRange(at, at + n)); at += n }
        }
        val out = File(dir, "streamed.jar")
        assertTrue(AppJar.writeData(out, rt, File(dir, "tpl"), listOf("META-INF/mezze/embedded-app.cbor" to streamed)))
        assertStored(out, "META-INF/mezze/embedded-app.cbor", data)

        val short = AppJar.Data.stored(data.size.toLong() + 1) { sink -> sink(data) }
        val bad = File(dir, "bad.jar")
        assertFalse(AppJar.writeData(bad, rt, File(dir, "tpl"), listOf("META-INF/mezze/embedded-app.cbor" to short)), "a stored entry short of its size was written")
        assertFalse(bad.exists())
    }

    /**
     * The app's own entries carry a fixed time, not the build's clock: the same
     * project builds the same jar byte for byte, wherever and whenever it is built.
     */
    @Test
    fun `the app's entries carry a fixed time, so a jar built again is the same bytes`() {
        val rt = runtimeJar()
        val entries = listOf("META-INF/mezze/embedded-app.cbor" to AppJar.Data.of(bigData(5), stored = true), "META-INF/mezze/embedded-app.meta" to AppJar.Data.of("meta".toByteArray()))
        val a = File(dir, "a.jar"); val b = File(dir, "b.jar")
        assertTrue(AppJar.writeData(a, rt, File(dir, "tpl"), entries))
        assertTrue(AppJar.writeData(b, rt, File(dir, "tpl"), entries))
        ZipFile(a).use { z ->
            for (n in listOf("META-INF/mezze/embedded-app.cbor", "META-INF/mezze/embedded-app.meta"))
                assertEquals(java.time.LocalDateTime.of(2000, 1, 1, 0, 0), z.getEntry(n).timeLocal, "$n carries the build's clock")
        }
        assertTrue(a.readBytes().contentEquals(b.readBytes()), "two builds of the same entries differ")
    }

    /**
     * [jar] with its central directory record for [name] given twice, both naming the one entry —
     * what a jar merged from many (each with its own `META-INF/LICENSE.txt`) can hold.
     */
    private fun withSharedRecord(jar: File, name: String) {
        val b = jar.readBytes()
        val bb = java.nio.ByteBuffer.wrap(b).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val end = b.size - 22
        val count = bb.getShort(end + 10).toInt() and 0xFFFF
        val cdSize = bb.getInt(end + 12); val cdOffset = bb.getInt(end + 16)
        var p = cdOffset; var rec: ByteArray? = null
        repeat(count) {
            val n = bb.getShort(p + 28).toInt() and 0xFFFF; val x = bb.getShort(p + 30).toInt() and 0xFFFF; val c = bb.getShort(p + 32).toInt() and 0xFFFF
            if (String(b, p + 46, n) == name) rec = b.copyOfRange(p, p + 46 + n + x + c)
            p += 46 + n + x + c
        }
        val dup = rec ?: error("no $name")
        val out = java.io.ByteArrayOutputStream()
        out.write(b, 0, cdOffset + cdSize); out.write(dup)
        val eocd = java.nio.ByteBuffer.allocate(22).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        eocd.putInt(0x06054b50).putShort(0).putShort(0).putShort((count + 1).toShort()).putShort((count + 1).toShort())
            .putInt(cdSize + dup.size).putInt(cdOffset).putShort(0)
        out.write(eocd.array())
        jar.writeBytes(out.toByteArray())
    }

    @Test
    fun `a runtime jar whose records share an entry is copied, the entry once`() {
        val rt = runtimeJar()
        withSharedRecord(rt, "META-INF/services/x")
        val out = File(dir, "app.jar")
        assertTrue(AppJar.write(out, rt, File(dir, "templates"), app), "copied as it is, not refused")
        assertEquals(
            listOf("com/example/A.class", "com/example/B.class", "META-INF/services/x") + app.map { it.first },
            contents(out).map { it.first },
        )
        ZipFile(out).use { z -> assertEquals("svc", String(z.getInputStream(z.getEntry("META-INF/services/x")).readBytes())) }
    }

    @Test
    fun `a jar written over the last one replaces it, and leaves nothing beside it`() {
        val rt = runtimeJar()
        val out = File(dir, "out/app.jar").apply { parentFile.mkdirs() }
        val templates = File(dir, "templates")
        assertTrue(AppJar.write(out, rt, templates, app))
        File(out.parentFile, "app.jar.old-1").writeText("left by a run that was killed")
        val other = app.map { (n, b) -> n to if (n.endsWith(".meta")) "other".toByteArray() else b }
        assertTrue(AppJar.write(out, rt, templates, other))
        ZipFile(out).use { z -> assertEquals("other", String(z.getInputStream(z.getEntry("META-INF/mezze/embedded-app.meta")).readBytes())) }
        val end = System.nanoTime() + 10_000_000_000L
        while (System.nanoTime() < end && out.parentFile.list()!!.size > 1) Thread.sleep(10)
        assertEquals(listOf("app.jar"), out.parentFile.list()!!.toList(), "the jar it replaced, and one left behind, are deleted")
    }
}
