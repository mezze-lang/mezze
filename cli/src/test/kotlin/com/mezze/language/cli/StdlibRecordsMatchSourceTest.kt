package com.mezze.language.cli

import com.mezze.language.parsedast.ParsedAbilityDecl
import com.mezze.language.parsedast.ParsedDecl
import com.mezze.language.parsedast.ParsedEffectDecl
import com.mezze.language.parsedast.ParsedImplAbilityDecl
import com.mezze.language.parsedast.ParsedLetDecl
import com.mezze.language.parsedast.ParsedPerformerDecl
import com.mezze.language.parsedast.ParsedPubUseDecl
import com.mezze.language.parsedast.ParsedTopLevelExpr
import com.mezze.language.parsedast.ParsedTypeDecl
import com.mezze.language.parsedast.ParsedUseDecl
import com.mezze.language.typechecker.ModuleResolver
import com.mezze.language.typechecker.StdlibSnapshotData
import com.mezze.language.typechecker.World
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/**
 * The standard library is never parsed or stamped on a normal run: the precompiled
 * snapshot carries every module stamped, and that is its stamp record. A record
 * that disagreed with stamping the source would hand every importer different
 * identities, silently — so every stdlib module is stamped from its source here,
 * in a world that reads all of it from source, and compared with the snapshot's.
 */
class StdlibRecordsMatchSourceTest {

    @TempDir
    lateinit var root: Path

    private val world = World.fresh("stdlib-from-source")

    @AfterEach
    fun forget() { ModuleResolver.forgetWorld(world) }

    private fun identityOf(d: ParsedDecl): String? = when (d) {
        is ParsedLetDecl -> d.contentHash?.hex
        is ParsedTypeDecl -> d.contentHash?.hex
        is ParsedAbilityDecl -> d.contentHash?.hex
        is ParsedEffectDecl -> d.contentHash?.hex
        is ParsedPerformerDecl -> d.contentHash?.hex
        is ParsedImplAbilityDecl -> d.contentHash?.hex
        is ParsedTopLevelExpr -> d.contentHash?.hex
        is ParsedUseDecl, is ParsedPubUseDecl -> null
    }

    @Test
    fun `every stdlib declaration has the identity stamping its source gives it`() {
        assertTrue(StdlibSnapshotData.present, "this test runs where the precompiled stdlib is on the classpath")
        val snapshot = StdlibSnapshotData.stamped
        assertTrue(snapshot.size > 50, "the snapshot holds the stdlib: ${snapshot.size} modules")

        // Every stdlib module overlaid with its own text: this world has nothing to serve from the snapshot.
        for (path in snapshot.keys) {
            val text = ModuleResolver.readStdlibFile("stdlib/std/" + path.removePrefix("std::").replace("::", "/") + ".mz")
                ?: error("no source for $path on the classpath")
            ModuleResolver.overlaySource(world, path, text)
        }
        val resolver = ModuleResolver(root, world)

        var compared = 0
        for ((path, stamped) in snapshot) {
            val fromSource = resolver.resolveModule(path)
            assertEquals(
                stamped.module.decls.map(::identityOf), fromSource.source!!.decls.map(::identityOf),
                "the identities of the declarations of $path",
            )
            compared += stamped.module.decls.count { identityOf(it) != null }
        }
        assertTrue(compared > 1000, "compared $compared declarations")
    }
}
