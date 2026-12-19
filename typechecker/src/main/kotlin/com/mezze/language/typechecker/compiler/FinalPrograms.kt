package com.mezze.language.typechecker.compiler

import com.mezze.language.stdlib.FunctionIRReachability
import com.mezze.language.store.MezzeStore
import com.mezze.language.truffleir.ChainCanonicalizer
import com.mezze.language.truffleir.FunctionIR
import com.mezze.language.truffleir.LazyFunctionList
import com.mezze.language.truffleir.ParamScalarizer
import com.mezze.language.truffleir.StageView
import com.mezze.language.truffleir.TrivialWrapperInliner
import com.mezze.language.typechecker.PhaseTiming
import com.mezze.language.typedast.Hash
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

/**
 * A built program's FINAL IR kept in the project store, function by function, so
 * the next build re-runs the whole-program passes ([ProgramPasses]) over only the
 * functions an edit can have changed, and packs the rest as they were.
 *
 * WHAT A FUNCTION'S FINAL IR DEPENDS ON. Its own IR as lowered (its unit's, by the
 * digest of its encoding), the IR of the functions the passes READ while rewriting
 * it — a wrapper they inline, a lambda they open, a callee a chain is peeled
 * through — and a few facts about the whole program. Everything a pass reads is
 * named by the function it rewrites, directly or through what it inlined, so the
 * functions whose final IR can change are those whose lowered IR changed and
 * every function that reaches one of them ([dirty]). Two passes need more:
 *  - ParamScalarizer is BACKWARD: a function's parameter plan depends on everyone
 *    who mentions it. Plans are kept; a plan is recomputed only for a function a
 *    changed function mentions (or mentioned), and when it differs, every function
 *    that mentions it is changed too.
 *  - Whether the program has any wrapper, any second-fold change, any HOF decides
 *    what a pass does to EVERY function. Kept as the set of functions that make it
 *    so; when an edit flips one, the build passes the whole program.
 *
 * HOW A FUNCTION IS REWRITTEN ALONE. Each pass is handed a [StageView] — the
 * changed functions to rewrite, every other function by lookup — and a function it
 * reads is brought to the stage it is read at ([Engine.at]), from its lowered IR
 * (decoded from its unit only then), and no further.
 *
 * Checked, not trusted: with store verification on, a build that reused final IR
 * lowers and passes the program from scratch and fails if any function or the
 * packed closure differs (`LoweredUnits.verify`, `NativeBuildPath`).
 */
object FinalPrograms {
    // 5: a ParamScalarizer plan gained the parameter's index and the function's parameter
    // count (a record carried beside other parameters is expanded in place).
    private const val SCHEME = "final-program-5"

    /** Set by a build that packs an app: only it keeps and reads final IR. */
    @Volatile
    var wanted: Boolean = false
        get() = field && "all" !in omit

    /**
     * Set by a build that writes the whole closure (a jar): the last closure's elements are read
     * beside lowering ([OldPack.prefetch]). `mez dev` ships only what its runtime lacks, and reads only that.
     */
    @Volatile
    var prefetchElements: Boolean = false

    /** The session of the last lowering in this process, for the build that asked ([wanted]). */
    @Volatile
    var last: Session? = null

    /** Parts left out, so a test can show each is what keeps reused final IR from being stale. */
    private val omit: Set<String> = System.getProperty("mezze.final.omit")?.split(',')?.map { it.trim() }?.toSet().orEmpty()

    private fun sha(s: String): String = hex(java.security.MessageDigest.getInstance("SHA-256").digest(s.toByteArray()))
    private fun hex(b: ByteArray): String = b.joinToString("") { "%02x".format(it) }

    private fun key(): Hash = Hash(sha(SCHEME + "\u0000" + LoweringFlags.NAMES.joinToString("\u0000") { it + "=" + (LoweringFlags.read(it) ?: "") }))

    private fun indexId(entry: String) = Hash(sha("final-program-index\u0000$entry"))

    /** The digest an element is kept under: of its bytes, and nothing else. */
    internal fun digestOf(element: ByteArray): ByteArray = java.security.MessageDigest.getInstance("SHA-256").digest(element)

    @Volatile private var pendingKeep: Thread? = null

    /** Wait for the last session's [Session.keepLater]: its index must be in the store before another is read. */
    fun awaitKept() { pendingKeep?.join(); pendingKeep = null }

    /** The session for lowering [entry]: the index the last build of it kept, if any. */
    fun open(store: MezzeStore, entry: String): Session {
        awaitKept()
        // What [readAhead] began, when it was for this store and entry; else read now.
        val ahead = early?.takeIf { it.store === store && it.entry == entry }
        early = null
        val (index, pack) = ahead?.let { a -> PhaseTiming.phase(null, "final-index-wait") { a.index.join() } to a.pack } ?: run {
            val index = readIndex(store, entry)
            index to index?.let { packAhead(store, entry) }
        }
        return Session(store, entry, index, pack).also { last = it }
    }

    private fun readIndex(store: MezzeStore, entry: String): Index? {
        val bytes = PhaseTiming.phase(null, "final-index-read") { store.getLoweredUnit(indexId(entry), key()) }
        return bytes?.let { PhaseTiming.phase(null, "final-index-decode") { runCatching { Index.read(store, entry, it) }.getOrNull() } }
    }

    // The closure the last build kept is needed only at packing: read beside lowering, on a thread
    // of its own (not the common pool lowering's parallel streams use) — its elements' bytes too, so
    // the jar is written from memory, not from queries made as it is written.
    private fun packAhead(store: MezzeStore, entry: String): java.util.concurrent.CompletableFuture<OldPack?> =
        java.util.concurrent.CompletableFuture.supplyAsync({ OldPack.read(store, entry)?.also { p -> if (prefetchElements) p.prefetch(store) } }) { r ->
            Thread(r, "mez-final-closure").apply { isDaemon = true }.start()
        }

    private class Early(val store: MezzeStore, val entry: String, val index: java.util.concurrent.CompletableFuture<Index?>,
                        val pack: java.util.concurrent.CompletableFuture<OldPack?>)

