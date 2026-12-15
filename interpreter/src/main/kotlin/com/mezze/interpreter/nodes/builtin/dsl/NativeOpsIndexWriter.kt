package com.mezze.interpreter.nodes.builtin.dsl

import java.io.File

/**
 * WRITES `META-INF/mezze/native-ops.txt` FROM THE DECLARATIONS THEMSELVES.
 *
 * The index maps each native's name to the `*Ops.kt` file that declares it, so
 * `NativeBootstrap.ensureLoadedFor` can load one file instead of all of them.
 * It used to be CHECKED IN AND HAND-EDITED: adding a declaration file meant
 * writing every one of its native names into a resource by hand, and
 * `NativeOpsIndexTest` existed to notice when someone got it wrong — on a
 * mismatch it wrote the correct file to `build/native-ops.txt` and asked a human
 * to copy it over. The generator was already there; it was just wearing a test
 * and being hand-applied.
 *
 * This is that generator, run by the `generateNativeOpsIndex` Gradle task, so
 * the declarations are the only place a native's name is written. The test
 * stays: it is now a check that the generated index and the declarations agree,
 * which is cheap and catches a stale build.
 */
object NativeOpsIndexWriter {
    fun render(): String {
        NativeBootstrap.ensureLoaded()
        val declared = NativeBootstrap.declarations().filterKeys { !it.startsWith("__test_") }
        val unknown = declared.entries.firstOrNull { it.value == "?" }
        require(unknown == null) {
            "native '${unknown?.key}' registered outside NativeBootstrap's loading, so its file is unknown"
        }
        return NativeBootstrap.FILES.joinToString("\n", postfix = "\n") { f ->
            (listOf(f) + declared.filterValues { it == f }.keys.sorted()).joinToString(" ")
        }
    }

    @JvmStatic
    fun main(args: Array<String>) {
        require(args.size == 1) { "usage: NativeOpsIndexWriter <output-file>" }
        val out = File(args[0])
        out.parentFile?.mkdirs()
        out.writeText(render())
        println("native-ops.txt: ${render().lines().count { it.isNotBlank() }} files -> ${out.path}")
    }
}
