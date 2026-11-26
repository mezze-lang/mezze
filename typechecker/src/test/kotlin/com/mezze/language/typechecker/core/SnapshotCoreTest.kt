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
 * The error snapshots under `fixtures/invalid`, checked by the new core: each
 * still reads as its snapshot, and the current core is asked about none but
 * the ones listed — a fault the new core has no wording for yet, or a
 * construct it does not handle. The list only shrinks.
 */
class SnapshotCoreTest {
    private val stillTheCurrentCores = setOf(
        // An operator no impl is for, and nothing else at fault: the new core leaves the ability use to the current one.
        "annotation_function_param_mismatch", "mixed_numeric_operations", "type_mismatch_arithmetic",
    )

    @Test
    fun `the new core words the error snapshots itself`() {
        val dir = Paths.get("src/test/resources/fixtures/invalid")
        val asked = sortedSetOf<String>()
        val differing = ArrayList<String>()
        for (path in Files.list(dir).filter { it.toString().endsWith(".mz") }.sorted().toList()) {
            val name = path.fileName.toString().removeSuffix(".mz")
            ModuleResolver.clearCache()
            TypeChecker.clearCache()
            val source = Files.readString(path)
            val (told, ran) = CoreSwitch.countingCurrentCore {
                CoreSwitch.watching(CoreSwitch.Mode.NEW, {}) {
                    try {
                        TypeChecker().typeCheck(MezzeParser().parseParsedModule(source, path.fileName.toString()), Paths.get("."))
                        "NO_ERROR\nType checking succeeded (expected failure)"
                    } catch (e: TypeCheckError) {
                        "${e.code.name}\n${e.message}"
                    } catch (e: ParseException) {
                        "PARSE_ERROR\n${e.message}"
                    }
                }
            }
            // The fixture is checked from source alone, so it has no path; the modules it imports have theirs.
            if (null in ran) asked += name
            val expected = path.resolveSibling("$name.expected")
            fun rows(s: String) = s.trimEnd().replace(Regex("row\\d+"), "row_")
            if (Files.exists(expected) && rows(Files.readString(expected)) != rows(told)) differing += name
        }
        assertEquals(emptyList(), differing, "each snapshot reads the same under the new core")
        assertEquals(stillTheCurrentCores.toSortedSet(), asked, "the fixtures the current core was asked about")
    }
}
