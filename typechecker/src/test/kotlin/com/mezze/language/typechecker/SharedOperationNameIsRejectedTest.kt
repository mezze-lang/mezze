package com.mezze.language.typechecker

import com.mezze.language.parsedast.diagnostics.ErrorCode
import com.mezze.language.parser.MezzeParser
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/**
 * Two abilities in one scope may not declare the same operation name.
 *
 * `ability Weigh { rank }` beside `ability Price { rank }` made `x.rank {}`
 * ambiguous wherever both applied, and made a generic `with Weigh 'a, Price 'a`
 * body depend on which dictionary a method NAME resolved to. That was patched at
 * each dispatch site in turn (BUG 9, the same-op ambiguity check). The rule
 * removes it at the source: an operation name means one ability in a scope, so
 * the second declaration is the error, and dispatch never meets the ambiguity.
 *
 * The prelude is in every scope, so an ability may not reuse `size` (Sized),
 * `add` (NumAdd), `eq` (Eq) and the rest either.
 */
class SharedOperationNameIsRejectedTest {

    @BeforeEach
    fun setUp() {
        ModuleResolver.clearCache()
        TypeChecker.clearCache()
    }

    private fun check(src: String): TypeCheckError? = try {
        TypeChecker().typeCheck(MezzeParser().parseParsedModule(src.trimIndent(), "ops.mz"), Paths.get("."), enablePrelude = true)
        null
    } catch (e: TypeCheckError) {
        e
    }

    @Test
    fun `two abilities declaring one operation name are rejected, naming both`() {
        val err = check(
            """
            ability Weigh for 'a where {
              rank: { it: 'a } -> Int
            }
            ability Price for 'a where {
              rank: { it: 'a } -> Int
            }
            """
        ) ?: fail("two abilities both declaring `rank` were accepted")
        assertEquals(ErrorCode.V0701_DUPLICATE_DECLARATION, err.code)
        assertTrue(err.message.contains("Weigh") && err.message.contains("Price") && err.message.contains("rank"), err.message)
    }

    @Test
    fun `an operation name the prelude's abilities already use is rejected`() {
        val err = check(
            """
            ability Container for 'c where {
              size: { it: 'c } -> Int
            }
            """
        ) ?: fail("`size` beside the prelude's Sized was accepted")
        assertEquals(ErrorCode.V0701_DUPLICATE_DECLARATION, err.code)
        assertTrue(err.message.contains("Sized"), err.message)
    }

    @Test
    fun `abilities with distinct operation names are fine`() {
        assertNull(check(
            """
            ability Weigh for 'a where {
              weight: { it: 'a } -> Int
            }
            ability Price for 'a where {
              price: { it: 'a } -> Int
            }
            """
        )?.message)
    }

    // ── what the diagnostic says: where the other declaration comes from, and what to do ──

    @TempDir lateinit var dir: Path

    /**
     * The one diagnostic checking [src] (as `src/app.mz` of [root], else a lone file) gives — RETURNED as the module's
     * result, as every other diagnostic is, not thrown past the callers that read one.
     */
    private fun rejected(src: String, root: Path? = null): TypeChecker.TypeCheckError {
        val r = TypeChecker().checkParsedModule(MezzeParser().parseParsedModule(src, "app.mz"), root?.resolve("src") ?: dir, enablePrelude = true)
        val f = r as? TypeChecker.TypeCheckResult.Failure ?: fail("expected a rejection of\n$src\ngot $r")
        assertEquals(1, f.errors.size, "one error: ${f.errors.map { it.message }}")
        return f.errors.single()
    }

    private fun span(e: TypeChecker.TypeCheckError) = e.loc?.let { "${it.startLine}:${it.startCol}-${it.endLine}:${it.endCol}" }

    @Test
    fun `an ability named as the prelude's Eq is told it is the standard library's, and how to implement that one`() {
        val e = rejected("ability Eq for 'a where { eq: { it: 'a, other: 'a } -> Bool }\nlet main = {} -> 1")
        assertEquals(ErrorCode.V0701_DUPLICATE_DECLARATION, e.code)
        assertEquals(
            "`Eq` is the standard library's ability (std::abilities::compare, always in scope through the prelude), and it already declares `eq`: " +
                "this `ability Eq` would be a second ability whose `eq` means something else. An operation name must mean one ability in a scope.",
            e.message,
        )
        assertEquals(
            listOf(
                "to give your type the standard `Eq`, implement it instead of declaring it: `impl Eq for T where { eq = { it, r } -> … }`",
                "to declare an ability of your own, name your ability something else, such as `MyEq`, and its operation too (`my_eq`)",
            ),
            e.hints,
        )
        // At the operation this module declares, never at the standard library's.
        assertEquals("1:27-1:28", span(e))
        assertEquals("app.mz", e.loc!!.file)
    }

