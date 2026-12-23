package com.mezze.language.typechecker

import com.mezze.language.parser.MezzeParser
import com.mezze.language.truffleir.CallDirectIR
import com.mezze.language.truffleir.CallIndirectScalarIR
import com.mezze.language.truffleir.InlineBinaryOpIR
import com.mezze.language.truffleir.ReadLocalIR
import com.mezze.language.truffleir.FunctionIR
import com.mezze.language.truffleir.IfIR
import com.mezze.language.truffleir.MakeRecordIR
import com.mezze.language.truffleir.NodeIR
import com.mezze.language.truffleir.ReadFieldIR
import com.mezze.language.truffleir.transformChildren
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Paths

/**
 * A parameter only ever FIELD-READ becomes one parameter per field, and the
 * record its callers built stops existing.
 *
 * THE SHAPE is the ordinary functional loop, where the state is a record:
 *
 *     let go = { st } ->
 *       if st.i <= 0 then st.acc
 *       else go { st = { i = st.i - 1, acc = st.acc + st.i } }
 *
 * One record per iteration, allocated by the caller and destructured by the
 * callee, which is the same function. MEASURED on `bench/cases/recordcost`
 * kernel 2 at 2 769 ps/iter with 25 young collections against 233 ps and 2 for
 * the same loop carrying `i` and `acc` positionally.
 *
 * WHAT THESE ASSERT. The parameter list is the direct evidence — two parameters
 * where there was one, named for the fields — and the self call carrying
 * positional arguments rather than a record is what makes the loop eligible for
 * `FusedLongTailLoop`. `MEZZE_TRACE_SELFTAIL` confirms the tier goes
 * `params=1 tier=not-fused` → `params=2 tier=FUSED`, but a tier is not
 * something a lowering test can read, so these assert the shape the tier
 * matches on.
 *
 * THE REFUSALS ARE WHERE THE RISK IS, because changing a function's arity is
 * sound only if every caller changes with it. A bare use of the parameter, a
 * caller whose field set differs, a closure that escapes — each has to leave
 * the function alone, and the last three cases pin that.
 *
 * ONE REFUSAL HAD TO BE RELAXED, carefully: every recursive local lambda
 * captures the slot it is stored in, so that it can call itself through its own
 * value. A capture reads the slot, so the "slot is only ever called" check
 * refused every recursive loop — the entire point of the pass. That capture is
 * dead by construction when the self-calls are direct, and the pass now allows
 * exactly that case: the candidate's OWN closure, whose body never reads the
 * capture index it occupies.
 */
class ParamScalarizationTest {

    private fun lower(src: String): List<FunctionIR> =
        TypeChecker().typeCheck(
            MezzeParser().parseParsedModule(src.trimIndent(), "p.mz"),
            Paths.get("."), true, null,
        ).loweredFunctions

    private fun userFns(src: String) = lower(src).filter { it.sourceFile == "p.mz" }

    /** The loop body: the lambda whose parameters came from `st`. */
    private fun loopFns(src: String) = userFns(src).filter { fn ->
        fn.paramNames.any { it.startsWith("st") }
    }

    private fun count(node: NodeIR, f: (NodeIR) -> Unit) {
        f(node)
        node.transformChildren { child -> count(child, f); child }
    }

    private val recordState = """
        let main = { n } -> do
          let go = { st } ->
            if st.i <= 0 then st.acc
            else go { st = { i = st.i - 1, acc = st.acc + st.i } }
          go { st = { i = n, acc = 0 } }
    """

    @Test
    fun `a record-only-field-read parameter becomes one parameter per field`() {
        val fns = loopFns(recordState)
        assertTrue(fns.isNotEmpty(), "no loop body found")
        assertTrue(
            fns.all { it.paramNames == listOf("st__i", "st__acc") },
            "parameters were not expanded: " + fns.map { it.paramNames },
        )
    }

