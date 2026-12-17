package com.mezze.interpreter.polyglot

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The context a runtime builds for its guests comes from what the PROVIDERS
 * declare, then the user's `[polyglot.<id>.options]` — mez itself names no
 * language and no option.
 *
 * Replaces the two language-specific rules mez used to carry, each now one
 * line of a provider's manifest — the fixtures below are those lines:
 *
 *  - CommonJS (the JS provider): `js.commonjs-require` / `-cwd` only when the
 *    provider's `runtime_dir` EXISTS. The callers passed GraalJS the declared
 *    `.deps/node` whether or not anything had created it, so a project opting
 *    in to plain ECMAScript with a bare `[polyglot.js]` had EVERY eval fail,
 *    `1 + 1` included: "Invalid CommonJS root folder". Now
 *    `[polyglot.provider.options_if_installed]`.
 *  - PythonPath (the python provider): GraalPy imports from the provider's
 *    `runtime_dir`, where `pip install --target` put the packages, when it
 *    exists — without it `import numpy` failed with ModuleNotFoundError. Also
 *    `options_if_installed`; an explicit user option wins, as `python_path`
 *    used to.
 */
class GuestSetupTest {

    @TempDir lateinit var tempDir: Path

    private fun project(userToml: String, vararg providers: Pair<String, String>): File {
        val root = tempDir.toFile()
        File(root, "Mezze.toml").writeText(userToml.trimIndent() + "\n")
        for ((dep, toml) in providers) {
            File(root, ".deps/mezze/$dep").mkdirs()
            File(root, ".deps/mezze/$dep/Mezze.toml").writeText(toml.trimIndent() + "\n")
        }
        return root
    }

    private val js = "mezze_js-0.7.0" to """
        [package]
        name = "mezze-js"
        version = "0.7.0"

        [polyglot.provider]
        language = "js"
        install = "npm install --prefix {dest} {packages}"
        runtime_env = "NODE_PATH"
        runtime_dir = ".deps/node"

        [polyglot.provider.options]
        "js.ecmascript-version" = "2024"

        [polyglot.provider.options_if_installed]
        "js.commonjs-require" = "true"
        "js.commonjs-require-cwd" = "{runtime_dir}"
    """

    private val python = "mezze_python-0.8.0" to """
        [package]
        name = "mezze-python"
        version = "0.8.0"

        [polyglot.provider]
        language = "python"
        install = "{launcher.graalpy} -m pip install --target {dest} {packages}"
        runtime_env = "PYTHONPATH"
        runtime_dir = ".deps/python"
        keep_context_on = ["macos"]

        [polyglot.provider.launchers.graalpy]
        main = "com.oracle.graal.python.shell.GraalPythonMain"
        self = "--python.Executable={self}"

        [polyglot.provider.options]
        "python.PosixModuleBackend" = "java"

        [polyglot.provider.options_if_installed]
        "python.PythonPath" = "{runtime_dir}"

        [polyglot.provider.eval]
        wrap = "__mezze_eval_result__ = ({source})"
        result = "__mezze_eval_result__"
    """

    private fun setup(root: File, installed: Set<String> = setOf("js", "python"), os: String = "linux") =
        PolyglotManifest.guestSetup(PolyglotManifest.load(root), root, installed, os)

    @Test
    fun `an option for the runtime dir is set only when the dir exists`() {
        val root = project("[polyglot.js]", js)
        val before = setup(root).options.getValue("js")
        assertEquals("2024", before["js.ecmascript-version"], "an always-option is set regardless")
        assertNull(before["js.commonjs-require"], "a runtime_dir nothing created enables nothing: $before")
        assertNull(before["js.commonjs-require-cwd"])

        val dir = File(root, ".deps/node").apply { mkdirs() }
        val after = setup(root).options.getValue("js")
        assertEquals("true", after["js.commonjs-require"])
        assertEquals(dir.canonicalPath, after["js.commonjs-require-cwd"], "{runtime_dir} is the absolute dir")
    }

    @Test
    fun `the user's option wins over the provider's`() {
        val explicit = File(tempDir.toFile(), "my-site").apply { mkdirs() }
        val root = project(
            """
            [polyglot.python]

            [polyglot.python.options]
            PythonPath = "${explicit.absolutePath}"
            PosixModuleBackend = "native"
            """,
            python,
        )
        File(root, ".deps/python").mkdirs()
        val opts = setup(root).options.getValue("python")
        assertEquals(explicit.absolutePath, opts["python.PythonPath"])
        assertEquals("native", opts["python.PosixModuleBackend"])
    }

    @Test
    fun `a language with no provider gets only the user's options`() {
        val root = project(
            """
            [polyglot.made_up]

            [polyglot.made_up.options]
            Thing = "1"
            """,
        )
        val s = setup(root, installed = setOf("made_up"))
        assertEquals(listOf("made_up"), s.languages)
        assertEquals(mapOf("made_up.Thing" to "1"), s.options["made_up"])
        assertTrue(s.evalWrappers.isEmpty())
    }

    @Test
    fun `a declared language the engine does not have is missing, and gets nothing`() {
        val root = project("[polyglot.js]\n[polyglot.python]", js, python)
        val s = setup(root, installed = setOf("js"))
        assertEquals(listOf("js"), s.languages)
        assertEquals(listOf("python"), s.missing)
        assertNull(s.options["python"])
    }

    @Test
    fun `the eval wrapper and the reload rule are the provider's`() {
        val root = project("[polyglot.js]\n[polyglot.python]", js, python)
        val linux = setup(root, os = "linux")
        assertEquals(EvalWrapper("__mezze_eval_result__ = ({source})", "__mezze_eval_result__"), linux.evalWrappers["python"])
        assertNull(linux.evalWrappers["js"], "a provider that declares none evaluates the source as is")
        assertTrue(linux.keepContext.isEmpty(), "on linux every reload gets a fresh context")
        assertEquals(setOf("python"), setup(root, os = "macos").keepContext)
    }

    @Test
    fun `shared_context is the provider's to declare, and off unless it does`() {
        // Whether a guest may run in the ambient context is a fact about the LANGUAGE
        // (GraalPy admits several threads into one context, GraalJS does not), so only
        // its provider can say so. Undeclared means the per-thread inner context.
        val plain = project("[polyglot.js]\n[polyglot.python]", js, python)
        assertTrue(setup(plain).sharedContext.isEmpty(), "no provider declared it")

        val sharing = python.first to python.second.replace(
            "keep_context_on = [\"macos\"]", "keep_context_on = [\"macos\"]\n        shared_context = true")
        val root = project("[polyglot.js]\n[polyglot.python]", js, sharing)
        assertEquals(setOf("python"), setup(root).sharedContext)

        val off = python.first to python.second.replace(
            "keep_context_on = [\"macos\"]", "keep_context_on = [\"macos\"]\n        shared_context = false")
        assertTrue(setup(project("[polyglot.python]", off)).sharedContext.isEmpty())
    }
}
