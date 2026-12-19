package com.mezze.language.typechecker.compiler

import com.mezze.language.parsedast.Loc
import com.mezze.language.store.MezzeStore
import com.mezze.language.store.StoreSerialization
import com.mezze.language.truffleir.FunctionIR
import com.mezze.language.typedast.Hash
import com.mezze.language.typedast.TypedAbilityImpl
import com.mezze.language.typedast.TypedLetDecl
import com.mezze.language.typedast.TypedModule
import java.security.MessageDigest

/**
 * Lowering kept in the project store, a declaration at a time.
 *
 * A UNIT is what lowering one declaration produces before the whole-program passes
 * run: the declaration's function and every lambda and wrapper lowering it
 * extracted. Units of imported project modules, project impl operations and mono
 * specializations are kept ([MezzeStore.putLoweredUnit]) under a KEY naming
 * everything their lowering reads, and a build that computes the same key reads the
 * unit back instead of lowering it again. The entry module is always lowered: it is
 * lowered under its own solver's substitution, which nothing outside it sees.
 *
 * WHAT THE KEY COVERS, and why each part is there:
 *  - the unit's own hash — its declaration's identity, which already covers its
 *    source and, by identity, every declaration it names (`DeclIdentity` hashes a
 *    reference by its target's identity, operators and `.member` by their
 *    providers);
 *  - the source of its OWN file: positions are in the IR and not in an identity,
 *    and a `let` is typed by later declarations of its module;
 *  - the per-call-site tables lowering reads for sites in its file (mono's
 *    rewrites and strips, decoder choice, instantiated arrows): the decoder table
 *    in particular is filled from the ENTRY module's derived decoders;
 *  - [world]: every type, ability, impl, effect and performer of the program, the
 *    specializations mono asked for, the constrained values, the module list, the
 *    dependency packages and the lowering flags. Impl choice, printing, record
 *    shapes and dictionary plans read these by name or across modules, so a change
 *    to any of them lowers everything again.
 *
 * WHAT IS CHECKED ON READ: the IR of other functions its lowering looked at — a
 * callee it inlined (with the callee's positions, from another file), one whose
 * suspension it asked about, a local lambda an earlier unit published. Each is
 * kept with a digest of the IR it saw ([Kept.lookups]) and a unit is reused only
 * when every one of them is the same IR now. That, and not the source of every
 * module it imports, is what a callee's edit reaches: the units that inlined it
 * or asked about it, and no others.
 *
 * The scheme is checked, not trusted: with store verification on (every test JVM),
 * a build that reused a unit lowers the program again from scratch and fails if the
 * two differ ([verify]).
 */
internal object LoweredUnits {
    /** Bumped when what a unit holds, or what its key covers, changes. */
    private const val SCHEME = "lowered-units-6"

    /** The flags lowering reads ([LoweringFlags]). */
    val LOWERING_FLAGS get() = LoweringFlags.NAMES

    /**
     * Parts of the key left out — `identity` (a unit is found by its module and NAME,
     * as a name-keyed cache would find it), `file`, `sites`, `world`, and `lookups`
     * (the IR it looked at, not checked on read) — so a test
     * can show that each part is what keeps a reused unit from being stale. Never set
     * outside tests; with any part left out, nothing verifies.
     */
    private val omit: Set<String> = System.getProperty("mezze.lowering.omit")?.split(',')?.map { it.trim() }?.toSet().orEmpty()

    /** Whether a build that reused units is checked against lowering from scratch. */
    val verifying: Boolean get() = com.mezze.language.store.StoreVerification.enabled && omit.isEmpty()

    /**
     * Where a unit is kept ([id]) and the key it must have been kept under, raw
     * ([keyRaw]): the rows hold both raw, and a build keys thousands of units, so
     * neither is spelled as hex unless a store call asks for a [Hash].
     */
    class Ref(val id: Hash, val keyRaw: ByteArray, val file: String? = null) {
        val key: Hash get() = Hash(hex(keyRaw))
        val idRaw: ByteArray by lazy(LazyThreadSafetyMode.PUBLICATION) { raw(id) }
    }

