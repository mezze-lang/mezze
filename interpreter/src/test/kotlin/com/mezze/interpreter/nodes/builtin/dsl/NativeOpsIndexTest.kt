package com.mezze.interpreter.nodes.builtin.dsl

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.io.File

/**
 * NativeBootstrap loads the `*Ops.kt` declarations a file at a time, finding a
 * native's file in `META-INF/mezze/native-ops.txt`; a name the index leaves out
 * is taken for a non-DSL native and loads nothing — so a scalar-ABI call to it
 * would find no handler. This keeps the index equal to what each file declares.
 *
 * On a mismatch the right file is written to `build/native-ops.txt`: copy it over
 * `src/main/resources/META-INF/mezze/native-ops.txt`.
 */
class NativeOpsIndexTest {
    @Test
    fun `the ops index names what each declaration file declares`() {
        NativeBootstrap.ensureLoaded()
        // TEST FIXTURES ARE NOT DECLARATIONS, and leaving them in made this
        // test ORDER-DEPENDENT. `BytecodeCompilerPhase2NeedsNodeTest` registers
        // a synthetic `__test_needs_node_probe` native, and it sits in a
        // different package than this test but the suite runs several classes
        // per fork — so whether this passed depended on which classes Gradle
        // happened to put beside it. Proven rather than guessed: this class
        // alone exits 0, and run together with that one it exits 1. It surfaced
        // when two unrelated test methods were added elsewhere in the
        // `bytecode` package and shifted the distribution.
        //
        // BOTH assertions below were poisoned, not just the first: a
        // test-registered native has no file ("?") AND is absent from
        // native-ops.txt, so it failed the index comparison too.
        //
        // The invariant is kept where it matters. A PRODUCTION native
        // registered outside NativeBootstrap's loading is a real defect — it
        // would be missing from the per-file index that the load-a-file-at-a-
        // time startup work reads — and that is still asserted. A `__test_`
        // name is self-evidently not one.
        val declared = NativeBootstrap.declarations()
            .filterKeys { !it.startsWith("__test_") }
        assertNull(declared.entries.firstOrNull { it.value == "?" },
            "a declaration registered outside NativeBootstrap's loading: its file is unknown")
        val have = HashMap<String, String>()
        javaClass.classLoader.getResourceAsStream(NativeBootstrap.INDEX)!!.readBytes().toString(Charsets.UTF_8)
            .split('\n').forEach { line ->
                val parts = line.trim().split(' ')
                if (parts.size >= 2) for (i in 1 until parts.size) have[parts[i]] = parts[0]
            }
        if (have != declared) {
            File("build/native-ops.txt").writeText(NativeBootstrap.FILES.joinToString("\n", postfix = "\n") { f ->
                (listOf(f) + declared.filterValues { it == f }.keys.sorted()).joinToString(" ")
            })
        }
        assertEquals(declared.toSortedMap(), have.toSortedMap(), "native-ops.txt is stale: the right one is in build/native-ops.txt")
    }
}
