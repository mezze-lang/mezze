package com.mezze.language.typechecker.core

import com.mezze.language.ast.prettyPrintType
import com.mezze.language.parsedast.diagnostics.ErrorCode
import com.mezze.language.parser.MezzeParser
import com.mezze.language.typechecker.TypeCheckError
import com.mezze.language.typechecker.TypeChecker
import com.mezze.language.typedast.TypedLetDecl
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Paths

/**
 * Programs inference refuses for a rule of its own, and the ones beside them it accepts: each refusal is a diagnostic
 * with a code, a place and — where there is something to write instead — a hint. None is an internal failure.
 */
class RefusalsTest {
    private fun fault(code: String): TypeCheckError? = try {
        TypeChecker().typeCheck(MezzeParser().parseParsedModule(code.trimIndent(), "test.mz"), Paths.get(".")); null
    } catch (e: TypeCheckError) { e }

    private fun typeOf(code: String, name: String): String {
        val checked = TypeChecker().typeCheck(MezzeParser().parseParsedModule(code.trimIndent(), "test.mz"), Paths.get("."))
        val d = checked.typedModule!!.decls.filterIsInstance<TypedLetDecl>().first { it.name == name }
        return prettyPrintType(d.scheme.type)
    }

    private fun refused(code: String, expected: ErrorCode, says: String, hinted: Boolean = true): TypeCheckError {
        val e = fault(code) ?: throw AssertionError("the program is refused")
        assertEquals(expected, e.code, e.message)
        assertTrue(e.message.contains(says), "the message says `$says`: ${e.message}")
        assertNotNull(e.loc, "the fault has a place: ${e.message}")
        if (hinted) assertTrue(e.hints.isNotEmpty(), "the fault says what to write instead: ${e.message}")
        return e
    }

    private val boxAndBag = """
        type Box = { v: Int }
        type Bag = { w: Int }
        impl Box where { total = {it} -> it.v }
        impl Bag where { total = {it} -> it.w }
    """.trimIndent()

    @Test
    fun `a destructuring top-level let takes an annotation`() {
        assertEquals("Int", typeOf("let { a, b }: { a: Int, b: Int } = { a = 1, b = 2 }\nlet c = a + b", "c"))
        val e = refused("let { a, b }: { a: Int, b: Str } = { a = 1, b = 2 }\nlet c = a", ErrorCode.T0210_ANNOTATION_VS_BODY_MISMATCH, "'{ a, b }'")
        assertEquals(1, e.loc!!.startLine)
    }

    @Test
    fun `a destructuring let in a ring with what it binds is refused`() {
        refused("let { a, b } = { a = f { x = 1 }, b = 2 }\nlet f = { x } -> x + b", ErrorCode.V0702_UNDEFINED_VARIABLE, "would be read before it is made")
    }

    @Test
    fun `a method on a value of a written type variable is refused`() {
        refused("$boxAndBag\nlet f: {x: 'a} -> Int = {x} -> x.total {}", ErrorCode.T0206_METHOD_NOT_FOUND, "a type variable")
    }

    @Test
    fun `a field read off an open variant is refused as off any variant`() {
        refused("let f = { v: | A, B, ... | } -> v.name", ErrorCode.T0205_FIELD_NOT_FOUND, "a variant has no fields", hinted = false)
    }

    @Test
    fun `a field read off a constructor is that constructor's fault or the variant's`() {
        refused("type T = | A { x: Int }, B |\nlet f = { v } -> A.x", ErrorCode.T0204_VARIANT_CONSTRUCTOR_ARITY, "requires a payload", hinted = false)
        refused("type T = | A { x: Int }, B |\nlet f = { v } -> B.x", ErrorCode.T0205_FIELD_NOT_FOUND, "a variant has no fields", hinted = false)
    }

    @Test
    fun `a callback with typed parameters against an open callback type says so with dots, as an untyped one does`() {
        val app = "let app: { f: { a: Int, ... } -> Int } -> Int = { f } -> f { a = 1, b = 2 }\n"
        refused(app + "let r = app { f = { a: Int } -> a }", ErrorCode.T0211_CALLBACK_PARAM_NAMES_MISMATCH, "`{ a, ... }`", hinted = false)
        refused(app + "let r = app { f = if True then ({ a } -> a) else ({ a } -> a + 1) }", ErrorCode.T0211_CALLBACK_PARAM_NAMES_MISMATCH, "`{ a, ... }`", hinted = false)
        assertEquals("Int", typeOf(app + "let r = app { f = { a, ... } -> a }", "r"))
    }

    @Test
    fun `an effect's operation is not a value`() {
        val e = refused("effect Log2 where { log: { msg: Str } -> {} <Log2> }\nlet f = Log2.log", ErrorCode.T0209_ABILITY_AS_VALUE, "'Log2.log' can only be called")
        assertEquals(2, e.loc!!.startLine)
    }