    /**
     * Units are kept a FILE at a time: one row ([bundleId]) per file their keys name,
     * holding each unit's id, key and header. A build reads a row per file — a
     * hundred point reads, not a scan of ten thousand rows each read as text — and a
     * unit is still reused or not on its own key: a row is a container, never a key.
     */
    private fun bundleId(file: String?): Hash = Hash(hex(digest { str(SCHEME); str("bundle"); str(file ?: "") }))
    private val BUNDLE_KEY: Hash by lazy { Hash(hex(digest { str(SCHEME); str("bundle") })) }

    /** A unit's place in its file's row as read: [bytes] from [from], its header [length] long, and its id and key raw. */
    internal class Entry(val bytes: ByteArray, val from: Int, val length: Int, val id: ByteArray, val key: ByteArray)

    private fun raw(h: Hash): ByteArray { val x = h.hex; return ByteArray(x.length / 2) { i -> ((Character.digit(x[2 * i], 16) shl 4) or Character.digit(x[2 * i + 1], 16)).toByte() } }

    private fun readBundle(bytes: ByteArray): List<Entry> {
        val d = java.io.DataInputStream(java.io.ByteArrayInputStream(bytes))
        val out = ArrayList<Entry>()
        var at = 0
        fun raw(): ByteArray = ByteArray(d.readUnsignedByte()).also { d.readFully(it) }
        val n = d.readInt(); at += 4
        repeat(n) {
            val id = raw(); val key = raw(); val len = d.readInt()
            at += 2 + id.size + key.size + 4
            out.add(Entry(bytes, at, len, id, key))
            d.skipNBytes(len.toLong()); at += len
        }
        return out
    }

