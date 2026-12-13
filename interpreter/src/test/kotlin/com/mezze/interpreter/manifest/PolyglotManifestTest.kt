package com.mezze.interpreter.manifest

import com.mezze.interpreter.polyglot.PolyglotManifest
import com.mezze.interpreter.polyglot.ResolvedPolyglot
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The runtime's reader of `[polyglot.*]`. mez knows no guest language: any
 * `[polyglot.<id>]` is a language, its options are the user's, and a
 * provider's `[polyglot.provider]` carries everything else.
 */
class PolyglotManifestTest {

    private val binaryBytes = byteArrayOf(0x7F, 0x45, 0x4C, 0x46)

    @Test
    fun `parses any language section with packages and options`() {
        val toml = """
            [package]
            name = "demo"
            version = "0.1.0"

            [polyglot.python]
            packages = ["numpy==2.2.4"]

            [polyglot.python.options]
            PosixModuleBackend = "java"
            WarnExperimentalFeatures = "false"

            [polyglot.made_up]

            [polyglot.made_up.options]
            "Some.Key" = "v"
        """.trimIndent()

        val sections = PolyglotManifest.parse(toml)
        assertEquals(listOf("python", "made_up"), sections.languages.keys.toList(), "a table opts its id in, in file order")
        assertEquals(listOf("numpy==2.2.4"), sections.languages.getValue("python").packages)
        assertEquals("java", sections.languages.getValue("python").options["PosixModuleBackend"])
        assertEquals("false", sections.languages.getValue("python").options["WarnExperimentalFeatures"])
        assertEquals(mapOf("Some.Key" to "v"), sections.languages.getValue("made_up").options)
    }

    @Test
    fun `jvm and provider are not languages`() {
        val sections = PolyglotManifest.parse(
            """
            [polyglot.jvm]
            classpath = ["a.jar"]

            [polyglot.provider]
            language = "x"
            install = "i {dest} {packages}"
            runtime_env = "E"
            runtime_dir = ".deps/x"
            """.trimIndent(),
        )
        assertTrue(sections.languages.isEmpty(), "${sections.languages}")
        assertEquals(listOf("a.jar"), sections.jvmClasspath)
        assertEquals("x", sections.provider?.language)
    }

    @Test
    fun `parses polyglot jvm classpath array`() {
        val toml = """
            [package]
            name = "demo"
            version = "0.1.0"

            [polyglot.jvm]
            classpath = ["libs/gson-2.10.jar", "libs/commons-lang3.jar"]
        """.trimIndent()

        val sections = PolyglotManifest.parse(toml)
        assertEquals(listOf("libs/gson-2.10.jar", "libs/commons-lang3.jar"), sections.jvmClasspath)
    }

    @Test
    fun `absent polyglot section yields no languages`(@TempDir tmp: File) {
        File(tmp, "Mezze.toml").writeText(
            """
            [package]
            name = "plain"
            version = "0.1.0"
            """.trimIndent(),
        )
        val resolved = PolyglotManifest.load(tmp)
        assertTrue(resolved.languages.isEmpty())
        assertTrue(resolved.jvmClasspath.isEmpty())
        assertNull(resolved.provider)
    }

    @Test
    fun `jvm classpath entries resolve relative to manifest`(@TempDir tmp: File) {
        File(tmp, "Mezze.toml").writeText(
            """
            [polyglot.jvm]
            classpath = ["libs/a.jar", "/abs/b.jar"]
            """.trimIndent(),
        )
        val resolved = PolyglotManifest.load(tmp)
        assertEquals(listOf(File(tmp, "libs/a.jar").canonicalPath, File("/abs/b.jar").canonicalPath), resolved.jvmClasspath)
    }