    @Test
    fun `a callback type that asks for an ability is refused`() {
        refused("let f: { g: ({ x: 'a } with Inspect 'a -> Str) } -> Str = { g } -> g { x = 1 }", ErrorCode.V0901_STRUCTURAL_VALIDATION, "with Inspect")
    }

    @Test
    fun `a receiver-less operation of an ability over several types is refused, and given its receiver it is the method call`() {
        val conv = "ability Conv 'b for 'a where { mk: {it: 'a} -> 'b, make: {} -> 'b }\nimpl Conv Str for Int where { mk = {it} -> \"a\", make = {} -> \"b\" }\n"
        refused(conv + "let x: Str = Conv.make {}", ErrorCode.T0216_AMBIGUOUS_DISPATCH, "an ability over 2 types")
        assertEquals("Str", typeOf(conv + "let x: Str = Conv.mk { it = 1 }", "x"))
    }

    @Test
    fun `a perform that yields a function under a handler that ends the block itself is refused`() {
        refused(
            """
            effect Fail2 having 'error where { fail: { error: 'error } -> 'a <Fail2> }
            impl Fail2 for ToRes having 'error = 'e where { fail = { error } -> cont.abort { val = Err { error } } }
            let x = {} -> perform ToRes in {} -> Fail2.fail { error = "a" }
            """,
            ErrorCode.V0511_SCOPED_HANDLER_ESCAPES, "yields a function",
        )
    }

    @Test
    fun `a scope hook takes nothing and performs what is known where it is written`() {
        refused(
            """
            effect Res where { get: {} -> Int <Res> }
            impl Res for Scoped where {
              initialize_scope = { n } -> { a = 1 },
              finalize_scope = {} -> {},
              get = {} -> cont.resume { val = scope.a }
            }
            """,
            ErrorCode.V0506_SCOPED_EFFECT_INIT_FINALIZE_REQUIRED, "takes no parameters",
        )
        refused(
            """
            effect Res where { get: {} -> Int <Res> }
            impl Res for Scoped where {
              initialize_scope: { n: Int } -> { a: Int } = { n } -> { a = 1 },
              finalize_scope = {} -> {},
              get = {} -> cont.resume { val = scope.a }
            }
            """,
            ErrorCode.V0506_SCOPED_EFFECT_INIT_FINALIZE_REQUIRED, "takes no parameters",
        )
        refused(
            """
            effect Res where { get: {} -> Int <Res> }
            impl Res for Scoped { f: {} -> { a: Int } <...> } where {
              initialize_scope = {} -> f {},
              finalize_scope = {} -> {},
              get = {} -> cont.resume { val = scope.a }
            }
            """,
            ErrorCode.V0714_OPEN_ROW_NOT_CARRIED, "effects are left open",
        )
    }

    @Test
    fun `a performer's operation is written as a function`() {
        refused(
            """
            effect Res where { get: {} -> Int <Res> }
            let impl_get = {} -> 1
            impl Res for P where {
              get = impl_get
            }
            """,
            ErrorCode.V0415_IMPL_OP_MUST_BE_LAMBDA, "must be written as a function",
        )
    }

    @Test
    fun `an ability use an operation's body leaves undetermined is refused where the operation is`() {
        val e = fault(
            """
            ability A for 'a where { op: {it: 'a} -> Str }
            impl A for Int where { op = {it} -> (Default.default {}).to_dbg {} }
            """,
        ) ?: throw AssertionError("the program is refused")
        assertTrue(e.code != ErrorCode.I0001_UNKNOWN_TYPECHECK_FAILURE && e.message.contains("nothing here determines that type"), e.message)
        assertNotNull(e.loc)
    }

    @Test
    fun `an inherent operation's written parameters are a record`() {
        refused("type Box 'a = { v: 'a }\nimpl Box 'a where {\n  show: Int -> Str = { it } -> \"a\"\n}", ErrorCode.V0416_ABILITY_OP_RECORD_PARAM_REQUIRED, "takes a record")
    }

    @Test
    fun `a method is typed before the methods of its impl that call it`() {
        // `a` is written first and calls `b`, whose body needs `Inspect` of the impl's variable: `b` is typed first.
        assertEquals(
            "{ x: Box 'a } with Inspect 'a -> Str",
            typeOf("type Box 'a = { v: 'a }\nimpl Box 'a where {\n  a = { it } -> it.b {},\n  b = { it } -> it.v.to_dbg {}\n}\nlet f = { x: Box 'a } -> x.a {}", "f"),
        )
        refused(
            "type Box 'a = { v: 'a }\nimpl Box 'a where {\n  a = { it } -> it.b {},\n  b = { it } -> if it.v == it.v then \"\" else it.a {}\n}",
            ErrorCode.V0402_ABILITY_NOT_SATISFIED, "before its own body is checked",
        )
    }

