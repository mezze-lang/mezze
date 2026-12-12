package com.mezze.language.cli.config

import com.mezze.language.cli.commands.EntryPointCheck
import com.mezze.language.cli.commands.NativeBuildPath
import com.mezze.language.store.StoreSerialization
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * Engine options travel to a built app inside its embedded metadata, by layer;
 * an app without any keeps byte-identical metadata. And an entry the app file
 * does not define is reported like every other configuration error.
 */
class EngineAndEntryConfigTest {

    @TempDir lateinit var dir: File

    @AfterEach fun reset() = ActiveConfig.reset()

    private fun meta(engine: NativeBuildPath.EngineLayers) =
        NativeBuildPath.packEmbeddedAppCbor(emptyList(), "app", "ab".repeat(32), "main", emptyList(), engine = engine).second

    @Test fun `engine options are baked into the app metadata by layer`() {
        val bytes = meta(NativeBuildPath.EngineLayers(mapOf("engine.Mode" to "latency"), mapOf("engine.Compilation" to "false")))
        val desc = StoreSerialization.deserializeEmbeddedAppMeta(bytes)
        assertEquals(mapOf("engine.Mode" to "latency"), desc.engineOptions)
        assertEquals(mapOf("engine.Compilation" to "false"), desc.engineOverrides)
    }

    @Test fun `an app without engine options has unchanged metadata bytes`() {
        val none = meta(NativeBuildPath.EngineLayers.NONE)
        val legacy = NativeBuildPath.packEmbeddedAppCbor(emptyList(), "app", "ab".repeat(32), "main", emptyList()).second
        assertArrayEquals(legacy, none)
        assertFalse(String(none, Charsets.ISO_8859_1).contains("engine"), "no engine fields are encoded")
    }

    @Test fun `a missing entry names its Mezze toml line and suggests the defined function`() {
        val root = File(dir, "p").apply { mkdirs() }
        File(root, "src").mkdirs()
        File(root, "src/app.mz").writeText("let main = {} -> {}\n")
        File(root, "Mezze.toml").writeText("[package]\nname = \"p\"\nversion = \"0.1.0\"\n\n[[app]]\nname = \"p\"\npath = \"src/app.mz\"\nentry = \"mian\"\n")
        ActiveConfig.forProject(root)
        val msg = EntryPointCheck.missingEntryMessage("mian", listOf("main", "helper"))
        assertTrue(msg.contains("Mezze.toml:8"), msg)
        assertTrue(msg.contains("did you mean `main`? fix: entry = \"main\""), msg)
    }

    @Test fun `a missing entry with nothing close says how to fix it`() {
        val msg = EntryPointCheck.missingEntryMessage("start", listOf("main"))
        assertTrue(msg.contains("define `let start = {} -> …`, or point `entry` at an existing function"), msg)
    }
}
