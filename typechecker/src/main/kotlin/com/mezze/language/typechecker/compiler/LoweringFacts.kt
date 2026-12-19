@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package com.mezze.language.typechecker.compiler

import com.mezze.language.ast.CompactBinary
import com.mezze.language.ast.MezzeType
import com.mezze.language.ast.TypeSharing
import com.mezze.language.parsedast.Loc
import com.mezze.language.store.MezzeStore
import com.mezze.language.typechecker.mono.Monomorphizer
import com.mezze.language.typedast.AbilityImplRef
import com.mezze.language.typedast.Hash
import com.mezze.language.typedast.TypedAbilityImpl
import com.mezze.language.typedast.TypedCall
import com.mezze.language.typedast.TypedExpr
import com.mezze.language.typedast.TypedLambda
import com.mezze.language.typedast.TypedLetDecl
import com.mezze.language.typedast.TypedModule
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import java.security.MessageDigest

/**
 * What lowering's whole-program passes work out of each imported project module,
 * kept in the project store a module at a time, so an edit build asks the passes
 * only about the modules the edit reached.
 *
 * Two passes read every module's bodies on every build: mono's SEED walk (the
 * generic calls each concrete declaration makes, at the types it makes them) and
 * the dictionary PRESCAN (which functions call an ability operation on a type
 * variable, and which calls hand a dictionary-needing callee types it cannot
 * resolve). Both answers are a function of the module's own declarations and of
 * the program's types and impls, so they are kept under a key naming exactly that:
 *
 *  - `decls`: the module, and the identity of each of its declarations and impls.
 *    An identity covers the declaration's source and, by identity, everything it
 *    names — a callee's scheme, an impl it calls;
 *  - `file`: the source of its own file. Positions are in the facts (a seed is
 *    found again by its call's location; closures carry theirs) and not in an
 *    identity;
 *  - `sites`: the per-call-site tables read for sites in its file (instantiated
 *    arrows, decoder choice);
 *  - `world`: every type, ability, impl, effect and performer of the program, the
 *    constrained values, the dependency packages and the lowering flags: impl
 *    choice, record shapes and dictionary resolution read these across modules.
 *
 * The fixpoint that spreads dictionary requirements through calls still runs
 * every build, over the kept call sites instead of the bodies. A call site keeps
 * the types it hands its callee only when the callee needs a dictionary; one
 * whose callee comes to need one with the key unchanged is worked out again from
 * the module's body.
 *
 * Checked, not trusted: with store verification on, every fact read back is
 * worked out again and compared.
 */
internal object LoweringFacts {
    private const val SCHEME = "lowering-facts-1"

    /** Parts of the key left out (`decls`, `file`, `sites`, `world`), for a test to show each one matters. Never set outside tests. */
    private val omit: Set<String> = System.getProperty("mezze.facts.omit")?.split(',')?.map { it.trim() }?.toSet().orEmpty()

    /** Whether facts read back are checked against working them out again. */
    val verifying: Boolean get() = com.mezze.language.store.StoreVerification.enabled && omit.isEmpty()

    /** A generic call a concrete declaration makes: where, and the request mono gets for it. */
    @Serializable
    class Seed(
        val loc: Loc,
        val generic: Hash,
        val typeArgs: List<MezzeType>,
        val impls: List<AbilityImplRef>,
        val closureArgs: Map<String, Hash>,
        val closureBodies: Map<String, TypedExpr>,
    ) {
        fun request() = Monomorphizer.SpecRequest(generic, typeArgs, impls, closureArgs,
            closureBodies.mapValues { it.value as TypedLambda })

        companion object {
            fun of(loc: Loc, r: Monomorphizer.SpecRequest) = Seed(loc, r.genericHash, r.typeArgs, r.abilityImpls, r.closureArgs, r.closureBodies)
        }
    }

    /**
     * A call by hash in a function's body, where the prescan would ask whether the
     * callee's dictionaries resolve from what the call hands it. [types] are those
     * types, worked out from [call] when first asked; kept only for a callee that
     * needs a dictionary.
     */
    @Serializable
    class Site(val callee: Hash, var types: List<MezzeType>? = null) {
        @Transient var call: TypedCall? = null
        /** method → whether it resolves from [types]. */
        @Transient var resolved: HashMap<String, Boolean>? = null
    }

    /** One function's prescan facts: the dict methods its body asks for itself, those its type declares, and its calls by hash. */
    @Serializable
    class Unit(
        val hash: Hash,
        /** A lambda (or impl op): only those propagate through their calls. */
        val propagates: Boolean,
        val direct: Set<String>,
        val declared: Set<String>,
        val sites: List<Site>,
        /** An impl operation's, not a `let`'s. */
        val isOp: Boolean = false,
    )

