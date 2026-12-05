package com.mezze.language.truffleir

import com.mezze.language.typedast.Hash

/**
 * A program's functions at one stage of the whole-program passes, as a pass sees
 * them when only some are rewritten: iterating it gives [own] — the functions to
 * rewrite — while a lookup also answers every other function of the program, at
 * the same stage, from [other] (which computes it on demand).
 *
 * This is what lets a build re-run the passes over the functions an edit reached
 * and nothing else: each pass rewrites what it iterates and reads the rest by
 * lookup, so a function it only reads is brought to the stage it is read at and
 * no further.
 */
class StageView(
    val own: Map<Hash, FunctionIR>,
    private val other: (Hash) -> FunctionIR?,
) : AbstractMap<Hash, FunctionIR>() {
    override val entries: Set<Map.Entry<Hash, FunctionIR>> get() = own.entries
    override val size: Int get() = own.size
    override fun isEmpty(): Boolean = own.isEmpty()
    override fun get(key: Hash): FunctionIR? = own[key] ?: other(key)
    override fun containsKey(key: Hash): Boolean = own.containsKey(key) || other(key) != null
}
