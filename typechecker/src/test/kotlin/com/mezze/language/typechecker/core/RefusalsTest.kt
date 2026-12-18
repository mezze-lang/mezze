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
        val e = refused("let { a, b }: { a: Int, b: Str } = { a = 1, b = 2 }\nlet c = a", ErrorCode.T0210_ANNOTATION_VS_BODY_MISMATCH, "`b` must be Str")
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
        refused("let f = { v: | A, B, ... | } -> v.name", ErrorCode.T0205_FIELD_NOT_FOUND, "is a variant, so it has no field `name`")
    }

    @Test
    fun `a field read off a constructor is that constructor's fault or the variant's`() {
        refused("type T = | A { x: Int }, B |\nlet f = { v } -> A.x", ErrorCode.T0204_VARIANT_CONSTRUCTOR_ARITY, "requires a payload", hinted = false)
        refused("type T = | A { x: Int }, B |\nlet f = { v } -> B.x", ErrorCode.T0205_FIELD_NOT_FOUND, "`T` is a variant, so it has no field `x`")
    }

    @Test
    fun `a callback with typed parameters against an open callback type says so with dots, as an untyped one does`() {
        val app = "let app: { f: { a: Int, ... } -> Int } -> Int = { f } -> f { a = 1, b = 2 }\n"
        refused(app + "let r = app { f = { a: Int } -> a }", ErrorCode.T0211_CALLBACK_PARAM_NAMES_MISMATCH, "`{ a, ... }`", hinted = false)
        refused(app + "let r = app { f = if True then ({ a } -> a) else ({ a } -> a + 1) }", ErrorCode.T0211_CALLBACK_PARAM_NAMES_MISMATCH, "`{ a, ... }`", hinted = false)
        assertEquals("Int", typeOf(app + "let r = app { f = { a, ... } -> a }", "r"))
    }

    @Test
    fun `an effect's operation is a value as a function in a record is, and a performer's is not`() {
        val log = "effect Log2 where { log: { msg: Str, at: Int } -> {} <Log2> }\n"
        // Read without being called, it is the function that performs it: taking it performs nothing.
        assertEquals("{ msg: Str, at: Int } -> {} <Log2>", typeOf(log + "let say = Log2.log", "say"))
        assertEquals("{} -> Int", typeOf(log + "let f = {} -> do\n  let say = Log2.log\n  1", "f"))
        assertEquals("{} -> {} <Log2>", typeOf(log + "let f = {} -> do\n  let say = Log2.log\n  say { msg = \"a\", at = 1 }", "f"))
        // Called with some of its arguments, it is the function of the rest.
        assertEquals("{ n: Int } -> { msg: Str } -> {} <Log2>", typeOf(log + "let f = { n } -> Log2.log { at = n }", "f"))
        // The value keeps the effect in its type: an annotation that drops it is refused.
        refused(log + "let f: {} -> ({ msg: Str, at: Int } -> {}) = {} -> Log2.log", ErrorCode.T0210_ANNOTATION_VS_BODY_MISMATCH, "<Log2>")
        // A performer's operation is never called or taken: the effect's is.
        val e = refused(log + "impl Log2 for Quiet where { log = { msg, at } -> cont.resume { val = {} } }\nlet f = {} -> Quiet.log", ErrorCode.T0209_ABILITY_AS_VALUE, "'Quiet' is a performer, not a value")
        assertEquals(3, e.loc!!.startLine)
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
    }

    @Test
    fun `a scope hook may call a callback of open effects, and each perform site performs what its callback does`() {
        val scoped = """
            effect Tick where { tick: {} -> Int <Tick> }
            effect Res where { get: {} -> Int <Res> }
            impl Res for Scoped { f: {} -> { a: Int } <...> } where {
              initialize_scope = {} -> f {},
              finalize_scope = {} -> {},
              get = {} -> cont.resume { val = scope.a }
            }
        """.trimIndent()
        assertEquals("{} -> Int <*>", typeOf("$scoped\nlet r = {} -> perform Scoped { f = {} -> { a = 1 } } in Res.get {}", "r"))
        assertEquals("{} -> Int <Tick, *>", typeOf("$scoped\nlet r = {} -> perform Scoped { f = {} -> { a = Tick.tick {} } } in Res.get {}", "r"))
        // An operation's callback as a hook's: what it performs is performed where the performer is installed.
        val plain = """
            effect Tick where { tick: {} -> Int <Tick> }
            effect Res where { get: {} -> Int <Res> }
            impl Res for Plain { f: {} -> Int <...> } where { get = {} -> cont.resume { val = f {} } }
        """.trimIndent()
        assertEquals("{} -> Int <Tick, *>", typeOf("$plain\nlet r = {} -> perform Plain { f = {} -> Tick.tick {} } in Res.get {}", "r"))
        assertEquals("{} -> Int <*>", typeOf("$plain\nlet r = {} -> perform Plain { f = {} -> 1 } in Res.get {}", "r"))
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
        assertTrue(e.code != ErrorCode.I0001_UNKNOWN_TYPECHECK_FAILURE && e.message.contains("nothing here says what type"), e.message)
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
    }

    @Test
    fun `methods of one impl that call each other each ask what any of them needs`() {
        val ring = "type Box 'a = { v: 'a }\nimpl Box 'a where {\n  a = { it } -> it.b {},\n  b = { it } -> if it.v == it.v then \"\" else it.a {}\n}\n"
        assertEquals("{ x: Box 'a } with Eq 'a -> Str", typeOf(ring + "let f = { x: Box 'a } -> x.a {}", "f"))
        assertEquals("{ x: Box 'a } with Eq 'a -> Str", typeOf(ring + "let f = { x: Box 'a } -> x.b {}", "f"))
        assertEquals("Str", typeOf(ring + "let f = { x: Box 'a } -> x.b {}\nlet r = f { x = { v = 1 } }", "r"))
        // With nothing needed, the ring is typed all the same: the impl's variable is one variable for both.
        assertEquals(
            "{ x: Box 'a } -> Str",
            typeOf("type Box 'a = { v: 'a }\nimpl Box 'a where {\n  a = { it } -> it.b {},\n  b = { it } -> if True then \"\" else it.a {}\n}\nlet f = { x: Box 'a } -> x.a {}", "f"),
        )
        // One that calls itself.
        assertEquals(
            "{ x: Box 'a } with Eq 'a -> Str",
            typeOf("type Box 'a = { v: 'a }\nimpl Box 'a where {\n  a = { it } -> if it.v == it.v then \"\" else it.a {}\n}\nlet f = { x: Box 'a } -> x.a {}", "f"),
        )
        // What one needs of its own, the other asks too: each reaches the body that needs it.
        assertEquals(
            "{ x: Box 'a } with Eq 'a, Inspect 'a -> Str",
            typeOf("type Box 'a = { v: 'a }\nimpl Box 'a where {\n  a = { it, n } -> if n > 3 then it.v.to_dbg {} else it.b { n = n + 1 },\n" +
                "  b = { it, n } -> if it.v == it.v then it.a { n = n + 1 } else \"ne\"\n}\nlet f = { x: Box 'a } -> x.b { n = 0 }", "f"),
        )
    }

    @Test
    fun `any value can be inspected, a function among them`() {
        assertEquals("Str", typeOf("let f = { x } -> x.to_dbg {}\nlet g = f.to_dbg {}", "g"))
    }

    @Test
    fun `a local function's open row is the enclosing function's where its body performs that`() {
        val tick = "effect Tick where { tick: {} -> Int <Tick> }\n"
        fun f(h: String, use: String) = tick + "let f: { g: {} -> Int <...> } -> Int <...> = { g } -> do\n  let h: { k: {} -> Int <...> } -> Int <...> = { k } -> $h\n  $use"
        assertEquals("{ g: {} -> Int } -> Int", typeOf(f("g {}", "h { k = g }"), "f"))
        assertEquals("{ g: {} -> Int } -> Int", typeOf(f("g {} + k {}", "h { k = g }"), "f"))
        assertEquals("{ g: {} -> Int } -> Int", typeOf(f("k {} + g {}", "h { k = {} -> 1 }"), "f"))
        // What a callback handed to it performs beyond that row, the call performs.
        assertEquals("{ g: {} -> Int } -> Int <Tick, ...>", typeOf(f("k {} + g {}", "h { k = {} -> Tick.tick {} }"), "f"))
        // A row of its own: each use has its own.
        assertEquals("{ g: {} -> Int } -> Int <Tick, ...>", typeOf(f("k {}", "h { k = {} -> 1 } + h { k = g } + h { k = {} -> Tick.tick {} }"), "f"))
        assertEquals("{ g: {} -> Int } -> Int", typeOf(f("k {}", "h { k = {} -> 1 } + h { k = g }"), "f"))
    }

    @Test
    fun `an open row written on a local function's own parameter is the enclosing function's where its body performs that`() {
        val tick = "effect Tick where { tick: {} -> Int <Tick> }\n"
        fun f(h: String, use: String) = tick + "let f: { g: {} -> Int <...> } -> Int <...> = { g } -> do\n  let h = { k: {} -> Int <...> } -> $h\n  $use\n" +
            "let ticks = {} -> f { g = {} -> Tick.tick {} }"
        // No annotation on the binding says the two rows are one: the body performs both, so they are.
        assertEquals("{ g: {} -> Int } -> Int", typeOf(f("k {} + g {}", "h { k = g }"), "f"))
        assertEquals("{} -> Int <Tick>", typeOf(f("k {} + g {}", "h { k = g }"), "ticks"))
        assertEquals("{} -> Int", typeOf(f("k {} + g {}", "h { k = g }") + "\nlet pure: {} -> Int = {} -> f { g = {} -> 1 }", "pure"))
        assertEquals("{ g: {} -> Int } -> Int <Tick, ...>", typeOf(f("k {} + g {}", "h { k = {} -> 1 } + h { k = {} -> Tick.tick {} }"), "f"))
        // A row of its own where the body performs no other: each use has its own.
        assertEquals("{ g: {} -> Int } -> Int <Tick, ...>", typeOf(f("k {}", "h { k = {} -> 1 } + h { k = g } + h { k = {} -> Tick.tick {} }"), "f"))
        assertEquals("{} -> Int <Tick>", typeOf(tick + "let f = {} -> do\n  let h = { k: {} -> Int <...> } -> k {}\n  h { k = {} -> 1 } + h { k = {} -> Tick.tick {} }", "f"))
    }

    @Test
    fun `a callback's open row that nothing of an unannotated function carries is closed`() {
        val tick = "effect Tick where { tick: {} -> Int <Tick> }\n"
        // The function neither calls the callback nor returns it: for every caller it performs nothing, so the slot takes none that does.
        val code = tick + "let h: { k: {} -> Int } -> Int = { k } -> k {}\nlet f = { g: {} -> Int <...> } -> h { k = g }\n"
        assertEquals("{} -> Int", typeOf(code + "let u = {} -> f { g = {} -> 1 }", "u"))
        refused(code + "let u = {} -> f { g = {} -> Tick.tick {} }", ErrorCode.T0201_TYPE_MISMATCH, "`g`", hinted = false)
        // Called, or returned in a function that calls it: carried.
        assertEquals("{} -> Int <Tick>", typeOf(tick + "let f = { g: {} -> Int <...> } -> g {}\nlet u = {} -> f { g = {} -> Tick.tick {} }", "u"))
        assertEquals("{} -> Int <Tick>", typeOf(tick + "let f = { g: {} -> Int <...> } -> {} -> g {}\nlet u = {} -> (f { g = {} -> Tick.tick {} }) {}", "u"))
        // A local function's annotation is read as a declaration's.
        refused(
            tick + "let f = {} -> do\n  let h: { k: {} -> Int <...> } -> Int = { k } -> k {}\n  h { k = {} -> Tick.tick {} }",
            ErrorCode.T0201_TYPE_MISMATCH, "argument 'k'", hinted = false,
        )
    }

    @Test
    fun `a local function annotated with a closed row whose body performs an enclosing function's open row is refused`() {
        val head = "effect Tick where { tick: {} -> Int <Tick> }\nlet f: { g: {} -> Int <...> } -> Int <...> = { g } -> do\n"
        val e = refused(head + "  let h: { k: {} -> Int <...> } -> Int = { k } -> g {}\n  h { k = g }", ErrorCode.T0210_ANNOTATION_VS_BODY_MISMATCH, "closes its effects")
        assertEquals(3, e.loc!!.startLine)
        assertTrue(e.hints.single().contains("<...>"), e.hints.single())
        refused(head + "  let h: {} -> Int = {} -> g {}\n  h {}", ErrorCode.T0210_ANNOTATION_VS_BODY_MISMATCH, "it writes no effect row")
        refused(head + "  let h: {} -> Int <Tick> = {} -> g {} + Tick.tick {}\n  h {}", ErrorCode.T0210_ANNOTATION_VS_BODY_MISMATCH, "it writes `<Tick>`")
        refused(head + "  let h: { k: {} -> Int <...> } -> Int = { k } -> k {} + g {}\n  h { k = g }", ErrorCode.T0210_ANNOTATION_VS_BODY_MISMATCH, "closes its effects")
        // Written open, the row carries them.
        assertEquals("{ g: {} -> Int } -> Int", typeOf(head + "  let h: {} -> Int <...> = {} -> g {}\n  h {}", "f"))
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
        // Wherever the impl is written: it is typed before the functions that use it.
        val after = "ability A for 'a where { op: {it: 'a} -> Bool }\n$use\n" + impl.substringAfter("\n")
        assertEquals("{ x: 'a } with Eq 'a -> Bool", typeOf(after, "f"))
        assertEquals("Bool", typeOf("$after\nlet r = f { x = 1 }", "r"))
        // An impl whose own operation uses the function that uses it cannot be typed first.
        refused(
            """
            ability A for 'a where { op: {it: 'a} -> Bool }
            let f = { x } -> (Cons { head = x, tail = Nil }).op {}
            impl A for List 'e where { op = {it} -> match it is
              Cons { head, tail } -> head == head && g { x = head }
              Nil -> False }
            let g = { x } -> f { x }
            """,
            ErrorCode.V0402_ABILITY_NOT_SATISFIED, "was checked before that was known",
        )
    }

    @Test
    fun `a performer in a ring with the functions that install it is typed with them`() {
        val ring = """
            effect Tick where { tick: {} -> Int <Tick> }
            impl Tick for P where { tick = {} -> cont.resume { val = helper { n = 0 } } }
            let helper = { n } -> if n > 0 then perform P in Tick.tick {} else 1
        """.trimIndent()
        assertEquals("{ n: Int } -> Int <*>", typeOf(ring, "helper"))
        assertEquals("{} -> Int <*>", typeOf("$ring\nlet r = {} -> helper { n = 1 }", "r"))
        // What the operation performs besides, each function that installs the performer performs.
        val two = """
            effect Tick where { tick: {} -> Int <Tick> }
            effect Note where { note: { msg: Str } -> {} <Note> }
            impl Tick for P where { tick = {} -> do
              Note.note { msg = "t" }
              cont.resume { val = helper { n = 0 } } }
            let helper = { n } -> if n > 0 then perform P in Tick.tick {} else other { n }
            let other = { n } -> if n > 5 then helper { n = n - 1 } else 1
        """.trimIndent()
        assertEquals("{ n: Int } -> Int <Note, *>", typeOf(two, "helper"))
        assertEquals("{ n: Int } -> Int <Note, *>", typeOf(two, "other"))
        // A value is made before anything reads it: one made by installing a performer whose operation reads it is not.
        refused(
            """
            effect Tick where { tick: {} -> Int <Tick> }
            impl Tick for P where { tick = {} -> cont.resume { val = v } }
            let v = (perform P in Tick.tick {}) + 1
            """,
            ErrorCode.V0709_CIRCULAR_TYPE_DEPENDENCY, "defined in terms of each other",
        )
    }

    @Test
    fun `a method on what an enclosing function is passed reads a field of it`() {
        val code = "$boxAndBag\nlet f = { x } -> do\n  let g = {} -> x.total {}\n  g {}\nlet h = f { x = { total = {} -> 1 } }"
        assertEquals("{ x: { total: {} -> 'a, ... } } -> 'a", typeOf(code, "f"))
        assertEquals("Int", typeOf(code, "h"))
    }

    @Test
    fun `a method whose receiver a later line settles is that type's method, its result with it`() {
        assertEquals("{ x: Box } -> Int", typeOf("$boxAndBag\nlet f = { x } -> do\n  let y = x\n  let r = y.total {}\n  let z: Box = y\n  r + z.v", "f"))
    }

    @Test
    fun `a method on a receiver only settled later performs what that type's method performs`() {
        val types = """
            effect Tick where { tick: {} -> Int <Tick> }
            type Box = { v: Int }
            type Bag = { w: Int }
            impl Box where { total = {it} -> Tick.tick {} }
            impl Bag where { total = {it} -> it.w }
            let want = { b: Box } -> b.v
            let wantb = { b: Bag } -> b.w
            impl Tick for One where { tick = {} -> cont.resume { val = 1 } }
        """.trimIndent()
        assertEquals("{ x: Box } -> Int <Tick>", typeOf("$types\nlet f = { x } -> do\n  let r = x.total {}\n  let z = want { b = x }\n  r + z", "f"))
        assertEquals("{ x: Bag } -> Int", typeOf("$types\nlet f = { x } -> do\n  let r = x.total {}\n  let z = wantb { b = x }\n  r + z", "f"))
        // A handler around the call takes it, the receiver settled inside its block or after it.
        assertEquals("{ x: Box } -> Int <*>", typeOf("$types\nlet f = { x } -> perform One in do\n  let r = x.total {}\n  let z = want { b = x }\n  r + z", "f"))
        assertEquals("{ x: Box } -> Int <*>", typeOf("$types\nlet f = { x } -> do\n  let r = perform One in x.total {}\n  let z = want { b = x }\n  r + z", "f"))
    }

    @Test
    fun `a function written inside, typed before its receiver is settled, performs what the method then performs`() {
        val types = """
            effect Tick where { tick: {} -> Int <Tick> }
            type Box = { v: Int }
            type Bag = { w: Int }
            impl Box where { total = {it} -> Tick.tick {} }
            impl Bag where { total = {it} -> it.w }
            let want = { b: Box } -> b.v
            let wantb = { b: Bag } -> b.w
            let open = { c: {} -> Int <...> } -> c {}
            let closed = { c: {} -> Int } -> c {}
            impl Tick for One where { tick = {} -> cont.resume { val = 1 } }
        """.trimIndent()
        fun f(body: String, params: String = "x") = "$types\nlet f = { $params } -> do\n" + body.trimIndent().prependIndent("  ")
        // The inner function's row is bound when the receiver is: what the method performs lands on it, and on what calls it.
        assertEquals("{ x: Box } -> Int <Tick>", typeOf(f("let k = {} -> x.total {}\nlet z = want { b = x }\nk {} + z"), "f"))
        assertEquals("{ x: Bag } -> Int", typeOf(f("let k = {} -> x.total {}\nlet z = wantb { b = x }\nk {} + z"), "f"))
        // Never called, it performs nothing here.
        assertEquals("{ x: Box } -> Int", typeOf(f("let k = {} -> x.total {}\nlet z = want { b = x }\nz"), "f"))
        // Through a function that calls it, and one written inside another.
        assertEquals("{ x: Box } -> Int <Tick>", typeOf(f("let k = {} -> do\n  let j = {} -> x.total {}\n  j {}\nlet z = want { b = x }\nk {} + z"), "f"))
        assertEquals("{ x: Box } -> Int <Tick>", typeOf(f("let k = {} -> x.total {}\nlet r = open { c = k }\nlet z = want { b = x }\nr + z"), "f"))
        // Beside a callback of the enclosing function: both are performed.
        assertEquals("{ x: Box, g: {} -> Int } -> Int <Tick, ...>", typeOf(f("let k = {} -> x.total {}\nlet r = g {} + k {}\nlet z = want { b = x }\nr + z", "x, g: {} -> Int <...>"), "f"))
        // A handler around the call of the function, or around the method's call inside it, takes what it takes.
        assertEquals("{ x: Box } -> Int <*>", typeOf(f("let k = {} -> x.total {}\nlet r = perform One in k {}\nlet z = want { b = x }\nr + z"), "f"))
        assertEquals("{ x: Box } -> Int <*>", typeOf(f("let k = {} -> perform One in x.total {}\nlet z = want { b = x }\nk {} + z"), "f"))
        // Handed where a function that performs nothing is asked, it cannot turn out to perform.
        refused(f("let k = {} -> x.total {}\nlet r = closed { c = k }\nlet z = want { b = x }\nr + z"), ErrorCode.T0206_METHOD_NOT_FOUND, "performs effects")
        assertEquals("{ x: Bag } -> Int", typeOf(f("let k = {} -> x.total {}\nlet r = closed { c = k }\nlet z = wantb { b = x }\nr + z"), "f"))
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
            ErrorCode.T0215_AMBIGUOUS_ABILITY_TYPE, "nothing here says what type `Tag.tag` produces",
        )
    }

    @Test
    fun `an operation of an effect that is not in scope is refused by name`() {
        refused("perform Nope::op { a = 1 }", ErrorCode.V0505_EFFECT_NOT_DEFINED, "`Nope` is not defined here")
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

    @Test
    fun `equality of records that hold a newtype with its own waits for a group still being built`() {
        val tens = """
            use std::abilities::compare::{ Eq, Hash }
            newtype Tens = Int
            impl Hash for Tens where { hash = {it} -> match it is
              Tens.(a) -> a }
            impl Eq for Tens where {
              eq = {it, r} -> match it is
                Tens.(a) -> match r is
                  Tens.(b) -> a == b,
              neq = {it, r} -> it.eq {r = r}.not {}
            }
        """.trimIndent()
        assertEquals("{} -> Bool", typeOf("$tens\nlet f = {} -> { n = Tens.(1), t = A } == { n = Tens.(1), t = A }", "f"))
        assertEquals("{ x: | A | } -> Bool", typeOf("$tens\nlet f = { x } -> { n = Tens.(1), t = x } == { n = Tens.(1), t = A }", "f"))
        assertEquals("{} -> Bool", typeOf("$tens\nlet f = {} -> { n = Tens.(1), t = Some { val = A } } == { n = Tens.(1), t = None }", "f"))
    }

    private val tens = """
        use std::abilities::compare::{ Eq, Hash }
        newtype Tens = Int
        impl Hash for Tens where { hash = {it} -> match it is
          Tens.(a) -> a / 10 }
        impl Eq for Tens where {
          eq = {it, r} -> match it is
            Tens.(a) -> match r is
              Tens.(b) -> a / 10 == b / 10,
          neq = {it, r} -> it.eq {r = r}.not {}
        }
    """.trimIndent()

    @Test
    fun `equality by structure never passes a newtype's own equality by`() {
        // A shape over a variable the annotation writes: no impl is generated for a shape not all known.
        val rigid = refused("$tens\nlet f: { x: 'a } -> Bool = { x } -> { n = Tens.(11), t = x } == { n = Tens.(12), t = x }", ErrorCode.V0402_ABILITY_NOT_SATISFIED, "`{ n: Tens, t: 'a }`")
        assertEquals(11, rigid.loc!!.startLine)
        // Where the annotation declares `Eq 'a`, the shape's impl is generated over the variable and asks it of the caller.
        assertTrue("-> Bool" in typeOf("$tens\nlet f: { x: 'a } with Eq 'a -> Bool = { x } -> { n = Tens.(11), t = x } == { n = Tens.(12), t = x }", "f"))
        // Constructors no type declares, holding a newtype: their equality is generated for the group, as a record shape's is.
        assertEquals("{} -> Bool", typeOf("$tens\nlet f = {} -> Foo { n = Tens.(11) } == Foo { n = Tens.(12) }", "f"))
        assertEquals("{} -> Bool", typeOf("$tens\nlet f = {} -> { k = Foo { n = Tens.(11) } } == { k = Foo { n = Tens.(12) } }", "f"))
        assertEquals("{} -> Bool", typeOf("$tens\nlet f = {} -> [Foo { n = Tens.(11) }] == [Foo { n = Tens.(12) }]", "f"))
        assertEquals("{} -> Int", typeOf("$tens\nlet f = {} -> Foo { n = Tens.(11) }.hash {}", "f"))
        // Declared, the same group has an equality of its own.
        assertEquals("{} -> Bool", typeOf("$tens\ntype T = | Foo { n: Tens } |\nlet a: T = Foo { n = Tens.(11) }\nlet f = {} -> a == a", "f"))
        // With no newtype inside, a variable nothing settles is compared by structure, as ever.
        assertEquals("{} -> Bool", typeOf("let f = {} -> { t = None } == { t = None }", "f"))
        assertEquals("{} -> Bool", typeOf("$tens\nlet f = {} -> { n = Tens.(11), t = None } == { n = Tens.(12), t = None }", "f"))
    }

    @Test
    fun `a comparison no impl answers is refused where it is written, whatever is left unknown of its type`() {
        val open = refused("let f = {} -> { a = None } < { a = None }", ErrorCode.T0215_AMBIGUOUS_ABILITY_TYPE, "nothing here says what type `Ord` is used at")
        assertEquals(1, open.loc!!.startLine)
        assertEquals(15, open.loc!!.startCol)
        val rigid = refused("let f: { x: 'a } -> Bool = { x } -> { a = x } < { a = x }", ErrorCode.T0210_ANNOTATION_VS_BODY_MISMATCH, "Ord")
        assertEquals(1, rigid.loc!!.startLine)
        // Left to the caller, it is refused at the call that chooses a type with no impl.
        val call = refused("let f = { x } -> { a = x } < { a = x }\nlet u = f { x = 1 }", ErrorCode.V0402_ABILITY_NOT_SATISFIED, "Ord", hinted = false)
        assertEquals(2, call.loc!!.startLine)
    }

    /**
     * USER RULING 2026-12-04: an ability's operation is a value as an effect's is — a function in a record. Read without a
     * call it is the function of its arguments, `{ it: 'a, r: 'a } with Eq 'a -> Bool`, generalised at the `let`; each call
     * of it chooses the impl. Called with some of its arguments it is the function of the rest. It was T0209.
     */
    @Test
    fun `an ability's operation is a value and called with some arguments the function of the rest`() {
        val shape = """
            ability Shape for 'a where { area: { it: 'a, scale: Int } -> Int }
            ability Blank for 'a where { blank: {} -> 'a }
        """.trimIndent()
        assertEquals("{ it: 'a, r: 'a } with Eq 'a -> Bool", typeOf("let same = Eq.eq", "same"))
        assertEquals("{ it: 'a, scale: Int } with Shape 'a -> Int", typeOf("$shape\nlet area = Shape.area", "area"))
        assertEquals("{ r: Int } -> Bool", typeOf("let one = Eq.eq { it = 1 }", "one"))
        assertEquals("{ it: 'a } with Shape 'a -> Int", typeOf("$shape\nlet twice = Shape.area { scale = 2 }", "twice"))
        // Receiver-less: the function of no arguments, its impl chosen by the type each call is used at.
        assertEquals("{} with Blank 'a -> 'a", typeOf("$shape\nlet z = Blank.blank", "z"))
        // An operation the ability does not declare is named as such, not as an access.
        refused("$shape\nlet a = Shape.aera", ErrorCode.T0206_METHOD_NOT_FOUND, "aera", hinted = false)
    }

    /**
     * A shape over a value whose type the caller chooses asks the ability of that type: its equality is each part's own, and
     * by structure alone it passed a newtype's own by. The function's type says it, as `a == b`'s does.
     */
    @Test
    fun `a shape over a parameter asks the parameter's type for equality and hash`() {
        assertEquals("{ a: 'a, b: 'a } with Eq 'a -> Bool", typeOf("let g = { a, b } -> { k = a } == { k = b }", "g"))
        assertEquals("{ a: 'a, b: 'a } with Eq 'a -> Bool", typeOf("let g = { a, b } -> Foo { v = a } == Foo { v = b }", "g"))
        assertEquals("{ a: 'a, b: 'a } with Eq 'a -> Bool", typeOf("let g = { a, b } -> [Foo { v = a }] == [Foo { v = b }]", "g"))
        assertEquals("{ a: 'a, b: 'a } with Eq 'a -> Bool", typeOf("let g = { a, b } -> { k = { j = a } } == { k = { j = b } }", "g"))
        assertTrue("with Hash 'a" in typeOf("let g = { a } -> { k = a }.hash {}", "g"))
        val rigid = refused("let g: { a: 'a, b: 'a } -> Bool = { a, b } -> { k = a } == { k = b }", ErrorCode.V0402_ABILITY_NOT_SATISFIED, "`{ k: 'a }`")
        assertTrue(rigid.hints.any { "with Eq 'a" in it }, rigid.hints.toString())
        // A group of constructors the function returns is not closed by the function: its caller may add to it.
        assertTrue("Foo" in typeOf("let g = { a, b } -> if Foo { v = a } == Foo { v = b } then Foo { v = a } else Bar", "g"))
    }

    @Test
    fun `a group of constructors still being built is closed for the comparison that needs it whole`() {
        assertEquals("{ x: | A | } -> Bool", typeOf("let g = { x } -> x == A", "g"))
        assertEquals("{} -> Bool", typeOf("let f = {} -> Some { val = A } == Some { val = A }", "f"))
        assertEquals("{} -> Bool", typeOf("let f = {} -> { n = 1, t = Some { val = A } } == { n = 1, t = Some { val = B } }", "f"))
    }

    @Test
    fun `a callback whose effects are left open may not go where a function that performs nothing is asked`() {
        val mk = "let mk: { k: {} -> Int } -> ({} -> Int) = { k } -> {} -> k {}"
        val e = refused("$mk\nlet f: { g: {} -> Int <...> } -> ({} -> Int) <...> = { g } -> mk { k = g }", ErrorCode.T0201_TYPE_MISMATCH, "is passed where one that performs nothing is asked")
        assertEquals(2, e.loc!!.startLine)
        assertEquals(63, e.loc!!.startCol)
        // Called there and then, too: the position's type says nothing is performed from it.
        refused("let run: { k: {} -> Int } -> Int = { k } -> k {}\nlet f: { g: {} -> Int <...> } -> Int <...> = { g } -> run { k = g }", ErrorCode.T0201_TYPE_MISMATCH, "performs nothing is asked")
        // Kept in a record a pure position asks for, or captured by a function handed to one.
        refused("let hold: { k: {} -> Int } -> { k: {} -> Int } = { k } -> { k = k }\nlet f: { g: {} -> Int <...> } -> Int <...> = { g } -> (hold { k = g }).k {}", ErrorCode.T0201_TYPE_MISMATCH, "performs nothing is asked")
        // A position that carries the row takes it.
        assertEquals("{ g: {} -> Int } -> {} -> Int", typeOf("let mk: { k: {} -> Int <...> } -> ({} -> Int <...>) = { k } -> {} -> k {}\nlet f: { g: {} -> Int <...> } -> ({} -> Int <...>) = { g } -> mk { k = g }", "f"))
        assertEquals("{ g: {} -> Int } -> Int", typeOf("let f: { g: {} -> Int <...> } -> Int <...> = { g } -> do\n  let h = { k } -> k {}\n  h { k = g }", "f"))
    }

    @Test
    fun `a bare open row nothing carries is the empty row, and its callback goes where a pure one is asked`() {
        val mk = "let mk = { k: {} -> Int } -> {} -> k {}"
        val tick = "effect Tick where { tick: {} -> Int <Tick> }"
        // Nothing of `f` carries the row: the slot is pure, and an effectful callback is refused at the call.
        assertEquals("{} -> {} -> Int", typeOf("$mk\nlet f = { g: {} -> Int <...> } -> mk { k = g }\nlet u = {} -> f { g = {} -> 1 }", "u"))
        val call = refused("$tick\n$mk\nlet f = { g: {} -> Int <...> } -> mk { k = g }\nlet u = {} -> f { g = {} -> Tick.tick {} }", ErrorCode.T0201_TYPE_MISMATCH, "`g`", hinted = false)
        assertEquals(4, call.loc!!.startLine)
        assertEquals("{ f: {} -> Int } -> Int", typeOf("let mk: { k: {} -> Int } -> Int = { k } -> k {}\nlet app: { f: {} -> Int <...> } -> Int = { f } -> mk { k = f }", "app"))
        // `f` calls the callback itself, so its row carries what the callback performs: the pure position would hide it.
        val e = refused("$tick\n$mk\nlet f = { g: {} -> Int <...> } -> do\n  let c = mk { k = g }\n  g {} + c {}", ErrorCode.T0201_TYPE_MISMATCH, "performs nothing is asked")
        assertEquals(4, e.loc!!.startLine)
    }

    @Test
    fun `an unannotated callback beside a function whose row is settled later has a bare open row in either order`() {
        val head = """
            effect Tick where { tick: {} -> Int <Tick> }
            effect Note where { note: {} -> Int <Note> }
            type Box = { v: Int }
            type Bag = { w: Int }
            impl Box where { total = {it} -> Tick.tick {} }
            impl Bag where { total = {it} -> it.w }
            let want = { b: Box } -> b.v
        """.trimIndent()
        val callers = "let pure = {} -> f { x = { v = 1 }, g = {} -> 1 }\nlet noted = {} -> f { x = { v = 1 }, g = {} -> Note.note {} }"
        // `k`'s row is known only once `want` settles what `x` is, after both calls are typed.
        val bodies = listOf(
            "let r: Int = %s\n  let z = want { b = x }\n  r + z",
            "let j = {} -> %s\n  let z = want { b = x }\n  j {} + z",
            "let r = %s + want { b = x }\n  r",
        )
        for (body in bodies) for (order in listOf("g {} + k {}", "k {} + g {}")) {
            val code = "$head\nlet f = { x, g } -> do\n  let k = {} -> x.total {}\n  ${body.format(order)}\n$callers"
            val f = typeOf(code, "f")
            // The callback's slot names no effect of its own; what `k` performs is the function's, beside whatever the callback does.
            assertTrue(f.startsWith("{ x: Box, g: {} -> 'a }"), "$order: $f")
            assertTrue(f.endsWith("<Tick, ...>"), "$order: $f")
            assertEquals("{} -> Int <Tick>", typeOf(code, "pure"), order)
            assertEquals("{} -> Int <Note, Tick>", typeOf(code, "noted"), order)
        }
    }

    @Test
    fun `an operation's callbacks each perform what they perform, and the call performs it all`() {
        val run = "effect Tick where { tick: {} -> Int <Tick> }\neffect Tock where { tock: {} -> Int <Tock> }\n" +
            "effect Run where { run: { f: {} -> 'a <...>, g: {} -> 'b <...> } -> 'a <Run> }\n"
        // One `<...>` on two callbacks is each callback's own row: one may perform what the other does not.
        assertEquals("{} -> Int <Run, Tick>", typeOf(run + "let f = {} -> Run.run { f = {} -> Tick.tick {}, g = {} -> 1 }", "f"))
        assertEquals("{} -> Int <Run, Tick, Tock>", typeOf(run + "let f = {} -> Run.run { f = {} -> Tick.tick {}, g = {} -> Tock.tock {} }", "f"))
        assertEquals(
            "{} -> { l: Int, r: Int } <Parallel, Tick>",
            typeOf("use std::effects::parallel::{ Parallel }\neffect Tick where { tick: {} -> Int <Tick> }\nlet f = {} -> Parallel.join { l = {} -> Tick.tick {}, r = {} -> 1 }", "f"),
        )
        // What the callbacks perform is the call's: an annotation that leaves it out is refused.
        refused(run + "let f: {} -> Int <Run> = {} -> Run.run { f = {} -> Tick.tick {}, g = {} -> 1 }", ErrorCode.T0210_ANNOTATION_VS_BODY_MISMATCH, "Tick")
        // A row the operation's result carries is one row for every callback that writes it.
        val carried = "effect Tick where { tick: {} -> Int <Tick> }\neffect Keep where { keep: { f: {} -> 'a <...>, g: {} -> 'b <...> } -> ({} -> 'a <...>) <Keep> }\n"
        refused(carried + "let f = {} -> Keep.keep { f = {} -> Tick.tick {}, g = {} -> 1 }", ErrorCode.T0201_TYPE_MISMATCH, "expected", hinted = false)
    }
}
