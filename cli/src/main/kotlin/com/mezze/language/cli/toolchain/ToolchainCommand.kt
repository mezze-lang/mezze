package com.mezze.language.cli.toolchain

import com.akuleshov7.ktoml.Toml
import com.mezze.language.cli.BuildInfo
import com.mezze.language.cli.`package`.MezzeToml
import java.io.File

/**
 * `mez toolchain` — inspect, pin, and manage installed Mezze toolchains.
 *
 * Toolchains install side by side under `~/.mezze/toolchains/<version>/` and the
 * `~/.mezze/bin/mez` proxy dispatches to the one this project/host resolves to
 * (see [ProxyDispatch]). The running (built-in) toolchain is always shown as
 * present even before it is formally installed, so the commands work in a dev
 * checkout too.
 */
class ToolchainCommand {

    fun execute(
        args: List<String>,
        currentDir: File = File(System.getProperty("user.dir")),
        paths: ToolchainPaths = ToolchainPaths.resolve(),
        envVersion: String? = System.getenv("MEZ_VERSION"),
    ) {
        when (args.firstOrNull()) {
            null, "list" -> list(paths, currentDir, envVersion)
            "which", "show" -> which(paths, currentDir, envVersion)
            "default" -> setDefault(paths, args.getOrNull(1))
            "pin" -> pin(currentDir, args.getOrNull(1))
            "remove", "uninstall" -> remove(paths, args.getOrNull(1))
            "install" -> install(paths, args.getOrNull(1))
            "dir" -> dir(paths, currentDir, envVersion)
            "shell" -> shell(rebuild = "--rebuild" in args)
            "-h", "--help", "help" -> usage()
            else -> { println("Unknown subcommand: toolchain ${args.first()}"); usage() }
        }
    }

    // The running toolchain (flat install) is always part of the installed set,
    // so the commands work before the multi-version layout exists.
    private fun installedVersions(paths: ToolchainPaths): List<String> =
        (paths.installed() + BuildInfo.VERSION).distinct()

    private fun resolveFor(paths: ToolchainPaths, currentDir: File, envVersion: String?) =
        ToolchainResolver.resolve(
            explicit = null,
            env = envVersion,
            projectChannel = projectChannel(currentDir),
            default = paths.defaultChannel(),
            installed = installedVersions(paths),
        )

    private fun list(paths: ToolchainPaths, currentDir: File, envVersion: String?) {
        val installed = installedVersions(paths)
        val def = paths.defaultChannel()
        val active = (resolveFor(paths, currentDir, envVersion) as? ToolchainResolver.Resolution.Ok)?.version
        println("Installed toolchains:")
        installed.sorted().forEach { v ->
            val marks = buildList {
                if (v == BuildInfo.VERSION) add("built-in")
                if (v == def) add("default")
                if (v == active) add("active here")
            }
            println("  $v${if (marks.isEmpty()) "" else "  (${marks.joinToString(", ")})"}")
        }
        if (paths.installed().isEmpty()) {
            println()
            println("Only the built-in toolchain is present (dev checkout, or not yet installed).")
            println("Install it with: ./gradlew :cli:installNative   ·   pin a project: mez toolchain pin <channel>")
        }
    }

    private fun which(paths: ToolchainPaths, currentDir: File, envVersion: String?) {
        when (val r = resolveFor(paths, currentDir, envVersion)) {
            is ToolchainResolver.Resolution.Ok ->
                println("${r.version}  (from ${r.request.source.name.lowercase()})")
            is ToolchainResolver.Resolution.NotInstalled -> {
                println("❌ toolchain '${r.request.channel}' (from ${r.request.source.name.lowercase()}) is not installed.")
                println("   installed: ${r.installed.joinToString(", ")}")
            }
            is ToolchainResolver.Resolution.None -> println("❌ no toolchains installed.")
        }
    }

    private fun setDefault(paths: ToolchainPaths, version: String?) {
        if (version.isNullOrBlank()) { println("Usage: mez toolchain default <version|channel>"); return }
        paths.setDefault(version)
        println("✅ global default toolchain → $version")
    }