    @Test
    fun `and its self call carries the fields positionally`() {
        // What the fused tail-loop tier matches on: the branch is the self call
        // with one argument per parameter, and no record anywhere in the body.
        val fns = loopFns(recordState)
        assertTrue(fns.isNotEmpty(), "no loop body found")
        for (fn in fns) {
            val body = fn.body as? IfIR
            assertTrue(body != null, "the loop body is no longer an if")
            val call = (body!!.elseBr as? CallDirectIR) ?: (body.thenBr as? CallDirectIR)
            assertTrue(call != null, "the branch is not a bare self call")
            assertTrue(call!!.args.size == 2, "the self call carries ${call.args.size} args, not 2")
            var records = 0
            count(fn.body) { if (it is MakeRecordIR) records++ }
            // The remaining record, if any, belongs to an ability op's argument
            // (`acc.add { r = … }`), never to the state.
            var stateReads = 0
            count(fn.body) { if (it is ReadFieldIR && it.fieldName in setOf("i", "acc")) stateReads++ }
            assertTrue(stateReads == 0, "a state field read survived: $stateReads")
        }
    }

    @Test
    fun `a parameter SPREAD with every field overridden is still expanded`() {
        // A spread is a bare use of the whole record, so it would normally
        // disqualify the parameter — and the type agrees: the row came back
        // `closed=false fields=[i, acc]`, so the TYPE permits more fields and
        // cannot authorise dropping it.
        //
        // The pass can, because it checks every call site and they all pass
        // exactly `{ i, acc }`. By induction over them the parameter only ever
        // holds a record with those two fields, so the spread carries nothing.
        // The whole-program check closes the row by PROOF rather than by
        // annotation — which matters, since annotating `st` does not even
        // help: the type then arrives as an unresolved `TypeApplication(St)`.
        val src = """
            let main = { n } -> do
              let go = { st } ->
                if st.i <= 0 then st.acc
                else go { st = { ...st, i = st.i - 1, acc = st.acc + st.i } }
              go { st = { i = n, acc = 0 } }
        """
        val fns = loopFns(src)
        assertTrue(fns.isNotEmpty(), "no loop body found")
        assertTrue(
            fns.all { it.paramNames == listOf("st__i", "st__acc") },
            "the spread form was not expanded: " + fns.map { it.paramNames },
        )
        for (fn in fns) {
            var spreads = 0
            count(fn.body) { node ->
                if (node is MakeRecordIR) {
                    spreads += node.fields.count { it.name == "__spread__" }
                }
            }
            assertTrue(spreads == 0, "a spread survived: $spreads")
        }
    }

    @Test
    fun `a parameter SPREAD with a field left over is expanded, the field carried by its parameter`() {
        // REPLACES "…with a field left over is refused" (2026-12-18). That test pinned
        // the refusal on the reasoning that `acc`, not given beside the spread, could
        // only come from the spread, "so expanding would lose it". It is not lost: by
        // the same whole-program induction that closes the row, the spread supplies
        // exactly the value the parameter already holds, and after expansion that
        // value is a parameter of its own. The self call must pass it THROUGH.
        val src = """
            let main = { n } -> do
              let go = { st } ->
                if st.i <= 0 then st.acc
                else go { st = { ...st, i = st.i - 1 } }
              go { st = { i = n, acc = 0 } }
        """
        val fns = loopFns(src)
        assertTrue(fns.isNotEmpty(), "no loop body found")
        assertTrue(fns.all { it.paramNames == listOf("st__i", "st__acc") },
            "a live spread was not expanded: " + fns.map { it.paramNames })
        for (fn in fns) {
            var spreads = 0; var records = 0
            count(fn.body) { node ->
                if (node is MakeRecordIR) { records++; spreads += node.fields.count { it.name == "__spread__" } }
            }
            assertTrue(spreads == 0, "a spread survived: $spreads")
            // The carried field: the self call's SECOND argument is the parameter that
            // holds `acc`, read as it stands. `st__acc` is the second expanded slot.
            val body = fn.body as IfIR
            val call = (body.elseBr as? CallDirectIR) ?: (body.thenBr as CallDirectIR)
            assertTrue(call.args.size == 2, "the self call carries ${call.args.size} args, not 2")
            val carried = call.args[1]
            assertTrue(carried is ReadLocalIR && carried.slot == fn.captureSlots.size + 1,
                "the un-overridden field is not passed through from its own parameter: $carried")
        }
    }