    @Volatile private var early: Early? = null

    /** Forget what [readAhead] read and no lowering took: it is the store as it was, not as it is after this run. */
    fun dropReadAhead() { early = null; LoweredUnits.dropReadAhead() }

    /**
     * Read what the last build of [entry] kept — its index, and the closure it packed — beginning
     * now, beside checking: for a build, which knows its entry before it checks anything and
     * lowers once ([open] takes it). Nothing writes either until this build keeps its own.
     */
    fun readAhead(store: MezzeStore, entry: String, sources: () -> Collection<String> = { emptyList() }) {
        awaitKept()
        // The lowered units' rows of the project's files too (LoweredUnits.readAhead).
        LoweredUnits.readAhead(store, sources)
        val index = java.util.concurrent.CompletableFuture.supplyAsync({ readIndex(store, entry) }) { r ->
            Thread(r, "mez-final-index").apply { isDaemon = true }.start()
        }
        early = Early(store, entry, index, packAhead(store, entry))
    }

    /**
     * The closure the last build packed, as the store keeps it ([MezzeStore.readFinalClosure]):
     * its functions in hash order, each one's element digest and length — not its
     * bytes, read only as the jar is written.
     */
    internal class OldPack(val order: Array<Hash>, val digests: Array<ByteArray>, val sizes: IntArray) {
        val at: HashMap<Hash, Int> = HashMap<Hash, Int>(order.size * 2).also { m -> for (i in order.indices) m[order[i]] = i }

        /**
         * Each element's bytes, in [order], read from the store beside lowering ([prefetch]); null
         * when they were not (packing then reads them a run at a time). An edit's build packs nearly
         * all of them again, so reading them all, early, is the same bytes read off the jar's path.
         */
        @Volatile var bytes: Array<ByteArray>? = null
            private set

        fun prefetch(store: MezzeStore) = PhaseTiming.phase(null, "final-closure-bytes") {
            val out = arrayOfNulls<ByteArray>(order.size)
            var i = 0
            val ok = runCatching { store.readIrElements(digests.asList()) { b -> out[i++] = b } }.getOrDefault(false)
            @Suppress("UNCHECKED_CAST")
            if (ok && i == order.size) bytes = out as Array<ByteArray>
        }

        companion object {
            fun read(store: MezzeStore, entry: String): OldPack? = PhaseTiming.phase(null, "final-closure-read") {
                val hs = ArrayList<Hash>(); val ds = ArrayList<ByteArray>(); val ns = ArrayList<Int>()
                val ok = store.readFinalClosure(entry, withBytes = false) { e -> hs.add(e.hash); ds.add(e.digest); ns.add(e.size) }
                if (!ok || ns.any { it < 0 }) null
                else OldPack(hs.toTypedArray(), ds.toTypedArray(), ns.toIntArray())
            }
        }
    }

    /** The elements of [digests], each handed to [each] in order as the store keeps them; failing loudly: the closure named them. */
    /** Elements read from the store in one go, at most (the store asks for 500 a query). */
    private const val RUN = 500

    private fun readElements(store: MezzeStore, digests: List<ByteArray>, each: (ByteArray) -> Unit) {
        if (digests.isNotEmpty() && !store.readIrElements(digests, each)) error("the packed closure names an element the store does not hold; delete .mez/store")
    }

    // ── the index ───────────────────────────────────────────────────────────

