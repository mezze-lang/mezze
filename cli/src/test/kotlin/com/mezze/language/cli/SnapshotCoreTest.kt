package com.mezze.language.cli

import com.mezze.language.cli.commands.TypeCheckRunner
import com.mezze.language.parser.MezzeParser
import com.mezze.language.typechecker.ModuleResolver
import com.mezze.language.typechecker.TypeCheckError
import com.mezze.language.typechecker.TypeChecker
import com.mezze.language.typechecker.core.CoreSwitch
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Paths
import kotlin.test.assertEquals

/**
 * The `mez check` error snapshots, checked by the new core: each prints as its
 * snapshot, and the current core is asked about none but the ones listed. The
 * list only shrinks.
 */
class SnapshotCoreTest {
    private val stillTheCurrentCores = setOf(
        // A module whose imports do not all resolve is not the new core's yet.
        "m0801-module-not-found",
    )

    @Test
    fun `the new core words the check snapshots itself`() {
        val dir = listOf("src/test/resources/error-snapshots", "cli/src/test/resources/error-snapshots").map(::File).first { it.isDirectory }
        val asked = sortedSetOf<String>()
        val differing = ArrayList<String>()
        for (file in dir.listFiles { f -> f.extension == "mz" }!!.sortedBy { it.name }) {
            val name = file.nameWithoutExtension
            val source = file.readText()
            ModuleResolver.clearCache()
            TypeChecker.clearCache()
            val parsed = MezzeParser().parseWithRecovery(source, file = file.name)
            // What the parser reports is no core's: the snapshot test proper prints it.
            if (parsed.errors.isNotEmpty()) continue
            val (printed, ran) = CoreSwitch.countingCurrentCore {
                CoreSwitch.watching(CoreSwitch.Mode.NEW, {}) {
                    try {
                        val r = TypeChecker().checkParsedModule(parsed.module, Paths.get("."), enablePrelude = false)
                        if (r is TypeChecker.TypeCheckResult.Failure) TypeCheckRunner.formatErrors(r, source) else ""
                    } catch (e: TypeCheckError) {
                        com.mezze.language.langservice.printing.ErrorFormatter.format(e, source)
                    } catch (e: com.mezze.language.typechecker.module.ModuleError) {
                        com.mezze.language.langservice.printing.ErrorFormatter.formatModuleError(e)
                    }
                }
            }
            if (null in ran) asked += name
            val expected = File(file.parentFile, "$name.expected")
            if (expected.exists() && expected.readText().trimEnd() != printed.trimEnd()) differing += name
        }
        assertEquals(emptyList(), differing, "each snapshot prints the same under the new core")
        assertEquals(stillTheCurrentCores.toSortedSet(), asked, "the snapshots the current core was asked about")
    }
}
