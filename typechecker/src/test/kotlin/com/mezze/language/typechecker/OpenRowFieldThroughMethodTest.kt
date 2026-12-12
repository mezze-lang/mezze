package com.mezze.language.typechecker

import com.mezze.language.ast.prettyPrintType
import com.mezze.language.parser.MezzeParser
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.nio.file.Paths

/**
 * A record field written `<...>` carries whatever its function performs, and what reads it back must say so.
 * `RouteGroup` is written this way: its handlers are stored in a record, and `app` came out as
 * `{ req: Request } -> Response` however much its handlers did — a missing database handler compiled,
 * and failed only when a request arrived.
 *
 * Three things lost the effect, and all three are pinned here. A value ANNOTATED with such a type kept the annotation's
 * rigid row, so the value's own effects bounced off it. A method call did not take its receiver into the join of callbacks that
 * share one row, so handlers added one at a time through methods could not widen each other. And a call that consumes a record
 * of handlers only looked at callbacks passed beside it, never at the ones the receiver holds.
 */
class OpenRowFieldThroughMethodTest {
    private lateinit var parser: MezzeParser
    private lateinit var tc: TypeChecker

    @BeforeEach fun setup() {
        ModuleResolver.clearCache(); TypeChecker.clearCache()
        parser = MezzeParser(); tc = TypeChecker()
    }

    private fun check(src: String) =
        tc.typeCheck(parser.parseParsedModule(src.trimIndent(), "t.mz"), Paths.get("."), enablePrelude = true)

    private fun typeOf(name: String, src: String): String? =
        check(src).getVariableType(name)?.let { prettyPrintType(it) }

    private fun err(src: String): String? =
        try { check(src); null } catch (e: TypeCheckError) { e.message }

    private val table = """
        effect Log where { log: { msg: Str } -> {} <Log> }

        type Entry = { path: Str, handler: {} -> Int <...> }
        type Group = { entries: [Entry] }

        let noisy: {} -> Int <Log> = {} -> do
          Log.log { msg = "hi" }
          1

        let group: Group = { entries = [{ path = "/", handler = noisy }] }

        let call = { g: Group } -> match g.entries.first {} is
          Some { val } -> val.handler {}
          None -> 0
    """

    @Test fun `a value annotated with a record of handlers keeps what the handlers perform`() {
        val t = typeOf("run", "$table\nlet run = {} -> call { g = group }")
        assertNotNull(t)
        assertTrue(t!!.contains("Log"), "the handler's effect must reach whatever calls it, got: $t")
    }

    @Test fun `reading a handler straight off the annotated value carries its effect`() {
        val t = typeOf("run", """
            effect Log where { log: { msg: Str } -> {} <Log> }
            type Job = { handle: {} -> Int <...> }

            let noisy: Job = { handle = {} -> do
              Log.log { msg = "hi" }
              1 }

            let run = {} -> noisy.handle {}
        """)
        assertNotNull(t)
        assertTrue(t!!.contains("Log"), "calling the stored function must show its effect, got: $t")
    }

    @Test fun `calling the stored handler from a function declared pure is refused`() {
        val message = err("""
            effect Log where { log: { msg: Str } -> {} <Log> }
            type Job = { handle: {} -> Int <...> }

            let noisy: Job = { handle = {} -> do
              Log.log { msg = "hi" }
              1 }

            let run: {} -> Int = {} -> noisy.handle {}
        """)
        assertNotNull(message, "a function declared pure must not run a handler that performs Log")
        assertTrue(message!!.contains("Log"), "the refusal must name the effect; got: $message")
    }

    @Test fun `handlers that perform nothing leave the caller pure`() {
        assertNull(err("""
            type Job = { handle: {} -> Int <...> }

            let quiet: Job = { handle = {} -> 1 }

            let run: {} -> Int = {} -> quiet.handle {}
        """))
    }

    @Test fun `a record of handlers that is never called stays pure`() {
        assertNull(err("$table\nlet unused: {} -> Int = {} -> 1"))
    }

    private val methods = """
        effect Log where { log: { msg: Str } -> {} <Log> }
        effect Tick where { tick: {} -> {} <Tick> }

        type Entry = { path: Str, handler: {} -> Int <...> }
        type Group = { entries: [Entry] }

        impl Group where {
          add = { it: 'it, path: Str, handler: {} -> Int <...> } ->
            { entries = it.entries.push { x = { path = path, handler = handler } } },
          first = { it: 'it } -> match it.entries.first {} is
            Some { val } -> val.handler {}
            None -> 0
        }

        let logs: {} -> Int <Log> = {} -> do
          Log.log { msg = "hi" }
          1

        let ticks: {} -> Int <Tick> = {} -> do
          Tick.tick {}
          2

        let empty: Group = { entries = [] }
    """

    @Test fun `a method that calls a stored handler carries the handler's effect`() {
        val t = typeOf("run", """
            $methods
            let one = empty.add { path = "/a", handler = logs }
            let run = {} -> one.first {}
        """)
        assertNotNull(t)
        assertTrue(t!!.contains("Log"), "got: $t")
    }

