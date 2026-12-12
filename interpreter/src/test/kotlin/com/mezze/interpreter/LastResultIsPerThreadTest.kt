package com.mezze.interpreter

import com.mezze.interpreter.runtime.MezzeLanguage
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicReference

/**
 * The value the last evaluation produced is read back by whoever called `Context.eval`. It used to be one slot for the whole
 * process, so a program finishing on one thread could hand its value to an eval running on another. A runtime now runs an app and
 * the editor's samples at the same time, each on its own thread.
 */
class LastResultIsPerThreadTest {
    @AfterEach fun clear() = MezzeLanguage.clearLastResult()

    @Test
    fun `a result recorded on one thread is not seen by another`() {
        MezzeLanguage.setLastExecutionResultForNestedEval("the app's value")
        val seenElsewhere = AtomicReference<Any?>("not read")
        Thread { seenElsewhere.set(MezzeLanguage.getLastExecutionResult()) }.apply { start(); join() }
        assertNull(seenElsewhere.get(), "another thread must not read this thread's result")
        assertEquals("the app's value", MezzeLanguage.getLastExecutionResult())
    }

    @Test
    fun `clearing on one thread leaves another thread's result alone`() {
        MezzeLanguage.setLastExecutionResultForNestedEval("kept")
        Thread { MezzeLanguage.clearLastResult() }.apply { start(); join() }
        assertEquals("kept", MezzeLanguage.getLastExecutionResult())
    }
}