    private fun pin(currentDir: File, channel: String?) {
        if (channel.isNullOrBlank()) { println("Usage: mez toolchain pin <channel>"); return }
        val manifest = File(currentDir, "Mezze.toml")
        if (!manifest.exists()) { println("❌ no Mezze.toml here to pin (run 'mez init' first)."); return }
        manifest.writeText(upsertToolchain(manifest.readText(), channel))
        println("✅ pinned [toolchain] channel = \"$channel\" in Mezze.toml")
        println("💡 run 'mez toolchain which' to see the resolved version")
    }

    /**
     * Install a toolchain from a release tarball — a local path, or a pinned
     * `<url>#sha256:<hash>` (verified). The archive's single top-level dir is the
     * version; it lands at `~/.mezze/toolchains/<version>/` and refreshes the PATH
     * proxy. Mirrors scripts/install-mez.sh, from inside the CLI. Reuses the
     * package downloader/extractor.
     */
    private fun install(paths: ToolchainPaths, src: String?) {
        if (src.isNullOrBlank()) {
            println("Usage: mez toolchain install <tarball-path | url#sha256:<hash>>")
            return
        }
        val tmp = java.io.File.createTempFile("mez-toolchain", "").let { it.delete(); it.mkdirs(); it }
        try {
            val tarball = if (src.startsWith("http://") || src.startsWith("https://")) {
                val hash = src.substringAfter("#sha256:", "").takeIf { it.isNotBlank() }
                    ?: return println("❌ a remote install must pin a hash: <url>#sha256:<hash>")
                com.mezze.language.cli.`package`.PackageDownloader(tmp)
                    .downloadPackage("toolchain", src.substringBefore("#"), hash)
            } else {
                java.io.File(src).takeIf { it.isFile } ?: return println("❌ no such tarball: $src")
            }

            val extractDir = java.io.File(tmp, "x").apply { mkdirs() }
            com.mezze.language.cli.`package`.ArchiveHandler().extractTarGz(tarball, extractDir, showProgress = false)
            val root = extractDir.listFiles()?.singleOrNull { it.isDirectory }
                ?: return println("❌ tarball must contain a single <version>/ directory")
            val version = root.name

            val dest = paths.dirFor(version)
            if (dest.exists()) dest.deleteRecursively()
            dest.parentFile.mkdirs()
            java.nio.file.Files.move(root.toPath(), dest.toPath())

            // Refresh the proxy with this binary (its path, not version, is what makes it the proxy).
            val bin = java.io.File(dest, "bin/mez").takeIf { it.isFile } ?: java.io.File(dest, "bin/mez.exe")
            if (bin.isFile) {
                val proxy = java.io.File(paths.home, "bin/${bin.name}")
                proxy.parentFile.mkdirs()
                if (proxy.exists()) proxy.delete()
                bin.copyTo(proxy, overwrite = true)
                proxy.setExecutable(true, false)
            }

            if (paths.defaultChannel() == null) paths.setDefault(version)
            println("✅ installed toolchain $version → $dest")
            println("💡 put ${java.io.File(paths.home, "bin")} on your PATH, then: mez toolchain list")
        } catch (e: Exception) {
            println("❌ install failed: ${e.message}")
        } finally {
            tmp.deleteRecursively()
        }
    }

    private fun remove(paths: ToolchainPaths, version: String?) {
        if (version.isNullOrBlank()) { println("Usage: mez toolchain remove <version>"); return }
        val dir = paths.dirFor(version)
        if (!dir.isDirectory) {
            println("❌ toolchain '$version' is not installed under ${paths.toolchainsDir.absolutePath}")
            return
        }
        if (version == BuildInfo.VERSION) {
            println("❌ refusing to remove '$version' — it is the running toolchain.")
            return
        }
        dir.deleteRecursively()
        println("✅ removed toolchain $version")
        if (paths.defaultChannel() == version) {
            println("⚠️  it was the global default — set a new one with: mez toolchain default <version>")
        }
    }

