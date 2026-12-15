package com.mezze.language.typechecker.core

import com.mezze.language.ast.MezzeType
import com.mezze.language.ast.TypeVar
import com.mezze.language.ast.collectTypeVariables
import com.mezze.language.ast.prettyPrintType
import com.mezze.language.parser.MezzeParser
import com.mezze.language.typechecker.ModuleResolver
import com.mezze.language.typechecker.TypeChecker
import com.mezze.language.typedast.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.nio.file.Paths
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Every node of a typed pattern carries the type it was matched at, solved, as an expression does: `Some { val }`
 * over `Some { val = 3 }` is `Option Int`, its payload `{ val: Int }`, `val` an `Int`. The tree used to give each
 * node a fresh variable of its own (`Some 'a : 'a` on hover), while the case's bindings and the match's
 * scrutinee type had the real types beside it.
 */
class PatternTypesTest {
    @BeforeEach
    fun setup() {
        ModuleResolver.clearCache()
        TypeChecker.clearCache()
    }

    private fun typed(code: String): TypedModule =
        TypeChecker().typeCheck(MezzeParser().parseParsedModule(code.trimIndent(), "test.mz"), Paths.get(".")).typedModule!!

    private fun decl(m: TypedModule, name: String): TypedLetDecl = m.decls.filterIsInstance<TypedLetDecl>().first { it.name == name }

    /** Each match and each case under [root], in source order. */
    private fun matches(root: Any?, out: MutableList<TypedMatch> = ArrayList()): List<TypedMatch> {
        when (root) {
            is TypedMatch -> { out += root; matches(root.scrutinee, out); for (c in root.cases) matches(c, out) }
            is TypedCase -> { root.guard?.let { matches(it, out) }; matches(root.body, out); for (g in root.ifLetBindings) matches(g.expr, out) }
            is Iterable<*> -> for (x in root) matches(x, out)
            is TypedExpr, is TypedStatement, is TypedRecordEntry, is TypedSeqElement, is TypedStringPart ->
                for (g in root.javaClass.methods) {
                    if (!g.name.startsWith("get") || g.parameterCount != 0 || g.name == "getType" || g.name == "getLoc") continue
                    val child = runCatching { g.invoke(root) }.getOrNull()
                    if (child is TypedExpr || child is Iterable<*> || child is TypedStatement || child is TypedRecordEntry ||
                        child is TypedSeqElement || child is TypedStringPart) matches(child, out)
                }
        }
        return out
    }

    /** Every pattern node under [p], [p] included. */
    private fun nodes(p: TypedPattern): List<TypedPattern> = listOf(p) + when (p) {
        is TypedVariantPattern -> p.payload?.let(::nodes).orEmpty()
        is TypedRecordPattern -> p.fields.flatMap { f -> f.pattern?.let(::nodes).orEmpty() }
        is TypedSeqPattern -> p.elements.flatMap(::nodes)
        else -> emptyList()
    }

    /** A pattern node as `kind: type`, nested nodes after it. */
    private fun shown(p: TypedPattern): String = nodes(p).joinToString(" / ") { n ->
        val kind = when (n) {
            is TypedVariantPattern -> n.tag
            is TypedRecordPattern -> "{${n.fields.joinToString(",") { it.name }}}"
            is TypedVarPattern -> n.name
            is TypedSeqPattern -> "[${n.elements.size}${n.rest?.let { ",...$it" } ?: ""}]"
            is TypedWildcardPattern -> "_"
            is TypedLiteralPattern -> "lit"
            is TypedStringInterpPattern -> "str"
        }
        "$kind: ${prettyPrintType(n.type)}"
    }

    private fun casePatterns(m: TypedModule, name: String): List<String> =
        matches(decl(m, name).value).flatMap { it.cases }.flatMap { c -> c.patterns.map(::shown) + c.ifLetBindings.map { shown(it.pattern) } }

    @Test
    fun `a constructor pattern, its payload and its binder are at their solved types`() {
        val m = typed(
            """
            let main = {} -> match Some { val = 3 } is
              Some { val } -> val
              None -> 0
            """,
        )
        assertEquals(listOf("Some: Option Int / {val}: { val: Int }", "None: Option Int"), casePatterns(m, "main"))
    }

    @Test
    fun `a record pattern and a nested pattern in one of its fields`() {
        val m = typed(
            """
            type Shape = | Circle { r: Int }, Square { side: Int } |
            let main = {} -> match { name = "a", shape = Circle { r = 2 } } is
              { name = n, shape = Circle { r } } -> n
              _ -> "other"
            let other = {} -> match { name = "a", shape = Square { side = 2 } } is
              { name = m, ... } -> m
            """,
        )
        assertEquals(
            listOf("{name,shape}: { name: Str, shape: Shape } / n: Str / Circle: Shape / {r}: { r: Int }", "_: { name: Str, shape: Shape }"),
            casePatterns(m, "main"),
        )
        assertEquals(listOf("{name}: { name: Str, shape: Shape } / m: Str"), casePatterns(m, "other"))
    }

    @Test
    fun `a sequence pattern, its elements and a literal and wildcard pattern`() {
        val m = typed(
            """
            let main = {} -> match [1, 2, 3] is
              [x, 2, ...rest] -> x
              [_] -> 1
              _ -> 0
            """,
        )
        val cases = casePatterns(m, "main")
        assertEquals("[2,...rest]: [Int] / x: Int / lit: Int", cases[0])
        assertEquals("[1]: [Int] / _: Int", cases[1])
        assertEquals("_: [Int]", cases[2])
    }

    @Test
    fun `an if-let guard's pattern and a guarded case`() {
        val m = typed(
            """
            let lookup = { key: Int } -> match key is
              1 -> Some { val = "one" }
              _ -> None
            let main = { k: Int } -> match k is
              n if let Some { val = v } = lookup { key = n } -> v
              n if n > 5 -> "big"
              _ -> "none"
            """,
        )
        val cases = casePatterns(m, "main")
        assertEquals(listOf("n: Int", "Some: Option Str / {val}: { val: Str } / v: Str", "n: Int", "_: Int"), cases)
    }

    @Test
    fun `a generic match's pattern is at the declaration's own variable, not a fresh one`() {
        val m = typed(
            """
            let get = { o, d } -> match o is
              Some { val } -> val
              None -> d
            """,
        )
        val d = decl(m, "get")
        val schemeVars = HashSet<TypeVar>().also { collectTypeVariables(d.scheme.type, it) }
        val patterns = matches(d.value).flatMap { it.cases }.flatMap { it.patterns }.flatMap(::nodes)
        assertTrue(patterns.isNotEmpty())
        for (p in patterns) {
            val vars = HashSet<TypeVar>().also { collectTypeVariables(p.type, it) }
            assertTrue(vars.isNotEmpty(), "a generic pattern keeps its variable: ${shown(p)}")
            assertTrue(schemeVars.containsAll(vars), "${shown(p)} is at the declaration's variables ${schemeVars.map { it.name }}, not fresh ones")
        }
        val top = matches(d.value).first().cases.first().patterns.first() as TypedVariantPattern
        assertTrue(top.type is MezzeType.TypeApplication || top.type is MezzeType.VariantType, "Option 'a, not a bare variable: ${shown(top)}")
    }
}
