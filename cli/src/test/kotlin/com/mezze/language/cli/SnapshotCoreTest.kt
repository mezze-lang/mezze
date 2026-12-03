package com.mezze.language.cli

import com.mezze.language.cli.commands.TypeCheckRunner
import com.mezze.language.parser.MezzeParser
import com.mezze.language.typechecker.ModuleResolver
import com.mezze.language.typechecker.TypeCheckError
import com.mezze.language.typechecker.TypeChecker
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Paths
import kotlin.test.assertEquals

/**
 * The `mez check` error snapshots, checked from source: each prints as its
 * snapshot, and none is a module inference could not check.
 */
class SnapshotCoreTest {
    @Test
    fun `the check snapshots print as written, each worded by inference`() {
        val dir = listOf("src/test/resources/error-snapshots", "cli/src/test/resources/error-snapshots").map(::File).first { it.isDirectory }
        val unhandled = sortedSetOf<String>()
        val differing = ArrayList<String>()
        for (file in dir.listFiles { f -> f.extension == "mz" }!!.sortedBy { it.name }) {
            val name = file.nameWithoutExtension
            val source = file.readText()
            ModuleResolver.clearCache()
            TypeChecker.clearCache()
            val parsed = MezzeParser().parseWithRecovery(source, file = file.name)
            // What the parser reports is not inference's: the snapshot test proper prints it.
            if (parsed.errors.isNotEmpty()) continue
            val printed = try {
                val r = TypeChecker().checkParsedModule(parsed.module, Paths.get("."), enablePrelude = false)
                if (r is TypeChecker.TypeCheckResult.Failure) TypeCheckRunner.formatErrors(r, source) else ""
            } catch (e: TypeCheckError) {
                com.mezze.language.langservice.printing.ErrorFormatter.format(e, source)
            } catch (e: com.mezze.language.typechecker.module.ModuleError) {
                com.mezze.language.langservice.printing.ErrorFormatter.formatModuleError(e)
            }
            if ("I0001" in printed) unhandled += name
            val expected = File(file.parentFile, "$name.expected")
            if (expected.exists() && expected.readText().trimEnd() != printed.trimEnd()) differing += name
        }
        assertEquals(emptyList(), differing, "each snapshot prints as written")
        assertEquals(sortedSetOf<String>(), unhandled, "the snapshots inference could not check")
    }
}