    private fun dir(paths: ToolchainPaths, currentDir: File, envVersion: String?) {
        when (val r = resolveFor(paths, currentDir, envVersion)) {
            is ToolchainResolver.Resolution.Ok -> {
                val d = paths.dirFor(r.version)
                println(if (d.isDirectory) d.absolutePath else "(built-in) ${paths.home.absolutePath}")
            }
            else -> println("(unresolved)")
        }
    }

    /**
     * `mez toolchain shell [--rebuild]`: the app-less shell level-1 native
     * builds copy (see NativeBuildPath.ToolchainShell). Builds it when this
     * toolchain has none yet — the toolchain install runs this — and prints its
     * path. Polyglot shells are built on demand by the first build that needs one.
     */
    private fun shell(rebuild: Boolean) {
        val shells = com.mezze.language.cli.commands.NativeBuildPath.ToolchainShell
        val existing = shells.locate()
        if (existing != null && !rebuild) { println(existing.absolutePath); return }
        val target = existing ?: File(shells.dir(), shells.fileName(
            com.mezze.language.cli.`package`.PolyglotResolver.Resolved.NONE, emptyList()))
        println("Building the toolchain shell (native-image, ~1-2 min) → ${target.absolutePath}")
        val start = System.nanoTime()
        shells.build(target) ?: throw com.mezze.language.cli.MezzeCliError(
            "building the toolchain shell failed", hint = "re-run with --verbose for the native-image output")
        println("✓ ${target.absolutePath} (${target.length() / (1024 * 1024)} MiB, ${(System.nanoTime() - start) / 1_000_000_000} s)")
    }

    private fun projectChannel(currentDir: File): String? =
        findManifest(currentDir)?.let { f ->
            runCatching { Toml.decodeFromString(MezzeToml.serializer(), f.readText()).toolchain?.channel }.getOrNull()
        }

    private fun findManifest(dir: File): File? {
        var d: File? = dir.absoluteFile
        while (d != null) {
            File(d, "Mezze.toml").takeIf { it.isFile }?.let { return it }
            d = d.parentFile
        }
        return null
    }

    private fun usage() {
        println(
            """
            mez toolchain — inspect and pin Mezze toolchains

              list                 installed toolchains (default)
              which                which toolchain is active here, and why
              default <channel>    set the global default channel
              pin <channel>        pin this project (writes [toolchain] to Mezze.toml)
              install <src>        install a release tarball (path | url#sha256:<hash>)
              remove <version>     uninstall a toolchain (~/.mezze/toolchains/<version>)
              dir                  the active toolchain's directory
              shell [--rebuild]    the shell `mez build --native` (level 1) copies; built if missing

            A channel is a track ("0.1", "nightly") or an exact version ("0.1.3").
            Precedence: +<ver> > MEZ_VERSION > project [toolchain] > global default > latest installed.
            """.trimIndent(),
        )
    }

    /** Add/replace `channel = "…"` under `[toolchain]` (create the section if absent). Line-based. */
    private fun upsertToolchain(text: String, channel: String): String {
        val lines = text.split("\n").toMutableList()
        val entry = "channel = \"$channel\""
        val secIdx = lines.indexOfFirst { it.trim() == "[toolchain]" }
        if (secIdx == -1) {
            if (lines.lastOrNull()?.isNotBlank() == true) lines.add("")
            lines.add("[toolchain]"); lines.add(entry)
            return lines.joinToString("\n")
        }
        var i = secIdx + 1
        while (i < lines.size) {
            if (Regex("""^\s*channel\s*=""").containsMatchIn(lines[i])) { lines[i] = entry; return lines.joinToString("\n") }
            val t = lines[i].trim()
            if (t.startsWith("[") && t.endsWith("]")) break
            i++
        }
        lines.add(i, entry)
        return lines.joinToString("\n")
    }
}