    @Test fun `handlers added one at a time through methods join their effects`() {
        val t = typeOf("run", """
            $methods
            let one = empty.add { path = "/a", handler = logs }
            let two = one.add { path = "/b", handler = ticks }
            let run = {} -> two.first {}
        """)
        assertNotNull(t)
        assertTrue(t!!.contains("Log") && t.contains("Tick"), "both handlers' effects must show, got: $t")
    }

    @Test fun `the group before a handler is added does not gain its effect`() {
        val t = typeOf("run", """
            $methods
            let one = empty.add { path = "/a", handler = logs }
            let two = one.add { path = "/b", handler = ticks }
            let run = {} -> one.first {}
        """)
        assertNotNull(t)
        assertTrue(t!!.contains("Log") && !t.contains("Tick"), "the earlier group still holds only Log, got: $t")
    }

    @Test fun `a method that only stores a handler performs nothing`() {
        val t = typeOf("build", """
            $methods
            let build = {} -> empty.add { path = "/a", handler = logs }
        """)
        assertNotNull(t)
        assertTrue(!t!!.contains("Log"), "storing a handler is not calling it, got: $t")
    }

    @Test fun `calling a method over stored handlers from a function declared pure is refused`() {
        val message = err("""
            $methods
            let one = empty.add { path = "/a", handler = logs }
            let run: {} -> Int = {} -> one.first {}
        """)
        assertNotNull(message, "a function declared pure must not run a handler that performs Log")
        assertTrue(message!!.contains("Log"), "the refusal must name the effect; got: $message")
    }

    /** Not about routing at all: any declared type that holds functions written `<...>` behaves the same way. */
    @Test fun `a declared type of tasks carries what its tasks perform`() {
        val t = typeOf("run", """
            effect Log where { log: { msg: Str } -> {} <Log> }
            type Task = { name: Str, run: {} -> Int <...> }

            impl Task where {
              go = { it: 'it } -> it.run {}
            }

            let task: Task = { name = "log", run = {} -> do
              Log.log { msg = "hi" }
              1 }

            let run = {} -> task.go {}
        """)
        assertNotNull(t)
        assertTrue(t!!.contains("Log"), "got: $t")
    }

    @Test fun `a declared type of tasks that perform nothing stays pure`() {
        assertNull(err("""
            type Task = { name: Str, run: {} -> Int <...> }

            impl Task where {
              go = { it: 'it } -> it.run {}
            }

            let task: Task = { name = "quiet", run = {} -> 1 }

            let run: {} -> Int = {} -> task.go {}
        """))
    }

    private val routerHead = """
        use std::effects::http::{ router, Request, Response, response_ok_text, not_found }
        effect Log where { log: { msg: Str } -> {} <Log> }
        effect Tick where { tick: {} -> {} <Tick> }

        let logging = {} -> do
          Log.log { msg = "hi" }
          response_ok_text { body = "x" }

        let ticking = {} -> do
          Tick.tick {}
          response_ok_text { body = "y" }
    """.trimIndent()

    /** The real router: the app is as effectful as the routes it holds, however they were added. */
    @Test fun `a router's app performs what every route's handler performs`() {
        val t = typeOf("app", routerHead + "\n" + """
            let app = router { path = "" }
              .get { path = "/", handler = { ... } -> logging {} }
              .get { path = "/tick", handler = { ... } -> ticking {} }
              .otherwise { fallback = { ... } -> not_found { body = "no" } }
        """.trimIndent())
        assertNotNull(t)
        assertTrue(t!!.contains("Log") && t.contains("Tick"), "the routes' effects must both show on the app, got: $t")
    }

    @Test fun `a router whose handlers perform nothing is pure`() {
        val t = typeOf("app", routerHead + "\n" + """
            let app = router { path = "" }
              .get { path = "/", handler = { ... } -> response_ok_text { body = "x" } }
              .otherwise { fallback = { ... } -> not_found { body = "no" } }
        """.trimIndent())
        assertNotNull(t)
        assertTrue(!t!!.contains("Log") && !t.contains("Tick"), "nothing to perform, got: $t")
    }

    @Test fun `a nested group keeps what its routes perform and can be added to`() {
        val t = typeOf("app", routerHead + "\n" + """
            let users = router { path = "/users" }
              .get { path = "/:id", handler = { ... } -> logging {} }
            let app = router { path = "/api" }
              .nest { group = users }
              .get { path = "/tick", handler = { ... } -> ticking {} }
              .otherwise { fallback = { ... } -> not_found { body = "no" } }
        """.trimIndent())
        assertNotNull(t)
        assertTrue(t!!.contains("Log") && t.contains("Tick"), "both the nested and the added route's effects, got: $t")
    }

    /** Where a route is declared pure, a handler that performs something is refused, naming it. */
    @Test fun `a function declared pure that builds the app is not charged for the handlers it stores`() {
        assertNull(err(routerHead + "\n" + """
            let build = {} -> router { path = "" }.get { path = "/", handler = { ... } -> logging {} }
        """.trimIndent()), "storing a handler is not calling it")
    }
}
