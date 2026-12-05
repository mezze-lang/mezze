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
    private const val SCHEME = "lowered-units-2"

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

    /** Where a unit is kept ([id]) and the key it must have been kept under. */
    data class Ref(val id: Hash, val key: Hash)

    /**
     * A unit: its function first, then what lowering it extracted, each with the
     * digest of its encoding; the lambdas it made visible to later units; and the
     * other functions' IR its lowering looked at, by hash, each with the digest of
     * what it saw ([ABSENT] for nothing, [PRE] for the fixed standard library's).
     */
    class Kept(val fns: List<FunctionIR>, val digests: List<ByteArray>, val published: List<Hash>, val lookups: List<Pair<Hash, ByteArray>>)

    private val ABSENT = ByteArray(0)
    private val PRE = byteArrayOf(1)

    private fun sha(b: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(b)

    private fun encode(published: List<Hash>, lookups: List<Pair<Hash, ByteArray>>, digests: List<ByteArray>, elements: List<ByteArray>): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val data = java.io.DataOutputStream(out)
        data.writeInt(published.size)
        for (h in published) data.writeUTF(h.hex)
        data.writeInt(lookups.size)
        for ((h, d) in lookups) { data.writeUTF(h.hex); data.writeByte(d.size); data.write(d) }
        data.writeInt(digests.size)
        for (d in digests) { data.writeByte(d.size); data.write(d) }
        data.write(StoreSerialization.joinFunctionIRList(elements))
        return out.toByteArray()
    }

    private fun decode(bytes: ByteArray): Kept {
        val input = java.io.DataInputStream(java.io.ByteArrayInputStream(bytes))
        fun digest() = ByteArray(input.readUnsignedByte()).also { input.readFully(it) }
        val published = List(input.readInt()) { Hash(input.readUTF()) }
        val lookups = List(input.readInt()) { Hash(input.readUTF()) to digest() }
        val digests = List(input.readInt()) { digest() }
        return Kept(StoreSerialization.deserializeFunctionIRList(input.readAllBytes()), digests, published, lookups)
    }

    /** What one unit's lowering produced, before it is encoded: the IR it looked at, as it was. */
    private class Lowered(val fns: List<FunctionIR>, val published: List<Hash>, val lookups: List<Pair<Hash, FunctionIR?>>)

    /** One build's units: those read back, and those it lowered and will keep. */
    class Session internal constructor(
        private val store: MezzeStore,
        val keys: Map<Hash, Ref>,
        private val cached: Map<Hash, Kept>,
        private val prelowered: Map<Hash, FunctionIR>,
    ) {
        /** What this build lowered of the units it has keys for, in the order lowered. */
        private val lowered = LinkedHashMap<Hash, Lowered>()

        /** The digest of a function's encoding, by the function (never by its hash: two can share one). */
        private val digestOf = java.util.IdentityHashMap<FunctionIR, ByteArray>()

        /** What [Kept.lookups] holds for [ir]: what lowering saw. */
        fun fingerprint(ir: FunctionIR?): ByteArray = when {
            ir == null -> ABSENT
            prelowered[ir.hash] === ir -> PRE
            else -> digestOf.getOrPut(ir) { sha(StoreSerialization.serializeFunctionIRElement(ir)) }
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
        fun hit(unit: Hash, current: (Hash) -> FunctionIR?): Kept? {
            val kept = cached[unit] ?: return null
            if ("lookups" !in omit) for ((h, d) in kept.lookups) {
                if (!fingerprint(current(h)).contentEquals(d)) { stale++; return null }
            }
            for (i in kept.fns.indices) digestOf[kept.fns[i]] = kept.digests[i]
            hits++
            return kept
        }

        /** [unit] lowered: [fns] (its function first), the lambdas it [published], and the IR it looked at ([lookups]). */
        fun lowered(unit: Hash, fns: List<FunctionIR>, published: List<Hash>, lookups: List<Pair<Hash, FunctionIR?>>) {
            if (unit !in keys) return
            // Its own functions are not inputs: they are what the unit makes.
            val own = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<FunctionIR, Boolean>()).apply { addAll(fns) }
            lowered[unit] = Lowered(fns, published, lookups.filter { (_, ir) -> ir == null || ir !in own }.distinctBy { it.first })
        }

        /** Keep what this build lowered, encoded on every core and put in the background. */
        fun keep() {
            if (lowered.isEmpty()) return
            val todo = lowered.entries.toList()
            val encoded = com.mezze.language.typechecker.PhaseTiming.phase(null, "units-encode") {
                val elements = todo.parallelStream().map { (_, u) -> u.fns.map { StoreSerialization.serializeFunctionIRElement(it) } }.toList()
                val digests = elements.parallelStream().map { es -> es.map { sha(it) } }.toList()
                for (i in todo.indices) {
                    val fns = todo[i].value.fns
                    for (j in fns.indices) digestOf.putIfAbsent(fns[j], digests[i][j])
                }
                todo.indices.map { i ->
                    val (u, l) = todo[i]
                    u to encode(l.published, l.lookups.map { (h, ir) -> h to fingerprint(ir) }, digests[i], elements[i])
                }
            }
            pending.add(com.mezze.language.typechecker.StorePuts.submit {
                store.transaction { for ((u, bytes) in encoded) keys.getValue(u).let { store.putLoweredUnit(it.id, it.key, bytes) } }
                store
            })
        }
    }

    private val pending = java.util.concurrent.ConcurrentLinkedQueue<java.util.concurrent.Future<*>>()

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
        val unitOf = keys.entries.associate { (u, r) -> r.id to u }
        val bytes = com.mezze.language.typechecker.PhaseTiming.phase(null, "units-read") {
            store.getLoweredUnits(keys.values.associate { it.id to it.key })
        }
        val cached = com.mezze.language.typechecker.PhaseTiming.phase(null, "units-decode") {
            bytes.entries.parallelStream()
                .map { (id, b) -> unitOf.getValue(id) to decode(b) }
                .toList().toMap()
        }
        return Session(store, keys, cached, prelowered)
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
        val env: (String) -> String? = System::getenv,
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
        val keys = HashMap<Hash, Ref>()
        fun put(unit: Hash, kind: String, ownSource: ByteArray, file: String?, name: () -> String) {
            if (unit in keys) return
            com.mezze.language.typechecker.PhaseTiming.acc("put") {
            val id = if ("identity" in omit) Hash(hex(digest { str(kind); str(name()) })) else unit
            keys[unit] = Ref(id, Hash(hex(digest {
                str(SCHEME); bytes(world); str(kind); str(id.hex); bytes(ownSource)
                bytes(file?.takeIf { "sites" !in omit }?.let { siteDigest[it] } ?: EMPTY)
            })))
            }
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
        for (spec in p.specializations) {
            val home = moduleOfDecl[spec.genericHash]
            val c = if (home != null) file(home) ?: continue else EMPTY
            put(spec.specializedHash, "spec", c, spec.specializedBody.loc.file) { spec.genericHash.hex + spec.typeArgs }
        }
        return keys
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
        fun str(s: String) { bytes(s.toByteArray()) }
        fun bytes(b: ByteArray) {
            md.update((b.size ushr 24).toByte()); md.update((b.size ushr 16).toByte())
            md.update((b.size ushr 8).toByte()); md.update(b.size.toByte())
            md.update(b)
        }
    }

    private inline fun digest(body: Digest.() -> Unit): ByteArray =
        Digest(MessageDigest.getInstance("SHA-512")).apply(body).md.digest()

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
