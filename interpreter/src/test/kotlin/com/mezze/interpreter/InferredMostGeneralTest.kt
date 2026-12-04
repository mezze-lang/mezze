package com.mezze.interpreter

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * Programs inference once refused for want of an annotation, a declaration order or a type known sooner. Each is typed
 * at its most general type with nothing more written, and runs.
 */
class InferredMostGeneralTest {
    private fun run(src: String): Any? = MezzeTestHelper.run(src.trimIndent())

    @Test
    fun `a performer's operation calls a function that installs the performer`() = assertEquals(
        42L,
        run("""
            effect Tick where { tick: {} -> Int <Tick> }
            impl Tick for P where { tick = {} -> cont.resume { val = helper { n = 0 } + 41 } }
            let helper = { n } -> if n > 0 then perform P in Tick.tick {} else 1
            let main = {} -> helper { n = 1 }
            main {}
        """),
    )

    @Test
    fun `a performer in a ring with two functions performs what its operation performs besides`() = assertEquals(
        13L,
        run("""
            effect Tick where { tick: {} -> Int <Tick> }
            effect Count where { count: {} -> Int <Count> }
            impl Tick for P where { tick = {} -> do
              let c = Count.count {}
              cont.resume { val = down { n = 0 } + c } }
            let down = { n } -> if n > 0 then (perform P in Tick.tick {}) + up { n = n - 1 } else 1
            let up = { n } -> if n > 0 then down { n } else 1
            impl Count for Five where { count = {} -> cont.resume { val = 5 } }
            let main = {} -> perform Five in down { n = 2 }
            main {}
        """),
    )

    @Test
    fun `a local function's open row is the enclosing function's when its body calls that function's callback`() = assertEquals(
        64L,
        run("""
            effect Tick where { tick: {} -> Int <Tick> }
            impl Tick for One where { tick = {} -> cont.resume { val = 20 } }
            let f: { g: {} -> Int <...> } -> Int <...> = { g } -> do
              let h: { k: {} -> Int <...> } -> Int <...> = { k } -> g {} + k {}
              h { k = g } + h { k = {} -> 1 }
            perform One in f { g = {} -> Tick.tick {} + 1 }
        """),
    )

    @Test
    fun `a local function with an open row of its own is used at each callback's row`() = assertEquals(
        43L,
        run("""
            effect Tick where { tick: {} -> Int <Tick> }
            impl Tick for One where { tick = {} -> cont.resume { val = 20 } }
            let f: { g: {} -> Int <...> } -> Int <...> = { g } -> do
              let h: { k: {} -> Int <...> } -> Int <...> = { k } -> k {}
              h { k = {} -> 1 } + h { k = g } + h { k = {} -> Tick.tick {} }
            perform One in f { g = {} -> Tick.tick {} + 2 }
        """),
    )

    private val needy = """
        ability A for 'a where { op: {it: 'a} -> Bool }
        impl A for List 'e where { op = {it} -> match it is
          Cons { head, tail } -> head == head
          Nil -> False }
    """.trimIndent()

    @Test
    fun `a function written before the impl it uses is given what the impl's bodies need`() {
        val ability = needy.substringBefore("\n")
        val impl = needy.substringAfter("\n")
        val f = "let f = { x } -> (Cons { head = x, tail = Nil }).op {}"
        val main = "\"$(f { x = 1 }.to_dbg {})/$(f { x = \"a\" }.to_dbg {})\""
        assertEquals("True/True", run("$ability\n$f\n$impl\n$main"))
        assertEquals("True/True", run("$ability\n$impl\n$f\n$main"))
    }

    @Test
    fun `two methods that call each other, one needing an ability of the impl's variable`() = assertEquals(
        "ne/b:3/b:\"x\"",
        run("""
            type Box 'a = { v: 'a, w: 'a }
            impl Box 'a where {
              a = { it, n } -> if n > 2 then "b:$(it.v.to_dbg {})" else it.b { n = n + 1 },
              b = { it, n } -> if it.v == it.w then it.a { n = n + 1 } else "ne"
            }
            let f = { x: Box 'a } -> x.a { n = 0 }
            let g = { x: Box 'a } -> x.b { n = 0 }
            let one: Box Int = { v = 3, w = 4 }
            let two: Box Int = { v = 3, w = 3 }
            let three: Box Str = { v = "x", w = "x" }
            "$(f { x = one })/$(g { x = two })/$(f { x = three })"
        """),
    )

    @Test
    fun `a method that calls itself and needs an ability of the impl's variable`() = assertEquals(
        3L,
        run("""
            type Box 'a = { v: 'a, w: 'a }
            impl Box 'a where {
              steps = { it, n } -> if it.v == it.w || n > 2 then n else it.steps { n = n + 1 }
            }
            let b: Box Str = { v = "x", w = "y" }
            b.steps { n = 0 }
        """),
    )

