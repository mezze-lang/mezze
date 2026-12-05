package com.mezze.language.cli.commands

import com.mezze.language.cli.commands.CheckReplay.Stat
import java.io.File

/**
 * A build none of whose inputs changed, and whose artifacts are still the ones
 * it wrote: nothing to do.
 *
 * Written after a build succeeds, beside its [BuildInputs] record. It holds a
 * digest of those inputs, a digest of everything else the artifacts depend on
 * ([options]: the command line, the runtime jar, the JVM that trains the CDS
 * archive, the native shell), and the [Stat] of every artifact. The next build
 * with the same inputs and options, finding every artifact as it was left,
 * reports the same artifacts without packing anything.
 *
 * Never written for a program with `comptime` blocks: those may read the world
 * as it is when the build runs, which no input digest covers. Deleted before a
 * build starts, so a build that dies half way leaves nothing to vouch for what
 * it half wrote.
 */
internal object BuildStamp {
    private const val FORMAT = "build-stamp 1"

    fun file(root: File, app: String): File = File(File(File(root, ".mez"), "build"), "$app.stamp")

    /** One artifact the summary names: its label ("jar", "native") and the file. */
    data class Artifact(val label: String, val file: File)

    /**
     * Everything besides the sources that decides what the artifacts are. [args]
     * is the command line; the environment is read through [env].
     */
    fun options(
        args: List<String>,
        runtimeJar: File?,
        env: (String) -> String? = System::getenv,
    ): String {
        val text = buildString {
            appendLine(FORMAT)
            appendLine(ProjectStore.binaryIdentity)
            // Order matters for the flags that take a value; the rest is the user's spelling, kept as typed.
            appendLine(args.joinToString("\u0001"))
            appendLine("runtime=${runtimeJar?.absolutePath}\t${runtimeJar?.let { Stat.of(it.toPath())?.encode() }}")
            // The CDS archive is trained by this JVM and is only valid for it; the
            // JDK the build resolves (and checks) is found through these.
            for (name in listOf("MEZZE_NO_CDS", "MEZZE_JAVA", "MEZZE_SHELL_BIN", "MEZZE_GRAALVM_HOME", "GRAALVM_HOME", "MEZZE_JAVA_HOME", "JAVA_HOME", "PATH")) {
                appendLine("$name=${env(name) ?: ""}")
            }
            // And each candidate JDK as a file, so one replaced where it stands is another build.
            for (home in listOf("MEZZE_GRAALVM_HOME", "GRAALVM_HOME", "MEZZE_JAVA_HOME", "JAVA_HOME").mapNotNull(env)) {
                appendLine("jdk=${javaStat(File(home, "bin/java"))}")
            }
            env("PATH")?.split(File.pathSeparatorChar)?.map { File(it, "java") }?.firstOrNull { it.isFile && it.canExecute() }
                ?.let { appendLine("path-java=${javaStat(it)}") }
            env("MEZZE_SHELL_BIN")?.let { appendLine("shell=${Stat.of(File(it).toPath())?.encode()}") }
        }
        return BuildInputs.sha256(text.toByteArray())
    }

    private fun javaStat(java: File): String =
        runCatching { java.toPath().toRealPath() }.getOrNull()?.let { "$it\t${Stat.of(it)?.encode()}" } ?: "-"

    /** Record a finished build: its inputs digest, its [options] digest, and its artifacts as they are now. */
    fun record(root: File, app: String, inputs: String, options: String, artifacts: List<Artifact>, written: List<File>) {
        val f = file(root, app)
        try {
            val text = buildString {
                appendLine(FORMAT)
                appendLine(inputs)
                appendLine(options)
                for (a in artifacts) appendLine("artifact\t${a.label}\t${a.file.absolutePath}")
                for (w in written.distinctBy { it.absolutePath }) {
                    val stat = Stat.of(w.toPath()) ?: run { f.delete(); return }
                    appendLine("file\t${stat.encode()}\t${w.absolutePath}")
                }
            }
            BuildInputs.write(f, text)
        } catch (_: Exception) {
            f.delete()
        }
    }

    /** Forget [app]'s stamp. */
    fun forget(root: File, app: String) {
        file(root, app).delete()
    }

    /**
     * The artifacts of the last build, when it was built from [inputs] with
     * [options] and every file it wrote is still the one it wrote; null
     * otherwise.
     */
    fun upToDate(root: File, app: String, inputs: String, options: String): List<Artifact>? {
        val lines = try {
            file(root, app).takeIf { it.isFile }?.readLines() ?: return null
        } catch (_: Exception) {
            return null
        }
        if (lines.size < 3 || lines[0] != FORMAT || lines[1] != inputs || lines[2] != options) return null
        val artifacts = ArrayList<Artifact>()
        var files = 0
        for (l in lines.drop(3)) {
            if (l.isEmpty()) continue
            val f = l.split('\t', limit = 3)
            if (f.size != 3) return null
            when (f[0]) {
                "artifact" -> artifacts += Artifact(f[1], File(f[2]))
                "file" -> {
                    files++
                    val recorded = Stat.decode(f[1]) ?: return null
                    if (Stat.of(File(f[2]).toPath()) != recorded) return null
                }
                else -> return null
            }
        }
        if (artifacts.isEmpty() || files == 0) return null
        if (artifacts.any { a -> !a.file.isFile }) return null
        return artifacts
    }
}