    /**
     * What the last build kept: every user function with the digest of its lowered
     * IR, what it names as lowered ([s0refs]) and as final ([s10refs]), the plan
     * candidates it mentions; the whole-program facts; the packed closure's order.
     * Hashes are numbered once ([hashes]); everything else refers to them by number.
     */
    class Index(
        val hashes: Array<Hash>,
        val user: IntArray,
        val digests: Array<ByteArray>,
        val s0refs: Array<IntArray>,
        val s10refs: Array<IntArray>,
        val mentions: Array<IntArray>,
        val wrappers: IntArray,
        val refolded: IntArray,
        val hofs: IntArray,
        val closureHofs: IntArray,
        /** A candidate (by number) → who mentions it. */
        val shaped: Map<Int, IntArray>,
        val plans: Map<Int, ParamScalarizer.Plan>,
    ) {
        val position: HashMap<Hash, Int> = HashMap<Hash, Int>(user.size * 2).also { m -> for (i in user.indices) m[hashes[user[i]]] = i }

        companion object {
            /**
             * The index as kept: [facts] (the whole-program facts, and how many rows
             * there are), and a row a user function in the store's `final_index` —
             * read whole; an edit's build writes only the rows it computed again.
             */
            internal fun read(store: MezzeStore, entry: String, facts: ByteArray): Index? {
                val n = Numbering()
                val d = DataInputStream(facts.inputStream())
                check(d.readUTF() == SCHEME)
                val scratch = ByteArray(254)
                fun hashes(): IntArray = IntArray(d.readInt()) { n.of(HashCodec.read(d, scratch)) }
                val count = d.readInt()
                val wrappers = hashes(); val refolded = hashes(); val hofs = hashes(); val closureHofs = hashes()
                val shaped = HashMap<Int, IntArray>().also { m -> repeat(d.readInt()) { m[n.of(HashCodec.read(d, scratch))] = hashes() } }
                val plans = HashMap<Int, ParamScalarizer.Plan>().also { m ->
                    repeat(d.readInt()) {
                        val h = HashCodec.read(d, scratch); val p = d.readUTF(); val fields = List(d.readInt()) { d.readUTF() }
                        val paramIndex = d.readInt(); val paramCount = d.readInt()
                        m[n.of(h)] = ParamScalarizer.Plan(h, p, fields, paramIndex, paramCount)
                    }
                }
                val user = IntArray(count); val digests = arrayOfNulls<ByteArray>(count)
                val s0 = arrayOfNulls<IntArray>(count); val s10 = arrayOfNulls<IntArray>(count); val mentions = arrayOfNulls<IntArray>(count)
                var i = 0
                val ok = store.readFinalIndex(entry) { h, row ->
                    if (i >= count) { i++; return@readFinalIndex }
                    // Read in place: thousands of rows, each a few dozen hashes.
                    var at = 0
                    fun int(): Int { val v = ((row[at].toInt() and 0xff) shl 24) or ((row[at + 1].toInt() and 0xff) shl 16) or ((row[at + 2].toInt() and 0xff) shl 8) or (row[at + 3].toInt() and 0xff); at += 4; return v }
                    // A hash's number, from its raw bytes in place: a [Hash] is made only for one not seen before.
                    fun number(): Int {
                        val len = row[at].toInt() and 0xff
                        if (len == 0xFF) {
                            val r = DataInputStream(java.io.ByteArrayInputStream(row, at, row.size - at))
                            val x = HashCodec.read(r, scratch)
                            at = row.size - r.available()
                            return n.of(x)
                        }
                        val x = n.of(row, at + 1, len)
                        at += 1 + len
                        return x
                    }
                    fun refs(): IntArray = IntArray(int()) { number() }
                    user[i] = n.of(h)
                    val dl = row[0].toInt() and 0xff
                    digests[i] = row.copyOfRange(1, 1 + dl); at = 1 + dl
                    s0[i] = refs(); s10[i] = refs(); mentions[i] = refs()
                    i++
                }
                // Rows and facts are written in one transaction; any other count is not this index.
                if (!ok && count > 0 || i != count) return null
                @Suppress("UNCHECKED_CAST")
                return Index(n.hashes.toTypedArray(), user, digests as Array<ByteArray>, s0 as Array<IntArray>, s10 as Array<IntArray>, mentions as Array<IntArray>,
                    wrappers, refolded, hofs, closureHofs, shaped, plans)
            }

            /** [r] as its `final_index` row. */
            internal fun row(r: Row): ByteArray {
                val out = ByteArrayOutputStream(64 + 34 * (r.s0refs.size + r.s10refs.size + r.mentions.size))
                val d = DataOutputStream(out)
                fun refs(hs: Collection<Hash>) { d.writeInt(hs.size); for (h in hs) HashCodec.write(d, h) }
                d.writeByte(r.digest.size); d.write(r.digest)
                refs(r.s0refs); refs(r.s10refs); refs(r.mentions.sortedBy { it.hex })
                return out.toByteArray()
            }

            /** The facts as kept, for an index of [count] rows. */
            internal fun facts(count: Int, f: Facts, closureHofs: Set<Hash>): ByteArray {
                val out = ByteArrayOutputStream()
                val d = DataOutputStream(out)
                fun hashes(hs: Collection<Hash>) { d.writeInt(hs.size); for (h in hs.sortedBy { it.hex }) HashCodec.write(d, h) }
                d.writeUTF(SCHEME)
                d.writeInt(count)
                hashes(f.wrappers); hashes(f.refolded); hashes(f.hofs); hashes(closureHofs)
                d.writeInt(f.shaped.size); for ((h, m) in f.shaped.entries.sortedBy { it.key.hex }) { HashCodec.write(d, h); hashes(m) }
                d.writeInt(f.plans.size)
                for ((h, p) in f.plans.entries.sortedBy { it.key.hex }) { HashCodec.write(d, h); d.writeUTF(p.paramName); d.writeInt(p.fields.size); for (x in p.fields) d.writeUTF(x); d.writeInt(p.paramIndex); d.writeInt(p.paramCount) }
                return out.toByteArray()
            }
        }
    }

    /** Numbers hashes for a new [Index]. */
    private class Numbering {
        val hashes = ArrayList<Hash>()
        private val of = HashMap<Hash, Int>()
        fun of(h: Hash): Int = of.getOrPut(h) { hashes.add(h); hashes.size - 1 }
        fun all(hs: Collection<Hash>): IntArray = hs.map { of(it) }.sorted().toIntArray()

        // Raw bytes → number, in front of [of]: an index names each hash many times (a hundred
        // thousand references, ten thousand hashes), and making a [Hash] of each — its hex, its
        // interning, its map lookup — was most of reading one. Entry e's bytes are pool[at[e], +len[e]].
        private var table = IntArray(1 shl 15)
        private var pool = ByteArray(1 shl 18)
        private var poolUsed = 0
        private var at = IntArray(1 shl 14)
        private var len = IntArray(1 shl 14)
        private var num = IntArray(1 shl 14)
        private var entries = 0

        private fun slot(raw: ByteArray, off: Int, n: Int): Int {
            var x = n
            for (i in 0 until minOf(n, 4)) x = (x shl 8) or (raw[off + i].toInt() and 0xff)
            return (x * -0x61c88647) ushr 1
        }

        /** The number of the hash whose raw bytes are [raw]'s [n] from [off]. */
        fun of(raw: ByteArray, off: Int, n: Int): Int {
            val mask = table.size - 1
            var i = slot(raw, off, n) and mask
            while (true) {
                val e = table[i] - 1
                if (e < 0) break
                if (len[e] == n && java.util.Arrays.equals(pool, at[e], at[e] + n, raw, off, off + n)) return num[e]
                i = (i + 1) and mask
            }
            val number = of(com.mezze.language.typedast.HashIntern.of(raw, off, n))
            if (entries == at.size) { at = at.copyOf(entries * 2); len = len.copyOf(entries * 2); num = num.copyOf(entries * 2) }
            if (poolUsed + n > pool.size) pool = pool.copyOf(maxOf(pool.size * 2, poolUsed + n))
            System.arraycopy(raw, off, pool, poolUsed, n)
            at[entries] = poolUsed; len[entries] = n; num[entries] = number
            poolUsed += n
            table[i] = ++entries
            if (entries * 2 > table.size) rehash()
            return number
        }

        private fun rehash() {
            val t = IntArray(table.size * 2)
            val mask = t.size - 1
            for (e in 0 until entries) {
                var i = slot(pool, at[e], len[e]) and mask
                while (t[i] != 0) i = (i + 1) and mask
                t[i] = e + 1
            }
            table = t
        }
    }

