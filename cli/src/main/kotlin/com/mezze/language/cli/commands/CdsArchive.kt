package com.mezze.language.cli.commands

import com.mezze.language.cli.commands.CheckReplay.Stat
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * The built app's AppCDS archive, trained against the RUNTIME alone so that it
 * outlives an edit to the app.
 *
 * WHY. A dynamic CDS archive records the class path it was dumped with, and the
 * JVM refuses it unless each jar on that path has the size and modification time
 * it had then. Trained against the app's own jar — the runtime's classes plus
 * the app's IR — every edit changed that jar, so every build trained a new
 * archive: a second JVM booting Truffle and writing ~20 MB, 1.6–2.2 s of each
 * build (MEASURED, 96-module project), the largest step after type checking.
 *
 * So the archive is dumped with ONLY a copy of the runtime jar on the class path
 * (`lib/mezze-runtime.jar` beside the app jar), and the launcher runs
 * `-cp lib/mezze-runtime.jar:<app>.jar`. The JVM accepts an archive whose class
 * path is a PREFIX of the one it runs with (verified: "Archived app classpath
 * validation: passed", 2769 of 2770 classes served from it, as many as the jar-
 * trained archive). The runtime's classes load from the copy — byte for byte the
 * classes inside the app jar — and the app's IR from the app jar, the only place
 * it is. `java -jar <app>.jar` is unchanged and still self-contained.
 *
 * The dry run that trains it reads the app from a sidecar (`MEZZE_APP_CBOR`),
 * since the app jar is not on its class path. The archive is trained again only
 * when what it depends on changes ([key]): the runtime jar, the JVM, or the
 * options. Reusing one is safe whatever happens: the JVM validates an archive
 * against the class path it runs with, and runs without it rather than wrongly.
 */
internal object CdsArchive {
    private const val FORMAT = "cds 1"

    /** Where the runtime copy lives, relative to the launcher: what it names and the archive is trained on. */
    const val RUNTIME_PATH = "lib/mezze-runtime.jar"

    /**
     * The JVM options the archive is trained with besides the dump flag. Must agree
     * with the launcher's on everything CDS checks (GC, module options, compressed
     * pointers via the heap option) — see [BuildCommand.writeUnixLauncher].
     */
    val TRAINING_OPTIONS: List<String> = listOf(
        BuildCommand.HEAP_OPT, "-XX:+UseSerialGC", "-XX:NewRatio=1",
        // Training is a dry run that exits at once: C1 only is faster, and an
        // archive does not record the compilation tiers it was dumped under.
        "-XX:+TieredCompilation", "-XX:TieredStopAtLevel=1",
        "--enable-native-access=ALL-UNNAMED",
        "--sun-misc-unsafe-memory-access=allow",
        "--add-modules=jdk.incubator.vector,jdk.internal.vm.ci",
    )

    private fun keyFile(root: File, app: String) = File(File(File(root, ".mez"), "build"), "$app.cds")

