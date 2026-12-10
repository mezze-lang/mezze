package com.mezze.interpreter.nodes.builtin

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * NativeDispatch fills its table a group at a time, as natives are first looked
 * up, and finds a name's group in `META-INF/mezze/native-groups.txt`. A name the
 * index puts in the wrong group (or leaves out) is still found — the lookup then
 * loads every group — but the start-up saving is gone, silently. This keeps the
 * index equal to what each group registers.
 *
 * On a mismatch the right file is written to `build/native-groups.txt`: copy it
 * over `src/main/resources/META-INF/mezze/native-groups.txt`.
 */
class NativeGroupIndexTest {

    private fun expected(): String = NativeDispatch.GROUPS.indices.joinToString("\n", postfix = "\n") { g ->
        (listOf(NativeDispatch.GROUPS[g]) + NativeDispatch.namesRegisteredBy(g)).joinToString(" ")
    }

    @Test
    fun `the group index names what each group registers`() {
        val want = expected()
        val have = javaClass.classLoader.getResourceAsStream(NativeDispatch.GROUP_INDEX)!!.readBytes().toString(Charsets.UTF_8)
        if (want != have) File("build/native-groups.txt").writeText(want)
        assertEquals(want, have, "native-groups.txt is stale: the right one is in build/native-groups.txt")
    }

    @Test
    fun `no native is registered by two groups`() {
        // A name in two groups would be won by whichever loads LAST — an order the
        // program's calls now decide.
        val seen = HashMap<String, String>()
        val twice = ArrayList<String>()
        for (g in NativeDispatch.GROUPS.indices) for (n in NativeDispatch.namesRegisteredBy(g)) {
            seen.put(n, NativeDispatch.GROUPS[g])?.let { twice += "$n: $it and ${NativeDispatch.GROUPS[g]}" }
        }
        assertTrue(twice.isEmpty(), "registered twice: $twice")
    }
}
