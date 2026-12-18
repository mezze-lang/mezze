package com.mezze.language.typechecker

import com.mezze.language.ast.MezzeType
import com.mezze.language.ast.MezzeType.*
import com.mezze.language.ast.TypeIdentity
import com.mezze.language.ast.prettyPrintType
import com.mezze.language.parser.MezzeParser
import com.mezze.language.typechecker.printing.ErrorMessageBuilder
import com.mezze.language.typechecker.printing.Mismatch
import com.mezze.language.typechecker.types.ErrorContext
import com.mezze.language.typedast.Hash
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.nio.file.Paths

/**
 * Values that hold handlers — a record whose fields are functions written `<...>`, like a route table — carry what their
 * handlers perform in their type (fe1691fd8). Two such values side by side in a list, or as the two branches of a match, hold
 * functions whose closed rows differ: one table performs `<WebSocket>`, the other nothing. They join as two such functions
 * on their own always did: the value made holds functions that perform what either's do.
 *
 * Before, the join only looked at a function at the top, so `[router.table {}, route {…}]` was refused with
 * `Seq element at index 1 has type Routes but seq expects Routes` (fixtures/native-server-smoke).
 */
class HeldRowsJoinTest {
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

    private val tables = """
        effect Log where { log: { msg: Str } -> {} <Log> }

        type Table = { run: {} -> Int <...> }

        let make: { f: {} -> Int <...> } -> Table = { f } -> { run = f }

        let quiet = make { f = {} -> 1 }

        let noisy = make { f = {} -> do
          Log.log { msg = "hi" }
          2 }

        let first: { ts: [Table] } -> Int <...> = { ts } -> match ts.first {} is
          Some { val } -> val.run {}
          None -> 0
    """.trimIndent()

    @Test fun `a list of tables whose handlers perform different effects is accepted`() {
        assertNull(err("$tables\nlet both = [noisy, quiet]"))
        assertNull(err("$tables\nlet both = [quiet, noisy]"))
    }

    /** Every effect named on a function anywhere in [t]. */
    private fun performed(t: MezzeType, into: MutableSet<String> = mutableSetOf()): Set<String> {
        when (t) {
            is FunctionType -> { t.effects?.let { into += it.allEffectNames }; performed(t.paramType, into); performed(t.returnType, into) }
            is RecordType -> t.fields.values.forEach { performed(it, into) }
            is TypeApplication -> t.args.forEach { performed(it, into) }
            else -> Unit
        }
        return into
    }

    @Test fun `the joined list's handlers perform what either's do`() {
        // Printed, the list is `[Table]`: the row is inside the name, so it is looked for in the type itself.
        val t = check("$tables\nlet both = [quiet, noisy]").getVariableType("both")
        assertNotNull(t)
        assertTrue("Log" in performed(t!!), "the list holds a handler that performs Log, so its type must say so; got: $t")
    }

    @Test fun `calling a handler from the joined list performs its effect`() {
        val t = typeOf("run", "$tables\nlet run = {} -> first { ts = [quiet, noisy] }")
        assertNotNull(t)
        assertTrue(t!!.contains("Log"), "the effect of the noisy handler must reach the caller; got: $t")
    }

    @Test fun `a function declared pure may not run a handler from the joined list`() {
        val message = err("$tables\nlet run: {} -> Int = {} -> first { ts = [quiet, noisy] }")
        assertNotNull(message, "the join must not launder Log away")
        assertTrue(message!!.contains("Log"), "the refusal must name the effect; got: $message")
    }

    @Test fun `two branches giving tables with different effects join too`() {
        assertNull(err("$tables\nlet pick = { b: Bool } -> match b is\n  True -> quiet\n  False -> noisy"))
    }

    @Test fun `tables that differ in a field's type are still refused`() {
        assertNotNull(err("""
            type A = { run: {} -> Int <...> }
            type B = { run: {} -> Str <...> }
            let a: A = { run = {} -> 1 }
            let b: B = { run = {} -> "x" }
            let both = [a, b]
        """))
    }

    /** The shape of fixtures/native-server-smoke: a router's table holding a socket handler beside a plain route. */
    @Test fun `a router table with a socket handler sits in a list beside a route`() {
        assertNull(err("""
            use std::effects::http::{ route, routes, router, not_found, messages, WebSocket }

            let echo = router { path = "" }.websocket { path = "/echo", handler = { m, socket } ->
                messages { socket = socket, init = {}, f = { acc, msg } -> do
                    WebSocket.send { socket = socket, msg = msg }
                    {} } }

            let ticks = route { method = Get, path = "/ticks", handler = { m } -> not_found { body = "x" } }

            let table = routes { of = [echo.table {}, ticks] }
        """))
    }

    /** Two types that print alike and are not one type: the message says where they differ, not only `Routes` twice. */
    @Test fun `a mismatch between two types printed alike says what differs`() {
        val id = TypeIdentity.Declared(Hash("7".repeat(64)), "Routes")
        fun routes(row: EffectRow?) = RecordType(
            linkedMapOf("run" to FunctionType(RecordType(emptyMap()), IntType, row)),
            identity = id,
        )
        val given = routes(null)
        val asked = routes(EffectRow(setOf("WebSocket")))
        val worded = ErrorMessageBuilder.word(
            given, asked, null, ErrorContext.SeqElement(1), Mismatch("expected Routes, but this is Routes", given, asked),
        )
        assertEquals("this element is Routes, but the list's elements are Routes", worded.message)
        val difference = worded.hints.joinToString("\n")
        assertTrue(difference.contains("`run`") && difference.contains("<WebSocket>"), "the row that differs must be named; got: $difference")
    }

    @Test fun `a mismatch between types printed differently is worded as before`() {
        val given: MezzeType = IntType
        val asked: MezzeType = StringType
        val message = ErrorMessageBuilder.generateBetterErrorMessage(
            given, asked, null, ErrorContext.SeqElement(1), Mismatch("expected Str, but this is Int", given, asked),
        )
        assertEquals("this element is Int, but the list's elements are Str", message)
    }
}