    @Test
    fun `discover walks up to find manifest`(@TempDir tmp: File) {
        File(tmp, "Mezze.toml").writeText("[polyglot.made_up]\n")
        val deep = File(tmp, "a/b/c").apply { mkdirs() }
        assertEquals(File(tmp, "Mezze.toml").canonicalPath, PolyglotManifest.discover(deep)?.canonicalPath)
        assertEquals(setOf("made_up"), PolyglotManifest.load(deep).languages.keys)
    }

    @Test
    fun `the synced dependencies' providers are read with their whole contract`(@TempDir tmp: File) {
        File(tmp, "Mezze.toml").writeText("[polyglot.made_up]\n")
        File(tmp, ".deps/mezze/mk-1.0.0").mkdirs()
        File(tmp, ".deps/mezze/mk-1.0.0/Mezze.toml").writeText(
            """
            [package]
            name = "mk"
            version = "1.0.0"

            [polyglot.provider]
            language = "made_up"
            install = "{launcher.mk} {dest} {packages}"
            runtime_env = "MK"
            runtime_dir = ".deps/made_up"
            keep_context_on = ["macos", "windows"]

            [polyglot.provider.launchers.mk]
            main = "x.Main"

            [polyglot.provider.options]
            "made_up.A" = "a"

            [polyglot.provider.options_if_installed]
            "made_up.Root" = "{runtime_dir}"

            [polyglot.provider.eval]
            wrap = "r = ({source})"
            result = "r"
            """.trimIndent(),
        )
        val p = assertNotNull(PolyglotManifest.load(tmp).providers["made_up"])
        assertEquals(".deps/made_up", p.runtimeDir)
        assertEquals(mapOf("made_up.A" to "a"), p.options)
        assertEquals(mapOf("made_up.Root" to "{runtime_dir}"), p.optionsIfInstalled)
        assertEquals("r = ({source})", p.evalWrap)
        assertEquals("r", p.evalResult)
        assertEquals(listOf("macos", "windows"), p.keepContextOn)
    }

    // ─── sidecar lookup (`mez build --native` bundles beside the binary) ────

    @Test
    fun `sidecarLookup enables each language a sidecar dir names, with its provider and runtime dir`(@TempDir tmp: File) {
        val binary = File(tmp, "myapp").apply { writeBytes(binaryBytes) }
        val lang = File(tmp, "myapp-polyglot/made_up").apply { mkdirs() }
        File(lang, "Mezze.toml").writeText(
            """
            [polyglot.provider]
            language = "made_up"
            install = "i {dest} {packages}"
            runtime_env = "MK"
            runtime_dir = ".deps/made_up"

            [polyglot.provider.options_if_installed]
            "made_up.Root" = "{runtime_dir}"
            """.trimIndent(),
        )
        val runtime = File(lang, "runtime").apply { mkdirs() }
        File(tmp, "myapp-polyglot/bare").mkdirs()
        val resolved = PolyglotManifest.sidecarLookup(binary)
        assertEquals(setOf("bare", "made_up"), resolved.languages.keys, "an empty dir still enables its language")
        assertEquals(runtime.canonicalPath, resolved.providers["made_up"]?.runtimeDir, "the bundled install is the runtime dir")
        val setup = PolyglotManifest.guestSetup(resolved, tmp, setOf("made_up", "bare"))
        assertEquals(runtime.canonicalPath, setup.options["made_up"]?.get("made_up.Root"))
    }

    @Test
    fun `sidecarLookup collects jvm jars`(@TempDir tmp: File) {
        val binary = File(tmp, "myapp").apply { writeBytes(binaryBytes) }
        val jvmDir = File(tmp, "myapp-jvm").apply { mkdirs() }
        val a = File(jvmDir, "aaa.jar").apply { writeBytes(byteArrayOf()) }
        val b = File(jvmDir, "bbb.jar").apply { writeBytes(byteArrayOf()) }
        val txt = File(jvmDir, "readme.txt").apply { writeText("ignore me") }
        val resolved = PolyglotManifest.sidecarLookup(binary)
        assertEquals(listOf(a.canonicalPath, b.canonicalPath), resolved.jvmClasspath)
        assertTrue(resolved.jvmClasspath.none { it.endsWith(txt.name) })
    }

