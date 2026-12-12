package com.mezze.language.typechecker.module

import com.mezze.language.ast.MezzeType
import com.mezze.language.ast.prettyPrintType
import com.mezze.language.parsedast.diagnostics.ErrorCode
import com.mezze.language.parser.MezzeParser
import com.mezze.language.store.InMemoryMezzeStore
import com.mezze.language.typechecker.ModuleResolver
import com.mezze.language.typechecker.TypeChecker
import com.mezze.language.typedast.TypedLetDecl
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.writeText

/**
 * `let update_name = { r, new_name } -> { ...r, name = new_name }`, unannotated, is
 * `{ r: { name: 'a, ...'r }, new_name: 'a } -> { name: 'a, ...'r }`: `r` is any record
 * with `name`, and the result is `r`'s own type, its other fields kept — the same
 * row on both sides. It must mean that in every module.
 *
 * It did only in its own module: finishing the declaration closed every row that
 * inference made (`zonkRow`), so the scheme an importer read was
 * `{ r: { name: 'a }, new_name: 'a } -> { name: 'a }` and a call with
 * `{ name, age }` was T0201 "unexpected 'age'" — from the store warm or cold. A
 * row a binding generalises is a variable of its scheme like any other, and an
 * importer's use copies it as a use in the same module does.
 */
class SpreadRowExportTest {

    @TempDir
    lateinit var project: Path

    private val store = InMemoryMezzeStore()

    private val people = """
        pub let update_name = { r, new_name } -> { ...r, name = new_name }
        pub let update_age = { r, new_age } -> { ...r, age = new_age }
        pub let get_name = { r } -> r.name
        pub let rename_owner = { r, n } -> { ...r, owner = update_name { r = r.owner, new_name = n } }
    """.trimIndent()

    /** What each test asks of the functions, written once for an importer and once beside the functions. */
    private val uses = """
        let there = update_name { r = { name = "Al", age = 3 }, new_name = "Bo" }
        let other = update_name { r = { name = 1, tags = ["x"], ok = True }, new_name = 2 }
        let g = get_name { r = { name = "Al", age = 3 } }
        let both = { r } -> update_name { r = update_age { r, new_age = 1 }, new_name = "x" }
        let used = both { r = { name = "a", age = 2, id = 7 } }
        let chained = update_name { r = update_age { r = { name = "a", age = 2, id = 7 }, new_age = 5 }, new_name = "b" }
        let then_read = { p } -> (update_name { r = p, new_name = "x" }).extra
        let nested = rename_owner { r = { id = 1, owner = { name = "A", email = "e" } }, n = "B" }
    """.trimIndent()

    private val importLine = "use people::{ update_name, update_age, get_name, rename_owner }"

    @BeforeEach
    fun setUp() {
        TypeChecker.clearCache()
        ModuleResolver.clearCache()
        ModuleResolver.cacheStore = lazyOf(store)
        project.resolve("people.mz").writeText(people)
    }

    @AfterEach
    fun tearDown() {
        ModuleResolver.cacheStore = null
        TypeChecker.clearCache()
    }

    private fun check(src: String, file: String = "app.mz"): TypeChecker.TypeCheckResult {
        val result = TypeChecker().checkParsedModule(MezzeParser().parseParsedModule(src, file), project, enablePrelude = true)
        CheckedModuleCache.flush()
        return result
    }

    private fun ok(src: String, file: String = "app.mz"): TypeChecker.TypeCheckResult.Success =
        check(src, file) as? TypeChecker.TypeCheckResult.Success ?: error("did not type-check: ${check(src, file)}")

    private fun TypeChecker.TypeCheckResult.Success.typeOf(name: String): String =
        prettyPrintType(typedModule!!.decls.filterIsInstance<TypedLetDecl>().single { it.name == name }.scheme.type)

    private val expected = mapOf(
        "there" to "{ name: Str, age: Int }",
        "other" to "{ name: Int, tags: [Str], ok: Bool }",
        "g" to "Str",
        "used" to "{ name: Str, age: Int, id: Int }",
        "chained" to "{ name: Str, age: Int, id: Int }",
        "nested" to "{ owner: { name: Str, email: Str }, id: Int }",
    )

    private fun assertUses(r: TypeChecker.TypeCheckResult.Success, where: String) {
        for ((name, ty) in expected) assertEquals(ty, r.typeOf(name), "$where: $name")
    }

    /** The exporter's scheme as importers read it: one row, the parameter's, is the result's. */
    private fun assertExported(r: TypeChecker.TypeCheckResult.Success) {
        val module = r.loadedModules.values.single { it.modulePath.endsWith("people") }
        val fn = module.typeContext["update_name"] as? MezzeType.FunctionType
        assertNotNull(fn, "people exports update_name as a function")
        assertEquals("{ r: { name: 'a, ...'r }, new_name: 'a } -> { name: 'a, ...'r }", prettyPrintType(fn!!))
        val param = (fn.paramType as MezzeType.RecordType).fields.getValue("r") as MezzeType.RecordType
        val result = fn.returnType as MezzeType.RecordType
        assertNotNull(param.rowVar, "the parameter record stays open")
        assertEquals(param.rowVar, result.rowVar, "the result is the parameter's own record: the same row")
        assertEquals("{ r: { name: 'a, ... } } -> 'a", prettyPrintType(module.typeContext.getValue("get_name")))
    }