    // ==================== a record BESIDE other parameters (2026-12-18) ====================

    private val besideOthers = """
        let main = { n } -> do
          let go = { i, acc, r } ->
            if i <= 0 then acc + r.a
            else go { i = i - 1, acc = acc + r.a, r = { ...r, a = i } }
          go { i = n, acc = 0, r = { a = 0, b = 7 } }
    """

    private fun fnsWith(src: String, param: String) = userFns(src).filter { fn -> fn.paramNames.any { it.startsWith(param) } && fn.name == "lambda" && fn.paramNames.size > 1 }

    @Test
    fun `a record carried beside other parameters is expanded in place`() {
        // `bench/cases/recsplit` row 13: 3 199 ps an iteration against 427 for the same
        // update written field by field. The pass took only a function whose SINGLE
        // parameter was the record.
        val fns = fnsWith(besideOthers, "r")
        assertTrue(fns.isNotEmpty(), "no loop body found: " + userFns(besideOthers).map { it.name to it.paramNames })
        assertTrue(fns.all { it.paramNames == listOf("i", "acc", "r__a", "r__b") },
            "the record parameter was not expanded in place: " + fns.map { it.paramNames })
        for (fn in fns) {
            var records = 0; var fieldReads = 0
            count(fn.body) { node ->
                if (node is MakeRecordIR && node.fields.any { it.name == "__spread__" || it.name == "a" || it.name == "b" }) records++
                if (node is ReadFieldIR && node.fieldName in setOf("a", "b")) fieldReads++
            }
            assertTrue(records == 0, "the carried record is still built: $records")
            assertTrue(fieldReads == 0, "a field read of the record survived: $fieldReads")
            val body = fn.body as IfIR
            val call = (body.elseBr as? CallDirectIR) ?: (body.thenBr as CallDirectIR)
            assertTrue(call.args.size == 4, "the self call carries ${call.args.size} args, not 4")
            // `b` is never written: it must arrive as the parameter that holds it, the
            // FOURTH slot after the captures.
            val b = call.args[3]
            assertTrue(b is ReadLocalIR && b.slot == fn.captureSlots.size + 3, "`b` is not passed through: $b")
        }
    }

    @Test
    fun `the caller passes the record's fields positionally, beside the others`() {
        val main = userFns(besideOthers).filter { it.paramNames == listOf("n") }
        assertTrue(main.isNotEmpty(), "no caller found")
        for (fn in main) {
            var seen = 0
            count(fn.body) { node ->
                if (node is CallIndirectScalarIR) {
                    seen++
                    assertTrue(node.args.size == 4, "the outer call carries ${node.args.size} args, not 4")
                    assertTrue(node.argFieldNames == listOf("i", "acc", "r__a", "r__b"),
                        "the outer call's names were not spliced: ${node.argFieldNames}")
                    assertTrue(node.args.none { it is MakeRecordIR }, "the outer call still builds the record")
                }
            }
            assertTrue(seen > 0, "the outer call is no longer a scalar indirect call")
        }
    }

    @Test
    fun `a parameter AFTER the record keeps its meaning`() {
        // The record is the FIRST of three parameters here, so the two after it move
        // up by one slot. A wrong renumbering would read `r__b` where `acc` was meant.
        val src = """
            let main = { n } -> do
              let go = { r, i, acc } ->
                if i <= 0 then acc + r.a
                else go { r = { ...r, a = i }, i = i - 1, acc = acc + r.a }
              go { r = { a = 0, b = 7 }, i = n, acc = 0 }
        """
        val fns = fnsWith(src, "r")
        assertTrue(fns.isNotEmpty(), "no loop body found")
        assertTrue(fns.all { it.paramNames == listOf("r__a", "r__b", "i", "acc") },
            "not expanded in place: " + fns.map { it.paramNames })
        for (fn in fns) {
            val base = fn.captureSlots.size
            val body = fn.body as IfIR
            val cond = body.cond as InlineBinaryOpIR
            val read = cond.left
            assertTrue(read is ReadLocalIR && read.slot == base + 2, "`i` is read from the wrong slot: $read")
        }
    }