    @Test
    fun `sidecarLookup returns NONE when no sidecars, or no binary`(@TempDir tmp: File) {
        val binary = File(tmp, "myapp").apply { writeBytes(binaryBytes) }
        assertEquals(ResolvedPolyglot.NONE, PolyglotManifest.sidecarLookup(binary))
        assertEquals(ResolvedPolyglot.NONE, PolyglotManifest.sidecarLookup(null))
    }

    @Test
    fun `loadForBinary prefers the manifest over the sidecar`(@TempDir tmp: File) {
        val binary = File(tmp, "myapp").apply { writeBytes(binaryBytes) }
        File(tmp, "myapp-polyglot/from_sidecar").mkdirs()
        File(tmp, "Mezze.toml").writeText("[polyglot.from_manifest]\n")
        assertEquals(setOf("from_manifest"), PolyglotManifest.loadForBinary(tmp, binary).languages.keys)
    }

    @Test
    fun `loadForBinary falls back to sidecar when manifest absent`(@TempDir tmp: File) {
        val dir = File(tmp, "shipped").apply { mkdirs() }
        val binary = File(dir, "myapp").apply { writeBytes(binaryBytes) }
        File(dir, "myapp-polyglot/made_up").mkdirs()
        assertEquals(setOf("made_up"), PolyglotManifest.loadForBinary(dir, binary).languages.keys)
    }

    // ─── per-language `packages`, [polyglot.provider], [jars] ─────

    @Test
    fun `parses per-language packages arrays`() {
        val toml = """
            [polyglot.python]
            packages = ["numpy>=1.24.0", "requests"]

            [polyglot.js]
            packages = [
                "lodash@4.17.21",
                "left-pad",
            ]

            [polyglot.jvm]
            packages = ["https://ex.test/a.jar#sha256:aaa"]
        """.trimIndent()
        val s = PolyglotManifest.parse(toml)
        assertEquals(listOf("numpy>=1.24.0", "requests"), s.languages.getValue("python").packages)
        assertEquals(listOf("lodash@4.17.21", "left-pad"), s.languages.getValue("js").packages, "multi-line array")
        assertEquals(listOf("https://ex.test/a.jar#sha256:aaa"), s.jvmPackages)
    }

    @Test
    fun `parses polyglot provider section`() {
        val s = PolyglotManifest.parse(
            """
            [polyglot.provider]
            language    = "made_up"
            install     = "{launcher.x} -m pip install --target {dest} {packages}"
            runtime_env = "MK"
            runtime_dir = ".deps/made_up"
            """.trimIndent(),
        )
        val p = assertNotNull(PolyglotManifest.resolve(s, File(".")).provider)
        assertEquals("made_up", p.language)
        assertEquals("{launcher.x} -m pip install --target {dest} {packages}", p.install)
        assertEquals("MK", p.runtimeEnv)
        assertEquals(".deps/made_up", p.runtimeDir)
    }

    @Test
    fun `parses universal jars table`() {
        val s = PolyglotManifest.parse(
            """
            [jars]
            a = "https://ex.test/a.jar#sha256:aaa"
            "b-c" = "https://ex.test/b.jar#sha256:bbb"
            """.trimIndent(),
        )
        assertEquals(mapOf("a" to "https://ex.test/a.jar#sha256:aaa", "b-c" to "https://ex.test/b.jar#sha256:bbb"), s.jars)
    }

    @Test
    fun `provider with a missing required field yields resolved provider null`() {
        val s = PolyglotManifest.parse(
            """
            [polyglot.provider]
            language = "made_up"
            install = "i {dest} {packages}"
            runtime_dir = ".deps/x"
            """.trimIndent(),
        )
        assertNotNull(s.provider, "the raw section is there")
        assertNull(PolyglotManifest.resolve(s, File(".")).provider, "but without runtime_env it is not a provider")
    }
}
