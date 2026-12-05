package com.mezze.language.typechecker.module

import com.mezze.language.parser.MezzeParser
import com.mezze.language.typechecker.ModuleResolver
import com.mezze.language.typechecker.TypeChecker
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The impls past a module's imports are reached, not copied: an importer of the
 * last module of a chain holds that module's own impls, however long the chain,
 * and still discharges a constraint with an impl declared at its far end.
 *
 * Each module `m<i>` declares a type and its `Describe` impl and imports `m<i-1>`;
 * `app` imports only the last one, and asks `Describe` of a value of `m1`'s type that each module passes on.
 */
class ImplClosureScalingTest {

    @TempDir
    lateinit var tempDir: Path

    @BeforeEach
    fun setUp() {
        ModuleResolver.clearCache()
        TypeChecker.clearCache()
        ModuleTypeChecker.clearCache()
        ModuleTypeChecker.clearTypeCheckingStack()
    }

    private fun write(dir: Path, name: String, body: String) {
        val src = dir.resolve("src")
        Files.createDirectories(src)
        Files.writeString(src.resolve("$name.mz"), body.trimIndent() + "\n")
    }

    private fun chain(dir: Path, k: Int) {
        write(dir, "m0", """
            ability Describe for 'a where {
              describe: { it: 'a } -> Str
            }

            pub let show: { x: 'a } with Describe 'a -> Str = { x } -> x.describe {}
        """)
        for (i in 1..k) write(dir, "m$i", """
            use m0::{ Describe }
            use m${i - 1}

            pub type T$i = | T$i { n: Int } |

            impl Describe for T$i where {
              describe = { it } -> "t$i"
            }

            pub let make$i = { n: Int } -> T$i { n = n }
            pub let deep$i = ${if (i == 1) "make1 { n = 1 }" else "m${i - 1}::deep${i - 1}"}
        """)
    }

    private val app = """
        use m0::{ show }

        let go = {} -> show { x = DEEP }

        go {}
    """

    /** The impls `app`'s import context holds as its own, for a chain of [k], once the program checks. */
    private fun importedImpls(k: Int): Int {
        val dir = tempDir.resolve("k$k")
        chain(dir, k)
        val source = "use m$k::{ deep$k }\n" + app.trimIndent().replace("DEEP", "deep$k")
        write(dir, "app", source)
        val parsed = MezzeParser().parseParsedModule(source, "app.mz")
        // The impl of `Describe` for `m1`'s type lives k-1 imports past `m$k`: reached, so the program checks.
        TypeChecker().typeCheck(parsed, dir)
        val r = ImportResolver(ModuleLoader.fromPath(dir.toString())).resolveImports(parsed)
        assertTrue(r is ImportResolutionResult.Success, "imports resolve: $r")
        val ctx = r.importContext
        // …and still seen, past the imports, by identity and by ability.
        val closure = assertNotNull(ctx.closureImpls, "the impls past m$k are reachable")
        assertEquals(k - 1, closure.named("Describe").size, "every impl of the chain below m$k is reached")
        return ctx.importedAbilityImpls.size
    }

    @Test
    fun `an importer holds its imports' own impls, whatever the depth of the chain behind them`() {
        val shallow = importedImpls(4)
        val deep = importedImpls(16)
        assertEquals(shallow, deep, "what an importer holds of its imports' impls does not grow with the chain behind them")
    }
}
