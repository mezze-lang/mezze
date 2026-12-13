package com.mezze.language.cli.config

import com.mezze.language.cli.MezzeHome
import com.mezze.language.store.ProjectLayout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * `[paths]` reaches every place that used to hard-code a location: the project
 * store (ProjectLayout — `.mez`), the dependency cache (maven, git, content
 * store), and mez home (toolchains, lib, settings).
 */
class PathsWiringTest {

    @TempDir lateinit var dir: File

    @AfterEach fun reset() = ActiveConfig.reset()

    private fun project(paths: String): File {
        val root = File(dir, "p").apply { mkdirs() }
        File(root, "src").mkdirs()
        File(root, "src/app.mz").writeText("let main = {} -> {}\n")
        File(root, "Mezze.toml").writeText(
            "[package]\nname = \"p\"\nversion = \"0.1.0\"\n\n[paths]\n$paths\n\n[[app]]\nname = \"p\"\npath = \"src/app.mz\"\nentry = \"main\"\n",
        )
        return root
    }

    @Test fun `paths store, deps and home are applied process-wide`() {
        val root = project("store = \"state\"\ndeps = \"${File(dir, "deps").path}\"\nhome = \"${File(dir, "home").path}\"")
        ActiveConfig.forProject(root)
        assertEquals(File(root, "state").absoluteFile, ProjectLayout.projectDir(root))
        assertEquals(File(root, "state/store/src.sqlite").absoluteFile, ProjectLayout.srcFile(root))
        assertEquals(File(dir, "deps/maven"), DepsDirs.maven)
        assertEquals(File(dir, "deps/git"), DepsDirs.git)
        assertEquals(File(dir, "deps/store"), DepsDirs.store)
        assertEquals(File(dir, "home"), MezzeHome.home)
        assertEquals(File(dir, "home"), com.mezze.language.cli.toolchain.ToolchainPaths.resolve().home)
        assertEquals(mapOf("MEZZE_STORE_DIR" to File(root, "state").absolutePath), ActiveConfig.childEnv())
    }

    @Test fun `--store-dir beats paths store`() {
        val root = project("store = \"state\"")
        ActiveConfig.forProject(root, listOf("--store-dir=${File(dir, "flagstore").path}"))
        assertEquals(File(dir, "flagstore"), ProjectLayout.projectDir(root))
    }

    @Test fun `defaults install no override, so nothing leaks into the next project`() {
        ActiveConfig.forProject(project("store = \"state\""))
        File(dir, "p").deleteRecursively()
        val plain = project("")
        ActiveConfig.forProject(plain)
        assertNull(ProjectLayout.storeDirOverride)
        assertEquals(File(plain, ".mez"), ProjectLayout.projectDir(plain))
        assertEquals(emptyMap<String, String>(), ActiveConfig.childEnv())
    }

    @Test fun `the language server opens each project's store where its paths store puts it`() {
        // `mez lsp` resolves no configuration up front (its projects come from the
        // editor); each project it opens must still get the store `mez check` uses.
        val root = project("store = \"state\"")
        val other = File(dir, "q").apply { mkdirs() }
        File(other, "Mezze.toml").writeText("[package]\nname = \"q\"\nversion = \"0.1.0\"\n")
        ActiveConfig.installPerProjectStore()
        assertNull(ProjectLayout.storeDirOverride)
        com.mezze.language.codebase.SQLiteMezzeStore.openProject(root).close()
        assertEquals(true, File(root, "state/store/src.sqlite").isFile)
        assertEquals(false, File(root, ".mez").exists())
        // a project without `[paths] store` keeps the default, in the same server
        assertEquals(File(other, ".mez/store/src.sqlite"), ProjectLayout.srcFile(other))
    }
}
