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
        // Production declarations only: a test registers synthetic natives of its own (`__test_*`), which nothing indexes, and which stay
        // registered for the rest of the JVM, so this test failed whenever one of them ran first.
        val declared = NativeBootstrap.declarations().filterKeys { !it.startsWith("__test_") }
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
