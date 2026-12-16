package com.mezze.language.ast

import com.mezze.language.ast.hashing.MezzeHashBuilder
import com.mezze.language.typedast.Hash
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * A value of a generic named type prints as the name and its arguments: `Pair 'a 'b`.
 *
 * Its arguments are variables of ONE type and must be named together with the
 * rest of it. A record printed at the top level with the alias map at hand (an
 * LSP hover of a parameter, `param p : Pair 'a 'b`) printed each argument with a
 * naming of its own, so every argument came out `'a`: `Pair 'a 'a`.
 */
class GenericAliasArgsPrintingTest {

    private fun hash(seed: String): Hash = MezzeHashBuilder().also { it.append(seed) }.buildHash()
    private fun v(name: String) = MezzeType.VarType(TypeVar.freshWithName(name))

    private val k = v("k")
    private val vv = v("v")
    private val pairDef = MezzeType.RecordType(linkedMapOf("l" to k, "r" to vv))
    private val aliases = mapOf("Pair" to TypeAliasInfo("Pair", listOf("k", "v"), pairDef))

    /** `Pair x y`, as the checker builds it: the fields instantiated, the arguments kept for printing. */
    private fun pair(x: MezzeType, y: MezzeType) = MezzeType.RecordType(
        linkedMapOf("l" to x, "r" to y),
        identity = TypeIdentity.declared("Pair", hash("Pair")),
        typeArgs = listOf(x, y),
    )

    @Test
    fun `a generic record alias at the top level names its arguments apart`() {
        assertEquals("Pair 'a 'b", prettyPrintTypeWithAliases(pair(v("a"), v("b")), aliases))
    }

    @Test
    fun `a nested generic record alias names every argument once`() {
        val t = pair(pair(v("a"), v("b")), v("c"))
        assertEquals("Pair (Pair 'a 'b) 'c", prettyPrintTypeWithAliases(t, aliases))
    }

    @Test
    fun `the same variable twice is one name`() {
        val a = v("a")
        assertEquals("Pair 'a 'a", prettyPrintTypeWithAliases(pair(a, a), aliases))
    }

    @Test
    fun `arguments read the same inside a function as at the top level`() {
        val p = pair(v("a"), v("b"))
        val f = MezzeType.FunctionType(MezzeType.RecordType(linkedMapOf("p" to p)), p)
        assertEquals("{ p: Pair 'a 'b } -> Pair 'a 'b", prettyPrintTypeWithAliases(f, aliases))
    }

    /** Inside a function the nested argument is parenthesised, as at the top level: `Pair Pair 'a 'b 'c` reads as four arguments. */
    @Test
    fun `a nested generic record alias inside a function is parenthesised`() {
        val a = v("a")
        val q = pair(pair(a, v("b")), v("c"))
        val f = MezzeType.FunctionType(MezzeType.RecordType(linkedMapOf("q" to q)), a)
        assertEquals("{ q: Pair (Pair 'a 'b) 'c } -> 'a", prettyPrintTypeWithAliases(f, aliases))
    }

    /**
     * An argument the fields do not hold (a phantom parameter) is still a variable
     * of the type: it is collected with the rest, so two of them are two names.
     */
    @Test
    fun `phantom arguments of a named record are named apart`() {
        val tag = MezzeType.RecordType(
            linkedMapOf("n" to MezzeType.IntType),
            identity = TypeIdentity.declared("Tag", hash("Tag")),
            typeArgs = listOf(v("x"), v("y")),
        )
        assertEquals("Tag 'a 'b", prettyPrintTypeWithAliases(tag))
        assertEquals(2, collectTypeVarsInOrder(tag).distinct().size)
    }

    /**
     * A substitution rewrites a record's arguments with its fields. It left them
     * behind: renamed fields under the old arguments, which then print as
     * variables of their own (`Pair 'c 'd` for a record whose fields are `'a`/`'b`).
     */
    @Test
    fun `renaming a record's variables renames its arguments with its fields`() {
        val normalized = normalizeTypeVariables(pair(v("x"), v("y"))) as MezzeType.RecordType
        assertEquals(normalized.fields.values.toList(), normalized.typeArgs)
        assertEquals("Pair 'a 'b", prettyPrintTypeWithAliases(normalized, aliases))
        assertEquals("Pair 'a 'b", prettyPrintType(normalized))
    }
}