    @Test
    fun `a scope hook calls the callback its performer is given, and the perform site performs what that callback does`() = assertEquals(
        27L,
        run("""
            effect Tick where { tick: {} -> Int <Tick> }
            effect Res where { get: {} -> Int <Res> }
            impl Tick for One where { tick = {} -> cont.resume { val = 20 } }
            impl Res for Scoped { f: {} -> { a: Int } <...> } where {
              initialize_scope = {} -> f {},
              finalize_scope = {} -> {},
              get = {} -> cont.resume { val = scope.a }
            }
            let plain = {} -> perform Scoped { f = {} -> { a = 7 } } in Res.get {}
            let ticking = {} -> perform Scoped { f = {} -> { a = Tick.tick {} } } in Res.get {}
            plain {} + (perform One in ticking {})
        """),
    )

    @Test
    fun `a method on a receiver settled later performs what that type's method performs`() = assertEquals(
        "23/9",
        run("""
            effect Tick where { tick: {} -> Int <Tick> }
            impl Tick for One where { tick = {} -> cont.resume { val = 20 } }
            type Box = { v: Int }
            type Bag = { w: Int }
            impl Box where { total = {it} -> Tick.tick {} }
            impl Bag where { total = {it} -> it.w }
            let want = { b: Box } -> b.v
            let wantb = { b: Bag } -> b.w
            let f = { x } -> do
              let r = x.total {}
              let z = want { b = x }
              r + z
            let g = { x } -> do
              let r = x.total {}
              let z = wantb { b = x }
              r + z + 1
            let box: Box = { v = 3 }
            let bag: Bag = { w = 4 }
            let main = {} -> do
              let a = perform One in f { x = box }
              "$(a.to_str {})/$((g { x = bag }).to_str {})"
            main {}
        """),
    )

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
    fun `records holding a newtype with its own equality are compared by it, beside a group still being built`() {
        assertEquals(true, run("$tens\nlet same = {} -> { n = Tens.(11), t = A } == { n = Tens.(12), t = A }\nsame {}"))
        assertEquals(false, run("$tens\nlet other = {} -> { n = Tens.(11), t = A } == { n = Tens.(21), t = A }\nother {}"))
        val given = "$tens\nlet given = { x } -> { n = Tens.(11), t = x } == { n = Tens.(19), t = A }\n"
        assertEquals(true, run(given + "given { x = A }"))
    }

    @Test
    fun `records holding a newtype and an option are compared field by field`() {
        assertEquals(true, run("$tens\nlet same = {} -> { n = Tens.(11), t = Some { val = A } } == { n = Tens.(12), t = Some { val = A } }\nsame {}"))
        assertEquals(false, run("$tens\nlet other = {} -> { n = Tens.(11), t = Some { val = A } } == { n = Tens.(12), t = None }\nother {}"))
        assertEquals(false, run("$tens\nlet other = {} -> { n = Tens.(11), t = Some { val = A } } == { n = Tens.(21), t = Some { val = A } }\nother {}"))
    }

    @Test
    fun `records holding a newtype and a declared variant are compared by the newtype's equality`() {
        val t = "$tens\ntype T = | A, B |\n"
        assertEquals(true, run(t + "let a: T = A\nlet same = {} -> { n = Tens.(11), t = a } == { n = Tens.(12), t = a }\nsame {}"))
        assertEquals(false, run(t + "let a: T = A\nlet b: T = B\nlet other = {} -> { n = Tens.(11), t = a } == { n = Tens.(12), t = b }\nother {}"))
        assertEquals(false, run(t + "let a: T = A\nlet other = {} -> { n = Tens.(11), t = a } == { n = Tens.(21), t = a }\nother {}"))
    }

    @Test
    fun `records holding a newtype and a list of tags are compared by the newtype's equality`() {
        assertEquals(true, run("$tens\nlet same = {} -> { n = Tens.(11), t = [A] } == { n = Tens.(12), t = [A] }\nsame {}"))
        assertEquals(false, run("$tens\nlet other = {} -> { n = Tens.(11), t = [A] } == { n = Tens.(21), t = [A] }\nother {}"))
    }

