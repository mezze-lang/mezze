package com.mezze.language.cli.commands

import com.mezze.language.parser.MezzeParser
import com.mezze.language.typechecker.TypeChecker
import com.mezze.language.typechecker.World
import java.nio.file.Paths

/**
 * Has the checker loaded and running before a check needs it.
 *
 * A check that finds modules to check — a project after an edit — starts with a cold JVM: the first
 * module checked pays for loading and interpreting the checker's classes, which was most of the
 * time it took (250 ms for one small module). Start-up has another ~200 ms in which every core but
 * one is idle, so a small program is checked in a world of its own meanwhile: the result is dropped,
 * and no cache or store the real check reads is written (only the default world is). Best effort — a
 * failure here is not the check's.
 */
internal object CheckWarmup {
    private val program = """
        pub type Shape = | Circle { r: Int }, Square { s: Int } |
        let area = { sh: Shape } -> match sh is
          Circle { r } -> r * r
          Square { s } -> s * s
        let pick = { a: Int, b: Int } -> if a > b then a + 1 else b - 3
        let rec = { x: Int } -> { v = x, w = [x, x + 1].size {} }
        let go = {} -> (rec { x = pick { a = 1, b = 2 } }).v + area { sh = Circle { r = 2 } }
    """.trimIndent() + "\n"

    fun start() {
        // On few cores it would compete with the check for them; with one checking thread asked for, there is one.
        if (Runtime.getRuntime().availableProcessors() < 4 || com.mezze.language.typechecker.module.ParallelModuleChecker.threads <= 1) return
        Thread({
            try {
                // Its type variables numbered apart: from the shared counter, they would shift the real
                // check's by however far this got first, and the same project would keep other bytes.
                com.mezze.language.ast.TypeVar.numberedFrom(com.mezze.language.ast.TypeVar.WARMUP) {
                    val parsed = MezzeParser().parseParsedModule(program, "warmup.mz")
                    // Nowhere near a project: nothing of it is read.
                    TypeChecker(world = World.fresh("warmup"))
                        .checkParsedModule(parsed, Paths.get(System.getProperty("java.io.tmpdir")), enablePrelude = true)
                }
            } catch (_: Throwable) {
            }
        }, "check-warmup").also { it.isDaemon = true; it.start() }
    }
}
