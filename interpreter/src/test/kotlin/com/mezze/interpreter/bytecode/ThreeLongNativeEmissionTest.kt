package com.mezze.interpreter.bytecode

import com.mezze.interpreter.nodes.builtin.dsl.NativeBootstrap
import com.mezze.interpreter.runtime.MezzeLanguage
import com.mezze.language.truffleir.CallNativeIR
import com.mezze.language.truffleir.FunctionIR
import com.mezze.language.truffleir.LongLitIR
import com.mezze.language.truffleir.SlotKind
import com.mezze.language.truffleir.SourceInfo
import com.mezze.language.typedast.Hash
import org.graalvm.polyglot.Context
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A three-`Int` native must be EMITTED as `CallNativeLLLL`, not as the generic
 * boxed `CallNativeScalar` behind a `@TruffleBoundary`.
 *
 * WHY THIS TEST EXISTS. The `(long, long, long) -> long` shape had an interface,
 * a registry, an operation and three registrations (`seeded_random_int`,
 * `int_clamp`, `nat_clamp`) — and was never emitted, because its lookup in
 * `BytecodeCompiler` sat inside the `arity == 2` block. Both paths return the
 * same value, so no value test could see it; the registration tests passed too.
 * Only the emitted instruction tells the two apart, so that is what is pinned.
 */
class ThreeLongNativeEmissionTest {
    private val src = SourceInfo(fileIndex = 0, startLine = 1, startCol = 1, endLine = 1, endCol = 1)

    private fun main(name: String, a: Long, b: Long, c: Long): FunctionIR = FunctionIR(
        hash = Hash("3c".repeat(32)),
        name = "main",
        qualifiedName = "main",
        paramSlots = emptyList(),
        paramNames = emptyList(),
        localSlots = emptyList(),
        localNames = emptyList(),
        captureSlots = emptyList(),
        captureNames = emptyList(),
        body = CallNativeIR(
            name = name,
            arg = LongLitIR(0L, src),
            src = src,
            args = listOf(LongLitIR(a, src), LongLitIR(b, src), LongLitIR(c, src)),
            argKinds = listOf(SlotKind.LONG, SlotKind.LONG, SlotKind.LONG),
        ),
        sourceFile = "test.mz",
        sourceSection = src,
    )

    private fun <T> compiled(fn: FunctionIR, use: (MezzeBytecodeRootNode) -> T): T {
        NativeBootstrap.ensureLoaded()
        val context = Context.newBuilder("mezze").allowExperimentalOptions(true).allowAllAccess(true).build()
        try {
            context.enter()
            try {
                val language: MezzeLanguage? = MezzeLanguage.get(null) as MezzeLanguage?
                return use(BytecodeCompiler(language).compileWithCallees(listOf(fn))[0] as MezzeBytecodeRootNode)
            } finally {
                context.leave()
            }
        } finally {
            context.close()
        }
    }

    private fun assertTyped(name: String) = compiled(main(name, 50L, 0L, 10L)) { root ->
        val dump = root.dump()
        assertTrue("CallNativeLLLL" in dump,
            "$name is not emitted as CallNativeLLLL — the three-long typed shape is dead again:\n$dump")
        assertTrue("CallNativeScalar" !in dump,
            "$name still goes through the generic boxed CallNativeScalar:\n$dump")
    }

    @Test
    fun `int clamp is emitted on the three-long typed op`() = assertTyped("__native_int_clamp")

    @Test
    fun `seeded random int is emitted on the three-long typed op`() = assertTyped("__native_seeded_random_int")

    @Test
    fun `the typed op computes the same value`() {
        assertEquals(10L, compiled(main("__native_int_clamp", 50L, 0L, 10L)) { it.callTarget.call() })
        assertEquals(0L, compiled(main("__native_int_clamp", -5L, 0L, 10L)) { it.callTarget.call() })
        assertEquals(7L, compiled(main("__native_int_clamp", 7L, 0L, 10L)) { it.callTarget.call() })
    }
}
