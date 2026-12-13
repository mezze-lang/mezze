package com.mezze.interpreter.polyglot

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * GraalPy imports from the python provider's `runtime_dir` when the manifest
 * names no `python_path`.
 *
 * `mez sync` runs the provider's install template, `pip install --target
 * .deps/python <packages>`, but nothing pointed `python.PythonPath` there, so
 * `examples/polyglot_numpy` synced numpy and then failed `import numpy` with
 * ModuleNotFoundError: `sys.path` held only GraalPy's own stdlib. Verified end
 * to end: with this fallback the example's reductions print real numbers.
 */
class PythonPathRootTest {

    @TempDir lateinit var tempDir: Path

    /** A project whose `.deps/mezze/<dep>` declares the python provider. */
    private fun projectWithPythonProvider(runtimeDir: String): File {
        val root = tempDir.toFile()
        val dep = File(root, ".deps/mezze/mezze_python-0.7.0")
        dep.mkdirs()
        Files.writeString(
            File(dep, "Mezze.toml").toPath(),
            """
            [package]
            name = "mezze-python"
            version = "0.7.0"

            [polyglot.provider]
            language = "python"
            install = "{graalpy} -m pip install --target {dest} {packages}"
            runtime_env = "PYTHONPATH"
            runtime_dir = "$runtimeDir"
            """.trimIndent(),
        )
        return root
    }

    @Test
    fun `the provider's runtime_dir is the python path when the manifest names none`() {
        val root = projectWithPythonProvider(".deps/python")
        File(root, ".deps/python").mkdirs()
        assertEquals(
            File(root, ".deps/python").canonicalPath,
            PolyglotManifest.pythonPathRoot(root, null),
        )
    }

    @Test
    fun `a runtime_dir nothing created is no python path`() {
        val root = projectWithPythonProvider(".deps/python")
        assertNull(PolyglotManifest.pythonPathRoot(root, null))
    }

    @Test
    fun `an explicit python_path wins over the provider's runtime_dir`() {
        val root = projectWithPythonProvider(".deps/python")
        File(root, ".deps/python").mkdirs()
        val explicit = File(root, "venv/site-packages").absolutePath
        assertEquals(explicit, PolyglotManifest.pythonPathRoot(root, explicit))
    }

    @Test
    fun `no python provider at all means no python path`() {
        assertNull(PolyglotManifest.pythonPathRoot(tempDir.toFile(), null))
    }
}
