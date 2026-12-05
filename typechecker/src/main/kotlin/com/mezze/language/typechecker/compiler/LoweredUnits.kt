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
 *  - the source of every project module its module imports, transitively, and its
 *    own: lowering inlines a callee's IR with its POSITIONS, and types a `let` by
 *    later declarations of its module — neither is in an identity;
 *  - the per-call-site tables lowering reads for sites in its file (mono's
 *    rewrites and strips, decoder choice, instantiated arrows): the decoder table
 *    in particular is filled from the ENTRY module's derived decoders;
 *  - [world]: every type, ability, impl, effect and performer of the program, the
 *    specializations mono asked for, the constrained values, the module list, the
 *    dependency packages and the lowering flags. Impl choice, printing, record
 *    shapes and dictionary plans read these by name or across modules, so a change
 *    to any of them lowers everything again.
 *
 * The scheme is checked, not trusted: with store verification on (every test JVM),
 * a build that reused a unit lowers the program again from scratch and fails if the
 * two differ ([verify]).
 */
internal object LoweredUnits {
    /** Bumped when what a unit holds, or what its key covers, changes. */
    private const val SCHEME = "lowered-units-1"

    /**
     * The `System.getenv` flags read under lowering that change what it produces —
     * a flag missing here makes a unit lowered under it reusable without it.
     */
    val LOWERING_FLAGS = listOf(
        "MEZZE_CHAIN_CANONICALIZE",
        "MEZZE_DEAD_LET_ELIMINATION",
        "MEZZE_DISABLE_INLINE",
        "MEZZE_DISABLE_SCALAR",
        "MEZZE_INLINE_WRAPPERS",
        "MEZZE_MONO_CLOSURES",
        "MEZZE_MONO_SEED_STDLIB",
        "MEZZE_MONO_STRIP",
    )

    /**
     * Parts of the key left out — `identity` (a unit is found by its module and NAME,
     * as a name-keyed cache would find it), `closure`, `sites`, `world` — so a test
     * can show that each part is what keeps a reused unit from being stale. Never set
     * outside tests; with any part left out, nothing verifies.
     */
    private val omit: Set<String> = System.getProperty("mezze.lowering.omit")?.split(',')?.map { it.trim() }?.toSet().orEmpty()

    /** Whether a build that reused units is checked against lowering from scratch. */
    val verifying: Boolean get() = com.mezze.language.store.StoreVerification.enabled && omit.isEmpty()

    /** Where a unit is kept ([id]) and the key it must have been kept under. */
    data class Ref(val id: Hash, val key: Hash)

    /** A unit: its function first, then what lowering it extracted; and the lambdas it made visible to later units. */
    class Kept(val fns: List<FunctionIR>, val published: List<Hash>)

    private fun encode(u: Kept): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val data = java.io.DataOutputStream(out)
        data.writeInt(u.published.size)
        for (h in u.published) data.writeUTF(h.hex)
        data.write(StoreSerialization.serializeFunctionIRListSequential(u.fns))
        return out.toByteArray()
    }

    private fun decode(bytes: ByteArray): Kept {
        val input = java.io.DataInputStream(java.io.ByteArrayInputStream(bytes))
        val published = List(input.readInt()) { Hash(input.readUTF()) }
        return Kept(StoreSerialization.deserializeFunctionIRList(input.readAllBytes()), published)
    }

    /** One build's units: those read back, and those it lowered and will keep. */
    class Session internal constructor(
        private val store: MezzeStore,
        val keys: Map<Hash, Ref>,
        private val cached: Map<Hash, Kept>,
    ) {
        /** What this build lowered of the units it has keys for, in the order lowered. */
        private val lowered = LinkedHashMap<Hash, Kept>()

        /** Units the store held under their keys. */
        val found: Int get() = cached.size

        /** Units read back and used. */
        var hits = 0
            private set

        fun hit(unit: Hash): Kept? = cached[unit]?.also { hits++ }

        fun lowered(unit: Hash, fns: List<FunctionIR>, published: List<Hash>) {
            if (unit in keys) lowered[unit] = Kept(fns, published)
        }

        /** Keep what this build lowered, encoded on every core and put in the background. */
        fun keep() {
            if (lowered.isEmpty()) return
            val todo = lowered.entries.toList()
            val encoded = com.mezze.language.typechecker.PhaseTiming.phase(null, "units-encode") {
                todo.parallelStream().map { (u, unit) -> u to encode(unit) }.toList()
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
        return Session(store, keys, cached)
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
        val closureOf = HashMap<String, ByteArray?>()
        fun closure(m: TypedModule): ByteArray? = if ("closure" in omit) EMPTY else closureOf.getOrPut(m.path) {
            // Every project module reachable from [m] by imports, with its source;
            // one the resolver cannot account for keeps nothing.
            val seen = HashMap<String, Hash>()
            val queue = ArrayDeque(listOf(m.path))
            while (queue.isNotEmpty()) {
                val file = queue.removeFirst()
                if (file in seen) continue
                val (src, imports) = p.moduleOf(file) ?: return@getOrPut null
                seen[file] = src
                queue.addAll(imports)
            }
            digest { for ((file, src) in seen.entries.sortedBy { it.key }) str(file + "=" + src.hex) }
        }
        fun fileOf(m: TypedModule): String? =
            m.decls.firstOrNull()?.let { (it as? TypedLetDecl)?.loc?.file }
                ?: m.abilityImpls.firstOrNull()?.loc?.file

        val keys = HashMap<Hash, Ref>()
        fun put(unit: Hash, kind: String, moduleClosure: ByteArray, file: String?, name: () -> String) {
            if (unit in keys) return
            com.mezze.language.typechecker.PhaseTiming.acc("put") {
            val id = if ("identity" in omit) Hash(hex(digest { str(kind); str(name()) })) else unit
            keys[unit] = Ref(id, Hash(hex(digest {
                str(SCHEME); bytes(world); str(kind); str(id.hex); bytes(moduleClosure)
                bytes(file?.takeIf { "sites" !in omit }?.let { siteDigest[it] } ?: EMPTY)
            })))
            }
        }
        val moduleOfDecl = HashMap<Hash, TypedModule>()
        for (m in p.imported) {
            val c = com.mezze.language.typechecker.PhaseTiming.phase(null, "keys-closure") { closure(m) } ?: continue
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
            val c = if (home != null) closure(home) ?: continue else EMPTY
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