    /** What a build knows of each user function, to keep in the next [Index]. */
    internal class Row(val hash: Hash, val digest: ByteArray, val s0refs: Collection<Hash>, val s10refs: Collection<Hash>, val mentions: Collection<Hash>)

    private fun refsOf(fn: FunctionIR): Set<Hash> {
        val q = ArrayDeque<Hash>()
        FunctionIRReachability.collectHashesFromNode(fn.body, q)
        return LinkedHashSet(q)
    }

    // ── a build's session ───────────────────────────────────────────────────

    /**
     * The closure a build packs from kept final IR: its functions in packing (hash)
     * order, each one's element size and digest, what the runtime registers — and
     * the elements' bytes, read from the store only as something asks ([emit]): the
     * jar's writer, which stores them as they come.
     */
    class Packed internal constructor(
        val size: Int,
        val performerRecords: List<Array<String>>,
        val order: List<Hash>,
        val sizes: IntArray,
        private val digestAt: (Int) -> ByteArray,
        /** Elements [from] until [to], each handed on in order: fresh encodings, or read from the store a run at a time. */
        val emit: (Int, Int, (ByteArray) -> Unit) -> Unit,
    ) {
        /** The list as one array — for a reader that needs it whole (a check, a delta); packing never does. */
        val bytes: ByteArray by lazy {
            val out = ByteArray(sizes.sum() + 2)
            out[0] = 0x9F.toByte(); out[out.size - 1] = 0xFF.toByte()
            var at = 1
            emit(0, order.size) { b -> System.arraycopy(b, 0, out, at, b.size); at += b.size }
            out
        }

        /** Element [k]'s digest: kept, or worked out from its fresh encoding. */
        fun digest(k: Int): ByteArray = digestAt(k)

        /** Elements [from] until [to], joined: fresh encodings, or read from the store. */
        fun elements(from: Int, to: Int): ByteArray = joined(from, to, { sizes[it] }, emit)
    }

