package com.mezze.language.codebase

import com.mezze.language.store.InMemoryMezzeStore
import com.mezze.language.store.MezzeStore
import com.mezze.language.store.WarningRow
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * What checking a module warned of is kept as rows under the key it was checked from: read for many
 * modules at once, in the order given; a module checked again replaces them, one that now warns of
 * nothing keeps none, and a new compiler wipes them.
 */
abstract class CheckedWarningsContract {

    abstract fun open(): MezzeStore

    private lateinit var store: MezzeStore

    @BeforeEach fun setUp() { store = open() }
    @AfterEach fun tearDown() { store.close() }

    private fun row(line: Int, message: String, file: String? = null) = WarningRow("W0104_UNUSED_PATTERN_BINDING", file, line, 3, line, 4, message)

    @Test
    fun `rows come back by module, in the order put, with their key`() {
        val rows = listOf(row(9, "b"), row(2, "a", file = "/elsewhere.mz"), WarningRow(null, null, 0, 0, 0, 0, "nowhere"))
        store.putCheckedWarnings("app::lib", "k1", rows)
        store.putCheckedWarnings("app::other", "k2", listOf(row(1, "c")))
        val got = store.getCheckedWarnings(listOf("app::lib", "app::other", "app::none"))
        assertEquals(setOf("app::lib", "app::other"), got.keys)
        assertEquals("k1", got.getValue("app::lib").key)
        assertEquals(rows, got.getValue("app::lib").rows)
        assertEquals(listOf(row(1, "c")), got.getValue("app::other").rows)
        assertEquals(setOf("app::other"), store.getCheckedWarnings(setOf("app::other")).keys, "only the modules asked about")
    }

    @Test
    fun `many modules are read as few are`() {
        val paths = (1..40).map { "app::m$it" }
        for ((i, p) in paths.withIndex()) store.putCheckedWarnings(p, "k$i", List(i % 3) { row(it + 1, "$p.$it") })
        val asked = paths.filterIndexed { i, _ -> i % 2 == 0 }
        val got = store.getCheckedWarnings(asked)
        assertEquals(asked.filterIndexed { i, _ -> (2 * i) % 3 != 0 }.toSet(), got.keys)
        for (p in got.keys) assertEquals(store.getCheckedWarnings(listOf(p)).getValue(p).rows, got.getValue(p).rows)
    }

    @Test
    fun `a module checked again replaces its rows, and one with none keeps none`() {
        store.putCheckedWarnings("app::lib", "k1", listOf(row(1, "a"), row(2, "b")))
        store.putCheckedWarnings("app::lib", "k2", listOf(row(5, "c")))
        val got = store.getCheckedWarnings(listOf("app::lib")).getValue("app::lib")
        assertEquals("k2", got.key)
        assertEquals(listOf(row(5, "c")), got.rows)
        store.putCheckedWarnings("app::lib", "k3", emptyList())
        assertEquals(emptyMap<String, Any>(), store.getCheckedWarnings(listOf("app::lib")))
    }

    @Test
    fun `a new compiler wipes them`() {
        store.putCheckedWarnings("app::lib", "k1", listOf(row(1, "a")))
        store.wipeTypecheckCaches()
        assertEquals(emptyMap<String, Any>(), store.getCheckedWarnings(listOf("app::lib")))
    }
}

class SQLiteCheckedWarningsTest : CheckedWarningsContract() {
    override fun open(): MezzeStore = SQLiteMezzeStore.inMemory()
}

class InMemoryCheckedWarningsTest : CheckedWarningsContract() {
    override fun open(): MezzeStore = InMemoryMezzeStore()
}

/**
 * A module's closure row — what it imports and its impls' abilities, as last stamped — is read for every
 * module in one call; a newer one replaces it, none removes it, and a new compiler wipes them.
 */
abstract class ModuleClosuresContract {

    abstract fun open(): MezzeStore

    private lateinit var store: MezzeStore

    @BeforeEach fun setUp() { store = open() }
    @AfterEach fun tearDown() { store.close() }

    private fun row(source: String, deps: List<String> = listOf("app::a", "std::str"), impls: List<Pair<String, String?>> = listOf("ab" to "Describe", "cd" to null)) =
        com.mezze.language.store.ModuleClosureRow("mez 1", "/p/src/lib.mz", source, "tk-$source", deps, impls)

    @Test
    fun `every row comes back in one read, as put`() {
        store.putModuleClosure("app::lib", row("s1"))
        store.putModuleClosure("app::leaf", row("s2", deps = emptyList(), impls = emptyList()))
        assertEquals(mapOf("app::lib" to row("s1"), "app::leaf" to row("s2", emptyList(), emptyList())), store.getModuleClosures())
    }

    @Test
    fun `a newer row replaces the older, and none removes it`() {
        store.putModuleClosure("app::lib", row("s1"))
        store.putModuleClosure("app::lib", row("s2"))
        assertEquals(mapOf("app::lib" to row("s2")), store.getModuleClosures())
        store.putModuleClosure("app::lib", null)
        assertEquals(emptyMap<String, Any>(), store.getModuleClosures())
    }

    @Test
    fun `a new compiler wipes them`() {
        store.putModuleClosure("app::lib", row("s1"))
        store.wipeTypecheckCaches()
        assertEquals(emptyMap<String, Any>(), store.getModuleClosures())
    }
}

class SQLiteModuleClosuresTest : ModuleClosuresContract() {
    override fun open(): MezzeStore = SQLiteMezzeStore.inMemory()
}

class InMemoryModuleClosuresTest : ModuleClosuresContract() {
    override fun open(): MezzeStore = InMemoryMezzeStore()
}