    /** A module's facts as kept. */
    @Serializable
    class Module(val seeds: List<Seed>, val units: List<Unit>)

    /** A call site's types are needed and only a body could give them. */
    class NeedsBody(val module: String) : RuntimeException(null, null, false, false)

    /** Where a module's facts are kept, and under what key. */
    class Ref(val id: Hash, val key: Hash)

    /** One build's facts: those read back, and those worked out, to keep. */
    class Session internal constructor(
        private val store: MezzeStore,
        private val refs: Map<String, Ref>,
    ) {
        /**
         * Every module's kept facts, read in one query and decoded on every core as the
         * session opens — beside what the build does before it asks for the first.
         */
        private val prefetched: java.util.concurrent.CompletableFuture<Map<String, Module>> = java.util.concurrent.CompletableFuture.supplyAsync {
            val byId = HashMap<Hash, String>(refs.size * 2)
            for ((path, r) in refs) byId[r.id] = path
            val rows = com.mezze.language.typechecker.PhaseTiming.phase(null, "facts-read") { store.getLoweredUnits(refs.values.associate { it.id to it.key }) }
            com.mezze.language.typechecker.PhaseTiming.phase(null, "facts-decode") {
                rows.entries.toList().parallelStream()
                    .map { (id, bytes) -> read(bytes, Module.serializer())?.let { byId.getValue(id) to it } }
                    .filter { it != null }.map { it!! }
                    .toList().toMap(java.util.concurrent.ConcurrentHashMap())
            }
        }
        private val cached = HashMap<String, Module>()
        private val seeds = HashMap<String, List<Seed>>()
        private val units = HashMap<String, List<Unit>>()
        private val fresh = HashSet<String>()
        var hits = 0; private set
        var misses = 0; private set

        private fun cached(m: TypedModule): Module? {
            val ref = refs[m.path] ?: return null
            if (refs[m.path] == null) return null
            cached[m.path]?.let { return it }
            val module = prefetched.join()[m.path] ?: return null
            cached[m.path] = module
            return module
        }

        /** Whether [m]'s facts are kept by this session at all. */
        fun covers(m: TypedModule) = m.path in refs

        /** [m]'s seeds: as kept, or [compute]d (and kept). */
        fun seeds(m: TypedModule, compute: () -> List<Seed>): List<Seed> {
            if (m.path !in refs) return compute()
            val kept = cached(m)
            if (kept != null) {
                hits++
                if (verifying) same("seeds", m.path, kept.seeds, compute(), kotlinx.serialization.builtins.ListSerializer(Seed.serializer()))
                seeds[m.path] = kept.seeds
                return kept.seeds
            }
            misses++
            return compute().also { seeds[m.path] = it; fresh.add(m.path) }
        }

        /** [m]'s prescan units: as kept, or [compute]d. */
        fun units(m: TypedModule, compute: () -> List<Unit>): List<Unit> {
            if (m.path !in refs) return compute()
            val kept = if (m.path in fresh) null else cached(m)
            if (kept != null) { units[m.path] = kept.units; return kept.units }
            return compute().also { units[m.path] = it; fresh.add(m.path) }
        }

        /** [m]'s units worked out again from its body: a call needed types they did not keep. */
        fun refresh(m: TypedModule, compute: () -> List<Unit>): List<Unit> =
            compute().also { units[m.path] = it; fresh.add(m.path) }

        /** Kept units, checked against [compute] when verifying, after the fixpoint settled [needs]. */
        fun verifyUnits(m: TypedModule, needs: (Hash) -> Boolean, typesOf: (Site) -> List<MezzeType>, compute: () -> List<Unit>) {
            if (!verifying || m.path in fresh) return
            val kept = units[m.path] ?: return
            val again = compute()
            settle(again, needs, typesOf)
            same("prescan", m.path, kept, again, kotlinx.serialization.builtins.ListSerializer(Unit.serializer()))
        }

        /** Keep what this build worked out; [settle] has given each kept site the types its callee needs. */
        fun keep() {
            val rows = fresh.mapNotNull { path ->
                val s = seeds[path] ?: return@mapNotNull null
                val u = units[path] ?: return@mapNotNull null
                refs.getValue(path) to write(Module.serializer(), Module(s, u))
            }
            if (rows.isEmpty()) return
            pending.add(com.mezze.language.typechecker.StorePuts.submit {
                store.transaction { for ((ref, bytes) in rows) store.putLoweredUnit(ref.id, ref.key, bytes) }
                store
            })
        }

        /** The modules whose units were worked out in this build: what [keep] writes, once [settle]d. */
        val freshUnits: List<List<Unit>> get() = fresh.mapNotNull { units[it] }
    }