    class Session internal constructor(
        private val store: MezzeStore,
        private val entry: String,
        private val index: Index?,
        private var pack: java.util.concurrent.CompletableFuture<OldPack?>?,
    ) {
        /** Why final IR was not reused, or null when it was (for tests and timing). */
        var fullBecause: String? = "not lowered"
            private set

        /** Functions whose final IR this build computed (null: all of them). */
        var dirty: Set<Hash>? = null
            private set

        private var engine: Engine? = null
        private var held: java.util.concurrent.atomic.AtomicReference<Engine?>? = null
        private var fullFinal: Map<Hash, FunctionIR>? = null
        private var rows: List<Row> = emptyList()
        private var facts: Facts? = null

        /**
         * The passes over [deduped] (the program's functions as lowered, one per
         * hash): rerun over what an edit reached when the last build's index allows,
         * else over everything, recording what the next build needs.
         */
        internal fun passes(deduped: List<LoweredUnits.Fn>, prelowered: Map<Hash, FunctionIR>): List<FunctionIR> {
            val reason = if (index == null) "no index" else if (System.getenv("MEZZE_DEAD_LET_ELIMINATION") == "1") "dead-let elimination"
                else if (com.mezze.language.typechecker.PrecompiledDeps.preloweredFunctions.isNotEmpty()) "dependency IR" else null
            if (reason == null) {
                val e = Engine(deduped, prelowered, index!!)
                val why = PhaseTiming.phase(null, "final-incremental") { e.run() }
                if (why == null) {
                    engine = e; fullBecause = null; dirty = e.dirtyHashes()
                    facts = e.facts()
                    // Through [held], not the engine itself: [release] lets the engine (and every
                    // function it read back) go, whoever still holds the list.
                    val ref = java.util.concurrent.atomic.AtomicReference(e)
                    held = ref
                    fun live() = ref.get() ?: error("the program's final IR was let go after its compile (FinalPrograms.release)")
                    return LazyFunctionList(deduped.map { it.hash }, { i -> live().fnAt(i).ir.name }) { i -> live().let { en -> en.at(10, en.fnAt(i).hash)!! } }
                }
                fullBecause = why
            } else fullBecause = reason
            val record = ProgramPasses.Record()
            val irs = deduped.map { it.ir }
            val final = ProgramPasses.run(irs, prelowered, record)
            fullFinal = HashMap<Hash, FunctionIR>(final.size * 2).also { m -> for (f in final) m[f.hash] = f }
            val report = record.pscalar
            val shaped = report?.shaped?.keys.orEmpty()
            rows = PhaseTiming.phase(null, "final-rows") {
                deduped.indices.toList().parallelStream().map { i ->
                    val fn = deduped[i]
                    Row(fn.hash, fn.digest, refsOf(fn.ir), refsOf(final[i]), record.mentions[fn.hash].orEmpty().filter { it in shaped })
                }.toList()
            }
            facts = Facts(record.wrappers.toSet(), record.refolded.toSet(), record.hofs.toSet(),
                report?.shaped.orEmpty(), report?.plans.orEmpty())
            return final
        }

        /** The functions of [final] lowering's last checks must walk: the ones this build computed. */
        internal fun computed(final: List<FunctionIR>): List<FunctionIR> {
            val e = engine ?: return final
            return e.dirtyHashes().mapNotNull { e.at(10, it) }
        }

        /**
         * The closure packed from kept final IR, when this build reused it and the
         * closure allows (no `comptime`, no whole-closure fact flipped); null to
         * pack the closure the ordinary way.
         */
        fun packed(
            ownRecords: List<Array<String>>,
            stdlibPerformers: (seed: Set<Hash>) -> Pair<List<Array<String>>, List<FunctionIR>>,
        ): Packed? {
            val e = engine ?: return null
            val ix = index!!
            val old = pack?.join() ?: run { fullBecause = "no pack"; return null }
            oldPack = old
            return PhaseTiming.phase(null, "final-pack") { e.pack(ix, old, ownRecords, stdlibPerformers, store) }
                .also { if (it == null) fullBecause = e.closureBail }
        }

        private var closureRows: Closure? = null
        /** The closure the last build kept, once read for packing (what an edit's write is the difference from). */
        private var oldPack: OldPack? = null
        private var closureHofs: Set<Hash> = emptySet()

        /** The closure a build packed the ordinary way, element by element, for the index it keeps. */
        fun packedFully(closure: List<FunctionIR>, elements: List<ByteArray>, hadComptime: Boolean) {
            if (hadComptime) { closureRows = null; return }
            val digests = elements.parallelStream().map { digestOf(it) }.toList()
            closureRows = Closure(closure.map { it.hash }, elements.map { it.size }.toIntArray(), { elements[it] }) { digests[it] }
            // The classifier the closure's canonicalization built: over the closure before it.
            val stdlib = com.mezze.language.typechecker.PrecompiledStdlib.preloweredFunctions
            val e = engine
            closureHofs = closure.mapNotNull { fn ->
                val before = fullFinal?.get(fn.hash) ?: e?.let { if (fn.hash in it.userHashes) it.at(10, fn.hash) else null } ?: stdlib[fn.hash] ?: fn
                fn.hash.takeIf { ChainCanonicalizer.isHof(before) }
            }.toSet()
        }

        private var keeping: Thread? = null

        /**
         * [keep] on a thread of its own; [awaitKept] waits for it (the next compile, the process's end).
         * One that fails is said: the next build then passes more of the program than it had to, and
         * a store that refuses its writes is something to see, not to find out from that.
         */
        fun keepLater() {
            keeping = Thread({
                runCatching { keep() }.onFailure { System.err.println("warning: the program's final IR was not kept in the store: ${it.message ?: it.javaClass.name}") }
                release()
            }, "final-keep").apply { isDaemon = false; start() }
            pendingKeep = keeping
        }

        /**
         * Let go of everything this session computed: between builds (a `mez dev`
         * session's reloads) nothing of the program stays in the heap — the next
         * compile reads what it needs from the store.
         */
        fun release() {
            rows = emptyList(); facts = null; fullFinal = null; closureRows = null; pack = null; oldPack = null
            engine?.packedClosure = null
            engine = null; held?.set(null); held = null
            if (last === this) last = null
            com.mezze.language.typedast.HashIntern.close()
        }

        /** Keep this build's index and pack for the next: after the jar is written, off its path. */
        fun keep() { prepareKeep()?.invoke() }

        /**
         * What [keep] does, in two halves: the index and the changed buckets worked
         * out now, on the calling thread, and returned is the write of them — for the
         * thread that writes the store, so this half can run beside that thread's
         * other writes. Null when there is nothing to keep.
         */
        fun prepareKeep(): (() -> Unit)? {
            // An index read ahead before this keep is not the store's any more.
            early = null
            val e = engine
            val reused = e?.packedClosure
            val c = reused ?: closureRows ?: return null
            val closure = c.order
            val f = facts ?: return null
            // The index's rows: an edit's build writes those of the functions it computed and drops
            // those of functions gone; a full build writes every one, in place of what was kept.
            val indexRows: List<Pair<Hash, ByteArray>>
            val gone: Collection<Hash>
            val count: Int
            if (e != null) {
                // `rows`: none written — for a test to show the next build reads the index whole or not at all.
                val now = if ("rows" in omit) emptyList() else e.dirtyHashes().filter { it in e.userHashes }
                indexRows = PhaseTiming.phase(null, "keep-rows") { now.toList().parallelStream().map { h -> h to Index.row(e.rowOf(h, f)) }.toList() }
                gone = if ("rows" in omit) emptyList() else e.removedHashes()
                count = e.userHashes.size
            } else {
                indexRows = rows.parallelStream().map { r -> r.hash to Index.row(r) }.toList()
                gone = emptyList()
                count = rows.size
            }
            val replace = e == null
            val bytes = PhaseTiming.phase(null, "keep-facts") { Index.facts(count, f, if (reused != null) e!!.closureHofsNow else closureHofs) }
            // Each element's digest: kept for one reused as it was, worked out for the rest.
            val elementDigests = PhaseTiming.phase(null, "keep-digests") { java.util.stream.IntStream.range(0, closure.size).parallel()
                .mapToObj { k -> c.keptDigest(k) ?: digestOf(c.element(k)) }.toList() }
            val was = oldPack
            return {
                store.transaction {
                    // What the store's closure names now, as read for packing or (a full build) asked here.
                    val old = HashMap<Hash, ByteArray>()
                    if (was != null) for (i in was.order.indices) old[was.order[i]] = was.digests[i]
                    else store.readFinalClosure(entry, withBytes = false) { r -> old[r.hash] = r.digest }
                    val put = ArrayList<com.mezze.language.store.FinalElement>()
                    for ((k, h) in closure.withIndex()) {
                        val d = elementDigests[k]
                        if (old[h]?.contentEquals(d) == true) continue
                        put.add(com.mezze.language.store.FinalElement(h, d, c.element(k), c.sizes[k]))
                    }
                    val now = closure.toHashSet()
                    store.updateFinalClosure(entry, put, old.keys.filter { it !in now })
                    store.updateFinalIndex(entry, indexRows, gone, replace)
                    store.putLoweredUnit(indexId(entry), key(), bytes)
                }
            }
        }
    }

    /**
     * A packed closure, to keep: its functions in order, each element's size and
     * bytes, and for an element reused as the last build kept it, its digest (null:
     * work it out).
     */
    private class Closure(
        val order: List<Hash>,
        val sizes: IntArray,
        val element: (Int) -> ByteArray,
        val keptDigest: (Int) -> ByteArray?,
    )

    /** Elements [from] until [to] of [emit], joined into one array of their [sizes]' length. */
    private fun joined(from: Int, to: Int, sizes: (Int) -> Int, emit: (Int, Int, (ByteArray) -> Unit) -> Unit): ByteArray {
        var n = 0
        for (k in from until to) n += sizes(k)
        val out = ByteArray(n)
        var at = 0
        emit(from, to) { b -> System.arraycopy(b, 0, out, at, b.size); at += b.size }
        check(at == n) { "the elements read are not the sizes kept" }
        return out
    }

