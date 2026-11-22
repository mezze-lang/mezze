package com.mezze.language.typechecker.module

import com.mezze.language.parsedast.DeclIdentity
import com.mezze.language.parsedast.IdentityScope
import com.mezze.language.parser.MezzeParser
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test

class ModuleIdentitySurfaceMemoTest {
    private val noModules = ModuleIdentity.Loader { null }

    private fun stamped(source: String) =
        DeclIdentity.stamp(MezzeParser().parseParsedModule(source.trimIndent(), file = "m.mz"), IdentityScope.NONE, "m")

    @Test
    fun `a module with no re-exports offers one surface to every importer`() {
        val visible = ModuleIdentity.Visible(stamped("pub let one = 1\n"), null)
        assertSame(
            ModuleIdentity.surface(visible, noModules, null),
            ModuleIdentity.surface(visible, noModules, null),
        )
    }

    @Test
    fun `a module that re-exports is worked out each time, as what it re-exports can change`() {
        val visible = ModuleIdentity.Visible(stamped("pub use other\npub let one = 1\n"), null)
        assertNotSame(
            ModuleIdentity.surface(visible, noModules, null),
            ModuleIdentity.surface(visible, noModules, null),
        )
    }
}
