package com.mezze.language.typechecker

import com.mezze.language.parsedast.diagnostics.WarningCode
import com.mezze.language.parser.MezzeParser
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

/**
 * A value of a `#{ must_use: … }` type dropped as a bare statement warns (W0307). The stdlib marks
 * `Promise`: `Async.spawn { … }` as a statement throws away the only way to see how the task
 * ended, so a failure in it would be lost. `await`, a `let`, or `go` (unwatched on purpose) are uses.
 */
class MustUseWarningTest {
    private lateinit var root: Path

    @BeforeEach
    fun setUp() {
        ModuleResolver.clearCache()
        TypeChecker.clearCache()
        root = Files.createTempDirectory("mezze_must_use_test")
    }

    private fun dropped(source: String): List<TypeChecker.TypeCheckWarning> {
        val parsed = MezzeParser().parseParsedModule(source, "app.mz")
        val result = TypeChecker().checkParsedModule(parsed, root, enablePrelude = true)
        val ok = result as? TypeChecker.TypeCheckResult.Success ?: error("did not type-check: $result")
        return ok.warnings.filter { it.code == WarningCode.W0307_DROPPED_MUST_USE }
    }

    @Test
    fun `a spawned task whose promise is dropped warns at the statement`() {
        val found = dropped("""
            use std::effects::async::{ Async, LoomAsync }

            let main = {} -> perform LoomAsync in do
              Async.spawn { f = {} -> 1 + 1 }
              42
        """.trimIndent())
        val only = found.single()
        assertTrue(only.message.startsWith("This `Promise` is dropped:"), only.message)
        assertTrue(only.message.contains("go { f }"), only.message)
        assertEquals(4, only.loc?.startLine)
    }

    @Test
    fun `awaiting, binding or go do not warn`() {
        val found = dropped("""
            use std::effects::async::{ Async, LoomAsync, await, go }

            let main = {} -> perform LoomAsync in do
              let p = Async.spawn { f = {} -> 1 }
              go { f = {} -> 2 }
              await { p = Async.spawn { f = {} -> 3 } }
              await { p = p }
        """.trimIndent())
        assertEquals(emptyList<TypeChecker.TypeCheckWarning>(), found)
    }

    @Test
    fun `a user type marked must_use warns the same way`() {
        val found = dropped("""
            #{ must_use: "commit it or roll it back" }
            type Txn = | Txn { id: Int } |

            let begin: { id: Int } -> Txn = { id } -> Txn { id = id }

            let main = {} -> do
              begin { id = 1 }
              0
        """.trimIndent())
        assertEquals("This `Txn` is dropped: commit it or roll it back", found.single().message)
    }
}
