package com.mezze.language.typechecker

import com.mezze.language.parser.MezzeParser
import com.mezze.language.truffleir.DictMethodCallIR
import com.mezze.language.truffleir.FunctionIR
import com.mezze.language.truffleir.MakeRecordIR
import com.mezze.language.truffleir.NodeIR
import com.mezze.language.truffleir.transformChildren
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import java.nio.file.Paths

/**
 * A function over an open record with an ability — `{ r: { name: Str, ...'r } } with Label { name: Str, ...'r } -> Str`,
 * inferred or written — is specialised per record its callers pass, as an `'a` function is per type: a copy taking no
 * dictionary exists for each record (USER 2026-12-13).
 *
 * It was not: lowering gave the record a type variable for dictionary passing and left it out of the declaration's type
 * parameters, because specialisation read the variable off the call's types, where the rows the call's inference left
 * open are closed — `{ name: Str }` for `{ name, age }` — and that record chose Owner's impl for a Person. The variable is
 * now bound to the whole record the call's argument is. OpenRecordAbilityRuntimeTest runs these and checks which impl ran.
 */
class OpenRecordAbilitySpecialisationTest {

    private val header = """
        ability Label for 'a where {
          label : {it: 'a} -> Str
        }
        pub type Person = { name: Str, age: Int }
        pub type Owner = { name: Str }
        impl Label for Person where { label = {it} -> "person $(it.name)" }
        impl Label for Owner where { label = {it} -> "owner $(it.name)" }
    """.trimIndent()

    /** Each function form: its definition. Big enough not to be inlined, so a copy is a specialisation and nothing else. */
    private val forms = listOf(
        "inferred" to "{ r } -> \"$(r.name) $(r.label {}) $(r.name) $(r.label {}) $(r.name)\"",
        "written bare" to "{ r: { name: Str, ... } } -> \"$(r.name) $(r.label {}) $(r.name) $(r.label {}) $(r.name)\"",
        "written named" to "{ r: { name: Str, ...'r } } -> \"$(r.name) $(r.label {}) $(r.name) $(r.label {}) $(r.name)\"",
        "annotated" to ": { r: { name: Str, ...'r } } with Label { name: Str, ...'r } -> Str = { r } -> \"$(r.name) $(r.label {}) $(r.name) $(r.label {}) $(r.name)\"",
    )

    private fun src(def: String) = header + "\n" + (if (def.startsWith(":")) "let show$def" else "let show = $def") + "\n" +
        "let main = {} -> \"$(show { r = { name = \"a\", age = 1 } }) $(show { r = { name = \"b\" } })\"\n"

    private fun userFns(src: String): List<FunctionIR> =
        TypeChecker().typeCheck(MezzeParser().parseParsedModule(src, "p.mz"), Paths.get("."), true, null)
            .loweredFunctions.filter { it.sourceFile == "p.mz" }

    private fun count(node: NodeIR, f: (NodeIR) -> Unit) {
        f(node)
        node.transformChildren { child -> count(child, f); child }
    }

    /** A call through a dictionary slot, or a `__dict_` field handed to a callee, in [fn]'s own body. */
    private fun dictPlumbing(fn: FunctionIR): Int {
        var n = 0
        count(fn.body) { node ->
            if (node is DictMethodCallIR) n++
            if (node is MakeRecordIR) n += node.fields.count { it.name.startsWith("__dict_") }
        }
        return n
    }

    /**
     * Through a caller that is general itself, and with the record passed in the entry's own expression: the caller is
     * specialised per record too, and its call of `show` goes to `show`'s copy for that record. A call inside the general
     * caller was specialised at the record with its open rows closed (`{ name: Str }`) — through the entry function's copy
     * of the caller's body, and through the solver's arrow for the call — and that copy, Owner's, ran for a Person.
     */
    @TestFactory
    fun `a general caller is specialised per record, and calls the callee's copy for it`(): List<DynamicTest> = forms.map { (form, def) ->
        DynamicTest.dynamicTest("[$form]") {
            val program = header + "\n" + (if (def.startsWith(":")) "let show$def" else "let show = $def") + "\n" +
                "let g = { r } -> show { r }\n" +
                "\"$(g { r = { name = \"a\", age = 1 } }) $(g { r = { name = \"b\" } })\"\n"
            val fns = userFns(program)
            val copies = fns.filter { it.name != "show" && it.name != "g" && it.paramNames == listOf("r") && dictPlumbing(it) == 0 }
            assertTrue(copies.size >= 4, "expected copies of `g` and of `show` per record; functions: ${fns.map { it.name + it.paramNames + " dict=" + dictPlumbing(it) }}")
            // A copy given no impl reads `label` as a field of the record, which it is not ("Field not found: label" when run).
            var reads = 0
            for (f in fns) count(f.body) { n -> if (n is com.mezze.language.truffleir.ReadFieldIR && n.fieldName == "label") reads++ }
            assertTrue(reads == 0, "$reads read(s) of `label` as a field: a copy was made with no impl for its record")
        }
    }

    @TestFactory
    fun `each call is specialised for its whole record`(): List<DynamicTest> = forms.map { (form, def) ->
        // (Whether `main` passes a dictionary is not asked: unspecialised, it hands it over positionally, which no
        // `__dict_` field shows — see ChainedOpMonoTest.)
        DynamicTest.dynamicTest("[$form] a copy taking no dictionary exists for each record") {
            val fns = userFns(src(def))
            // A specialised copy takes the record alone and calls no dictionary; the generic `show` is still there with its slot.
            val copies = fns.filter { it.name != "show" && it.paramNames == listOf("r") && dictPlumbing(it) == 0 }
            assertTrue(copies.size >= 2, "expected a specialised copy of `show` per record (Person, Owner); functions: ${fns.map { it.name + it.paramNames + " dict=" + dictPlumbing(it) }}")
        }
    }
}
