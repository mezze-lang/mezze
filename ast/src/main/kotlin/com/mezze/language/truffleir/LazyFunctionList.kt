package com.mezze.language.truffleir

import com.mezze.language.typedast.Hash

/**
 * A program's functions, most of them never brought into the heap: [hashes] and
 * [names] are known, and a function is computed (or read back) only when [get]
 * asks for it. A build that changed one declaration reuses the final IR of the
 * rest from the store; something that walks every function still gets every
 * function, just at the cost of making it.
 */
class LazyFunctionList(
    val hashes: List<Hash>,
    private val names: (Int) -> String,
    private val at: (Int) -> FunctionIR,
) : AbstractList<FunctionIR>() {
    override val size: Int get() = hashes.size
    override fun get(index: Int): FunctionIR = at(index)
    fun nameAt(index: Int): String = names(index)
}

/** Every function's hash, without making the functions of a [LazyFunctionList]. */
fun List<FunctionIR>.functionHashes(): List<Hash> = if (this is LazyFunctionList) hashes else map { it.hash }

/** The first function named [name], making no other function of a [LazyFunctionList]. */
fun List<FunctionIR>.firstNamed(name: String): FunctionIR? =
    if (this is LazyFunctionList) hashes.indices.firstOrNull { nameAt(it) == name }?.let { get(it) } else firstOrNull { it.name == name }
