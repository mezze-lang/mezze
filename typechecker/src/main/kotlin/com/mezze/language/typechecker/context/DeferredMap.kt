package com.mezze.language.typechecker.context

import com.mezze.language.ast.solving.PersistentHashMap

/**
 * One of a context's maps with a module's imports in it, none of them computed
 * until asked for: [source] answers a key as the map with every import merged
 * in would, and [over] is what was added since. Walking the map computes all of
 * it, in the order the merged map would be walked.
 */
internal class DeferredMap<K, V> private constructor(
    private val source: Source<K, V>,
    private val over: PersistentHashMap<K, V>,
) : AbstractMap<K, V>() {

    /** A map with a module's imports merged in, answered a key at a time. */
    abstract class Source<K, V> {
        /** What the merged map holds for [key]. */
        abstract fun resolve(key: K): V?

        /** The merged map, whole. */
        abstract fun all(): PersistentHashMap<K, V>
    }

    constructor(source: Source<K, V>) : this(source, PersistentHashMap.empty())

    val imports: Source<K, V> get() = source

    /** What was bound since the imports, over them. */
    val added: Map<K, V> get() = over

    private val full: PersistentHashMap<K, V> by lazy { source.all().plusAll(over) }

    override fun get(key: K): V? = over[key] ?: source.resolve(key)

    override fun containsKey(key: K): Boolean = get(key) != null

    fun plus(key: K, value: V): DeferredMap<K, V> = DeferredMap(source, over.plus(key, value))

    override val size: Int get() = full.size

    override val entries: Set<Map.Entry<K, V>> get() = full.entries
}
