package com.mezze.language.cli.commands

import org.junit.jupiter.api.Assertions.assertEquals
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

    @Test
    fun `the jar has the runtime's entries then the app's, and is a jar`() {
        val rt = runtimeJar()
        val out = File(dir, "app.jar")
        val templates = File(dir, "templates")
        assertTrue(AppJar.write(out, rt, templates, app), "a plain runtime jar is used as a template")

        val names = contents(out).map { it.first }
        assertEquals(
            listOf("com/example/A.class", "com/example/B.class", "META-INF/services/x") + app.map { it.first },
            names,
            "manifest and signatures dropped, order kept, the app's last",
        )
        ZipFile(out).use { z ->
            for ((name, bytes) in app) assertTrue(bytes.contentEquals(z.getInputStream(z.getEntry(name)).readBytes()), name)
            assertEquals("class B", String(z.getInputStream(z.getEntry("com/example/B.class")).readBytes()))
        }
        JarFile(out).use { j -> assertEquals("Main", j.manifest.mainAttributes.getValue("Main-Class")) }

        // Again from the same template: the same entries and data.
        val again = File(dir, "again.jar")
        assertTrue(AppJar.write(again, rt, templates, app))
        assertEquals(contents(out), contents(again))
        assertEquals(1, templates.listFiles()!!.count { it.name.startsWith("runtime-") })
    }

    @Test
    fun `a changed runtime jar gets a new template`() {
        val rt = runtimeJar()
        val templates = File(dir, "templates")
        assertTrue(AppJar.write(File(dir, "a.jar"), rt, templates, app))
        ZipOutputStream(rt.outputStream()).use { z -> z.putNextEntry(ZipEntry("com/example/C.class")); z.write("c".toByteArray()); z.closeEntry() }
        rt.setLastModified(rt.lastModified() + 5_000)
        val out = File(dir, "b.jar")
        assertTrue(AppJar.write(out, rt, templates, app))
        assertEquals(listOf("com/example/C.class") + app.map { it.first }, contents(out).map { it.first })
    }

    @Test
    fun `an entry deflated in parallel chunks reads back whole, the same at any thread count`() {
        // 3.5 chunks of compressible but not trivial bytes: every chunk boundary, and a short last chunk.
        val rnd = java.util.Random(7)
        val data = ByteArray(AppJar.CHUNK * 7 / 2) { i -> if (i % 97 < 60) (i % 251).toByte() else rnd.nextInt().toByte() }
        val packed = AppJar.deflate(data)
        val one = java.util.concurrent.ForkJoinPool(1).let { p -> try { p.submit<ByteArray> { AppJar.deflate(data) }.get() } finally { p.shutdown() } }
        assertTrue(packed.contentEquals(one), "the deflated bytes do not depend on the thread count")
        val inf = java.util.zip.Inflater(true).apply { setInput(packed) }
        val back = ByteArray(data.size)
        var n = 0
        while (n < back.size && !inf.finished()) n += inf.inflate(back, n, back.size - n)
        assertEquals(data.size, n)
        assertTrue(inf.finished(), "one stream, ended once")
        assertTrue(data.contentEquals(back))
        val rt = runtimeJar()
        val out = File(dir, "big.jar")
        assertTrue(AppJar.write(out, rt, File(dir, "tpl"), listOf("META-INF/mezze/embedded-app.cbor" to data)))
        ZipFile(out).use { z -> assertTrue(data.contentEquals(z.getInputStream(z.getEntry("META-INF/mezze/embedded-app.cbor")).readBytes())) }
    }

    /**
     * The app's IR is packed as the slices it is spliced from (kept elements in the
     * store's buckets, fresh ones on their own), never joined: deflated across slice
     * and chunk boundaries alike, it is the stream the whole array deflates to.
     */
    @Test
    fun `an entry written from slices is the entry written whole`() {
        val rnd = java.util.Random(11)
        val data = ByteArray(AppJar.CHUNK * 5 / 2 + 123) { i -> if (i % 89 < 50) (i % 241).toByte() else rnd.nextInt().toByte() }
        // Slices of every size, some crossing a chunk boundary, some tiny.
        val parts = ArrayList<AppJar.Data.Part>()
        var at = 0
        while (at < data.size) {
            val len = minOf(data.size - at, 1 + rnd.nextInt(if (rnd.nextBoolean()) 40 else 400_000))
            parts.add(AppJar.Data.Part(data, at, len)); at += len
        }
        val sliced = AppJar.Data(parts)
        val joined = AppJar.deflateParts(sliced).let { ps -> ByteArray(ps.sumOf { it.size }).also { o -> var x = 0; for (p in ps) { System.arraycopy(p, 0, o, x, p.size); x += p.size } } }
        assertTrue(joined.contentEquals(AppJar.deflate(data)), "slices deflate to the stream the whole array does")
        val rt = runtimeJar()
        val out = File(dir, "sliced.jar")
        assertTrue(AppJar.writeData(out, rt, File(dir, "tpl"), listOf("META-INF/mezze/embedded-app.cbor" to sliced)))
        ZipFile(out).use { z -> assertTrue(data.contentEquals(z.getInputStream(z.getEntry("META-INF/mezze/embedded-app.cbor")).readBytes())) }
    }
}