    /** Give each site whose callee [needs] a dictionary its types, and drop the rest's: what a kept unit holds. */
    fun settle(units: List<Unit>, needs: (Hash) -> Boolean, typesOf: (Site) -> List<MezzeType>) {
        for (u in units) for (s in u.sites) s.types = if (needs(s.callee)) typesOf(s) else null
    }

    private fun <T> same(what: String, module: String, kept: T, again: T, ser: KSerializer<T>) {
        if (!write(ser, kept).contentEquals(write(ser, again))) {
            throw IllegalStateException("lowering facts ($what) of $module read back from the store differ from working them out again: a key missed an input")
        }
    }

    private val pending = java.util.concurrent.ConcurrentLinkedQueue<java.util.concurrent.Future<*>>()

    /** Wait until every fact kept so far is in the store. */
    fun flush() {
        while (true) (pending.poll() ?: return).get()
    }

    /** The inputs every module's facts read beyond its own declarations. */
    class World(
        val entry: TypedModule,
        val allModules: List<TypedModule>,
        val abilityImpls: List<TypedAbilityImpl>,
        val constrainedValues: Collection<Hash>,
        val depDeclHashes: Collection<Hash>,
        val env: (String) -> String? = LoweringFlags::read,
    )

    /**
     * The session for one build: a key for each module in [imported] whose facts can be
     * kept — one the resolver knows the source of ([moduleOf]) — null without a store.
     */
    fun open(
        store: MezzeStore?,
        world: World,
        imported: List<TypedModule>,
        moduleOf: (String) -> Hash?,
        siteTables: List<Map<Loc, *>>,
        skip: (TypedModule) -> Boolean,
    ): Session? {
        if (store == null) return null
        val w = if ("world" in omit) EMPTY else digest {
            str(SCHEME)
            for (f in LoweringFlags.NAMES) str(f + "=" + (world.env(f) ?: ""))
            str(world.entry.path)
            for (impl in world.abilityImpls) str("impl " + impl.hash.hex)
            for (m in world.allModules) {
                for (d in m.decls) if (d !is TypedLetDecl) str("decl " + d.hash.hex)
                for (a in m.abilityDecls) str("ability " + a.hash.hex)
                for (e in m.effectDecls) str("effect " + e.hash.hex)
                for (pd in m.performerDecls) str("performer " + pd.hash.hex)
            }
            for (h in world.constrainedValues.map { it.hex }.sorted()) str("constrained $h")
            for (h in world.depDeclHashes.map { it.hex }.sorted()) str("dep $h")
        }
        val sites = siteDigests(siteTables)
        val refs = HashMap<String, Ref>()
        for (m in imported) {
            if (skip(m)) continue
            val src = moduleOf(m.path) ?: continue
            val files = m.decls.mapTo(sortedSetOf()) { it.loc.file }.apply { m.abilityImpls.forEach { add(it.loc.file) } }
            val key = digest {
                str(SCHEME); bytes(w); str(m.path)
                if ("decls" !in omit) {
                    for (d in m.decls) if (d is TypedLetDecl) str("let " + d.hash.hex)
                    for (impl in m.abilityImpls) str("impl " + impl.hash.hex)
                }
                if ("file" !in omit) str("source " + src.hex)
                if ("sites" !in omit) for (f in files) bytes(sites[f] ?: EMPTY)
            }
            refs[m.path] = Ref(Hash(hex(digest { str("facts"); str(m.path) })), Hash(hex(key)))
        }
        return Session(store, refs)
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

    private inline fun digest(body: Digest.() -> kotlin.Unit): ByteArray =
        Digest(MessageDigest.getInstance("SHA-256")).apply(body).md.digest()

    private val DIGITS = "0123456789abcdef".toCharArray()

    private fun hex(b: ByteArray): String {
        val out = CharArray(b.size * 2)
        for (i in b.indices) {
            val v = b[i].toInt() and 0xff
            out[2 * i] = DIGITS[v ushr 4]
            out[2 * i + 1] = DIGITS[v and 0x0f]
        }
        return String(out)
    }

    private fun <T> read(bytes: ByteArray, serializer: KSerializer<T>): T? = try {
        TypeSharing.read { CompactBinary.decode(serializer, bytes) }
    } catch (e: Exception) {
        // A schema this build cannot read: worked out again instead.
        null
    }

    private fun <T> write(serializer: KSerializer<T>, value: T): ByteArray =
        TypeSharing.write { CompactBinary.encode(serializer, value) }
}
