package com.mezze.language.typechecker

import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * A source file a command already knows for this check ([ModuleResolver.preRead]):
 * its SHA-256 as hex, and its text.
 *
 * The text was read with the hash, or — where the command knows the file is the
 * one [hash] names without reading it — is read when first asked for. Read so,
 * it is taken only if it still hashes to [hash]: a check never goes on with text
 * other than the hash it decided by. Text that does not is a file written while
 * the check ran (or a file whose size and times were set to another's); it is
 * refused like a file that cannot be read, and noted in [contradicted].
 */
class KnownSource private constructor(val hash: String, private val file: Path?, @Volatile private var held: String?) {
    /** Whether the text is in hand: read with the hash, or since. */
    val isRead: Boolean get() = held != null

    /** The text [hash] names. */
    val text: String get() = held ?: readNow()

    @Synchronized
    private fun readNow(): String {
        held?.let { return it }
        val path = file!!
        val text = Files.readString(path)
        if (sha256(text) != hash) {
            contradicted.add(path.toAbsolutePath().normalize().toString())
            throw java.io.IOException("$path changed while it was being checked: check again")
        }
        held = text
        return text
    }

    companion object {
        /** A file read just now: [text], whose hash is [hash]. */
        fun read(text: String, hash: String) = KnownSource(hash, null, text)

        /** [file], known to hold the text [hash] names, not yet read. */
        fun unread(file: Path, hash: String) = KnownSource(hash, file, null)

        /** The files, by absolute normalized path, whose text read late was not what they were known to hold. */
        val contradicted: MutableSet<String> = ConcurrentHashMap.newKeySet()

        private fun sha256(text: String): String =
            java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.toByteArray()))
    }
}