    @Test
    fun `an operation name a prelude ability declares names that ability and its module`() {
        val e = rejected("ability Same for 'a where { eq: { it: 'a, other: 'a } -> Bool }\nlet main = {} -> 1")
        assertEquals(
            "Ability `Same` declares operation `eq`, which the standard library's `Eq` (std::abilities::compare, always in scope through the prelude) " +
                "already declares. An operation name must mean one ability in a scope.",
            e.message,
        )
        assertEquals(
            listOf(
                "to give your type the standard `Eq`, implement it instead of declaring it: `impl Eq for T where { eq = { it, r } -> … }`",
                "to declare an ability of your own, rename the operation `eq` in `Same`",
            ),
            e.hints,
        )
        assertEquals("1:29-1:30", span(e))
    }

    @Test
    fun `one ability declaring an operation twice is placed at the second`() {
        val e = rejected("ability Dup for 'a where { go: { it: 'a } -> Int, go: { it: 'a } -> Int }\nlet main = {} -> 1")
        assertEquals(ErrorCode.V0701_DUPLICATE_DECLARATION, e.code)
        assertEquals("Ability `Dup` declares operation `go` twice. An ability's operations must have different names.", e.message)
        assertEquals("1:51-1:52", span(e))
    }

    @Test
    fun `two abilities of this module declaring one operation name`() {
        val e = rejected("ability Weigh for 'a where { rank: { it: 'a } -> Int }\nability Price for 'a where { rank: { it: 'a } -> Int }\nlet main = {} -> 1")
        assertEquals(
            "Ability `Price` declares operation `rank`, which `Weigh`, declared in this module, already declares. An operation name must mean one ability in a scope.",
            e.message,
        )
        assertEquals(listOf("rename the operation in one of the two abilities"), e.hints)
        assertEquals("2:30-2:33", span(e))
    }

    /** A project whose modules `weigh` and `price` each declare an ability with an operation `rank`. */
    private fun twoRanks(): Path {
        val root = Files.createDirectories(dir.resolve("proj"))
        Files.writeString(root.resolve("Mezze.toml"), "[package]\nname = \"proj\"\nversion = \"0.1.0\"\n")
        Files.createDirectories(root.resolve("src"))
        Files.writeString(root.resolve("src/weigh.mz"), "ability Weigh for 'a where { rank: { it: 'a } -> Int }\n")
        Files.writeString(root.resolve("src/price.mz"), "ability Price for 'a where { rank: { it: 'a } -> Int }\n")
        return root
    }

    @Test
    fun `two imported abilities declaring one operation name are named with their modules, at this module's use`() {
        val e = rejected("use weigh::{ Weigh }\nuse price::{ Price }\nlet main = {} -> 1", twoRanks())
        assertEquals(
            "`Price` (imported from `price`, src/price.mz:1) and `Weigh` (imported from `weigh`, src/weigh.mz:1) both declare operation `rank`. " +
                "An operation name must mean one ability in a scope.",
            e.message,
        )
        assertEquals(listOf("import only one of the two abilities into this module, or rename the operation in the module you own"), e.hints)
        assertEquals("2:14-2:18", span(e))
        assertEquals("app.mz", e.loc!!.file)
    }

    @Test
    fun `an ability of this module sharing an operation with an imported one names its module`() {
        val e = rejected("use weigh::{ Weigh }\nability Mine for 'a where { rank: { it: 'a } -> Int }\nlet main = {} -> 1", twoRanks())
        assertEquals(
            "Ability `Mine` declares operation `rank`, which `Weigh` (imported from `weigh`, src/weigh.mz:1) already declares. An operation name must mean one ability in a scope.",
            e.message,
        )
        assertEquals(listOf("rename the operation `rank` in `Mine`, or do not import `Weigh` into this module"), e.hints)
        assertEquals("2:29-2:32", span(e))
    }

    @Test
    fun `a type named as a prelude ability names the ability's module`() {
        val e = rejected("type Eq = { x: Int }\nlet main = {} -> 1")
        assertEquals(
            "Cannot define type `Eq`: `Eq` is already the standard library's ability `Eq` (std::abilities::compare, always in scope through the prelude). " +
                "A type and an ability in one scope must have different names.",
            e.message,
        )
        assertEquals(listOf("give the type another name, such as `MyEq`", "to give your type the standard `Eq`, implement it: `impl Eq for YourType where { … }`"), e.hints)
        assertEquals("1:1-1:20", span(e))
    }

    @Test
    fun `an ability named as a built-in type is placed at the ability, not in the compiler`() {
        val e = rejected("ability Option for 'a where { opt: { it: 'a } -> Int }\nlet main = {} -> 1")
        assertEquals(
            "Cannot define ability `Option`: `Option` is already the built-in type `Option`, always in scope. " +
                "An ability and a type in one scope must have different names.",
            e.message,
        )
        assertEquals(listOf("give the ability another name, such as `MyOption`"), e.hints)
        assertEquals("app.mz", e.loc!!.file)
        assertEquals(1, e.loc!!.startLine)
    }

    @Test
    fun `a variant constructor named as a prelude ability names the ability's module`() {
        val e = rejected("type P = | Eq, Ne |\nlet main = {} -> 1")
        assertEquals(
            "Cannot define variant constructor `Eq` in type `P`: `Eq` is already the standard library's ability `Eq` " +
                "(std::abilities::compare, always in scope through the prelude). A variant constructor must not share its name with an ability or an effect.",
            e.message,
        )
        assertEquals("1:12-1:13", span(e))
    }
}
