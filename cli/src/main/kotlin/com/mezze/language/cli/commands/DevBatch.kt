package com.mezze.language.cli.commands

import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

/**
 * When `mez dev` starts a compile for the saves it has seen: once no save has come
 * for [quietNanos], or [maxWaitNanos] after the first one still waiting — whichever
 * is first. A burst of saves (several agents, or one saving many files) is then
 * ONE compile of their union, not one per save; and a stream of saves that never
 * pauses still compiles every [maxWaitNanos].
 *
 * Only the clock decides, so it is tested without a file system.
 */
internal class BatchWindow(val quietNanos: Long, val maxWaitNanos: Long) {
    private var first = 0L
    private var last = 0L
    private var open = false

    /** A save seen at [now]. */
    fun saw(now: Long) {
        if (!open) { first = now; open = true }
        last = now
    }

    val waiting: Boolean get() = open

    /** Nanoseconds until the batch is due at [now]; zero or less once it is, [Long.MAX_VALUE] with nothing waiting. */
    fun dueIn(now: Long): Long =
        if (!open) Long.MAX_VALUE else minOf(last + quietNanos, first + maxWaitNanos) - now

    /** The batch was taken: nothing waits now. */
    fun taken() { open = false }

    companion object {
        /** `MEZZE_DEV_BATCH_MS` (quiet window) and `MEZZE_DEV_BATCH_MAX_MS` (longest wait); 30 ms / 400 ms by default. */
        fun fromEnv(env: (String) -> String? = System::getenv): BatchWindow {
            val quiet = env("MEZZE_DEV_BATCH_MS")?.toLongOrNull()?.coerceIn(0, 10_000) ?: 30
            val max = env("MEZZE_DEV_BATCH_MAX_MS")?.toLongOrNull()?.coerceIn(quiet, 60_000) ?: maxOf(400, quiet)
            return BatchWindow(quiet * 1_000_000, max * 1_000_000)
        }
    }
}

/**
 * The project's sources as `mez dev` last compiled them, by id only: each file's
 * SHA-256, never its text. What a file event is compared with (a duplicate event of
 * a compiled save, or one of this process's own writes, is no change), and what a
 * compile is told its sources are ([ModuleResolver.preRead]): one snapshot, so a
 * compile never mixes a file as it was with another as it is.
 */
internal class SourceIds {
    private val ids = HashMap<Path, String>()

    /** [file]'s id now; null when it cannot be read (deleted, or mid-rename). */
    fun idNow(file: Path): String? = textOf(file)?.let(::idOf)

    /** Record every `.mz` file in [dirs] not recorded yet. */
    fun rememberAll(dirs: Collection<Path>) {
        for (dir in dirs) {
            val files = dir.toFile().listFiles { f -> f.isFile && f.name.endsWith(".mz") } ?: continue
            for (f in files) {
                val p = f.toPath().toAbsolutePath().normalize()
                if (p !in ids) idNow(p)?.let { ids[p] = it }
            }
        }
    }

    /** Whether [file] differs from what was recorded — or was never recorded, or is gone. */
    fun changedSince(file: Path): Boolean {
        val p = file.toAbsolutePath().normalize()
        val now = idNow(p)
        return now == null || ids[p] != now
    }

    /**
     * The sources of one compile, by absolute normalized path: [files] read now
     * (and recorded so), every other recorded file as its recorded id says — read
     * only if the compile asks, and refused then if it no longer is that file
     * ([KnownSource.unread]). Holds the text of [files] only, for the compile.
     */
    fun snapshot(files: Collection<Path>): Map<String, com.mezze.language.typechecker.KnownSource> {
        val fresh = HashMap<Path, com.mezze.language.typechecker.KnownSource>()
        for (f in files) {
            val p = f.toAbsolutePath().normalize()
            val text = textOf(p)
            if (text == null) { ids.remove(p); continue }
            val id = idOf(text)
            ids[p] = id
            fresh[p] = com.mezze.language.typechecker.KnownSource.read(text, id)
        }
        val read = HashMap<String, com.mezze.language.typechecker.KnownSource>(ids.size * 2)
        for ((p, id) in ids) read[p.toString()] = fresh[p] ?: com.mezze.language.typechecker.KnownSource.unread(p, id)
        return read
    }

    val size: Int get() = ids.size

    private fun textOf(p: Path): String? = try { String(Files.readAllBytes(p), Charsets.UTF_8) } catch (_: Exception) { null }

    /** As the resolver hashes a source: SHA-256 of its text's UTF-8 bytes, in hex. */
    private fun idOf(text: String): String =
        java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)))
}
