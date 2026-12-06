package com.mezze.language.cli.commands

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import kotlin.io.path.createDirectories
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * `mez build` lowers only what an edit can have changed and reads the rest back
 * from the project store (`LoweredUnits`) — and what it packs is, byte for byte,
 * what a build from nothing packs.
 *
 * Each edit below is one of the ways a reused unit could be stale: a callee it
 * inlined changed, a callee it inlined MOVED (positions are in the IR, not in an
 * identity), an impl it dispatches to changed, a specialization appeared, a type it
 * reads changed shape. [`each part of the key is what keeps a reused unit fresh`]
 * proves the key is what catches each one: with that part of the key left out
 * (`-Dmezze.lowering.omit`, a test-only switch), the incremental build packs
 * something a from-scratch build does not.
 */
class IncrementalLoweringTest {

    @TempDir
    lateinit var project: Path

    private fun write(path: String, text: String) {
        project.resolve(path).also { it.parent.createDirectories() }.writeText(text.trimIndent() + "\n")
    }

    private fun edit(path: String, from: String, to: String) {
        val p = project.resolve(path)
        val text = p.readText()
        assertTrue(from in text, "$path does not contain `$from`")
        p.writeText(text.replace(from, to))
    }

    private fun mez(vararg args: String, jvm: List<String> = emptyList()): Pair<Int, String> {
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val process = ProcessBuilder(listOf(java) + jvm + listOf("-cp", System.getProperty("java.class.path"), "com.mezze.language.cli.MainKt") + args)
            .directory(project.toFile())
            .redirectErrorStream(true)
            .also {
                it.environment()["MEZZE_HOME"] = project.resolve(".home").toString()
                it.environment()["MEZZE_TIMING"] = "1"
            }
            .start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(5, TimeUnit.MINUTES)) { "mez did not finish" }
        return process.exitValue() to output
    }

    /** A stand-in for `mezze-runtime.jar`: what is under test is the IR the jar gets. */
    private fun runtimeJar() {
        val jar = project.resolve(".home/lib/mezze-runtime.jar").also { it.parent.createDirectories() }
        java.util.zip.ZipOutputStream(Files.newOutputStream(jar)).use { z ->
            z.putNextEntry(java.util.zip.ZipEntry("placeholder.txt"))
            z.write("runtime".toByteArray())
            z.closeEntry()
        }
    }

    private fun program() {
        runtimeJar()
        write("Mezze.toml", """
            [package]
            name = "inc"
            version = "0.1.0"

            [[app]]
            name = "inc"
            path = "src/app.mz"
            entry = "main"
        """)
        write("src/leaf.mz", """
            use std::abilities::numeric::{ NumAdd }

            pub newtype Money = Int

            impl NumAdd Money for Money having 'out = Money where {
              add = { it, r } -> match it is
                Money.(a) -> match r is
                  Money.(b) -> Money.(a + b + 1)
            }

            pub type Point = { x: Int, y: Int }

            pub let inc = { n: Int } -> n + 1
            pub let scale = { x } -> x * 2
            pub let money = { n: Int } -> Money.(n)
            pub let cents = { m: Money } -> match m is
              Money.(v) -> v
            pub let point = { n: Int } -> { x = n, y = n + 1 }
        """)
        write("src/mid.mz", """
            use leaf

            pub let twice = { n: Int } -> leaf::inc { n = n } * 2
            pub let total = { n: Int } -> leaf::cents { m = leaf::money { n = n } + leaf::money { n = n } }
            pub let across = { n: Int } -> do
              let p = leaf::point { n = n }
              p.x + p.y
            pub let si = { n: Int } -> leaf::scale { x = n }
        """)
        // Imports nothing the edits touch: its units are the ones an edit build reads back.
        write("src/side.mz", """
            pub let side = { n: Int } -> n * 3
            pub let side2 = { n: Int } -> side { n = n } + 1
        """)
        write("src/app.mz", """
            use mid
            use side

            let main = {} -> do
              let a = mid::twice { n = 3 }
              let b = mid::total { n = 4 }
              let c = mid::across { n = 5 }
              let d = mid::si { n = 6 }
              let e = side::side2 { n = 7 }
              {}
        """)
    }

    /**
     * The edits, each a way a kept unit could go stale. The first two leave the
     * program's types, impls and specializations alone, so `side` is read back; the
     * rest change what every unit's key covers ([LoweredUnits] world), and lower all.
     */
    private val edits: List<Pair<String, () -> Unit>> = listOf(
        "a callee that is inlined changed" to { edit("src/leaf.mz", "n + 1\n", "n + 7\n") },
        "a callee that is inlined moved" to { edit("src/leaf.mz", "pub newtype Money", "\n\npub newtype Money") },
        "an impl changed" to { edit("src/leaf.mz", "a + b + 1", "a + b + 2") },
        "a specialization appeared" to { edit("src/mid.mz", "pub let si = ", "pub let sf = { x: Float } -> leaf::scale { x = x }\npub let si = ") },
        "a type changed shape" to {
            edit("src/leaf.mz", "{ x: Int, y: Int }", "{ x: Int, y: Int, z: Int }")
            edit("src/leaf.mz", "{ x = n, y = n + 1 }", "{ x = n, y = n + 1, z = 0 }")
        },
    )

    /** The IR packed into the app's jar. */
    private fun packedIr(): ByteArray =
        ZipFile(project.resolve(".build/inc.jar").toFile()).use { z ->
            z.getInputStream(z.getEntry("META-INF/mezze/embedded-app.cbor")).readBytes()
        }

    /**
     * The jar's IR entry is STORED, its central and local headers' CRC and sizes
     * are its bytes', and ZipInputStream — which checks a stored entry's CRC as it
     * reads — reads it whole.
     */
    private fun assertStored() {
        val jar = project.resolve(".build/inc.jar").toFile()
        val name = "META-INF/mezze/embedded-app.cbor"
        val bytes = ZipFile(jar).use { z ->
            val e = z.getEntry(name)
            assertEquals(java.util.zip.ZipEntry.STORED, e.method, "the IR entry is not stored")
            val b = z.getInputStream(e).readBytes()
            assertEquals(b.size.toLong(), e.size); assertEquals(b.size.toLong(), e.compressedSize)
            assertEquals(java.util.zip.CRC32().apply { update(b) }.value, e.crc, "the central directory's CRC is not the entry's")
            b
        }
        java.util.zip.ZipInputStream(jar.inputStream().buffered()).use { zin ->
            while (true) {
                val e = zin.nextEntry ?: error("no $name in the jar's local headers")
                if (e.name != name) continue
                assertEquals(java.util.zip.ZipEntry.STORED, e.method)
                assertTrue(bytes.contentEquals(zin.readBytes()), "the local entry is not the central one's bytes")
                break
            }
        }
    }

    private fun reused(out: String): Int =
        Regex("""\[units] reused=(\d+)""").find(out)?.groupValues?.get(1)?.toInt() ?: error("no [units] line:\n$out")

    private fun build(jvm: List<String>): Pair<ByteArray, String> {
        val (rc, out) = mez("build", jvm = jvm)
        assertEquals(0, rc, out)
        return packedIr() to out
    }

    /**
     * The same sources built from nothing, in the same place; the incremental
     * build's store and output are put back after, so the sequence goes on from them.
     */
    private fun fromScratch(jvm: List<String>): ByteArray {
        val kept = listOf(".mez", ".build").map { project.resolve(it).toFile() }
        val aside = kept.map { File(it.path + "-kept") }
        kept.zip(aside).forEach { (k, a) -> a.deleteRecursively(); if (k.exists()) check(k.renameTo(a)) }
        try {
            return build(jvm).first
        } finally {
            kept.forEach { it.deleteRecursively() }
            kept.zip(aside).forEach { (k, a) -> if (a.exists()) check(a.renameTo(k)) }
        }
    }

    private val verify = listOf("-Dmezze.store.verify=1")

    private val localEdits = setOf("a callee that is inlined changed", "a callee that is inlined moved")

    @Test
    fun `each build in a sequence of edits packs what a build from nothing packs, reusing what it can`() {
        program()
        build(verify)
        for ((what, change) in edits) {
            change()
            val (incremental, out) = build(verify)
            if (what in localEdits) assertTrue(reused(out) > 0, "after `$what` nothing was reused:\n$out")
            assertTrue(incremental.contentEquals(fromScratch(verify)), "after `$what` the incremental build packed other IR than a build from nothing")
        }
        // Nothing changed: the build is skipped altogether, and still the same.
        val (again, _) = build(verify)
        assertTrue(again.contentEquals(fromScratch(verify)))
    }

    @Test
    fun `the packed IR is the same whatever the number of threads lowering runs on`() {
        program()
        val one = fromScratch(listOf("-Dmezze.lowering.threads=1"))
        for (n in listOf(2, 8)) {
            assertTrue(one.contentEquals(fromScratch(listOf("-Dmezze.lowering.threads=$n"))), "lowering on $n threads packed other IR than on one")
        }
    }

    /**
     * For each edit, the parts of the key that each alone keep the units it
     * affects from being reused; left out together, the incremental build is stale.
     */
    @Test
    fun `each part of the key is what keeps a reused unit fresh`() {
        val needs = mapOf(
            "a callee that is inlined changed" to "identity,file,lookups",
            "a callee that is inlined moved" to "file,sites,lookups",
            "an impl changed" to "identity,file,world,lookups",
            "a specialization appeared" to "identity,file,world,sites,lookups",
            "a type changed shape" to "identity,file,world,lookups",
        )
        val stale = mutableListOf<String>()
        for ((what, change) in edits) {
            project.toFile().listFiles()!!.forEach { it.deleteRecursively() }
            program()
            // Every earlier edit first, as the sequence makes them; only this one is checked.
            for ((before, earlier) in edits) {
                if (before == what) break
                earlier()
            }
            val omit = listOf("-Dmezze.lowering.omit=${needs.getValue(what)}")
            build(omit)
            change()
            val (incremental, _) = build(omit)
            if (!incremental.contentEquals(fromScratch(omit))) stale += what
        }
        assertEquals(edits.map { it.first }, stale, "an edit whose key parts were left out was still lowered fresh")
    }

    /**
     * A unit is not keyed on the source of what it imports, only on its own file:
     * what keeps a caller fresh when a callee it INLINED moves (same identity, new
     * positions) is the check, on read, of the IR its lowering looked at. Without
     * that check alone, the caller's kept unit — positions of the old callee — is
     * reused. And a module that inlines nothing of the edited one is read back.
     */
    @Test
    fun `a unit that inlined a callee is lowered again when the callee's IR moved, and only then`() {
        program()
        build(verify)
        edits.first { it.first == "a callee that is inlined moved" }.second()
        val (incremental, out) = build(verify)
        assertTrue(incremental.contentEquals(fromScratch(verify)))
        val stale = Regex("""stale=(\d+)""").find(out)?.groupValues?.get(1)?.toInt() ?: error("no stale count:\n$out")
        assertTrue(stale > 0, "no kept unit was found stale by what it looked at:\n$out")
        assertTrue(reused(out) >= 2, "side's units were not read back:\n$out")

        project.toFile().listFiles()!!.forEach { it.deleteRecursively() }
        program()
        val omit = listOf("-Dmezze.lowering.omit=lookups")
        build(omit)
        edits.first { it.first == "a callee that is inlined moved" }.second()
        val (unchecked, _) = build(omit)
        assertFalse(unchecked.contentEquals(fromScratch(omit)), "with what a unit looked at unchecked, the moved callee's caller was still lowered fresh")
    }

    private fun factsReused(out: String): Int =
        Regex("""\[facts] reused=(\d+)""").find(out)?.groupValues?.get(1)?.toInt() ?: error("no [facts] line:\n$out")

    /**
     * An imported module's seeds and prescan facts are read back from the store
     * (`LoweringFacts`) when the edit did not reach it, and each part of their key
     * is what keeps them fresh: moving a module's calls changes no identity, only
     * its file; changing the constraint of a generic it calls changes no byte of its file, only the
     * identities of its declarations. With that part left out
     * (`-Dmezze.facts.omit`), the incremental build packs something a build from
     * nothing does not.
     */
    @Test
    fun `each part of the facts key is what keeps an imported module's kept seeds fresh`() {
        val factsEdits = listOf(
            Triple("a module's calls moved", "file") { edit("src/mid.mz", "pub let twice", "\n\npub let twice") },
            Triple("the constraint of a generic it calls changed", "decls") { edit("src/leaf.mz", "{ x } -> x * 2", "{ x } -> x + x") },
        )
        for ((what, part, change) in factsEdits) {
            for (omitted in listOf(false, true)) {
                project.toFile().listFiles()!!.forEach { it.deleteRecursively() }
                program()
                // A closure handed to a generic: the specialization splices it in, positions and all.
                edit("src/mid.mz", "use leaf\n", "use leaf\nuse std::collections::seq\n")
                edit("src/mid.mz", "pub let si = ", "pub let bumped = { xs: [Int] } -> seq::map { xs = xs, f = { x } -> x + 1 }\npub let si = ")
                edit("src/app.mz", "let e = side::side2 { n = 7 }", "let e = side::side2 { n = 7 }\n  let g = mid::bumped { xs = [1, 2] }")
                val jvm = if (omitted) listOf("-Dmezze.facts.omit=$part") else verify
                build(jvm)
                change()
                val (incremental, out) = build(jvm)
                if (!omitted) assertTrue(factsReused(out) > 0, "after `$what` no module's facts were read back:\n$out")
                assertEquals(omitted, !incremental.contentEquals(fromScratch(jvm)),
                    if (omitted) "after `$what` with `$part` left out of the facts key, the build was still fresh"
                    else "after `$what` the build that read facts back packed other IR than a build from nothing")
            }
        }
    }

    private fun finalLine(out: String): MatchResult =
        Regex("""\[final] reused=(\w+) computed=(\w+) full=(.*)""").find(out) ?: error("no [final] line:\n$out")

    /** A wrapper the entry inlines only in the whole-program passes: lowering the entry never sees its body. */
    private fun wrapperProgram() {
        program()
        edit("src/side.mz", "pub let side2", "pub let bump = { n: Int } -> n + 1\npub let side2")
        edit("src/app.mz", "let e = side::side2 { n = 7 }", "let e = side::side2 { n = 7 }\n  let f = side::bump { n = 8 }")
    }

    /**
     * A build reuses the final IR of every function an edit cannot reach and packs
     * what a build from nothing packs. The edit MOVES a wrapper: its identity — so
     * every caller's lowering — is the same, but its IR (positions) is not, and the
     * entry inlines it only in the whole-program passes. What keeps the entry fresh
     * is the reach: with only the functions whose lowering changed computed again
     * (`-Dmezze.final.omit=reach`), the entry is packed as it was.
     */
    @Test
    fun `final IR is reused for what an edit cannot reach, and reaching is what keeps it fresh`() {
        wrapperProgram()
        build(verify)
        edit("src/side.mz", "pub let bump", "\n\npub let bump")
        val (incremental, out) = build(verify)
        val line = finalLine(out)
        assertEquals("true", line.groupValues[1], out)
        assertTrue(incremental.contentEquals(fromScratch(verify)), "the build that reused final IR packed other IR than a build from nothing")

        project.toFile().listFiles()!!.forEach { it.deleteRecursively() }
        wrapperProgram()
        val omit = listOf("-Dmezze.final.omit=reach")
        build(omit)
        edit("src/side.mz", "pub let bump", "\n\npub let bump")
        val (unchecked, out2) = build(omit)
        assertEquals("true", finalLine(out2).groupValues[1], out2)
        assertFalse(unchecked.contentEquals(fromScratch(omit)), "with only changed functions computed again, the entry that inlined the wrapper was still packed fresh")
    }

    /**
     * The jar's IR entry is STORED (no deflate): written as its elements come —
     * those an edit changed fresh, the rest read from the store — with the CRC
     * worked out on the way. After an edit the entry is what a build from nothing
     * writes, its header's CRC and sizes are its bytes', and a reader that checks
     * the CRC (ZipInputStream) reads it.
     */
    @Test
    fun `the IR entry is stored, and an edit's build stores what a build from nothing does`() {
        program()
        build(verify)
        assertStored()
        edit("src/leaf.mz", "n + 1\n", "n + 7\n")
        val (incremental, out) = build(verify)
        assertEquals("true", finalLine(out).groupValues[1], out)
        assertStored()
        assertTrue(incremental.contentEquals(fromScratch(verify)), "the jar an edit's build stored holds other IR than a build from nothing")
    }

    /**
     * The final-IR index is kept a row a function, and an edit's build writes only
     * the rows of the functions it computed again (and drops those of functions
     * gone): each build of a sequence of edits reuses what the one before it kept,
     * and packs what a build from nothing packs. With the rows not written
     * (`-Dmezze.final.omit=rows`), the next build finds the functions the last one
     * computed unknown or changed, and computes them again.
     */
    @Test
    fun `an edit's build rewrites the index rows of the functions it computed`() {
        val sequence = { jvm: List<String> ->
            program()
            build(jvm)
            edit("src/leaf.mz", "n + 1\n", "n + 7\n")
            val (_, out1) = build(jvm)
            // Elsewhere: what the first edit computed is unchanged now, and read from its rows.
            edit("src/side.mz", "n * 3", "n * 4")
            val (ir, out2) = build(jvm)
            Triple(ir, out1, out2)
        }
        val (kept, first, second) = sequence(verify)
        assertEquals("true", finalLine(first).groupValues[1], first)
        assertEquals("true", finalLine(second).groupValues[1], second)
        assertTrue(kept.contentEquals(fromScratch(verify)), "the build after two edits packed other IR than a build from nothing")

        project.toFile().listFiles()!!.forEach { it.deleteRecursively() }
        val (_, _, unwritten) = sequence(listOf("-Dmezze.final.omit=rows"))
        val computed = { out: String -> finalLine(out).groupValues[2].toIntOrNull() ?: Int.MAX_VALUE }
        assertTrue(computed(unwritten) > computed(second),
            "with the rows not written, the next build computed no more than with them: ${finalLine(unwritten).value} vs ${finalLine(second).value}")
    }

    /**
     * A `mez dev` compile packs no jar but keeps its final IR: the build after it
     * packs the closure from the store (reusing final IR) and stores what a build
     * from nothing stores.
     */
    @Test
    fun `a build after a dev compile stores the closure the dev compile kept`() {
        program()
        // Compiles as `mez dev` does; the runtime is a stand-in, so running it fails — the compile is what is under test.
        val (_, dev) = mez("dev", "--no-watch")
        assertTrue("[final]" in dev, "the dev compile did not keep final IR:\n$dev")
        val (packed, out) = build(verify)
        assertEquals("true", finalLine(out).groupValues[1], out)
        assertStored()
        assertTrue(packed.contentEquals(fromScratch(verify)), "the jar written from what dev kept holds other IR than a build from nothing")
    }

    /**
     * A build with nothing to compile — its jar gone, its sources as the last build
     * left them — packs what that build packed. Moving the wrapper the entry inlines
     * keeps the entry's identity and changes its final IR: IR kept per identity
     * (a function's blob, written once) gave the next such build the entry as the
     * build BEFORE the move packed it.
     */
    @Test
    fun `a build from the store packs the last build's final IR, not an earlier one's`() {
        runtimeJar()
        write("Mezze.toml", """
            [package]
            name = "inc"
            version = "0.1.0"

            [[app]]
            name = "inc"
            path = "src/app.mz"
            entry = "main"
        """)
        write("src/app.mz", """
            let bump = { n: Int } -> n + 1

            let main = {} -> do
              let f = bump { n = 8 }
              {}
        """)
        build(emptyList())
        edit("src/app.mz", "let bump", "\n\nlet bump")
        val (moved, _) = build(emptyList())
        project.resolve(".build").toFile().deleteRecursively()
        val (again, _) = build(emptyList())
        assertTrue(again.contentEquals(moved), "the build after the jar was deleted packed other IR than the build before it")
        assertTrue(again.contentEquals(fromScratch(emptyList())))
    }

    /** Reusing final IR, the packed IR is the same whatever the number of threads the passes run on. */
    @Test
    fun `an incremental build packs the same IR at any thread count`() {
        val packs = listOf(1, 2, 8).map { n ->
            project.toFile().listFiles()!!.forEach { it.deleteRecursively() }
            wrapperProgram()
            val threads = listOf("-Dmezze.lowering.threads=$n")
            build(threads)
            edit("src/side.mz", "pub let bump", "\n\npub let bump")
            val (ir, out) = build(threads)
            assertEquals("true", finalLine(out).groupValues[1], out)
            ir
        }
        assertTrue(packs[0].contentEquals(packs[1]) && packs[0].contentEquals(packs[2]), "the incremental build packed other IR on 2 or 8 threads than on one")
    }
}
