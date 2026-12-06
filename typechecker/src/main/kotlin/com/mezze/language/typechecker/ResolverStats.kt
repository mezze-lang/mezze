package com.mezze.language.typechecker

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

/**
 * What the resolver did, counted, for PROJECT modules (never the stdlib): tests
 * ask for work NOT done, which a timing cannot say. Never read by the compiler.
 */
object ResolverStats {
    /** The modules parsed (or decoded from a store) from source text, one entry per parse. */
    val parsed = ConcurrentLinkedQueue<String>()
    /** The modules stamped, one entry per stamping. */
    val stamped = ConcurrentLinkedQueue<String>()
    /** Declarations given an identity by stamping. */
    val stampedDecls = AtomicInteger()
    /** Modules put in the cache from a stamp record, neither parsed nor stamped. */
    val recordHits = ConcurrentLinkedQueue<String>()
    /** Restored modules whose ability impls were read from the store: a walk for impls reads their names only. */
    val implsRead = ConcurrentLinkedQueue<String>()
    /** Modules whose tree was then read from the store, because something needed it. */
    val treesRead = ConcurrentLinkedQueue<String>()

    /** The project modules whose kept interface was decoded (a module read back from the store is decoded only when something reads it). */
    val interfacesDecoded = ConcurrentLinkedQueue<String>()

    /** The project modules whose kept check (its interface's trace and summary) was read from the store. */
    val keptRead = ConcurrentLinkedQueue<String>()

    /** How many times the store was asked for the stamp records (one query for all of them). */
    val recordBatches = AtomicInteger()

    /** The project modules type-checked (not read back from a cache), one entry per check. */
    val checked = ConcurrentLinkedQueue<String>()

    /**
     * Project modules whose kept result was taken although their identity changed
     * — by their check trace ([com.mezze.language.typechecker.module.CheckTrace]) —
     * their identities re-pointed. One entry per reuse.
     */
    val reusedByInterface = ConcurrentLinkedQueue<String>()

    /** Project modules whose trees the resolver let go once checked and kept ([ModuleResolver.release]). */
    val released = ConcurrentLinkedQueue<String>()

    fun reset() { parsed.clear(); stamped.clear(); stampedDecls.set(0); recordHits.clear(); implsRead.clear(); treesRead.clear(); checked.clear(); reusedByInterface.clear(); recordBatches.set(0); interfacesDecoded.clear(); released.clear(); keptRead.clear() }
}