    @Test
    fun `an impl's operation compares a generic type whose argument has only structural equality`() {
        val w = """
            type W = { t: Option (| A, B |) }
            impl W where { same = {it, r: W} -> it.t == r.t }
            let f = { x: Option (| A, B |), y: Option (| A, B |) } -> do
              let w: W = { t = x }
              let v: W = { t = y }
              w.same { r = v }
        """.trimIndent()
        assertEquals(true, run("$w\nf { x = Some { val = A }, y = Some { val = A } }"))
        assertEquals(false, run("$w\nf { x = Some { val = A }, y = Some { val = B } }"))
        assertEquals(false, run("$w\nf { x = Some { val = A }, y = None }"))
    }

    @Test
    fun `a variable nothing ever settles does not keep a newtype's equality from the records around it`() {
        fun eq(a: String, b: String) = run("$tens\nlet same = {} -> $a == $b\nsame {}")
        assertEquals(true, eq("{ n = Tens.(11), t = Ok { val = 1 } }", "{ n = Tens.(12), t = Ok { val = 1 } }"))
        assertEquals(false, eq("{ n = Tens.(11), t = Ok { val = 1 } }", "{ n = Tens.(12), t = Ok { val = 2 } }"))
        assertEquals(false, eq("{ n = Tens.(11), t = Ok { val = 1 } }", "{ n = Tens.(21), t = Ok { val = 1 } }"))
        assertEquals(true, eq("{ n = Tens.(11), t = None }", "{ n = Tens.(12), t = None }"))
        assertEquals(true, eq("{ n = Tens.(11), t = [] }", "{ n = Tens.(12), t = [] }"))
        assertEquals(true, eq("{ a = Ok { val = Tens.(11) }, b = 1 }", "{ a = Ok { val = Tens.(12) }, b = 1 }"))
        assertEquals(true, eq("{ a = { n = Tens.(11), t = None } }", "{ a = { n = Tens.(12), t = None } }"))
        assertEquals(true, eq("[{ n = Tens.(11), t = None }]", "[{ n = Tens.(12), t = None }]"))
        assertEquals(true, eq("Some { val = { n = Tens.(11), t = None } }", "Some { val = { n = Tens.(12), t = None } }"))
        assertEquals(false, run("$tens\nlet differ = {} -> { n = Tens.(11), t = Ok { val = 1 } } != { n = Tens.(12), t = Ok { val = 1 } }\ndiffer {}"))
        assertEquals(true, run("$tens\nlet f = {} -> do\n  let b = { n = Tens.(11), t = None } == { n = Tens.(12), t = None }\n  b\nf {}"))
        assertEquals(true, run("$tens\n{ n = Tens.(11), t = Ok { val = 1 } } == { n = Tens.(12), t = Ok { val = 1 } }"))
    }

    @Test
    fun `a function comparing records that hold a newtype and its parameter asks each caller for that record's equality`() {
        val given = "$tens\nlet given = { x, y } -> { n = Tens.(11), t = x } == { n = Tens.(19), t = y }\n"
        assertEquals("True/False/True", run(given + "\"$((given { x = 1, y = 1 }).to_dbg {})/$((given { x = 1, y = 2 }).to_dbg {})/$((given { x = None, y = None }).to_dbg {})\""))
        val local = "$tens\nlet f = { x } -> do\n  let b = { n = Tens.(11), t = x } == { n = Tens.(12), t = x }\n  b\n"
        assertEquals("True/True", run(local + "\"$((f { x = 1 }).to_dbg {})/$((f { x = \"a\" }).to_dbg {})\""))
    }

    @Test
    fun `a group of constructors still being built is, for every comparison, the constructors it has`() {
        assertEquals(true, run("let f = {} -> Some { val = A } == Some { val = A }\nf {}"))
        assertEquals(false, run("let f = {} -> Some { val = A } == Some { val = B }\nf {}"))
        assertEquals(true, run("let f = {} -> { n = 1, t = Some { val = A } } == { n = 1, t = Some { val = A } }\nf {}"))
        assertEquals(false, run("let f = {} -> { n = 1, t = Some { val = A } } == { n = 1, t = Some { val = B } }\nf {}"))
        assertEquals(true, run("let f = {} -> [A] == [A]\nf {}"))
        assertEquals(true, run("let g = { x } -> x == A\ng { x = A }"))
        assertEquals(true, run("Some { val = A } == Some { val = A }"))
    }

    @Test
    fun `an operation given two callbacks performs what each of them does`() = assertEquals(
        21L,
        run("""
            use std::effects::parallel::{ Parallel, LoomParallel }
            effect Tick where { tick: {} -> Int <Tick> }
            impl Tick for One where { tick = {} -> cont.resume { val = 20 } }
            let f = {} -> Parallel.join { l = {} -> Tick.tick {}, r = {} -> 1 }
            let main = {} -> do
              let both = perform LoomParallel in perform One in f {}
              both.l + both.r
            main {}
        """),
    )
}