    private fun writeBundle(entries: List<Triple<ByteArray, ByteArray, Pair<ByteArray, IntArray>>>): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val d = java.io.DataOutputStream(out)
        d.writeInt(entries.size)
        for ((id, key, h) in entries) {
            d.writeByte(id.size); d.write(id); d.writeByte(key.size); d.write(key)
            d.writeInt(h.second[1]); d.write(h.first, h.second[0], h.second[1])
        }
        return out.toByteArray()
    }

    /**
     * A function of the program being lowered: its IR as lowered now, or as kept in
     * the store — decoded only when something reads it. A build that changed one
     * module reads back thousands of kept functions it never looks inside; holding
     * them as their encodings, not as IR trees, is what keeps the heap (and the
     * serial collector's copying) small.
     */
    class Fn private constructor(
        val hash: Hash,
        @Volatile private var lowered: FunctionIR?,
        private val kept: Kept?,
        private val index: Int,
        /** The fixed standard library's prelowered IR ([PRE] when looked at). */
        val pre: Boolean,
    ) {
        /** The IR, decoded from the store on first use. */
        val ir: FunctionIR get() = lowered ?: synchronized(this) { lowered ?: kept!!.decode(index).also { lowered = it } }

        /** Whether the IR is in the heap now. */
        val materialized: Boolean get() = lowered != null

        @Volatile internal var digest0: ByteArray? = kept?.digests?.get(index)
        @Volatile internal var element0: ByteArray? = null

        /** Its encoding ([StoreSerialization.serializeFunctionIRElement]): the kept bytes, or encoded once. */
        val element: ByteArray get() = element0 ?: (kept?.element(index) ?: StoreSerialization.serializeFunctionIRElement(ir)).also { element0 = it }

        /** SHA-256 of [element]. */
        val digest: ByteArray get() = digest0 ?: sha(element).also { digest0 = it }

        companion object {
            fun of(ir: FunctionIR): Fn = Fn(ir.hash, ir, null, 0, false)
            fun pre(ir: FunctionIR): Fn = Fn(ir.hash, ir, null, 0, true)
            internal fun kept(k: Kept, i: Int): Fn = Fn(k.hashes[i], null, k, i, false)
        }
    }

    /**
     * A unit as kept: its function first, then what lowering it extracted — each by
     * hash, with the digest of its encoding and the encoding itself, undecoded; the
     * lambdas it made visible to later units; and the other functions' IR its
     * lowering looked at, by hash, each with the digest of what it saw ([ABSENT]
     * for nothing, [PRE] for the fixed standard library's).
     */
    class Kept internal constructor(
        val hashes: List<Hash>,
        val digests: List<ByteArray>,
        val published: List<Hash>,
        val lookups: List<Pair<Hash, ByteArray>>,
        /** The functions' encodings, read from the store only when one is decoded. */
        private val body: () -> ByteArray,
        private val starts: IntArray,
    ) {
        private val bytes: ByteArray by lazy { body() }
        fun element(i: Int): ByteArray = bytes.copyOfRange(starts[i], starts[i + 1])
        fun decode(i: Int): FunctionIR = StoreSerialization.deserializeFunctionIRElement(element(i))

        /** Its functions, each decoded on first use. */
        val fns: List<Fn> = List(hashes.size) { Fn.kept(this, it) }
    }

    private val ABSENT = ByteArray(0)
    private val PRE = byteArrayOf(1)

    internal fun sha(b: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(b)

    /** A unit's header (all a build reads of a unit it reuses unchanged) and its body (the encodings). */
    private fun encode(published: List<Hash>, lookups: List<Pair<Hash, ByteArray>>, fns: List<Fn>): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val data = java.io.DataOutputStream(out)
        data.writeInt(published.size)
        for (h in published) HashCodec.write(data, h)
        data.writeInt(lookups.size)
        for ((h, d) in lookups) { HashCodec.write(data, h); data.writeByte(d.size); data.write(d) }
        data.writeInt(fns.size)
        for (f in fns) { HashCodec.write(data, f.hash); data.writeByte(f.digest.size); data.write(f.digest); data.writeInt(f.element.size) }
        return out.toByteArray()
    }

    private fun decode(bytes: ByteArray, from: Int, length: Int, body: (List<ByteArray>) -> ByteArray): Kept {
        val input = java.io.DataInputStream(java.io.ByteArrayInputStream(bytes, from, length))
        fun digest() = ByteArray(input.readUnsignedByte()).also { input.readFully(it) }
        val scratch = ByteArray(254)
        val published = List(input.readInt()) { HashCodec.read(input, scratch) }
        val lookups = List(input.readInt()) { HashCodec.read(input, scratch) to digest() }
        val n = input.readInt()
        val hashes = ArrayList<Hash>(n)
        val digests = ArrayList<ByteArray>(n)
        val sizes = IntArray(n)
        for (i in 0 until n) { hashes.add(HashCodec.read(input, scratch)); digests.add(digest()); sizes[i] = input.readInt() }
        val starts = IntArray(n + 1)
        for (i in 0 until n) starts[i + 1] = starts[i] + sizes[i]
        return Kept(hashes, digests, published, lookups, { body(digests) }, starts)
    }

    /** What one unit's lowering produced, before it is encoded: the IR it looked at, as it was. */
    private class Lowered(val fns: List<Fn>, val published: List<Hash>, val lookups: List<Pair<Hash, Fn?>>)

    /** One build's units: those read back, and those it lowered and will keep. */
    class Session internal constructor(
        private val store: MezzeStore,
        val keys: Map<Hash, Ref>,
        private val cached: Map<Hash, Kept>,
        /** Each file's row as read: the entries of units this build did not lower are written back as they were. */
        private val bundles: Map<String?, Map<java.nio.ByteBuffer, Entry>> = emptyMap(),
    ) {
        /** What this build lowered of the units it has keys for, in the order lowered. */
        private val lowered = LinkedHashMap<Hash, Lowered>()

        /** What [Kept.lookups] holds for [fn]: what lowering saw. */
        fun fingerprint(fn: Fn?): ByteArray = when {
            fn == null -> ABSENT
            fn.pre -> PRE
            else -> fn.digest
        }

        /** Units the store held under their keys. */
        val found: Int get() = cached.size

        /** Units read back and used. */
        var hits = 0
            private set

        /** Units the store held under their keys but whose lowering looked at IR that is different now. */
        var stale = 0
            private set

        /** [unit] as kept, if every function its lowering looked at is, in [current], what it saw then. */
        fun hit(unit: Hash, current: (Hash) -> Fn?, prelowered: (Hash) -> Boolean): Kept? {
            val kept = cached[unit] ?: return null
            // A function lowering looked at in the fixed standard library is asked about, not read: reading one decodes it.
            if ("lookups" !in omit) for ((h, d) in kept.lookups) {
                val now = current(h)?.let { fingerprint(it) } ?: if (prelowered(h)) PRE else ABSENT
                if (!now.contentEquals(d)) { stale++; return null }
            }
            hits++
            return kept
        }

        /** [unit] lowered: [fns] (its function first), the lambdas it [published], and the IR it looked at ([lookups]). */
        fun lowered(unit: Hash, fns: List<Fn>, published: List<Hash>, lookups: List<Pair<Hash, Fn?>>) {
            if (unit !in keys) return
            // Its own functions are not inputs: they are what the unit makes.
            val own = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Fn, Boolean>()).apply { addAll(fns) }
            lowered[unit] = Lowered(fns, published, lookups.filter { (_, fn) -> fn == null || fn !in own }.distinctBy { it.first })
        }

        /** Keep what this build lowered, encoded on every core and put in the background. */
        fun keep() {
            if (lowered.isEmpty()) return
            // Rows read ahead before this write are not the store's any more.
            early = null
            val todo = lowered.entries.toList()
            val encoded = com.mezze.language.typechecker.PhaseTiming.phase(null, "units-encode") {
                // Every function's encoding and digest first, on every core: a lookup's fingerprint is one of them.
                todo.parallelStream().forEach { (_, u) -> for (f in u.fns) f.digest }
                todo.map { (u, l) -> u to encode(l.published, l.lookups.map { (h, fn) -> h to fingerprint(fn) }, l.fns) }
            }
            // Each file a unit was lowered in: its row again, the units lowered now and every other unit it held that this build still keys.
            val byFile = LinkedHashMap<String?, MutableMap<java.nio.ByteBuffer, Triple<ByteArray, ByteArray, Pair<ByteArray, IntArray>>>>()
            for ((u, header) in encoded) { val r = keys.getValue(u); byFile.getOrPut(r.file) { LinkedHashMap() } }
            val wanted = HashMap<java.nio.ByteBuffer, ByteArray>()
            for (r in keys.values) if (r.file in byFile) wanted[java.nio.ByteBuffer.wrap(r.idRaw)] = r.keyRaw
            for ((file, m) in byFile) for (e in bundles[file].orEmpty().values) {
                val id = java.nio.ByteBuffer.wrap(e.id)
                if (wanted[id]?.contentEquals(e.key) == true) m[id] = Triple(e.id, e.key, e.bytes to intArrayOf(e.from, e.length))
            }
            for ((u, header) in encoded) { val r = keys.getValue(u)
                byFile.getValue(r.file)[java.nio.ByteBuffer.wrap(r.idRaw)] = Triple(r.idRaw, r.keyRaw, header to intArrayOf(0, header.size)) }
            val rows = byFile.map { (file, m) -> bundleId(file) to writeBundle(m.values.toList()) }
            pending.add(com.mezze.language.typechecker.StorePuts.submit {
                com.mezze.language.typechecker.PhaseTiming.phase(null, "units-write") { store.transaction {
                    for ((id, row) in rows) store.putLoweredUnit(id, BUNDLE_KEY, row)
                    // Its functions' encodings by digest: one a packed closure names too is kept once.
                    store.putLoweredUnitElementsAll(encoded.map { (u, _) -> keys.getValue(u).let {
                        val fns = lowered.getValue(u).fns
                        com.mezze.language.store.UnitElements(it.id, it.key, fns.map { f -> f.digest }, fns.map { f -> f.element })
                    } })
                } }
                store
            })
        }
    }

    private val pending = java.util.concurrent.ConcurrentLinkedQueue<java.util.concurrent.Future<*>>()

    /** Each of [files]' rows the store holds, read (one query for all) and parsed. */
    private fun readBundles(store: MezzeStore, files: Collection<String?>): Map<String?, Map<java.nio.ByteBuffer, Entry>> {
        if (files.isEmpty()) return emptyMap()
        val m = HashMap<String?, Map<java.nio.ByteBuffer, Entry>>()
        val ids = files.associateBy { bundleId(it) }
        for ((id, b) in store.getLoweredUnits(ids.keys.associateWith { BUNDLE_KEY })) m[ids.getValue(id)] = readBundle(b).associateBy { java.nio.ByteBuffer.wrap(it.id) }
        return m
    }

    /** What [readAhead] read: the files it was asked for, and each one's row the store held. */
    private class Early(val store: MezzeStore, val rows: java.util.concurrent.CompletableFuture<Pair<Set<String?>, Map<String?, Map<java.nio.ByteBuffer, Entry>>>>)

    @Volatile private var early: Early? = null

    /**
     * Read the rows of [files] — the project's sources, by the names their positions give them —
     * now, beside checking, for the build's [open] to take: a build knows its files before it
     * checks anything. A unit is still reused only on its own key; a file [open] needs that is
     * not among these is read then. Nothing writes a row until this build keeps its units.
     */
    fun dropReadAhead() { early = null }

    fun readAhead(store: MezzeStore, files: () -> Collection<String>) {
        val rows = java.util.concurrent.CompletableFuture<Pair<Set<String?>, Map<String?, Map<java.nio.ByteBuffer, Entry>>>>()
        Thread({
            try {
                val set: Set<String?> = files().toHashSet()
                rows.complete(set to com.mezze.language.typechecker.PhaseTiming.phase(null, "units-read-ahead") { readBundles(store, set) })
            } catch (t: Throwable) { rows.completeExceptionally(t) }
        }, "mez-units-ahead").apply { isDaemon = true }.start()
        early = Early(store, rows)
    }

    /** Wait until every unit kept so far is in the store. */
    fun flush() {
        while (true) (pending.poll() ?: return).get()
    }

    /**
     * The session for one build: every unit's key, and the units the store holds
     * under them, decoded. Null without a store.
     */
    fun open(
        store: MezzeStore?,
        keys: Map<Hash, Ref>,
        prelowered: Map<Hash, FunctionIR>,
    ): Session? {
        if (store == null) return null
        val files = keys.values.mapTo(LinkedHashSet()) { it.file }
        val bundles = com.mezze.language.typechecker.PhaseTiming.phase(null, "units-read") {
            // What [readAhead] read already (for this store), and the rows of any other file now.
            val ahead = early?.takeIf { it.store === store }
            early = null
            val read = ahead?.let { a -> com.mezze.language.typechecker.PhaseTiming.phase(null, "units-read-wait") { runCatching { a.rows.join() }.getOrNull() } }
            val m = HashMap<String?, Map<java.nio.ByteBuffer, Entry>>()
            if (read != null) for (f in files) read.second[f]?.let { m[f] = it }
            m.putAll(readBundles(store, if (read == null) files else files.filter { it !in read.first }))
            m
        }
        val cached = com.mezze.language.typechecker.PhaseTiming.phase(null, "units-decode") {
            keys.entries.toList().parallelStream()
                .map { (u, r) ->
                    val e = bundles[r.file]?.get(java.nio.ByteBuffer.wrap(r.idRaw))
                    if (e == null || !e.key.contentEquals(r.keyRaw)) null
                    else u to decode(e.bytes, e.from, e.length) { digests ->
                        // Written with the header, in one transaction.
                        store.getLoweredUnitElements(r.id, r.key, digests) ?: error("lowered unit ${r.id.hex.take(12)}: its body is not in the store")
                    }
                }
                .filter { it != null }.map { it!! }
                .toList().toMap()
        }
        return Session(store, keys, cached, bundles)
    }

    /** What a build's lowering reads beyond each unit's own declaration. */
    class Program(
        /** The imported project modules, in the order lowering compiles them. */
        val imported: List<TypedModule>,
        /**
         * A project module by its file ([TypedModule.path]): its source hash and the
         * files of the project modules it imports; null for one the resolver does
         * not know, which then keeps no units.
         */
        val moduleOf: (String) -> Pair<Hash, Collection<String>>?,
        /** The module being built. */
        val entry: TypedModule,
        val abilityImpls: List<TypedAbilityImpl>,
        val allModules: List<TypedModule>,
        val specializations: List<com.mezze.language.typechecker.mono.Monomorphizer.Specialization>,
        val constrainedValues: Collection<Hash>,
        val siteTables: List<Map<Loc, *>>,
        val depDeclHashes: Collection<Hash>,
        val env: (String) -> String? = LoweringFlags::read,
    )

    /**
     * The key of every unit this build could reuse: the declarations of imported
     * project modules, the operations of their impls, and every specialization.
     */
    fun keys(p: Program, opHash: (Hash, String) -> Hash): Map<Hash, Ref> {
        val world = if ("world" in omit) EMPTY else com.mezze.language.typechecker.PhaseTiming.phase(null, "keys-world") { world(p) }
        val siteDigest = com.mezze.language.typechecker.PhaseTiming.phase(null, "keys-sites") { siteDigests(p.siteTables) }
        val ownFile = HashMap<String, ByteArray?>()
        // The source of [m]'s own file; null for one the resolver cannot account for, which keeps nothing.
        fun file(m: TypedModule): ByteArray? = if ("file" in omit) EMPTY else ownFile.getOrPut(m.path) {
            val (src, _) = p.moduleOf(m.path) ?: return@getOrPut null
            digest { str(m.path + "=" + src.hex) }
        }
        // Each unit's key worked out after, on every core: a digest each, and thousands of units.
        class Todo(val unit: Hash, val kind: String, val ownSource: ByteArray, val file: String?, val name: () -> String)
        val todo = LinkedHashMap<Hash, Todo>()
        fun put(unit: Hash, kind: String, ownSource: ByteArray, file: String?, name: () -> String) {
            todo.putIfAbsent(unit, Todo(unit, kind, ownSource, file, name))
        }
        val moduleOfDecl = HashMap<Hash, TypedModule>()
        for (m in p.imported) {
            val c = file(m) ?: continue
            for (d in m.decls) if (d is TypedLetDecl) {
                moduleOfDecl.putIfAbsent(d.hash, m)
                put(d.hash, "let", c, d.loc.file) { m.path + "::" + d.name }
            }
            for (impl in m.abilityImpls) for ((name, _) in impl.operations) {
                put(opHash(impl.hash, name), "op", c, impl.loc.file) { m.path + "::" + impl.loc + "." + name }
            }
        }
        // A specialization is its generic's body at concrete types: keyed by the
        // generic's module where that is a project module, else (the standard
        // library, fixed for this compiler) by nothing more than the world.
        //
        // A closure a call site handed it is spliced in, positions and all: the source
        // of each closure's file is part of the key too — the generic's module alone
        // does not move when the caller's does.
        val moduleOfFile = HashMap<String, TypedModule>()
        for (m in listOf(p.entry) + p.imported) for (d in m.decls) moduleOfFile.putIfAbsent(d.loc.file, m)
        specs@ for (spec in p.specializations) {
            val home = moduleOfDecl[spec.genericHash]
            var c = if (home != null) file(home) ?: continue else EMPTY
            if (spec.closureBodies.isNotEmpty() && "file" !in omit) {
                val parts = ArrayList<ByteArray>()
                parts.add(c)
                for (f in spec.closureBodies.values.mapTo(sortedSetOf()) { it.loc.file }) {
                    // A closure from a file the program does not account for: nothing to key it by, so not kept.
                    val m = moduleOfFile[f] ?: continue@specs
                    parts.add(file(m) ?: continue@specs)
                }
                c = digest { for (b in parts) bytes(b) }
            }
            put(spec.specializedHash, "spec", c, spec.specializedBody.loc.file) { spec.genericHash.hex + spec.typeArgs }
        }
        return com.mezze.language.typechecker.PhaseTiming.phase(null, "keys-digest") {
            todo.values.toList().parallelStream().map { t ->
                val id = if ("identity" in omit) Hash(hex(digest { str(t.kind); str(t.name()) })) else t.unit
                t.unit to Ref(id, file = t.file, keyRaw = (digest {
                    str(SCHEME); bytes(world); str(t.kind); str(id.hex); bytes(t.ownSource)
                    bytes(t.file?.takeIf { "sites" !in omit }?.let { siteDigest[it] } ?: EMPTY)
                }))
            }.toList().toMap(HashMap())
        }
    }

    private fun world(p: Program): ByteArray = digest {
        str(SCHEME)
        for (f in LOWERING_FLAGS) str(f + "=" + (p.env(f) ?: ""))
        str(p.entry.path)
        // The modules, not their text: file numbering follows this list ([TypedASTCompiler.fileOrder]).
        for (m in p.imported) str("module " + m.path)
        for (impl in p.abilityImpls) str("impl " + impl.hash.hex)
        for (m in p.allModules) {
            for (d in m.decls) if (d !is TypedLetDecl) str("decl " + d.hash.hex)
            for (a in m.abilityDecls) str("ability " + a.hash.hex)
            for (e in m.effectDecls) str("effect " + e.hash.hex)
            for (pd in m.performerDecls) str("performer " + pd.hash.hex)
        }
        for (h in p.specializations.map { it.specializedHash.hex }.sorted()) str("spec $h")
        for (h in p.constrainedValues.map { it.hex }.sorted()) str("constrained $h")
        for (h in p.depDeclHashes.map { it.hex }.sorted()) str("dep $h")
    }

    /** Per file: a digest of every site-table entry located in it. */
    private fun siteDigests(tables: List<Map<Loc, *>>): Map<String, ByteArray> {
        val byFile = HashMap<String, MutableList<String>>()
        tables.forEachIndexed { i, t ->
            for ((loc, v) in t) {
                val value = when (v) {
                    is Hash -> v.hex
                    is Set<*> -> v.map { it.toString() }.sorted().joinToString(",")
                    else -> v.toString()
                }
                byFile.getOrPut(loc.file) { ArrayList() }
                    .add("$i ${loc.startLine}:${loc.startCol}-${loc.endLine}:${loc.endCol} $value")
            }
        }
        return byFile.mapValues { (_, rows) -> digest { for (r in rows.sorted()) str(r) } }
    }

    private val EMPTY = ByteArray(0)

    private class Digest(val md: MessageDigest) {
        /** Scratch for a string's bytes: thousands of keys a build, each a few hashes' text. */
        var scratch = ByteArray(256)
        fun str(s: String) {
            // Latin-1 text (every hash, kind and path this keys by, nearly always) is its UTF-8 bytes; anything else is encoded.
            if (s.any { it.code >= 0x80 }) { bytes(s.toByteArray()); return }
            if (scratch.size < s.length) scratch = ByteArray(s.length * 2)
            for (i in s.indices) scratch[i] = s[i].code.toByte()
            len(s.length); md.update(scratch, 0, s.length)
        }
        fun bytes(b: ByteArray) { len(b.size); md.update(b) }
        private fun len(n: Int) {
            md.update((n ushr 24).toByte()); md.update((n ushr 16).toByte())
            md.update((n ushr 8).toByte()); md.update(n.toByte())
        }
    }

    /** One digest object a thread, reset by each [digest]: keying makes one per unit. */
    private val digests = ThreadLocal.withInitial { Digest(MessageDigest.getInstance("SHA-512")) }

    private inline fun digest(body: Digest.() -> Unit): ByteArray {
        val d = digests.get()
        d.md.reset()
        d.body()
        return d.md.digest()
    }

    private val DIGITS = "0123456789abcdef".toCharArray()

    // Not `"%02x".format`: two digests per unit, and formatting each byte was most of keying a build.
    private fun hex(b: ByteArray): String {
        val out = CharArray(b.size * 2)
        for (i in b.indices) {
            val v = b[i].toInt() and 0xff
            out[2 * i] = DIGITS[v ushr 4]
            out[2 * i + 1] = DIGITS[v and 0x0f]
        }
        return String(out)
    }

    /**
     * With store verification on: [incremental] — lowered reusing units — must be
     * what lowering from scratch ([fromScratch]) gives, function for function and
     * byte for byte. A difference is a key that missed an input.
     */
    fun verify(incremental: List<FunctionIR>, fromScratch: () -> List<FunctionIR>) {
        val scratch = fromScratch()
        fun enc(fns: List<FunctionIR>) = fns.map { it.hash.hex to StoreSerialization.serializeFunctionIRListSequential(listOf(it)) }
        val a = enc(incremental)
        val b = enc(scratch)
        if (a.size == b.size && a.indices.all { a[it].first == b[it].first && a[it].second.contentEquals(b[it].second) }) return
        val differ = a.indices.filter { it >= b.size || a[it].first != b[it].first || !a[it].second.contentEquals(b[it].second) }
            .take(5).map { i -> incremental[i].name + "@" + a[i].first.take(12) }
        throw IllegalStateException(
            "lowering reused a stale unit: the program lowered with kept units differs from it lowered from scratch " +
                "(${a.size} vs ${b.size} functions; first differences: $differ)"
        )
    }
}