    /**
     * Put a copy of [runtimeJar] at [dest], unless the one there already is it
     * (same size and modification time: the copy keeps the original's). A copy,
     * not a link: a toolchain reinstalled in place must not change, under a
     * built app, the classes it runs.
     */
    fun stageRuntime(runtimeJar: File, dest: File): File? = try {
        if (!(dest.isFile && dest.length() == runtimeJar.length() && dest.lastModified() == runtimeJar.lastModified())) {
            dest.parentFile.mkdirs()
            val tmp = File(dest.parentFile, dest.name + ".tmp")
            Files.copy(runtimeJar.toPath(), tmp.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES)
            Files.move(tmp.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        }
        dest
    } catch (_: Exception) {
        null
    }

    /** The JVM that trains the archive: `MEZZE_JAVA`, or `java` on the PATH — what the launcher runs. */
    fun javaCommand(env: (String) -> String? = System::getenv): String = env("MEZZE_JAVA") ?: "java"

    /** That JVM's executable, resolved, or null when it cannot be found. */
    private fun resolveJava(command: String, env: (String) -> String?): File? {
        val f = File(command)
        val found = if (f.isAbsolute || command.contains('/')) f.takeIf { it.canExecute() }
        else env("PATH")?.split(File.pathSeparatorChar)?.map { File(it, command) }?.firstOrNull { it.isFile && it.canExecute() }
        return found?.let { runCatching { it.toPath().toRealPath().toFile() }.getOrNull() }
    }

    /** Everything an archive depends on: the runtime jar it was trained on, the JVM, the options. */
    fun key(runtimeCopy: File, env: (String) -> String? = System::getenv): String? {
        val java = resolveJava(javaCommand(env), env) ?: return null
        val text = listOf(
            FORMAT,
            TRAINING_OPTIONS.joinToString(" "),
            "${runtimeCopy.absolutePath}\t${runtimeCopy.length()}\t${runtimeCopy.lastModified()}",
            "${java.path}\t${Stat.of(java.toPath())?.encode()}",
        ).joinToString("\n")
        return BuildInputs.sha256(text.toByteArray())
    }

    /**
     * Make [jsa] an archive for [runtimeCopy]: kept when the one there was trained
     * for the same [key] and is still the file written; trained otherwise, with
     * the app ([appCbor], [appMeta]) read from a sidecar. True when [jsa] is an
     * archive afterwards.
     */
    fun ensure(
        root: File, app: String, runtimeCopy: File, jsa: File, appCbor: ByteArray, appMeta: ByteArray,
        timing: Boolean, ms: () -> Long,
        env: (String) -> String? = System::getenv,
    ): Boolean {
        val key = key(runtimeCopy, env) ?: return false
        val keyFile = keyFile(root, app)
        val recorded = runCatching { keyFile.takeIf { it.isFile }?.readLines() }.getOrNull()
        if (recorded != null && recorded.size == 3 && recorded[0] == key && recorded[1] == jsa.absolutePath &&
            Stat.of(jsa.toPath())?.encode() == recorded[2]
        ) {
            if (timing) System.err.println("[${ms()}ms] CDS archive reused (runtime unchanged)")
            return true
        }
        keyFile.delete()
        val sidecarDir = Files.createTempDirectory(keyFile.parentFile.apply { mkdirs() }.toPath(), "cds-app").toFile()
        try {
            val cbor = File(sidecarDir, "app.cbor")
            cbor.writeBytes(appCbor)
            File(sidecarDir, "app.cbor.meta").writeBytes(appMeta)
            if (!train(runtimeCopy, jsa, cbor, timing, ms, env)) return false
        } finally {
            sidecarDir.deleteRecursively()
        }
        val stat = Stat.of(jsa.toPath()) ?: return false
        runCatching { BuildInputs.write(keyFile, "$key\n${jsa.absolutePath}\n${stat.encode()}\n") }
        return true
    }

    /**
     * Run the app once with `MEZZE_CDS_DRYRUN=1` (load the runtime and the app,
     * run nothing) and the runtime copy alone on the class path; the JVM writes
     * the archive as it exits.
     */
    private fun train(runtimeCopy: File, jsa: File, sidecar: File, timing: Boolean, ms: () -> Long, env: (String) -> String?): Boolean {
        jsa.delete()
        val cmd = listOf(javaCommand(env), "-XX:ArchiveClassesAtExit=${jsa.absolutePath}") + TRAINING_OPTIONS +
            listOf("-cp", runtimeCopy.absolutePath, BuildCommand.APP_MAIN_CLASS)
        val pb = ProcessBuilder(cmd)
        pb.environment()["MEZZE_CDS_DRYRUN"] = "1"
        pb.environment()["MEZZE_APP_CBOR"] = sidecar.absolutePath
        // `mez build` only cares whether the archive was written; CDS prints
        // warnings about JFR and proxy classes that are not actionable.
        pb.redirectErrorStream(true)
        pb.redirectOutput(ProcessBuilder.Redirect.DISCARD)
        return try {
            val proc = pb.start()
            if (!proc.waitFor(60, java.util.concurrent.TimeUnit.SECONDS)) {
                proc.destroyForcibly()
                if (timing) System.err.println("[${ms()}ms] CDS dry-run timed out — skipping")
                return false
            }
            if (proc.exitValue() != 0) {
                if (timing) System.err.println("[${ms()}ms] CDS dry-run exited with ${proc.exitValue()} — skipping")
                return false
            }
            jsa.isFile && jsa.length() > 0
        } catch (e: Exception) {
            if (timing) System.err.println("[${ms()}ms] CDS dry-run failed: ${e.message} — skipping")
            false
        }
    }
}