    @Test
    fun `an imported update takes records of any shape that has the field`() {
        val r = ok("$importLine\n$uses")
        assertUses(r, "imported")
        assertExported(r)
    }

    @Test
    fun `the same from the store warm`() {
        ok("$importLine\n$uses")
        TypeChecker.clearCache()   // a new run: only the store is left
        ModuleResolver.clearCache()
        val warm = ok("$importLine\n$uses")
        assertUses(warm, "warm")
        assertExported(warm)
    }

    @Test
    fun `two imported updates compose in an unannotated function of the importer`() {
        val r = ok("$importLine\n$uses")
        assertEquals("{ r: { age: Int, name: Str, ...'r } } -> { name: Str, age: Int, ...'r }", r.typeOf("both"))
        assertEquals("{ p: { name: Str, extra: 'a, ... } } -> 'a", r.typeOf("then_read"))
    }

    @Test
    fun `the same module behaves as it did and as an importer does`() {
        val same = ok("$people\n$uses", "people_here.mz")
        assertUses(same, "same module")
        val imported = ok("$importLine\n$uses")
        for (name in listOf("update_name", "get_name", "rename_owner"))
            assertEquals(prettyPrintType(imported.loadedModules.values.single { it.modulePath.endsWith("people") }.typeContext.getValue(name)),
                same.typeOf(name), "$name: its type beside its uses is the type an importer reads")
        for (name in listOf("both", "then_read")) assertEquals(same.typeOf(name), imported.typeOf(name), "$name: the same in both modules")
    }

    @Test
    fun `a nested update reaches through an imported record field`() {
        val r = ok("$importLine\nlet n = rename_owner { r = { id = 1, owner = { name = \"A\", email = \"e\", age = 4 } }, n = \"B\" }")
        assertEquals("{ owner: { name: Str, email: Str, age: Int }, id: Int }", r.typeOf("n"))
    }

    /** Not spread alone: any record whose fields a function's body uses is a record with at least those fields, imported too. */
    @Test
    fun `an imported field read takes a record with more fields and one with exactly those`() {
        project.resolve("reads.mz").writeText(
            """
            pub let two = { r } -> r.a + r.b
            pub let deep = { r } -> r.a.b
            pub let lit = { name = "a", age = 1 }
            """.trimIndent(),
        )
        val r = ok(
            """
            use people::{ get_name }
            use reads::{ two, deep, lit }
            let wide = get_name { r = { name = "foo", age = 6 } }
            let exact = get_name { r = { name = "foo" } }
            let both_fields = two { r = { a = 1, b = 2, c = "x" } }
            let both_exact = two { r = { a = 1, b = 2 } }
            let nested = deep { r = { a = { b = 1, z = 2 }, w = 3 } }
            let nested_exact = deep { r = { a = { b = 1 } } }
            let l = lit
            """.trimIndent(),
        )
        assertEquals("Str", r.typeOf("wide"))
        assertEquals("Str", r.typeOf("exact"))
        assertEquals("Int", r.typeOf("both_fields"))
        assertEquals("Int", r.typeOf("both_exact"))
        assertEquals("Int", r.typeOf("nested"))
        assertEquals("Int", r.typeOf("nested_exact"))
        val reads = r.loadedModules.values.single { it.modulePath.endsWith("reads") }.typeContext
        assertEquals("{ r: { a: { b: 'a, ... }, ... } } -> 'a", prettyPrintType(reads.getValue("deep")))
        // A record literal is a record declared: it stays closed, exported and used.
        assertEquals("{ name: Str, age: Int }", prettyPrintType(reads.getValue("lit")))
        assertEquals("{ name: Str, age: Int }", r.typeOf("l"))
    }

    private fun codes(src: String): List<ErrorCode> {
        val r = check("$importLine\n$src")
        assertTrue(r is TypeChecker.TypeCheckResult.Failure, "expected a rejection of: $src")
        return (r as TypeChecker.TypeCheckResult.Failure).errors.map { it.code }
    }

    @Test
    fun `through an import a spread still adds no field`() {
        assertEquals(listOf(ErrorCode.T0203_RECORD_EXTRA_FIELDS),
            codes("let adds = { ...update_name { r = { name = \"a\", age = 1 }, new_name = \"b\" }, extra = 1 }"))
    }

    @Test
    fun `through an import an update still changes no field's type`() {
        assertEquals(listOf(ErrorCode.T0201_TYPE_MISMATCH), codes("let changes = update_name { r = { name = \"a\", age = 1 }, new_name = 3 }"))
    }

    @Test
    fun `through an import a record without the field is still rejected`() {
        assertEquals(listOf(ErrorCode.T0201_TYPE_MISMATCH), codes("let missing = update_name { r = { age = 3 }, new_name = \"x\" }"))
    }
}