    @Test
    fun `call sites that disagree about the fields split on the fields they share`() {
        // 2026-12-22, was "refuse": the parameter is only field-read and spread into its own self call, so a
        // field outside the intersection is never observed, and the site's inert extra `c = 1` is dropped.
        val src = """
            let main = { n } -> do
              let go = { i, r } ->
                if i <= 0 then r.a
                else go { i = i - 1, r = { ...r, a = i } }
              go { i = n, r = { a = 0, b = 7 } } + go { i = n, r = { a = 0, b = 7, c = 1 } }
        """
        val fns = fnsWith(src, "r")
        assertTrue(fns.isNotEmpty() && fns.all { it.paramNames == listOf("i", "r__a", "r__b") },
            "not split on the shared fields: " + fns.map { it.paramNames })
    }

    @Test
    fun `an extra field computed by a call refuses`() {
        // Dropping the field would drop the call. A recursive function, so no pass inlines it to a literal.
        val src = """
            let count = { k } -> if k <= 0 then 0 else 1 + count { k = k - 1 }
            let main = { n } -> do
              let go = { i, r } ->
                if i <= 0 then r.a
                else go { i = i - 1, r = { ...r, a = i } }
              go { i = n, r = { a = 0, b = 7 } } + go { i = n, r = { a = 0, b = 7, c = count { k = n } } }
        """
        val fns = fnsWith(src, "r")
        if (fns.isNotEmpty()) {
            assertTrue(fns.all { it.paramNames == listOf("i", "r") },
                "expanded although an extra field was computed by a call: " + fns.map { it.paramNames })
        }
    }

    @Test
    fun `call sites sharing fewer than two fields refuse`() {
        val src = """
            let main = { n } -> do
              let go = { i, r } ->
                if i <= 0 then r.a
                else go { i = i - 1, r = { ...r, a = i } }
              go { i = n, r = { a = 0, b = 7 } } + go { i = n, r = { a = 0, c = 1 } }
        """
        val fns = fnsWith(src, "r")
        if (fns.isNotEmpty()) {
            assertTrue(fns.all { it.paramNames == listOf("i", "r") },
                "expanded on a one-field intersection: " + fns.map { it.paramNames })
        }
    }

    @Test
    fun `a spread of the parameter anywhere but its own self call refuses`() {
        // The spread is RETURNED here — a bare use of the whole record that no
        // parameter can stand in for.
        val src = """
            let main = { n } -> do
              let go = { i, r } ->
                if i <= 0 then { ...r, a = 99 }
                else go { i = i - 1, r = { a = i, b = r.b } }
              go { i = n, r = { a = 0, b = 7 } }
        """
        val fns = fnsWith(src, "r")
        if (fns.isNotEmpty()) {
            assertTrue(fns.all { it.paramNames == listOf("i", "r") },
                "expanded although the record escapes through a spread: " + fns.map { it.paramNames })
        }
    }

    @Test
    fun `a parameter used BARE is left alone`() {
        // The record is a value in its own right — returned here — so there is
        // nothing to expand it into.
        val src = """
            let main = { n } -> do
              let go = { st } ->
                if st.i <= 0 then st
                else go { st = { i = st.i - 1, acc = st.acc + st.i } }
              go { st = { i = n, acc = 0 } }
        """
        val fns = loopFns(src)
        assertTrue(fns.isNotEmpty(), "no loop body found")
        assertTrue(fns.all { it.paramNames == listOf("st") },
            "a bare-used parameter was expanded: " + fns.map { it.paramNames })
    }

    @Test
    fun `a closure that ESCAPES is left alone`() {
        // Handed out as a value, its arity is visible somewhere this pass
        // cannot rewrite, so the parameter has to stay a record.
        val src = """
            let apply = { f, v } -> f { st = v }
            let main = { n } -> do
              let go = { st } -> st.i + st.acc
              apply { f = go, v = { i = n, acc = 1 } }
        """
        val fns = loopFns(src)
        if (fns.isNotEmpty()) {
            assertTrue(fns.all { it.paramNames == listOf("st") },
                "an escaping closure's parameter was expanded: " + fns.map { it.paramNames })
        }
    }
}
