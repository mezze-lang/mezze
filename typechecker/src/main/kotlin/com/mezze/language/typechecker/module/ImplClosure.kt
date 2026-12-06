package com.mezze.language.typechecker.module

import com.mezze.language.parsedast.ParsedImplAbilityDecl
import com.mezze.language.typechecker.ClosureInfo
import com.mezze.language.typedast.Hash
import java.util.BitSet

/**
 * Every module one view of the sources has walked for impls, each numbered once,
 * with its own impls: what [ImplClosure]s are answered from. One per view (see
 * [com.mezze.language.typechecker.ModuleResolver]); nothing in it is copied per importer.
 */
class ImplUniverse {
    private val ids = HashMap<String, Int>()
    private val infos = ArrayList<ClosureInfo>()
    private val named = ArrayList<Map<String?, List<Hash>>?>()
    /** Each impl's module, by the impl's identity; more than one only if two modules hold one impl. */
    private val owners = HashMap<Hash, IntArray>()
    /** Each module's import closure, once worked out without meeting a cycle. */
    private val closures = HashMap<String, BitSet>()

    @Synchronized fun idOf(path: String, info: ClosureInfo): Int = ids[path] ?: run {
        val id = infos.size
        ids[path] = id; infos.add(info); named.add(null)
        for (key in info.implNames.keys) owners[key] = owners[key]?.let { it + id } ?: intArrayOf(id)
        id
    }

    @Synchronized internal fun info(id: Int): ClosureInfo = infos[id]

    @Synchronized internal fun ownersOf(key: Hash): IntArray? = owners[key]

    /** Module [id]'s own impls of the ability named [name], by identity. */
    @Synchronized internal fun namedIn(id: Int, name: String?): List<Hash> {
        val m = named[id] ?: HashMap<String?, ArrayList<Hash>>().also { out ->
            for ((k, name) in infos[id].implNames) out.getOrPut(name) { ArrayList() }.add(k)
        }.also { named[id] = it }
        return m[name].orEmpty()
    }

    @Synchronized internal fun closureOf(path: String): BitSet? = closures[path]
    @Synchronized internal fun keep(path: String, bits: BitSet) { closures.putIfAbsent(path, bits) }
}

/**
 * The ability impls reachable through a module's imports, transitively — held as
 * the set of modules they live in, never as a map copied at each level. Asked by
 * identity or by ability; walked whole only by a caller that needs every impl.
 *
 * Seeing the whole closure is sound because impls are coherent (the orphan rule
 * admits one impl per ability and type in a program): a wider view can complete a
 * discharge, never change which impl answers it.
 */
class ImplClosure internal constructor(
    private val universe: ImplUniverse,
    private val modules: BitSet,
    /** A closure over another view of the sources, joined to this one: met only where a view changed mid-check. */
    private val rest: ImplClosure? = null,
) {
    /** The impl [key], if a module in this closure holds it. */
    operator fun get(key: Hash): ParsedImplAbilityDecl? {
        val owners = universe.ownersOf(key)
        if (owners != null) for (id in owners) if (modules[id]) return universe.info(id).impls[key]
        return rest?.get(key)
    }

    /** Each impl of the ability named [name] here, in module order, each once. */
    fun named(name: String?): List<Pair<Hash, ParsedImplAbilityDecl>> {
        val out = ArrayList<Pair<Hash, ParsedImplAbilityDecl>>()
        val seen = HashSet<Hash>()
        var id = modules.nextSetBit(0)
        while (id >= 0) {
            val keys = universe.namedIn(id, name)
            if (keys.isNotEmpty()) {
                val impls = universe.info(id).impls
                for (k in keys) if (seen.add(k)) out.add(k to impls.getValue(k))
            }
            id = modules.nextSetBit(id + 1)
        }
        rest?.named(name)?.forEach { if (seen.add(it.first)) out.add(it) }
        return out
    }

    /** Every impl here, in module order, each once. */
    fun all(): Map<Hash, ParsedImplAbilityDecl> {
        val out = LinkedHashMap<Hash, ParsedImplAbilityDecl>()
        var id = modules.nextSetBit(0)
        while (id >= 0) {
            for ((k, d) in universe.info(id).impls) out.putIfAbsent(k, d)
            id = modules.nextSetBit(id + 1)
        }
        rest?.all()?.forEach { (k, d) -> out.putIfAbsent(k, d) }
        return out
    }

    /** This closure and [other]'s together. */
    fun union(other: ImplClosure?): ImplClosure {
        if (other == null || other === this) return this
        if (other.universe !== universe || other.rest != null) return ImplClosure(universe, modules, rest?.union(other) ?: other)
        val bits = modules.clone() as BitSet
        bits.or(other.modules)
        return ImplClosure(universe, bits, rest)
    }

    companion object {
        /** The closure of the modules [bits] names in [universe]; null for none. */
        internal fun of(universe: ImplUniverse, bits: BitSet): ImplClosure? = if (bits.isEmpty) null else ImplClosure(universe, bits)
    }
}
