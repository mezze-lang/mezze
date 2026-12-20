package com.mezze.interpreter.concurrency

import com.mezze.interpreter.nodes.builtin.effects.AsyncNatives
import com.mezze.interpreter.nodes.builtin.effects.AsyncNatives.MezzePromise
import com.mezze.interpreter.values.MezzeGuestException
import com.mezze.interpreter.values.MezzeRecord
import com.mezze.interpreter.values.MezzeVariant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * A task that dies of a HOST exception died of a bug in Mezze, and the house rule is that a host
 * exception reaching the user surfaces as one (I0004), with its type and stack. Awaiting such a task
 * used to hand back `Err { AsyncFailed { msg } }` carrying only the Java message, so the bug looked like
 * an ordinary task failure. A GUEST failure (`crash`) is still the task's own outcome.
 */
class TaskHostFailureTest {

    private fun awaitOn(p: MezzePromise): Any =
        AsyncNatives.promiseAwaitResult(MezzeRecord.fromFields(arrayOf("p"), arrayOf<Any>(p)))

    @Test
    fun `a host exception in a task is re-raised at await, the original object`() {
        val boom = IllegalStateException("a bug in a native")
        val p = MezzePromise(null, null)
        p.fail(boom)
        val thrown = assertThrows<IllegalStateException> { awaitOn(p) }
        assertSame(boom, thrown, "the awaiter must see the task's own exception, type and stack intact")
    }

    @Test
    fun `a guest failure in a task is still AsyncFailed`() {
        val p = MezzePromise(null, null)
        p.fail(MezzeGuestException("crash: expected"))
        val r = awaitOn(p) as MezzeVariant
        assertEquals("Err", r.constructorName)
        assertTrue(r.toString().contains("AsyncFailed") && r.toString().contains("crash: expected"), r.toString())
    }
}