    /** The whole-program facts a build keeps ([Index]). */
    internal class Facts(
        val wrappers: Set<Hash>,
        val refolded: Set<Hash>,
        val hofs: Set<Hash>,
        val shaped: Map<Hash, List<Hash>>,
        val plans: Map<Hash, ParamScalarizer.Plan>,
    )

    // ── the incremental passes ──────────────────────────────────────────────

    private const val LAST = 10

    /**
     * The passes, a function at a time: [at] gives a function at a stage (0, as
     * lowered, to [LAST], final), computing what it needs on demand. Stages, as in
     * [ProgramPasses.run]: 1 Mut erasure, 2 wrapper inlining, 3 variant fold, 4
     * record scalarization, 5 copy propagation, 6 second fold (and propagation when
     * the program had any), 7 parameter scalarization, 8 chain-let inlining, 9 the
     * user-only rewrites (fold-to-sum, bytes map), 10 chain canonicalization.
     */
    private class Engine(
        private val deduped: List<LoweredUnits.Fn>,
        private val prelowered: Map<Hash, FunctionIR>,
        private val old: Index,
    ) {
        private val user = HashMap<Hash, LoweredUnits.Fn>(deduped.size * 2).also { m -> for (f in deduped) m[f.hash] = f }
        private val memo = Array(LAST + 1) { HashMap<Hash, FunctionIR?>() }
        private val lock = Any()

        private var dirty = LinkedHashSet<Hash>()
        private var removed: Set<Hash> = emptySet()
        private var anyWrapper = false
        private var anyRefold = false
        private var anyHof = false
        private val newPlans = HashMap<Hash, ParamScalarizer.Plan?>()
        private val newShaped = HashMap<Hash, List<Hash>?>()

        private fun oldSet(a: IntArray): Set<Hash> = a.mapTo(HashSet()) { old.hashes[it] }
        private val oldWrappers = oldSet(old.wrappers)
        private val oldRefolded = oldSet(old.refolded)
        private val oldHofs = oldSet(old.hofs)
        private val oldShaped: Map<Hash, List<Hash>> = old.shaped.entries.associate { (h, m) -> old.hashes[h] to m.map { old.hashes[it] } }
        private val oldPlans: Map<Hash, ParamScalarizer.Plan> = old.plans.entries.associate { (h, p) -> old.hashes[h] to p }

        fun dirtyHashes(): Set<Hash> = dirty

        /** The [i]th function as lowered, in the order the program lists them. */
        fun fnAt(i: Int): LoweredUnits.Fn = deduped[i]

        val userHashes: Set<Hash> get() = user.keys

        /** [h] at [stage]; null when the program has no such function (or, past 8, it is not the user's). */
        fun at(stage: Int, h: Hash): FunctionIR? = synchronized(lock) {
            val m = memo[stage]
            if (m.containsKey(h)) return m[h]
            val v = if (stage == 0) (user[h]?.ir ?: prelowered[h])
                else if (stage >= 9 && h !in user) null
                else at(stage - 1, h)?.let { prev -> run(stage, mapOf(h to prev))[h] }
            m[h] = v
            v
        }

        /** Stage [stage] over [own] (functions at stage - 1), every other function read through [at]. */
        private fun run(stage: Int, own: Map<Hash, FunctionIR>): Map<Hash, FunctionIR> {
            val view = StageView(own) { at(stage - 1, it) }
            return when (stage) {
                1 -> com.mezze.language.truffleir.MutEraser.erase(view)
                2 -> if (System.getenv("MEZZE_INLINE_WRAPPERS") == "0") own else TrivialWrapperInliner.inline(view, anyWrapper = anyWrapper)
                3 -> com.mezze.language.truffleir.VariantMatchFolder.fold(view)
                4 -> com.mezze.language.truffleir.RecordScalarizer.scalarize(view)
                5 -> com.mezze.language.truffleir.LetCopyPropagation.propagate(view)
                6 -> com.mezze.language.truffleir.VariantMatchFolder.fold(view).let { if (anyRefold) com.mezze.language.truffleir.LetCopyPropagation.propagate(it) else it }
                7 -> own.mapValues { (h, fn) -> ParamScalarizer.applyTo(fn, planOf(h), plansView) }
                8 -> com.mezze.language.truffleir.ChainLetInliner.inline(view)
                9 -> {
                    val s8 = StageView(emptyMap()) { at(8, it) }
                    own.mapValues { (_, fn) ->
                        var f = fn
                        com.mezze.language.truffleir.FoldToSumRewriter.rewrite(f.body, s8).let { if (it !== f.body) f = f.copy(body = it) }
                        com.mezze.language.truffleir.BytesMapArithRewriter.rewrite(f.body, s8).let { if (it !== f.body) f = f.copy(body = it) }
                        f
                    }
                }
                10 -> ChainCanonicalizer.canonicalize(StageView(own) { at(9, it) }, StageView(emptyMap()) { at(8, it) }, anyHof = anyHof)
                else -> error("stage $stage")
            }
        }

        private fun planOf(h: Hash): ParamScalarizer.Plan? = if (newPlans.containsKey(h)) newPlans[h] else oldPlans[h]

        private val plansView = object : AbstractMap<Hash, ParamScalarizer.Plan>() {
            override val entries: Set<Map.Entry<Hash, ParamScalarizer.Plan>> get() = emptySet()
            override fun get(key: Hash): ParamScalarizer.Plan? = planOf(key)
            override fun containsKey(key: Hash): Boolean = planOf(key) != null
        }

        /** [stage] for every dirty function not yet at it, together (the passes' own parallelism applies). */
        private fun batch(stage: Int) {
            val todo = synchronized(lock) { dirty.filter { !memo[stage].containsKey(it) } }
            if (todo.isEmpty()) return
            val own = LinkedHashMap<Hash, FunctionIR>()
            for (h in todo) at(stage - 1, h)?.let { own[h] = it }
            val out = if (stage >= 9) own.filterKeys { it in user }.let { if (it.isEmpty()) it else run(stage, it) } else run(stage, own)
            synchronized(lock) { for (h in todo) memo[stage][h] = out[h] ?: (if (stage >= 9 && h !in user) null else own[h]) }
        }

        /** Every user function that reaches one of [from] through what lowering left them naming, and [from]. */
        private fun reaching(from: Collection<Hash>, rev: Map<Hash, List<Hash>>): Set<Hash> {
            val out = LinkedHashSet<Hash>(from)
            val q = ArrayDeque(from)
            while (q.isNotEmpty()) for (r in rev[q.removeFirst()].orEmpty()) if (out.add(r)) q.add(r)
            return out
        }

        private lateinit var rev: Map<Hash, List<Hash>>
        private lateinit var changed: Set<Hash>

        /** Rerun the passes over what changed; the reason when the whole program must be passed instead. */
        fun run(): String? {
            changed = deduped.filter { f ->
                val i = old.position[f.hash]
                i == null || !f.digest.contentEquals(old.digests[i])
            }.mapTo(LinkedHashSet()) { it.hash }
            removed = old.position.keys.filterTo(HashSet()) { it !in user }
            // Who names whom, as lowered: a changed function's from its IR, the rest as kept.
            val r = HashMap<Hash, MutableList<Hash>>()
            for (f in deduped) {
                val refs: Collection<Hash> = if (f.hash in changed) refsOf(f.ir) else old.s0refs[old.position.getValue(f.hash)].map { old.hashes[it] }
                for (x in refs) if (x != f.hash && x in user) r.getOrPut(x) { ArrayList() }.add(f.hash)
            }
            rev = r
            dirty = LinkedHashSet(if ("reach" in omit) changed else reaching(changed, rev))

            for (s in 1..6) {
                if (s == 2) anyWrapper = fact(oldWrappers) { f -> at(1, f)?.let { TrivialWrapperInliner.isWrapper(it) } == true } ?: return "wrappers"
                if (s == 6) anyRefold = fact(oldRefolded) { f ->
                    val s5 = at(5, f) ?: return@fact false
                    val v = StageView(mapOf(f to s5)) { at(5, it) }
                    com.mezze.language.truffleir.VariantMatchFolder.fold(v) !== v
                } ?: return "second fold"
                batch(s)
            }
            if ("plans" !in omit) plans()
            anyHof = run {
                for (s in 7..8) batch(s)
                fact(oldHofs) { f -> at(8, f)?.let { ChainCanonicalizer.isHof(it) } == true || (f in user && batch9(f)) }
            } ?: return "HOFs"
            for (s in 7..LAST) batch(s)
            return null
        }

        private fun batch9(f: Hash): Boolean = at(9, f)?.let { ChainCanonicalizer.isHof(it) } == true

        /**
         * A whole-program fact — some function of it is a wrapper, say — as it is
         * now: kept as the functions that made it so, less those that changed, plus
         * those of the changed that do. Null when it is not what it was: every
         * function's pass would then differ, and the build passes them all.
         */
        private fun fact(was: Set<Hash>, holds: (Hash) -> Boolean): Boolean? {
            val before = was.isNotEmpty()
            val now = was.any { it !in dirty && it !in removed } || dirty.any(holds)
            return if (now == before) now else null
        }

        /**
         * Parameter plans: every candidate a dirty or removed function mentions (or
         * mentioned) is planned again; a plan that differs makes every function that
         * mentions it dirty — and with it what reaches them — until nothing moves.
         */
        private fun plans() {
            val view6 = StageView(emptyMap()) { at(6, it) }
            val decided = HashSet<Hash>()
            while (true) {
                val candidates = LinkedHashSet<Hash>()
                fun mentionedBy(h: Hash) {
                    old.position[h]?.let { i -> for (x in old.mentions[i]) candidates.add(old.hashes[x]) }
                }
                for (f in dirty) { candidates.add(f); at(6, f)?.let { candidates.addAll(ParamScalarizer.mentions(it)) }; mentionedBy(f) }
                for (f in removed) mentionedBy(f)
                val grow = LinkedHashSet<Hash>()
                for (g in candidates) {
                    if (g in decided) continue
                    if (g !in dirty && g !in oldShaped) continue
                    val fn = at(6, g) ?: continue
                    decided.add(g)
                    val shape = ParamScalarizer.shape(fn)
                    val wasMentioned = oldShaped[g].orEmpty()
                    val mentioning = if (shape == null) null else LinkedHashSet<Hash>().apply {
                        for (m in wasMentioned) if (m !in dirty && m !in removed) add(m)
                        for (m in dirty) if (at(6, m)?.let { g in ParamScalarizer.mentions(it) } == true) add(m)
                    }.toList()
                    newShaped[g] = mentioning
                    val plan = if (shape == null) null else ParamScalarizer.plan(g, shape, view6, mentioning!!)
                    newPlans[g] = plan
                    if (plan != oldPlans[g]) {
                        grow.add(g); grow.addAll(wasMentioned); grow.addAll(mentioning.orEmpty())
                    }
                }
                val more = reaching(grow.filter { it in user && it !in dirty }, rev).filter { it !in dirty }
                if (more.isEmpty()) return
                dirty.addAll(more)
                for (s in 1..6) batch(s)
            }
        }

        /** [h]'s row for the next index, computed now: [h] is dirty. */
        fun rowOf(h: Hash, f: Facts): Row {
            val fn = user.getValue(h)
            return Row(h, fn.digest, refsOf(fn.ir), refsOf(at(10, h)!!), ParamScalarizer.mentions(at(6, h)!!).filter { it in f.shaped })
        }

        /** The functions the last build kept that this program has no more. */
        fun removedHashes(): Set<Hash> = removed

        private var factsMemo: Facts? = null

        fun facts(): Facts = factsMemo ?: run {
            fun now(was: Set<Hash>, holds: (Hash) -> Boolean): Set<Hash> =
                was.filterTo(HashSet()) { it !in dirty && it !in removed }.also { s -> for (f in dirty) if (holds(f)) s.add(f) }
            val shaped = HashMap<Hash, List<Hash>>()
            for ((h, m) in oldShaped) if (h !in removed && !newShaped.containsKey(h)) shaped[h] = m
            for ((h, m) in newShaped) if (m != null) shaped[h] = m
            val plans = HashMap<Hash, ParamScalarizer.Plan>()
            for ((h, p) in oldPlans) if (h !in removed && !newPlans.containsKey(h)) plans[h] = p
            for ((h, p) in newPlans) if (p != null) plans[h] = p
            Facts(
                now(oldWrappers) { f -> at(1, f)?.let { TrivialWrapperInliner.isWrapper(it) } == true },
                now(oldRefolded) { f ->
                    val s5 = at(5, f) ?: return@now false
                    val v = StageView(mapOf(f to s5)) { at(5, it) }
                    com.mezze.language.truffleir.VariantMatchFolder.fold(v) !== v
                },
                now(oldHofs) { f -> at(8, f)?.let { ChainCanonicalizer.isHof(it) } == true || batch9(f) },
                shaped, plans,
            ).also { factsMemo = it }
        }

        // ── the closure ──────────────────────────────────────────────────────

        var closureBail: String? = null
        var packedClosure: Closure? = null
        var closureHofsNow: Set<Hash> = emptySet()

        fun pack(
            ix: Index,
            old: OldPack,
            ownRecords: List<Array<String>>,
            stdlibPerformers: (seed: Set<Hash>) -> Pair<List<Array<String>>, List<FunctionIR>>,
            store: MezzeStore,
        ): Packed? {
            val stdlib = com.mezze.language.typechecker.PrecompiledStdlib.preloweredFunctions
            // What the user functions name as final, kept or computed; then the standard library's own graph.
            val seed = LinkedHashSet<Hash>()
            val queue = ArrayDeque<Hash>()
            for (f in deduped) {
                seed.add(f.hash)
                if (f.hash in dirty) FunctionIRReachability.collectHashesFromNode(at(LAST, f.hash)!!.body, queue)
                else for (x in ix.s10refs[ix.position.getValue(f.hash)]) queue.add(ix.hashes[x])
            }
            val graph = com.mezze.language.stdlib.StdlibRuntimeData.dependencyGraph
            val referenced = HashSet<Hash>(seed)
            while (queue.isNotEmpty()) {
                val h = queue.removeFirst()
                if (!referenced.add(h)) continue
                graph[h]?.let { queue.addAll(it) }
            }
            val (records, opFunctions) = stdlibPerformers(referenced)
            val all = HashSet(referenced)
            if (opFunctions.isNotEmpty()) all.addAll(FunctionIRReachability.collectReferencedHashes(opFunctions))
            val closure = HashSet<Hash>(seed)
            for (f in opFunctions) closure.add(f.hash)
            for (h in all) if (h in stdlib) closure.add(h)
            val order = closure.sortedBy { it.hex }

            val oldAt = old.at
            val fresh = order.filter { it in dirty || it !in oldAt }
            val comptime = com.mezze.language.comptime.ComptimeIr()
            fun s10(h: Hash): FunctionIR? = if (h !in closure) null else if (h in user) at(LAST, h) else stdlib[h]
            for (h in fresh) if (s10(h)?.let { comptime.hasSite(it.body) } == true) { closureBail = "comptime"; return null }
            val oldClosureHofs = ix.closureHofs.mapTo(HashSet()) { ix.hashes[it] }
            val hofsNow = oldClosureHofs.filterTo(HashSet()) { it in closure && it !in fresh }
            for (h in fresh) if (s10(h)?.let { ChainCanonicalizer.isHof(it) } == true) hofsNow.add(h)
            if (hofsNow.isNotEmpty() != oldClosureHofs.isNotEmpty()) { closureBail = "closure HOFs"; return null }
            closureHofsNow = hofsNow
            val own = LinkedHashMap<Hash, FunctionIR>()
            for (h in fresh) own[h] = s10(h)!!
            val canon = ChainCanonicalizer.canonicalize(StageView(own) { s10(it) }, anyHof = hofsNow.isNotEmpty())
            val encoded = own.keys.toList().parallelStream().map { h -> h to com.mezze.language.store.StoreSerialization.serializeFunctionIRElement(canon[h] ?: own.getValue(h)) }
                .toList().toMap()
            val sizes = IntArray(order.size) { k -> encoded[order[k]]?.size ?: old.sizes[oldAt.getValue(order[k])] }
            // Each element is its fresh encoding, or the store's bytes, read only for a run something asks for.
            val digests = arrayOfNulls<ByteArray>(order.size)
            fun digestAt(k: Int): ByteArray = digests[k] ?: (encoded[order[k]]?.let { digestOf(it) } ?: old.digests[oldAt.getValue(order[k])]).also { digests[k] = it }
            val prefetched = old.bytes
            fun emit(from: Int, to: Int, each: (ByteArray) -> Unit) {
                var k = from
                while (k < to) {
                    encoded[order[k]]?.let { each(it); k++; continue }
                    if (prefetched != null) { each(prefetched[oldAt.getValue(order[k])]); k++; continue }
                    // A run of elements the store holds: read together, a query's worth at a time, so no
                    // more than that is held between the store and the jar.
                    val run = ArrayList<ByteArray>(RUN)
                    while (k < to && order[k] !in encoded && run.size < RUN) { run.add(old.digests[oldAt.getValue(order[k])]); k++ }
                    readElements(store, run, each)
                }
            }
            packedClosure = Closure(order, sizes, { k -> encoded[order[k]] ?: joined(k, k + 1, { sizes[it] }, ::emit) }) { k -> if (order[k] in encoded) null else old.digests[oldAt.getValue(order[k])] }
            return Packed(order.size, ownRecords + records, order, sizes, ::digestAt, ::emit)
        }
    }
}
