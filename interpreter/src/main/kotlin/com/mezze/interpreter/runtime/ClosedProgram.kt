package com.mezze.interpreter.runtime

import com.mezze.language.truffleir.FunctionIR
import com.mezze.language.truffleir.ReadGlobalByHashIR
import com.mezze.language.typedast.Hash
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReferenceArray

/**
 * A built app's program: every function it can call, already reachable-closed,
 * comptime-folded and canonicalised by `mez build`. Nothing about it is worked
 * out again at the app's start.
 *
 * Its functions are decoded one at a time, the first time something asks for
 * one ([function]); the app's start reads only each function's hash and name
 * ([hashes], [nameOf]). A 9,000-function app whose `main` reaches eight of them
 * decodes eight.
 *
 * Two sources: a built jar's IR entry, an indefinite-length CBOR list whose
 * elements are each one function's own encoding ([fromEncodedList]), and an
 * already-decoded list ([of]: a native image, whose functions live in its heap).
 */
class ClosedProgram private constructor(
    /** Each function's hash, in the order the build wrote them. */
    val hashes: List<Hash>,
    private val names: Array<String>,
    private val decode: (Int) -> FunctionIR,
) {
    private val indexOf: HashMap<Hash, Int> = HashMap<Hash, Int>(hashes.size * 2).also { m ->
        // The last occurrence wins, as it did when every function was registered in turn
        // (a closure never repeats a hash, so this only matters to a hand-made list).
        for (i in hashes.indices) m[hashes[i]] = i
    }
    private val decoded = AtomicReferenceArray<FunctionIR?>(hashes.size)
    private val decodedCount = AtomicInteger()

    val size: Int get() = hashes.size

    operator fun contains(hash: Hash): Boolean = hash in indexOf

    /** The function's declared name, read from the build's index without decoding it. */
    fun nameOf(hash: Hash): String? = indexOf[hash]?.let { names[it] }

    fun nameAt(i: Int): String = names[i]

    /** The function itself, decoded on first ask. */
    fun function(hash: Hash): FunctionIR? {
        val i = indexOf[hash] ?: return null
        decoded.get(i)?.let { return it }
        val fn = decode(i)
        return if (decoded.compareAndSet(i, null, fn)) { decodedCount.incrementAndGet(); fn } else decoded.get(i)
    }

    /**
     * Whether an alias resolves to its target in [registered]. The list loader
     * registered every alias as its target and then, when eager compilation is
     * on (the default), registered every function as itself over that — so
     * aliases resolve only with `MEZZE_EAGER=0`, and here likewise.
     */
    @Volatile var resolveAliases: Boolean = false

    /**
     * What the runtime registers under [hash]: the function, or — for an alias
     * (`let toggle_bool = toggle`, a slotless function whose whole body reads
     * another global) when [resolveAliases] — the function it names, when the
     * program holds it. The list loader's rule, applied to the one asked for.
     */
    fun registered(hash: Hash): FunctionIR? {
        val fn = function(hash) ?: return null
        if (resolveAliases && fn.paramSlots.isEmpty() && fn.captureSlots.isEmpty() && fn.localSlots.isEmpty()) {
            val body = fn.body
            if (body is ReadGlobalByHashIR) function(body.hash)?.let { return it }
        }
        return fn
    }

    /** The functions named [name], in the program's order: only they are decoded. */
    fun functionsNamed(name: String): List<FunctionIR> =
        hashes.indices.filter { names[it] == name }.mapNotNull { function(hashes[it]) }

    /**
     * Decode what a start decodes first — the entry, the entry wrapper, the
     * performers' factories and ops — ahead of being asked (EmbeddedExec does
     * it while the engine builds).
     */
    fun prefetch(entryHash: String?, performerRecords: List<Array<String>>) {
        entryHash?.let { function(Hash(it)) }
        for (i in hashes.indices) if (names[i] == com.mezze.language.ast.MagicParams.ENTRY_FN) function(hashes[i])
        for (pr in performerRecords) {
            if (pr.isNotEmpty()) function(Hash(pr[0]))
            var i = 2
            while (i + 1 < pr.size) { function(Hash(pr[i])); i += 2 }
        }
    }

    /**
     * Decode everything the start's eager compile will walk to: what the roots it
     * seeds (main, top-level expressions, the entry) reach. Pure IR walking, no
     * runtime — so it can run before the engine exists.
     */
    fun prefetchReachable(entryHash: String?) {
        val roots = LinkedHashSet<Hash>()
        for (i in hashes.indices) {
            val n = names[i]
            if (n == com.mezze.language.ast.MagicParams.MAIN_FN || n.startsWith(com.mezze.language.ast.MagicParams.TOPLEVEL_EXPR_PREFIX)) roots.add(hashes[i])
        }
        entryHash?.let { Hash(it) }?.takeIf { it in this }?.let { roots.add(it) }
        if (roots.isEmpty() && hashes.isNotEmpty()) roots.add(hashes.last())
        ReachabilityWalker.walk(roots, { function(it) })
    }

    /** How many functions have been decoded so far: the start-up guard's counter. */
    fun decodedCount(): Int = decodedCount.get()

    companion object {
        /**
         * The program of the context entered on this thread, if it runs a built
         * app's program. The stdlib-wide tables the bytecode compiler builds (which
         * read every stdlib function) are worked out from it instead, a function at
         * a time: a built app holds every stdlib function it calls.
         */
        @JvmStatic
        fun current(): ClosedProgram? = try { MezzeContext.get(null)?.program } catch (_: Throwable) { null }

        /** A program from functions already decoded. */
        @JvmStatic
        fun of(functions: List<FunctionIR>): ClosedProgram =
            ClosedProgram(functions.map { it.hash }, Array(functions.size) { functions[it].name }) { functions[it] }

        /**
         * A program from a built jar's IR entry: `0x9F`, each function's encoding,
         * `0xFF`. Each element is located and its hash and name read from its
         * front; the rest of it is decoded when the function is first asked for.
         * Null when [bytes] is not laid out that way — the caller decodes it whole.
         */
        @JvmStatic
        @JvmOverloads
        fun fromEncodedList(bytes: ByteArray, sizes: IntArray? = null, decodeElement: (ByteArray) -> FunctionIR): ClosedProgram? {
            // The build's element sizes, when it wrote them, save reading through the list.
            val index = (if (sizes != null) CborListIndex.fromSizes(bytes, sizes) else null)
                ?: CborListIndex.read(bytes) ?: return null
            return ClosedProgram(index.hashes.map { Hash(it) }, index.names) { i ->
                decodeElement(bytes.copyOfRange(index.starts[i], index.ends[i]))
            }
        }
    }
}

