package com.mezze.language.typechecker

import com.mezze.language.parser.MezzeParser
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.writeText

/**
 * Checking a program parses each module it imports once. The entry's imports were
 * parsed ahead of its scope, and then again by the pass that stamped each import —
 * every module reached through another twice.
 */
class ModuleParsedOnceTest {

    @TempDir
    lateinit var project: Path

    @BeforeEach
    fun setUp() {
        Lowering.enabled = false
        TypeChecker.clearCache()
        ModuleResolver.clearCache()
        project.resolve("a.mz").writeText("pub let one = { x: Int } -> x + 1\n")
        project.resolve("b.mz").writeText("use a::{ one }\npub let two = { x: Int } -> one { x = one { x = x } }\n")
        project.resolve("c.mz").writeText("use b::{ two }\npub let three = { x: Int } -> two { x = x } + 1\n")
        project.resolve("d.mz").writeText("use a::{ one }\nuse c::{ three }\npub let four = { x: Int } -> three { x = one { x = x } }\n")
    }

    @AfterEach
    fun tearDown() {
        Lowering.enabled = true
        TypeChecker.clearCache()
        ModuleResolver.clearCache()
    }

    @Test
    fun `every module reached through the entry's imports is parsed once`() {
        ResolverStats.reset()
        val app = MezzeParser().parseParsedModule("use d::{ four }\nlet go = {} -> four { x = 1 }\n", "app.mz")
        TypeChecker().checkParsedModule(app, project, enablePrelude = true)
        assertEquals(listOf("a", "b", "c", "d"), ResolverStats.parsed.toList().sorted(), "one parse of each")
    }
}
