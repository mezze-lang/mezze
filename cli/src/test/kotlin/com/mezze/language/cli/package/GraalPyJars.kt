package com.mezze.language.cli.`package`

import org.junit.jupiter.api.Assumptions
import java.io.File
import java.security.MessageDigest

/**
 * The real GraalPy 25.0.3 jars (what `mezze-python@0.7.0`'s `[maven]` resolves
 * to, in its lock's order), read from the maven cache `mez sync` fills. Tests
 * that run GraalPy for real need them and the real runtime jar; without either
 * (a machine that never synced a python project, no network) they are SKIPPED,
 * not failed — `mez sync` in `examples/polyglot_numpy` once fetches them.
 */
object GraalPyJars {
    val PATHS = listOf(
        "org/bouncycastle/bcpkix-jdk18on/1.78.1/bcpkix-jdk18on-1.78.1.jar",
        "org/bouncycastle/bcprov-jdk18on/1.78.1/bcprov-jdk18on-1.78.1.jar",
        "org/bouncycastle/bcutil-jdk18on/1.78.1/bcutil-jdk18on-1.78.1.jar",
        "org/graalvm/polyglot/polyglot/25.0.3/polyglot-25.0.3.jar",
        "org/graalvm/python/python-language/25.0.3/python-language-25.0.3.jar",
        "org/graalvm/python/python-launcher/25.0.3/python-launcher-25.0.3.jar",
        "org/graalvm/python/python-resources/25.0.3/python-resources-25.0.3.jar",
        "org/graalvm/regex/regex/25.0.3/regex-25.0.3.jar",
        "org/graalvm/sdk/collections/25.0.3/collections-25.0.3.jar",
        "org/graalvm/sdk/launcher-common/25.0.3/launcher-common-25.0.3.jar",
        "org/graalvm/sdk/maven-downloader/25.0.3/maven-downloader-25.0.3.jar",
        "org/graalvm/sdk/nativeimage/25.0.3/nativeimage-25.0.3.jar",
        "org/graalvm/sdk/word/25.0.3/word-25.0.3.jar",
        "org/graalvm/shadowed/icu4j/25.0.3/icu4j-25.0.3.jar",
        "org/graalvm/shadowed/jline/25.0.3/jline-25.0.3.jar",
        "org/graalvm/shadowed/json/25.0.3/json-25.0.3.jar",
        "org/graalvm/shadowed/xz/25.0.3/xz-25.0.3.jar",
        "org/graalvm/tools/profiler-tool/25.0.3/profiler-tool-25.0.3.jar",
        "org/graalvm/truffle/truffle-api/25.0.3/truffle-api-25.0.3.jar",
        "org/graalvm/truffle/truffle-nfi-libffi/25.0.3/truffle-nfi-libffi-25.0.3.jar",
        "org/graalvm/truffle/truffle-nfi-panama/25.0.3/truffle-nfi-panama-25.0.3.jar",
        "org/graalvm/truffle/truffle-nfi/25.0.3/truffle-nfi-25.0.3.jar",
    )

    /** The launcher mezze-python 0.8 declares (`[polyglot.provider.launchers.graalpy]`). */
    val LAUNCHER = JarSet.Launcher("graalpy", "com.oracle.graal.python.shell.GraalPythonMain", "--python.Executable={self}")

    /** mezze-python 0.8's `[polyglot.provider]` — the shape its Mezze.toml declares. */
    val PROVIDER_TOML = """
        [package]
        name = "mezze-python"
        version = "0.8.0"

        [polyglot.provider]
        language    = "python"
        install     = "{launcher.graalpy} -m pip install --target {dest} {packages}"
        runtime_env = "PYTHONPATH"
        runtime_dir = ".deps/python"
        keep_context_on = ["macos"]
        native_runtime_compilation = false

        [polyglot.provider.launchers.graalpy]
        main = "com.oracle.graal.python.shell.GraalPythonMain"
        self = "--python.Executable={self}"

        [polyglot.provider.options]
        "python.PosixModuleBackend" = "java"
        "python.WarnExperimentalFeatures" = "false"

        [polyglot.provider.options_if_installed]
        "python.PythonPath" = "{runtime_dir}"

        [polyglot.provider.eval]
        wrap   = "__mezze_eval_result__ = ({source})"
        result = "__mezze_eval_result__"
    """.trimIndent() + "\n"

    val mavenDir: File get() = com.mezze.language.cli.config.DepsDirs.maven

    /** The real runtime jar `:cli:test` is handed (`mezze.test.runtimeJar`). */
    val runtimeJar: File? get() = System.getProperty("mezze.test.runtimeJar")?.let(::File)?.takeIf { it.isFile }

    /** The jars, or the test is skipped. */
    fun assumeAvailable(): List<File> {
        val files = PATHS.map { File(mavenDir, it) }
        val missing = files.filterNot { it.isFile }
        Assumptions.assumeTrue(missing.isEmpty() && runtimeJar != null) {
            "GraalPy 25.0.3 jars or the runtime jar missing (${missing.size} jars not in ${mavenDir}; runtime=$runtimeJar) — " +
                "`mez sync` a python project once"
        }
        return files
    }

    fun entries(files: List<File>): List<ResolvedJarsClasspath.JarEntry> = files.map { f ->
        val sha = f.inputStream().use { input ->
            val md = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(1 shl 16)
            while (true) { val n = input.read(buf); if (n < 0) break; md.update(buf, 0, n) }
            md.digest().joinToString("") { "%02x".format(it) }
        }
        ResolvedJarsClasspath.JarEntry(f.name, f.name, sha, f)
    }

    /** The java running this test: Java 25, which the runtime jar needs. */
    val java: File get() = File(System.getProperty("java.home"), "bin/java")
}
