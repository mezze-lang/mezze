package com.mezze.language.typechecker.core

import com.mezze.language.parser.MezzeParser
import com.mezze.language.typechecker.ModuleResolver
import com.mezze.language.typechecker.TypeChecker
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.nio.file.Paths
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The why of a type conflict, and the place to change: each side of a mismatch is labelled where its type came from
 * (the binding, the other branch, the place in a function's body that made a parameter a type); a fault the body of a
 * function makes on its own is reported in the body, once, not at every call; a misspelled tag, method or type name
 * behind a far-away fault is reported where it is written; one bad field of a record literal is one error at the field.
 */
class ProvenanceDiagnosticsTest {
    @BeforeEach
    fun setup() {
        ModuleResolver.clearCache()
        TypeChecker.clearCache()
    }

    private fun result(code: String): TypeChecker.TypeCheckResult =
        TypeChecker().checkParsedModule(MezzeParser().parseParsedModule(code.trimIndent(), "test.mz"), Paths.get("."))

    private fun errors(code: String): List<TypeChecker.TypeCheckError> = (result(code) as? TypeChecker.TypeCheckResult.Failure)?.errors.orEmpty()

    private fun at(l: com.mezze.language.parsedast.Loc?) = "${l?.startLine}:${l?.startCol}-${l?.endLine}:${l?.endCol}"

    /** The one error [code] gets: its code, place and message, then each label. */
    private fun one(code: String): List<String> {
        val es = errors(code)
        assertEquals(1, es.size, es.joinToString("\n") { "${it.code} @${at(it.loc)} ${it.message}" })
        val e = es.single()
        return listOf("${e.code.name.substringBefore('_')} @${at(e.loc)} ${e.message}") +
            e.labels.map { "${at(it.loc)} ${if (it.primary) "^" else "-"} ${it.message}" }
    }

    private fun warnings(code: String): List<String> {
        val r = result(code)
        assertTrue(r is TypeChecker.TypeCheckResult.Success, "the program checks: $r")
        return (r as TypeChecker.TypeCheckResult.Success).warnings.filter { it.code?.name?.startsWith("W030") == true }
            .map { "${it.code!!.name.substringBefore('_')} @${at(it.loc)} ${it.message}" }
    }

    // ---- provenance ---------------------------------------------------------------

    @Test
    fun `a parameter its function's body made a type is labelled there at the call that does not fit it`() {
        val told = one(
            """
            let isPositive = { x } -> x > "x"

            let a = isPositive { x = 42 }

            let b = isPositive { x = "y" }
            """,
        )
        assertEquals("T0201 @3:26-3:27 `x` must be Str, but this is Int", told[0])
        assertTrue(told.contains("1:27-1:33 - `x` is Str here"), told.toString())
    }

    @Test
    fun `a body every call disagrees with alike is the one error, in the body, each call labelled`() {
        val told = one(
            """
            let isPositive = { x } -> x > "x"

            let a = isPositive { x = 42 }

            let b = isPositive { x = 0 }
            """,
        )
        assertEquals("T0201 @1:27-1:33 Every call of `isPositive` passes `x` as Int, but its body uses `x` as Str", told[0])
        assertEquals(listOf("1:27-1:33 ^ here `x` is used as Str", "3:26-3:27 - Int here", "5:26-5:26 - Int here"), told.drop(1))
    }

    @Test
    fun `a top-level value passed to a function is the fault where it is made`() {
        val told = one(
            """
            let greet = { user } -> "${'$'}(user.name)!"

            let ana = { name = 42 }
            let a = greet { user = ana }
            """,
        )
        assertEquals("T0201 @3:20-3:21 `user.name` must be Str, but this is Int", told[0])
    }

    @Test
    fun `a value passed by a name labels the binding that made it`() {
        val told = one(
            """
            let f = { n: Int } -> n + 1

            let s = "hello"
            let a = f { n = s }
            """,
        )
        assertTrue(told.contains("3:9-3:15 - `s` is Str here"), told.toString())
    }

    @Test
    fun `the other branch of an if is labelled`() {
        val told = one("""let classify = { n: Int } -> if n > 0 then "positive" else 0""")
        assertEquals("T0201 @1:60-1:60 the `else` branch is Int, but the `then` branch is Str", told[0])
        assertTrue(told.contains("1:44-1:53 - the `then` branch is Str"), told.toString())
    }

    @Test
    fun `the arm a match's other arms are set against is labelled by its constructor`() {
        val told = one(
            """
            type T = | A, B |

            let f = { t } -> match t is
              A -> 1
              B -> "two"
            """,
        )
        assertTrue(told.contains("4:8-4:8 - the `A` arm is Int"), told.toString())
    }

    @Test
    fun `a call of a name a let bound to a value labels the let and what it hides`() {
        val told = one(
            """
            let greet = { who: Str } -> who

            let main = {} -> do
              let greet = 0
              greet { who = "a" }
            """,
        )
        assertTrue(told[0].startsWith("T0201 @5:3-5:7 `greet` is Int, not a function"), told[0])
        assertTrue(told.contains("4:15-4:15 - `greet` is Int here: this `let` hides the function `greet` declared at line 1"), told.toString())
    }

    @Test
    fun `an operator on a side no impl fits labels the binding that made that side`() {
        val told = one("let x = True\nlet y = x + 1")
        assertTrue(told[0].startsWith("V0402 @2:9-2:9 Cannot use '+' on Bool"), told[0])
        assertTrue(told.contains("1:9-1:12 - `x` is Bool here"), told.toString())
    }

    @Test
    fun `a result no impl gives labels the arm that made it that type`() {
        val told = one(
            """
            type T = | A, B |

            let f = { t, x } -> match t is
              A -> "a"
              B -> x + 1
            """,
        )
        assertTrue(told[0].startsWith("V0408 @5:8-5:12"), told[0])
        assertTrue(told.contains("4:8-4:10 - the `A` arm is Str"), told.toString())
    }

    @Test
    fun `a function passed where an operator takes a value is described by its call, not its type variables`() {
        val told = one("let add = { x, y } -> x + y\n\nlet inc = { x } -> x\nlet r = add { x = 1, y = inc }")
        assertTrue(told[0].endsWith("and here `y` is a function, one called as `f { x = … }`."), told[0])
        assertTrue(told.contains("1:23-1:27 - `+` is used here"), told.toString())
    }

    @Test
    fun `two fields of a constructor given each other's values are reported as swapped, not as an infinite type`() {
        val es = errors(
            """
            type Tree 'a = | Leaf, Node { left: Tree 'a, val: 'a, right: Tree 'a } |

            let insert = { tree, v } -> match tree is
              Leaf -> Node { left = Leaf, val = v, right = Leaf }
              Node { left, val, right } -> Node { left = val, val = left, right }
            """,
        )
        assertEquals(1, es.size, es.map { it.message }.toString())
        val e = es.single()
        assertEquals("`val` must be a whole Tree 'a, but `left` is one of the values a Tree 'a holds", e.message)
        assertEquals("5:57-5:60", at(e.loc))
        assertEquals(listOf("`val` and `left` look swapped"), e.hints)
        val fix = e.fixHints.filterIsInstance<com.mezze.language.parsedast.diagnostics.FixHint.Suggestion>().single()
        assertEquals(listOf("val", "left"), fix.edits.map { it.newText })
    }

    // ---- blame: the place to change ----------------------------------------------

    @Test
    fun `an operator whose right side the body writes as text is the body's fault, reported once in the body`() {
        val told = one(
            """
            let double = { x } -> x * "x"

            let a = double { x = 4 }
            let b = double { x = 5 }
            """,
        )
        assertEquals("V0402 @1:27-1:29 Cannot use '*' on Int and Str", told[0])
        assertTrue(told.any { it.startsWith("3:22-3:22 - `x` is Int here") }, told.toString())
    }

    @Test
    fun `an operator through a call is blamed on the argument whose side is wrong, with the binding that made it`() {
        val told = one(
            """
            let price = { unit, qty } -> unit * qty

            let n = "4"
            let total = price { unit = 3, qty = n }
            """,
        )
        assertEquals("V0402 @4:37-4:37 Cannot use '*' on Int and Str", told[0])
        assertTrue(told.contains("3:9-3:11 - `n` is Str here"), told.toString())
    }

    @Test
    fun `a field the function misreads under a near spelling is reported at the read, with the record labelled`() {
        val es = errors(
            """
            let describe = { order } -> "${'$'}(order.idd) waiting"

            let order = { id = "A-1" }
            let a = describe { order }
            let b = describe { order = { id = "B-2" } }
            """,
        )
        assertEquals(1, es.size, es.map { it.message }.toString())
        val e = es.single()
        assertEquals("1:32-1:40", at(e.loc))
        assertEquals(listOf("3:13-3:26 - the record given for `order` is written here", "1:32-1:40 ^ `order` has no field `idd`"),
            e.labels.map { "${at(it.loc)} ${if (it.primary) "^" else "-"} ${it.message}" })
        val fix = e.fixHints.filterIsInstance<com.mezze.language.parsedast.diagnostics.FixHint.Suggestion>().single()
        assertEquals("order.id", fix.edits.single().newText)
    }

    // ---- one bad field, one error at the field --------------------------------------

    @Test
    fun `one bad field in a list of records is one error at that field`() {
        val told = one(
            """
            type Item = { name: Str, qty: Int }

            let total = { items: [Item] } -> items.map { f = { x } -> x.qty }.sum {}

            let t = total { items = [
              { name = "a", qty = 1 },
              { name = "b", qty = "2" },
              { name = "c", qty = 3 },
            ] }
            """,
        )
        assertEquals("T0201 @7:23-7:25 `qty` must be Int, but this is Str", told[0])
        assertTrue(told.contains("6:23-6:23 - `qty` is Int here"), told.toString())
    }

    @Test
    fun `a constructor's payload field of the wrong type is reported at the field, with its declaration`() {
        val told = one(
            """
            type Shape = | Circle { r: Float }, Rect { w: Float, h: Float } |

            let c = Circle { r = "2.0" }
            """,
        )
        assertEquals("T0201 @3:22-3:26 `r` of `Circle` must be Float, but this is Str", told[0])
        assertTrue(told.contains("1:28-1:32 - `Circle` declares `r` as Float here"), told.toString())
    }

    // ---- the real cause behind a type nothing determines ---------------------------

    @Test
    fun `a misspelled tag is reported as the constructor it misspells`() {
        val told = one(
            """
            let natFunction = { x: Nat } -> x + Truen
            """,
        )
        assertEquals("V0704 @1:37-1:41 `Truen` is not a constructor any type here declares — did you mean `True`?", told[0])
    }

    @Test
    fun `a misspelled method is reported where it is called, not at the call of its function`() {
        val told = one(
            """
            let show = { x } -> x.too_dbg {}

            let s = show { x = 3 }
            """,
        )
        assertEquals("T0206 @1:21-1:29 No method `too_dbg` — did you mean `to_dbg`?", told[0])
    }

    @Test
    fun `a lowercase type name is reported as the type it means`() {
        val told = one("let f = { x: int } -> x + 1")
        assertEquals("T0201 @1:14-1:16 `int` is not a type — did you mean `Int`?", told[0])
    }

    // ---- warnings for code that checks but cannot be what was meant ------------------

    @Test
    fun `text on the right of an arithmetic operator warns, and offers the name in quotes`() {
        val w = warnings("let compute = { x } -> x * \"x\"")
        assertEquals(listOf("W0305 @1:28-1:30 Nothing can be used with `*` and a Str on the right: no type's `*` takes Str, so no call of this code can check"), w)
    }

    @Test
    fun `a misspelled method on a parameter warns with the method it is near`() {
        val w = warnings("let show = { x } -> x.too_dbg {}")
        assertEquals(listOf("W0306 @1:21-1:29 No type has a method `too_dbg` — did you mean `to_dbg`? As written, `too_dbg` is asked of the value as a record field"), w)
    }

    @Test
    fun `a method no near name matches, and arithmetic with numbers, do not warn`() {
        assertEquals(emptyList(), warnings("let f = { x } -> x * 2\nlet g = { r } -> r.frobnicate {}"))
    }
}