/**
 * Where each element of a CBOR list of encoded functions lies, with its hash and
 * name — read without decoding anything else. The encoding is kotlinx's: a
 * function is a map whose first two entries are `hash` (a map `{hex: text}`) and
 * `name` (text). Anything else is refused (null), never guessed at.
 */
internal class CborListIndex(
    val starts: IntArray,
    val ends: IntArray,
    val hashes: Array<String>,
    val names: Array<String>,
) {
    companion object {
        fun read(b: ByteArray): CborListIndex? = try { Reader(b).list() } catch (_: RuntimeException) { null }

        /** The index from each element's length; null when they do not tile the list exactly. */
        fun fromSizes(b: ByteArray, sizes: IntArray): CborListIndex? = try {
            val r = Reader(b)
            val n = sizes.size
            val starts = IntArray(n); val ends = IntArray(n)
            val hashes = arrayOfNulls<String>(n); val names = arrayOfNulls<String>(n)
            var at = 1
            var ok = b.isNotEmpty() && (b[0].toInt() and 0xff) == 0x9F
            var i = 0
            while (ok && i < n) {
                starts[i] = at; ends[i] = at + sizes[i]
                r.p = at
                val head = r.headAt()
                if (head == null || ends[i] > b.size - 1) ok = false
                else { hashes[i] = head.first; names[i] = head.second; at = ends[i] }
                i++
            }
            @Suppress("UNCHECKED_CAST")
            if (!ok || at != b.size - 1 || (b[at].toInt() and 0xff) != 0xFF) null
            else CborListIndex(starts, ends, hashes as Array<String>, names as Array<String>)
        } catch (_: RuntimeException) { null }
    }

    private class Reader(val b: ByteArray) {
        var p = 0

        fun list(): CborListIndex? {
            if (b.isEmpty() || (b[0].toInt() and 0xff) != 0x9F) return null
            p = 1
            var starts = IntArray(1024); var ends = IntArray(1024)
            var hashes = arrayOfNulls<String>(1024); var names = arrayOfNulls<String>(1024)
            var n = 0
            while ((b[p].toInt() and 0xff) != 0xFF) {
                if (n == starts.size) {
                    starts = starts.copyOf(n * 2); ends = ends.copyOf(n * 2)
                    hashes = hashes.copyOf(n * 2); names = names.copyOf(n * 2)
                }
                val start = p
                val head = head() ?: return null
                starts[n] = start; hashes[n] = head.first; names[n] = head.second
                p = start
                skip()
                ends[n] = p
                n++
            }
            if (p != b.size - 1) return null
            @Suppress("UNCHECKED_CAST")
            return CborListIndex(starts.copyOf(n), ends.copyOf(n), hashes.copyOf(n) as Array<String>, names.copyOf(n) as Array<String>)
        }

        fun headAt(): Pair<String, String>? = head()

        /** An element's `hash` and `name`, its first two entries; null if it does not start that way. */
        private fun head(): Pair<String, String>? {
            if (!mapStart()) return null
            if (text() != "hash") return null
            if (!mapStart()) return null
            if (text() != "hex") return null
            val hex = text()
            if ((b[p].toInt() and 0xff) != 0xFF) return null
            p++
            if (text() != "name") return null
            return hex to text()
        }

        /** An indefinite-length map's start — the only kind this encoder writes for a class. */
        private fun mapStart(): Boolean = if ((b[p].toInt() and 0xff) == 0xBF) { p++; true } else false

        private fun text(): String {
            val ib = b[p++].toInt() and 0xff
            require(ib ushr 5 == 3) { "not text" }
            val n = arg(ib and 31)
            require(n >= 0 && p + n <= b.size) { "text runs past the end" }
            val s = String(b, p, n.toInt(), Charsets.UTF_8)
            p += n.toInt()
            return s
        }

        private fun arg(ai: Int): Long = when {
            ai < 24 -> ai.toLong()
            ai == 24 -> (b[p++].toLong() and 0xff)
            ai == 25 -> { val v = ((b[p].toInt() and 0xff) shl 8) or (b[p + 1].toInt() and 0xff); p += 2; v.toLong() }
            ai == 26 -> { var v = 0L; for (i in 0 until 4) v = (v shl 8) or (b[p + i].toLong() and 0xff); p += 4; v }
            ai == 27 -> { var v = 0L; for (i in 0 until 8) v = (v shl 8) or (b[p + i].toLong() and 0xff); p += 8; v }
            ai == 31 -> -1L
            else -> throw IllegalStateException("reserved CBOR argument $ai")
        }

        /** Step over one whole item. */
        fun skip() {
            val ib = b[p++].toInt() and 0xff
            val mt = ib ushr 5
            val ai = ib and 31
            val n = arg(ai)
            when (mt) {
                0, 1 -> {}
                2, 3 -> if (n < 0) { while ((b[p].toInt() and 0xff) != 0xFF) skip(); p++ } else p += Math.toIntExact(n)
                4 -> if (n < 0) { while ((b[p].toInt() and 0xff) != 0xFF) skip(); p++ } else { var i = 0L; while (i < n) { skip(); i++ } }
                5 -> if (n < 0) { while ((b[p].toInt() and 0xff) != 0xFF) { skip(); skip() }; p++ } else { var i = 0L; while (i < 2 * n) { skip(); i++ } }
                6 -> skip()
                else -> {} // simple values and floats: the argument was the whole payload
            }
            if (p > b.size) throw IllegalStateException("an item runs past the end")
        }
    }
}
