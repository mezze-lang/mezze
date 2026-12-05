package com.mezze.language.codebase

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Where sqlite-jdbc finds its native library: a copy kept once per user and driver version, not one written to
 * the temporary directory by every process.
 *
 * Left to itself, the driver's first connection in a process lists the temporary directory to clean up after
 * earlier ones, asks the OS what it is (on Linux by running `uname -o`: a fork of this process), and writes its
 * library out again under a fresh name before loading it. MEASURED in the native `mez`, on a store of a
 * 101-module project: 124 ms of a 145 ms `mez check` — 50 ms listing `/tmp`, 17 ms on the fork, 49 ms writing and
 * loading the copy. Given a library path, it loads that and does none of it.
 *
 * Only the library this build carries for this OS and architecture is copied, and the copy is compared with it
 * by content on every use: a copy that differs (another driver, a truncated write) is written again. Anything
 * this does not recognise leaves the driver to find its library as it always has.
 */
internal object SqliteNativeLibrary {
    private val prepared: Unit by lazy { prepareNow() }

    /** Point the driver at the kept copy. Safe to call more than once; only the first does anything. */
    fun prepare() = prepared

    private fun prepareNow() {
        if (System.getProperty("org.sqlite.lib.path") != null) return
        try {
            val resource = resourcePath() ?: return
            val bytes = SqliteNativeLibrary::class.java.getResourceAsStream(resource)?.use { it.readAllBytes() } ?: return
            val name = resource.substringAfterLast('/')
            val dir = File(cacheRoot() ?: return, "sqlite-jdbc-${version()}-${bytes.size}")
            val lib = File(dir, name)
            if (!(lib.isFile && lib.length() == bytes.size.toLong() && lib.readBytes().contentEquals(bytes))) {
                dir.mkdirs()
                val tmp = File.createTempFile("lib", ".tmp", dir)
                try {
                    tmp.writeBytes(bytes)
                    Files.move(tmp.toPath(), lib.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                } finally {
                    tmp.delete()
                }
            }
            System.setProperty("org.sqlite.lib.path", dir.absolutePath)
            System.setProperty("org.sqlite.lib.name", name)
            // The driver still looks through its temporary directory for copies earlier processes left: here
            // there are none to look through.
            if (System.getProperty("org.sqlite.tmpdir") == null) System.setProperty("org.sqlite.tmpdir", dir.absolutePath)
        } catch (_: Exception) {
            // The driver finds its library as it always has.
        }
    }

    /** The library's resource in the driver's jar for this OS and architecture, as the driver names it; null for one not recognised here. */
    private fun resourcePath(): String? {
        val os = System.getProperty("os.name").orEmpty()
        val folder = when {
            os.startsWith("Linux") -> if (File("/system/bin/app_process").exists() || musl()) return null else "Linux"
            os.startsWith("Mac") || os.startsWith("Darwin") -> "Mac"
            else -> return null
        }
        val arch = when (System.getProperty("os.arch").orEmpty().lowercase()) {
            "amd64", "x86_64" -> "x86_64"
            "aarch64", "arm64" -> "aarch64"
            else -> return null
        }
        return "/org/sqlite/native/$folder/$arch/${System.mapLibraryName("sqlitejdbc")}"
    }

    /** Whether this Linux's C library is musl (whose copy of the library is another): its loader is in `/lib`. */
    private fun musl(): Boolean = File("/lib").list()?.any { it.startsWith("ld-musl") } ?: false

    private fun cacheRoot(): File? {
        val xdg = System.getenv("XDG_CACHE_HOME")?.takeIf { it.isNotBlank() }
        val home = System.getProperty("user.home")?.takeIf { it.isNotBlank() }
        return when {
            xdg != null -> File(xdg, "mezze")
            home != null -> File(home, ".cache/mezze")
            else -> null
        }
    }

    private fun version(): String =
        org.sqlite.SQLiteJDBCLoader::class.java.`package`?.implementationVersion?.replace(Regex("[^A-Za-z0-9._-]"), "_") ?: "unknown"
}