    @Test
    fun `any value can be inspected, a function among them`() {
        assertEquals("Str", typeOf("let f = { x } -> x.to_dbg {}\nlet g = f.to_dbg {}", "g"))
    }

    @Test
    fun `a local function's own open row does not stand for an enclosing function's`() {
        refused(
            """
            let f: { g: {} -> Int <...> } -> Int <...> = { g } -> do
              let h: { k: {} -> Int <...> } -> Int <...> = { k } -> g {}
              h { k = g }
            """,
            ErrorCode.T0210_ANNOTATION_VS_BODY_MISMATCH, "another open row",
        )
    }

    @Test
    fun `an impl whose bodies need an ability of its variable asks it of each use`() {
        val impl = """
            ability A for 'a where { op: {it: 'a} -> Bool }
            impl A for List 'e where { op = {it} -> match it is
              Cons { head, tail } -> head == head
              Nil -> False }
        """.trimIndent()
        val use = "let f = { x } -> (Cons { head = x, tail = Nil }).op {}"
        assertEquals("{ x: 'a } with Eq 'a -> Bool", typeOf("$impl\n$use", "f"))
        refused(
            "ability A for 'a where { op: {it: 'a} -> Bool }\n$use\n" + impl.substringAfter("\n"),
            ErrorCode.V0402_ABILITY_NOT_SATISFIED, "an impl written later in this module",
        )
    }

    @Test
    fun `a performer in a ring with a function that installs it is refused`() {
        refused(
            """
            effect Tick where { tick: {} -> Int <Tick> }
            impl Tick for P where { tick = {} -> cont.resume { val = helper { n = 0 } } }
            let helper = { n } -> if n > 0 then perform P in Tick.tick {} else 1
            """,
            ErrorCode.V0709_CIRCULAR_TYPE_DEPENDENCY, "defined in terms of each other",
        )
    }

    @Test
    fun `a method on what an enclosing function is passed reads a field of it`() {
        val code = "$boxAndBag\nlet f = { x } -> do\n  let g = {} -> x.total {}\n  g {}\nlet h = f { x = { total = {} -> 1 } }"
        assertEquals("{ x: { total: {} -> 'a } } -> 'a", typeOf(code, "f"))
        assertEquals("Int", typeOf(code, "h"))
    }

    @Test
    fun `a method whose receiver a later line settles is that type's method, its result with it`() {
        assertEquals("{ x: Box } -> Int", typeOf("$boxAndBag\nlet f = { x } -> do\n  let y = x\n  let r = y.total {}\n  let z: Box = y\n  r + z.v", "f"))
    }

    @Test
    fun `a method that performs, on a receiver only settled later, is refused`() {
        refused(
            """
            effect Tick where { tick: {} -> Int <Tick> }
            type Box = { v: Int }
            type Bag = { w: Int }
            impl Box where { total = {it} -> Tick.tick {} }
            impl Bag where { total = {it} -> it.w }
            let want = { b: Box } -> b.v
            let f = { x } -> do
              let r = x.total {}
              let z = want { b = x }
              r + z
            """,
            ErrorCode.T0206_METHOD_NOT_FOUND, "performs effects",
        )
    }

    @Test
    fun `a receiver-less operation nothing determines is refused in mutually recursive functions too`() {
        refused(
            """
            ability Tag for 'a where { tag: {} -> 'a }
            impl Tag for Int where { tag = {} -> 1 }
            let a = {} -> b {}
            let b = {} -> do
              let t = Tag.tag {}
              a {}
            """,
            ErrorCode.T0215_AMBIGUOUS_ABILITY_TYPE, "'Tag.tag' takes no receiver",
        )
    }

    @Test
    fun `an operation of an effect that is not in scope is refused by name`() {
        refused("perform Nope::op { a = 1 }", ErrorCode.V0505_EFFECT_NOT_DEFINED, "Effect 'Nope' is not defined")
    }

    @Test
    fun `an impl's operation that calls a callback of open effects says what it performs beyond its declaration`() {
        refused(
            "ability A for 'a where { op: {it: 'a, f: {} -> Int <...>} -> Int }\nimpl A for Int where { op = {it, f} -> f {} }",
            ErrorCode.V0421_IMPL_EFFECT_MISMATCH, "whatever a callback it calls performs", hinted = false,
        )
    }

    @Test
    fun `a format's use over a function's own variable is that function's constraint`() {
        val code = "use std::codec::json::{ Json, JsonC, json_default, to_str }\nuse std::codec::core::{ Encode }\n" +
            "let enc = { x } -> to_str { json = x.encode { config = json_default } }\n"
        assertEquals("{ x: 'a } with Encode JsonC 'a having 'out = Json -> Str", typeOf(code, "enc"))
    }
}
