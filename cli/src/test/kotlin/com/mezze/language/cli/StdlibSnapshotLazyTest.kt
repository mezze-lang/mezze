package com.mezze.language.cli

import com.mezze.language.stdlib.SnapshotContainer
import com.mezze.language.stdlib.StdlibSnapshotFile
import com.mezze.language.typechecker.PrecompiledStdlib
import com.mezze.language.typechecker.StdlibSnapshot
import com.mezze.language.typechecker.StdlibSnapshotData
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.cbor.Cbor
import kotlinx.serialization.encodeToByteArray
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * The precompiled stdlib is read where it is used. What a run decodes is checked in a JVM of its own
 * ([SnapshotProbe]); that the lazy readers give what an eager read of the whole file gives is checked
 * here, against the real snapshot.
 */
class StdlibSnapshotLazyTest {

    private class Probe(val exit: Int, val out: List<String>, val err: String) {
        val present get() = out.first { it.startsWith("present ") }.removePrefix("present ").toBoolean()
        /** section -> times decoded */
        val decoded: Map<String, Int> get() = out.filter { it.startsWith("decoded ") }
            .associate { l -> l.split(' ').let { it[1] to it[2].toInt() } }
    }

    private fun probe(mode: String, vararg classpathFirst: File): Probe {
        val java = File(System.getProperty("java.home"), "bin/java").path
        val cp = (classpathFirst.map { it.path } + System.getProperty("java.class.path")).joinToString(File.pathSeparator)
        val p = ProcessBuilder(java, "-Xss16m", "-cp", cp, "com.mezze.language.cli.SnapshotProbe", mode)
            .redirectErrorStream(false).start()
        val err = StringBuilder()
        val errThread = Thread { err.append(p.errorStream.bufferedReader().readText()) }.also { it.start() }
        val out = com.mezze.testing.ChildOutput.within(p, 300, TimeUnit.SECONDS, "probe timed out").lines().let { if (it.last().isEmpty()) it.dropLast(1) else it }
        errThread.join()
        return Probe(p.exitValue(), out, err.toString())
    }

    private val container get() = StdlibSnapshotFile.container() ?: error("no snapshot on the class path — run :cli:compileStdlib")

    @Test
    fun `a check-shaped run decodes no lowered functions and only the modules it touches`() {
        val r = probe("check")
        assertEquals(0, r.exit, r.err)
        assertTrue(r.present, r.err)
        assertTrue("result Success" in r.out, "the probe's program must check: ${r.out} ${r.err}")
        val d = r.decoded
        println("check-shaped run decoded: " + d.keys.sorted())
        assertTrue(d.keys.none { it.startsWith("functions/") }, "a check decoded lowered functions: ${d.keys.filter { it.startsWith("functions/") }}")
        for (never in listOf("dependencyGraph", "abilityImpls", "dictMethods")) assertFalse(never in d, "a check decoded $never")
        val total = StdlibSnapshotData.modules.size
        val typed = d.keys.filter { it.startsWith("typed/") }.map { it.removePrefix("typed/") }
        val stamped = d.keys.filter { it.startsWith("stamped/") }.map { it.removePrefix("stamped/") }
        assertTrue("std::effects::log" in stamped, "the module the program imports is read: $stamped")
        assertTrue(typed.size < total / 2, "bodies read: ${typed.size} of $total: $typed")
        assertTrue(stamped.size < total, "stamped read: ${stamped.size} of $total")
        for (unrelated in listOf("std::http", "std::effects::db", "std::effects::net", "std::syntax", "std::codebase")) {
            assertFalse(unrelated in typed || unrelated in stamped, "$unrelated is not imported, and was read")
        }
        for ((section, n) in d) assertEquals(1, n, "section $section was decoded $n times in one run")
    }

    @Test
    fun `concurrent first access reads each section once and every thread gets the one`() {
        val r = probe("race")
        assertEquals(0, r.exit, r.err)
        for (i in 0..2) assertTrue("same-instance $i true" in r.out, "threads got different objects for access $i: ${r.out}")
        assertTrue("same-modules true" in r.out, "threads got different module results: ${r.out}")
        for ((section, n) in r.decoded) assertEquals(1, n, "section $section was decoded $n times by racing threads")
    }

