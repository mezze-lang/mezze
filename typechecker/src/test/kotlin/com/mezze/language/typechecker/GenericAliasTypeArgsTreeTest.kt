package com.mezze.language.typechecker

import com.mezze.language.ast.MezzeType
import com.mezze.language.ast.TypeVar
import com.mezze.language.parser.MezzeParser
import com.mezze.language.typedast.TypedLambda
import com.mezze.language.typedast.TypedLetDecl
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.nio.file.Paths

/**
 * A value of a generic named type carries its arguments twice: in its parts
 * (a record's fields, a variant's payloads) and in `typeArgs`, which is what a
 * name prints with. The typed tree must hold them as the SAME variables —
 * `Pair 'a 'b` whose fields are `'a`/`'b` but whose arguments are two other
 * variables prints, wherever the arguments are named on their own, as nonsense
 * (`Pair 'a 'a` on a hover of the parameter).
 */
class GenericAliasTypeArgsTreeTest {

    private lateinit var parser: MezzeParser
    private lateinit var typeChecker: TypeChecker

    @BeforeEach
    fun setup() {
        ModuleResolver.clearCache()
        TypeChecker.clearCache()
        parser = MezzeParser()
        typeChecker = TypeChecker()
    }

    private val source = """
        type Pair 'k 'v = { l: 'k, r: 'v }
        type Two 'x 'y = | One { a: 'x }, Other { b: 'y } |
        let first = { p: Pair 'a 'b } -> p.l
        let both = { p: Pair 'a 'b } -> p
        let nested = { q: Pair (Pair 'a 'b) 'c } -> q
        let either = { t: Two 'a 'b } -> t
    """.trimIndent()

    private fun lambdas(): Map<String, TypedLambda> {
        val parsed = parser.parseParsedModule(source, "test.mz")
        val r = typeChecker.typeCheck(parsed, Paths.get("."), enablePrelude = false)
        return r.typedModule!!.decls.filterIsInstance<TypedLetDecl>()
            .mapNotNull { d -> (d.value as? TypedLambda)?.let { d.name to it } }.toMap()
    }

    /** Variables of [t]'s parts, NOT counting any `typeArgs`. */
    private fun partVars(t: MezzeType, out: MutableSet<TypeVar> = mutableSetOf()): Set<TypeVar> {
        when (t) {
            is MezzeType.VarType -> out += t.variable
            is MezzeType.RecordType -> t.fields.values.forEach { partVars(it, out) }
            is MezzeType.VariantType -> t.constructors.values.forEach { it?.let { p -> partVars(p, out) } }
            is MezzeType.FunctionType -> { partVars(t.paramType, out); partVars(t.returnType, out) }
            else -> {}
        }
        return out
    }

    /** Every named type inside [t] whose arguments name a variable its parts do not hold. */
    private fun strayArgs(t: MezzeType, out: MutableList<String> = mutableListOf()): List<String> {
        val args = when (t) {
            is MezzeType.RecordType -> t.typeArgs
            is MezzeType.VariantType -> t.typeArgs
            else -> emptyList()
        }
        val held = partVars(t)
        args.flatMap { partVars(it) }.filter { it !in held }.forEach { out += "$it in ${t::class.simpleName} args" }
        when (t) {
            is MezzeType.RecordType -> { t.fields.values.forEach { strayArgs(it, out) }; t.typeArgs.forEach { strayArgs(it, out) } }
            is MezzeType.VariantType -> { t.constructors.values.forEach { it?.let { p -> strayArgs(p, out) } }; t.typeArgs.forEach { strayArgs(it, out) } }
            is MezzeType.FunctionType -> { strayArgs(t.paramType, out); strayArgs(t.returnType, out) }
            else -> {}
        }
        return out
    }

    @Test
    fun `a parameter of a generic named type holds its arguments as the variables of its parts`() {
        val all = lambdas()
        for (name in listOf("first", "both", "nested", "either")) {
            val lambda = all.getValue(name)
            for (p in lambda.params) {
                assertEquals(emptyList<String>(), strayArgs(p.type), "$name's param ${p.name} : ${p.type}")
            }
            assertEquals(emptyList<String>(), strayArgs(lambda.body.type), "$name's body : ${lambda.body.type}")
        }
    }
}
