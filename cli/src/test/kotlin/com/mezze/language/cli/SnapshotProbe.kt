package com.mezze.language.cli

import com.mezze.language.parser.MezzeParser
import com.mezze.language.stdlib.SnapshotContainer
import com.mezze.language.typechecker.Lowering
import com.mezze.language.typechecker.StdlibSnapshotData
import com.mezze.language.typechecker.TypeChecker
import com.mezze.language.typechecker.module.ModuleTypeChecker
import java.nio.file.Paths
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

/**
 * Runs in a JVM of its own, started by [StdlibSnapshotLazyTest]: what a process decodes of the snapshot
 * is a fact about that process alone — in the test JVM, anything an earlier test read is already read.
 * Prints `present <bool>` and one `decoded <section> <times>` line per section read.
 */
object SnapshotProbe {
    private const val PROGRAM = """
        use std::effects::log::{ Console, println }
        pub let main = {} -> perform Console in println { msg = "hi" }
    """

    @JvmStatic
    fun main(args: Array<String>) {
        // A big stack, as the CLI's main thread has.
        val t = Thread(null, { run(args[0]) }, "probe", 512L * 1024 * 1024)
        t.start(); t.join()
        System.out.flush()
        System.exit(0)
    }

    private fun run(mode: String) {
        when (mode) {
            "check" -> {
                // As `mez check` does: no lowering.
                Lowering.enabled = false
                val ast = MezzeParser().parseParsedModule(PROGRAM.trimIndent(), "probe.mz")
                val r = TypeChecker(strictTopLevel = true).checkParsedModule(ast, Paths.get("."), enablePrelude = true)
                println("result ${r::class.simpleName}")
            }
            "present" -> {}
            "race" -> race()
            else -> error("unknown mode $mode")
        }
        println("present ${StdlibSnapshotData.present}")
        report()
    }

    private fun report() {
        val byHash = StdlibSnapshotData.modules.associate { it.typedModule.hex to it.path }
        for ((name, n) in SnapshotContainer.decodeLog().toSortedMap()) {
            // Name a typed module by its path, so the test can say which modules' bodies a run read.
            val shown = if (name.startsWith("typed/")) "typed/" + (byHash[name.removePrefix("typed/")] ?: name.removePrefix("typed/")) else name
            println("decoded $shown $n")
        }
    }

    /** Many threads at the first access of the same things: each section must be read once, by one winner. */
    private fun race() {
        // The stdlib's modules are registered with the checker's cache when the precompiled stdlib initialises.
        com.mezze.language.typechecker.PrecompiledStdlib.stdlibModuleHashes
        val threads = 8
        val pool = Executors.newFixedThreadPool(threads)
        val go = CountDownLatch(1)
        val typedKey = StdlibSnapshotData.typedModules.keys.first()
        val stampedKey = StdlibSnapshotData.stamped.keys.first()
        val fnKey = StdlibSnapshotData.functions.keys.first()
        val results = (1..threads).map {
            pool.submit<List<Any?>> {
                go.await()
                listOf(
                    StdlibSnapshotData.typedModules[typedKey],
                    StdlibSnapshotData.stamped[stampedKey],
                    StdlibSnapshotData.functions[fnKey],
                    StdlibSnapshotData.abilityImpls.size,
                    StdlibSnapshotData.dictMethods.size,
                    ModuleTypeChecker.getAllCachedModules().filterKeys { it.startsWith("std::") }.toSortedMap(),
                )
            }
        }
        go.countDown()
        val all = results.map { it.get() }
        pool.shutdown()
        val first = all[0]
        for (i in 0..2) println("same-instance $i ${all.all { it[i] === first[i] }}")
        val modules = first[5] as Map<*, *>
        println("same-modules ${all.all { r -> (r[5] as Map<*, *>).all { (k, v) -> modules[k] === v } }}")
    }
}