    @OptIn(ExperimentalSerializationApi::class)
    @Test
    fun `a snapshot in the old layout is refused with the stale-snapshot error and not read`(@TempDir dir: File) {
        val meta = File(dir, "META-INF/mezze").also { it.mkdirs() }
        // The old file was one CBOR map holding the whole snapshot.
        File(meta, "stdlib-snapshot.cbor").writeBytes(Cbor { }.encodeToByteArray(mapOf("version" to 1, "functions" to 2)))
        val r = probe("present", dir)
        assertEquals(0, r.exit, r.err)
        assertFalse(r.present, "an old-layout snapshot was read")
        assertTrue("stdlib snapshot is STALE" in r.err, "expected the stale-snapshot message, got: ${r.err}")
    }

    @Test
    fun `a snapshot of another layout version or schema is refused too`(@TempDir dir: File) {
        val meta = File(dir, "META-INF/mezze").also { it.mkdirs() }
        // The real file, with its fingerprint falsified: the existing skew path, before any section is read.
        File(meta, "stdlib-snapshot.cbor").writeBytes(SnapshotContainer.assemble("x", linkedMapOf("core" to byteArrayOf(1))))
        File(meta, "stdlib-snapshot.fp").writeText("deadbeef")
        val skew = probe("present", dir)
        assertFalse(skew.present)
        assertTrue("stdlib snapshot is STALE" in skew.err, skew.err)
        // A file in this layout with a version tag that is not this reader's: the layout check refuses it.
        val good = SnapshotContainer.assemble("x", linkedMapOf("core" to byteArrayOf(1)))
        val at = (1 until good.size).first { good[it] == 0x02.toByte() && good[it - 1] == 't'.code.toByte() }
        File(meta, "stdlib-snapshot.cbor").writeBytes(good.copyOf().also { it[at] = 0x07 })
        File(meta, "stdlib-snapshot.fp").delete()
        val wrong = probe("present", dir)
        assertFalse(wrong.present)
        assertTrue("stdlib snapshot is STALE" in wrong.err && "layout 7" in wrong.err, wrong.err)
    }

    @Test
    fun `lazy reads equal an eager read of the whole file`() {
        assertTrue(StdlibSnapshotData.present, "this test runs where the precompiled stdlib is on the classpath")
        val eager = StdlibSnapshot.readEager(container)
        // Typed modules, stamped modules, lowered functions, ability impls: each read through its lazy reader.
        assertEquals(eager.typedModules.keys.toList(), StdlibSnapshotData.typedModules.keys.toList())
        for ((h, t) in eager.typedModules) assertEquals(t, StdlibSnapshotData.typedModules[h], "typed module ${t.path}")
        assertEquals(eager.stamped.map { it.modulePath }, StdlibSnapshotData.stamped.keys.toList())
        for (s in eager.stamped) assertEquals(s, StdlibSnapshotData.stamped[s.modulePath], "stamped module ${s.modulePath}")
        assertEquals(eager.functions.keys, StdlibSnapshotData.functions.keys)
        for ((h, f) in eager.functions) assertEquals(f, StdlibSnapshotData.functions[h], "function ${f.qualifiedName}")
        assertEquals(eager.abilityImpls, StdlibSnapshotData.abilityImpls)
        assertEquals(eager.dictMethods, StdlibSnapshotData.dictMethods)
        assertEquals(eager.dependencyGraph, StdlibSnapshotData.dependencyGraph)
        assertEquals(eager.performers.map { it.toList() }, StdlibSnapshotData.performers.map { it.toList() })
        // The modules an importer reads: the checked interface, and the body behind it.
        assertEquals(eager.modules.map { it.modulePath }, StdlibSnapshotData.modules.map { it.path })
        for ((i, e) in StdlibSnapshotData.modules.withIndex()) {
            val want = eager.modules[i]
            val got = StdlibSnapshotData.moduleResult(e)
            assertEquals(want.typedModule, got.typedModule?.hash, "${e.path}: typed module")
            assertEquals(want.parsedModule, got.parsedModule, "${e.path}: parsed body")
            assertEquals(want.toResult(eager.typedModules.getValue(want.typedModule)).exports, got.exports, "${e.path}: exports")
            assertEquals(want.typeContext, got.typeContext, "${e.path}: type context")
            assertEquals(want.headers, got.declarationHeaders, "${e.path}: headers")
        }
        // What the pre-section file carried as a separate list is exactly the typed modules' own impls, in order.
        assertEquals(eager.typedModules.values.flatMap { it.abilityImpls }, StdlibSnapshotData.abilityImpls)
        assertEquals(PrecompiledStdlib.stdlibDeclHashes, eager.declHashes)
    }
}
