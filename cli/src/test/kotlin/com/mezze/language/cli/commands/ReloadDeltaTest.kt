package com.mezze.language.cli.commands

import com.mezze.language.truffleir.FunctionIR
import com.mezze.language.truffleir.LongLitIR
import com.mezze.language.truffleir.SourceInfo
import com.mezze.language.typedast.Hash
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * A `mez dev` reload ships the runtime only what it does not already hold.
 *
 * What the child holds after a reload must be exactly the closure this compile
 * produced — the same thing a fresh start would load. So a function is left out
 * only when the child holds that hash with EQUAL IR: a hash whose IR changed is
 * shipped again, and a hash the closure no longer has is dropped.
 */
class ReloadDeltaTest {

    private val src = SourceInfo(0, 1, 1, 1, 1)

    private fun fn(hashByte: String, value: Long) = FunctionIR(
        hash = Hash(hashByte.repeat(32)),
        name = "f$hashByte", qualifiedName = "f$hashByte",
        paramSlots = emptyList(), paramNames = emptyList(),
        localSlots = emptyList(), localNames = emptyList(),
        captureSlots = emptyList(), captureNames = emptyList(),
        body = LongLitIR(value, src),
        sourceFile = "app.mz", sourceSection = src,
    )

    /** What the child holds of a function: the digest of its encoding. */
    private fun digest(fn: FunctionIR): ByteArray =
        java.security.MessageDigest.getInstance("SHA-256").digest(com.mezze.language.store.StoreSerialization.serializeFunctionIRElement(fn))

    private fun delta(closure: List<FunctionIR>, held: List<FunctionIR>): Pair<List<FunctionIR>, List<String>> =
        WireRunner.closureDelta(closure.map { it.hash }, closure.map { digest(it) }, held.associate { it.hash to digest(it) })
            .let { (changed, drop) -> changed.map { closure[it] } to drop }

    @Test
    fun `an unchanged closure ships nothing`() {
        val held = listOf(fn("aa", 1), fn("bb", 2))
        // Equal, not the same objects: a recompile builds new IR for unchanged code.
        val (ship, drop) = delta(listOf(fn("aa", 1), fn("bb", 2)), held)
        assertEquals(emptyList(), ship)
        assertEquals(emptyList(), drop)
    }

    @Test
    fun `a new hash is shipped and a vanished one dropped`() {
        val (ship, drop) = delta(listOf(fn("aa", 1), fn("cc", 3)), listOf(fn("aa", 1), fn("bb", 2)))
        assertEquals(listOf(fn("cc", 3)), ship)
        assertEquals(listOf("bb".repeat(32)), drop)
    }

    @Test
    fun `a hash the child holds with different IR is shipped again`() {
        // Hash identity is not trusted to mean IR identity: the child must end up
        // with what this compile produced, as a fresh start would.
        val (ship, drop) = delta(listOf(fn("aa", 9)), listOf(fn("aa", 1)))
        assertEquals(listOf(fn("aa", 9)), ship)
        assertEquals(emptyList(), drop)
    }
}
