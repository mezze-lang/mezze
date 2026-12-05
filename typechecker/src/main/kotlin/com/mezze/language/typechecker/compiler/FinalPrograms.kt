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
    private const val SCHEME = "final-program-1"

    /** Set by a build that packs an app: only it keeps and reads final IR. */
    @Volatile
    var wanted: Boolean = false
        get() = field && "all" !in omit

    /** The session of the last lowering in this process, for the build that asked ([wanted]). */
    @Volatile
    var last: Session? = null

    /** Parts left out, so a test can show each is what keeps reused final IR from being stale. */
    private val omit: Set<String> = System.getProperty("mezze.final.omit")?.split(',')?.map { it.trim() }?.toSet().orEmpty()

    private fun sha(s: String): String = hex(java.security.MessageDigest.getInstance("SHA-256").digest(s.toByteArray()))
    private fun hex(b: ByteArray): String = b.joinToString("") { "%02x".format(it) }

    private fun key(): Hash = Hash(sha(SCHEME + "\u0000" + LoweringFlags.NAMES.joinToString("\u0000") { it + "=" + (System.getenv(it) ?: "") }))

    private fun indexId(entry: String) = Hash(sha("final-program-index\u0000$entry"))
    /**
     * The packed closure is kept in [BUCKETS] rows by the first two hex digits of a
     * function's hash — the closure is in hash order, so the buckets in order are the
     * pack — and an edit rewrites only the buckets whose functions changed.
     */
    private const val BUCKETS = 256
    private fun packId(entry: String, bucket: Int) = Hash(sha("final-program-pack\u0000$entry\u0000$bucket"))
    private fun bucketOf(h: Hash): Int = Character.digit(h.hex[0], 16) * 16 + Character.digit(h.hex[1], 16)

    @Volatile private var pendingKeep: Thread? = null

    /** Wait for the last session's [Session.keepLater]: its index must be in the store before another is read. */
    fun awaitKept() { pendingKeep?.join(); pendingKeep = null }

    /** The session for lowering [entry]: the index the last build of it kept, if any. */
    fun open(store: MezzeStore, entry: String): Session {
        awaitKept()
        val bytes = PhaseTiming.phase(null, "final-index-read") { store.getLoweredUnit(indexId(entry), key()) }
        val index = bytes?.let { PhaseTiming.phase(null, "final-index-decode") { runCatching { Index.decode(it) }.getOrNull() } }
        // The pack is large and needed only at packing: read beside lowering.
        val pack = index?.let { ix ->
            java.util.concurrent.CompletableFuture.supplyAsync {
                val out = arrayOfNulls<ByteArray>(BUCKETS)
                for (b in 0 until BUCKETS) {
                    val k = ix.buckets[b]
                    if (k.isEmpty()) continue
                    out[b] = store.getLoweredUnit(packId(entry, b), Hash(k)) ?: return@supplyAsync null
                }
                out
            }
        }
        return Session(store, entry, index, pack).also { last = it }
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
        val closure: IntArray,
        val closureSizes: IntArray,
        /** Each bucket's key (the digest of its bytes); empty for an empty bucket. */
        val buckets: Array<String>,
    ) {
        val position: HashMap<Hash, Int> = HashMap<Hash, Int>(user.size * 2).also { m -> for (i in user.indices) m[hashes[user[i]]] = i }

        fun encode(): ByteArray {
            val out = ByteArrayOutputStream()
            val d = DataOutputStream(out)
            fun ints(a: IntArray) { d.writeInt(a.size); for (x in a) d.writeInt(x) }
            d.writeUTF(SCHEME)
            d.writeInt(hashes.size); for (h in hashes) d.writeUTF(h.hex)
            d.writeInt(user.size)
            for (i in user.indices) {
                d.writeInt(user[i]); d.writeByte(digests[i].size); d.write(digests[i])
                ints(s0refs[i]); ints(s10refs[i]); ints(mentions[i])
            }
            ints(wrappers); ints(refolded); ints(hofs); ints(closureHofs)
            d.writeInt(shaped.size); for ((h, m) in shaped.entries.sortedBy { it.key }) { d.writeInt(h); ints(m) }
            d.writeInt(plans.size)
            for ((h, p) in plans.entries.sortedBy { it.key }) { d.writeInt(h); d.writeUTF(p.paramName); d.writeInt(p.fields.size); for (f in p.fields) d.writeUTF(f) }
            ints(closure); ints(closureSizes)
            for (b in buckets) d.writeUTF(b)
            return out.toByteArray()
        }

        companion object {
            fun decode(bytes: ByteArray): Index {
                val d = DataInputStream(bytes.inputStream())
                fun ints(): IntArray = IntArray(d.readInt()) { d.readInt() }
                check(d.readUTF() == SCHEME)
                val hashes = Array(d.readInt()) { Hash(d.readUTF()) }
                val n = d.readInt()
                val user = IntArray(n); val digests = arrayOfNulls<ByteArray>(n)
                val s0 = arrayOfNulls<IntArray>(n); val s10 = arrayOfNulls<IntArray>(n); val mentions = arrayOfNulls<IntArray>(n)
                for (i in 0 until n) {
                    user[i] = d.readInt(); digests[i] = ByteArray(d.readUnsignedByte()).also { d.readFully(it) }
                    s0[i] = ints(); s10[i] = ints(); mentions[i] = ints()
                }
                val wrappers = ints(); val refolded = ints(); val hofs = ints(); val closureHofs = ints()
                val shaped = HashMap<Int, IntArray>().also { m -> repeat(d.readInt()) { m[d.readInt()] = ints() } }
                val plans = HashMap<Int, ParamScalarizer.Plan>().also { m ->
                    repeat(d.readInt()) {
                        val h = d.readInt(); val p = d.readUTF(); val fields = List(d.readInt()) { d.readUTF() }
                        m[h] = ParamScalarizer.Plan(hashes[h], p, fields)
                    }
                }
                val closure = ints(); val sizes = ints()
                @Suppress("UNCHECKED_CAST")
                return Index(hashes, user, digests as Array<ByteArray>, s0 as Array<IntArray>, s10 as Array<IntArray>, mentions as Array<IntArray>,
                    wrappers, refolded, hofs, closureHofs, shaped, plans, closure, sizes, Array(BUCKETS) { d.readUTF() })
            }
        }
    }

    /** Numbers hashes for a new [Index]. */
    private class Numbering {
        val hashes = ArrayList<Hash>()
        private val of = HashMap<Hash, Int>()
        fun of(h: Hash): Int = of.getOrPut(h) { hashes.add(h); hashes.size - 1 }
        fun all(hs: Collection<Hash>): IntArray = hs.map { of(it) }.sorted().toIntArray()
    }

    /** What a build knows of each user function, to keep in the next [Index]. */
    private class Row(val hash: Hash, val digest: ByteArray, val s0refs: Collection<Hash>, val s10refs: Collection<Hash>, val mentions: Collection<Hash>)

    private fun refsOf(fn: FunctionIR): Set<Hash> {
        val q = ArrayDeque<Hash>()
        FunctionIRReachability.collectHashesFromNode(fn.body, q)
        return LinkedHashSet(q)
    }

    // ── a build's session ───────────────────────────────────────────────────

    /** The closure a build packs: its functions' final IR, by hash, in packing order, and what the runtime registers. */
    /** A run of a packed closure's bytes: [length] bytes of [array] from [from]. */
    class Segment(val array: ByteArray, val from: Int, val length: Int)

    class Packed(
        /**
         * The closure as the CBOR list a runtime loads, between its opening and
         * closing bytes: the slices it is made of, in order, never joined ([writeTo]).
         */
        val segments: List<Segment>,
        val size: Int,
        val performerRecords: List<Array<String>>,
        /** The closure's functions, in the list's order, and each one's element size. */
        val order: List<Hash> = emptyList(),
        val sizes: IntArray = IntArray(0),
    ) {
        /** The list's length in bytes. */
        val byteSize: Long get() = 2L + segments.sumOf { it.length.toLong() }

        /** The list, written to [out] slice by slice. */
        fun writeTo(out: java.io.OutputStream) {
            out.write(0x9F)
            for (s in segments) out.write(s.array, s.from, s.length)
            out.write(0xFF)
        }

        /** The list as one array — for a reader that needs it whole (a check, a delta); packing never does. */
        val bytes: ByteArray by lazy {
            val out = ByteArray(byteSize.toInt())
            out[0] = 0x9F.toByte(); out[out.size - 1] = 0xFF.toByte()
            var at = 1
            for (s in segments) { System.arraycopy(s.array, s.from, out, at, s.length); at += s.length }
            out
        }
    }

    class Session internal constructor(
        private val store: MezzeStore,
        private val entry: String,
        private val index: Index?,
        private val pack: java.util.concurrent.CompletableFuture<Array<ByteArray?>?>?,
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
                    rows = e.rows(); facts = e.facts()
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
            return PhaseTiming.phase(null, "final-pack") { e.pack(ix, old, ownRecords, stdlibPerformers) }
                .also { if (it == null) fullBecause = e.closureBail }
        }

        private var closureRows: Closure? = null
        private var closureHofs: Set<Hash> = emptySet()

        /** The closure a build packed the ordinary way, element by element, for the index it keeps. */
        fun packedFully(closure: List<FunctionIR>, elements: List<ByteArray>, hadComptime: Boolean) {
            if (hadComptime) { closureRows = null; return }
            closureRows = Closure(closure.map { it.hash }, elements.map { it.size }.toIntArray(), { elements[it] }, { null })
            // The classifier the closure's canonicalization built: over the closure before it.
            val stdlib = com.mezze.language.typechecker.PrecompiledStdlib.preloweredFunctions
            val e = engine
            closureHofs = closure.mapNotNull { fn ->
                val before = fullFinal?.get(fn.hash) ?: e?.let { if (fn.hash in it.userHashes) it.at(10, fn.hash) else null } ?: stdlib[fn.hash] ?: fn
                fn.hash.takeIf { ChainCanonicalizer.isHof(before) }
            }.toSet()
        }

        private var keeping: Thread? = null

        /** [keep] on a thread of its own; [awaitKept] waits for it (the next compile, the process's end). */
        fun keepLater() {
            keeping = Thread({ runCatching { keep() }; release() }, "final-keep").apply { isDaemon = false; start() }
            pendingKeep = keeping
        }

        /**
         * Let go of everything this session computed: between builds (a `mez dev`
         * session's reloads) nothing of the program stays in the heap — the next
         * compile reads what it needs from the store.
         */
        fun release() {
            rows = emptyList(); facts = null; fullFinal = null; closureRows = null
            engine?.packedClosure = null
            engine = null; held?.set(null); held = null
            if (last === this) last = null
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
            val e = engine
            val reused = e?.packedClosure
            val c = reused ?: closureRows ?: return null
            val closure = c.order
            val f = facts ?: return null
            val n = Numbering()
            val user = IntArray(rows.size); val digests = ArrayList<ByteArray>(); val s0 = ArrayList<IntArray>(); val s10 = ArrayList<IntArray>(); val m = ArrayList<IntArray>()
            for ((i, r) in rows.withIndex()) {
                user[i] = n.of(r.hash); digests.add(r.digest)
                s0.add(r.s0refs.map { n.of(it) }.toIntArray()); s10.add(r.s10refs.map { n.of(it) }.toIntArray()); m.add(n.all(r.mentions))
            }
            // The pack by bucket; a bucket the last build kept the same is neither assembled nor written again.
            val members = Array(BUCKETS) { ArrayList<Int>() }
            for ((i, h) in closure.withIndex()) members[bucketOf(h)].add(i)
            val buckets = arrayOfNulls<ByteArray>(BUCKETS)
            val keys = Array(BUCKETS) { b ->
                if (members[b].isEmpty()) "" else c.sameAs(b) ?: run {
                    val out = ByteArrayOutputStream(members[b].sumOf { c.sizes[it] })
                    for (i in members[b]) out.write(c.element(i))
                    out.toByteArray().also { buckets[b] = it }.let { hex(LoweredUnits.sha(it)) }
                }
            }
            val closureIdx = closure.map { n.of(it) }.toIntArray()
            val facts = arrayOf(n.all(f.wrappers), n.all(f.refolded), n.all(f.hofs), n.all(if (reused != null) e!!.closureHofsNow else closureHofs))
            val shapedIdx = f.shaped.entries.associate { (h, ms) -> n.of(h) to n.all(ms) }
            val plansIdx = f.plans.entries.associate { (h, p) -> n.of(h) to p }
            val bytes = Index(n.hashes.toTypedArray(), user, digests.toTypedArray(), s0.toTypedArray(), s10.toTypedArray(), m.toTypedArray(),
                facts[0], facts[1], facts[2], facts[3], shapedIdx, plansIdx, closureIdx, c.sizes, keys).encode()
            val was = index?.buckets
            return {
                store.transaction {
                    for (b in 0 until BUCKETS) {
                        val bb = buckets[b] ?: continue
                        if (was != null && was[b] == keys[b]) continue
                        store.putLoweredUnit(packId(entry, b), Hash(keys[b]), bb)
                    }
                    store.putLoweredUnit(indexId(entry), key(), bytes)
                }
            }
        }
    }

    /**
     * A packed closure, for the index: its functions in order, each element's size
     * and bytes, and for a bucket that holds exactly what the last build's did, its
     * kept key (null: assemble and write it).
     */
    private class Closure(val order: List<Hash>, val sizes: IntArray, val element: (Int) -> ByteArray, val sameAs: (Int) -> String?)

    /** The whole-program facts a build keeps ([Index]). */
    private class Facts(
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

        /** Each user function's row for the next index: the kept one unless it was computed now. */
        fun rows(): List<Row> {
            val shaped = facts().shaped.keys
            return deduped.map { f ->
                val i = old.position[f.hash]
                if (f.hash !in dirty && i != null) Row(f.hash, old.digests[i], old.s0refs[i].map { old.hashes[it] }, old.s10refs[i].map { old.hashes[it] },
                    old.mentions[i].map { old.hashes[it] })
                else Row(f.hash, f.digest, refsOf(f.ir), refsOf(at(10, f.hash)!!), ParamScalarizer.mentions(at(6, f.hash)!!).filter { it in shaped })
            }
        }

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
            oldPack: Array<ByteArray?>,
            ownRecords: List<Array<String>>,
            stdlibPerformers: (seed: Set<Hash>) -> Pair<List<Array<String>>, List<FunctionIR>>,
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

            // Where each function of the last closure is in its bucket.
            val oldAt = HashMap<Hash, Int>(ix.closure.size * 2)
            val oldStart = IntArray(ix.closure.size)
            val fill = IntArray(BUCKETS)
            val oldMembers = Array(BUCKETS) { ArrayList<Hash>() }
            for (i in ix.closure.indices) {
                val h = ix.hashes[ix.closure[i]]
                val b = bucketOf(h)
                oldAt[h] = i; oldStart[i] = fill[b]; fill[b] += ix.closureSizes[i]; oldMembers[b].add(h)
            }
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
            val sizes = IntArray(order.size) { k -> encoded[order[k]]?.size ?: ix.closureSizes[oldAt.getValue(order[k])] }
            // The list never joined: each element is a slice of its bucket as read from the store, or
            // its fresh encoding — and neighbours in one bucket are one slice. Written to the jar as is.
            val arrays = arrayOfNulls<ByteArray>(order.size)
            val starts = IntArray(order.size)
            val segments = ArrayList<Segment>()
            for ((k, h) in order.withIndex()) {
                val fresh = encoded[h]
                val (arr, from) = if (fresh != null) fresh to 0 else { val i = oldAt.getValue(h); oldPack[bucketOf(h)]!! to oldStart[i] }
                arrays[k] = arr; starts[k] = from
                val last = segments.lastOrNull()
                if (last != null && last.array === arr && last.from + last.length == from) segments[segments.size - 1] = Segment(arr, last.from, last.length + sizes[k])
                else segments.add(Segment(arr, from, sizes[k]))
            }
            val newMembers = Array(BUCKETS) { ArrayList<Hash>() }
            for (h in order) newMembers[bucketOf(h)].add(h)
            packedClosure = Closure(order, sizes, { k -> arrays[k]!!.copyOfRange(starts[k], starts[k] + sizes[k]) }) { b ->
                ix.buckets[b].takeIf { it.isNotEmpty() && newMembers[b] == oldMembers[b] && newMembers[b].none { it in encoded } }
            }
            return Packed(segments, order.size, ownRecords + records, order, sizes)
        }
    }
}
