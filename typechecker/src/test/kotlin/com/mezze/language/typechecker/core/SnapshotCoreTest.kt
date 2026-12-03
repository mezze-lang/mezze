package com.mezze.language.typechecker.core

import com.mezze.language.parser.MezzeParser
import com.mezze.language.parser.ParseException
import com.mezze.language.typechecker.ModuleResolver
import com.mezze.language.typechecker.TypeCheckError
import com.mezze.language.typechecker.TypeChecker
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Paths
import kotlin.test.assertEquals

/**
 * The error snapshots under `fixtures/invalid`: each still reads as its
 * snapshot, and none is a module inference could not check.
 */
class SnapshotCoreTest {
    @Test
    fun `the error snapshots read as written, each worded by inference`() {
        val dir = Paths.get("src/test/resources/fixtures/invalid")
        val unhandled = sortedSetOf<String>()
        val differing = ArrayList<String>()
        for (path in Files.list(dir).filter { it.toString().endsWith(".mz") }.sorted().toList()) {
            val name = path.fileName.toString().removeSuffix(".mz")
            ModuleResolver.clearCache()
            TypeChecker.clearCache()
            val source = Files.readString(path)
            val told = try {
                TypeChecker().typeCheck(MezzeParser().parseParsedModule(source, path.fileName.toString()), Paths.get("."))
                "NO_ERROR\nType checking succeeded (expected failure)"
            } catch (e: TypeCheckError) {
                "${e.code.name}\n${e.message}"
            } catch (e: ParseException) {
                "PARSE_ERROR\n${e.message}"
            }
            if (told.startsWith("I0001")) unhandled += name
            val expected = path.resolveSibling("$name.expected")
            fun rows(s: String) = s.trimEnd().replace(Regex("row\\d+"), "row_")
            if (Files.exists(expected) && rows(Files.readString(expected)) != rows(told)) differing += name
        }
        assertEquals(emptyList(), differing, "each snapshot reads as written")
        assertEquals(sortedSetOf<String>(), unhandled, "the fixtures inference could not check")
    }
}
