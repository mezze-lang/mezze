package com.mezze.language.typechecker

import com.mezze.language.ast.MezzeType
import com.mezze.language.ast.prettyPrintType
import com.mezze.language.langservice.lookup.TypedAstLookup
import com.mezze.language.parser.MezzeParser
import com.mezze.language.typedast.TypedLetDecl
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.nio.file.Paths

/**
 * An open record is printed open, everywhere a type is printed (USER, 2026-12-12):
 *  - `...` alone where its row is written out once in the printed type;
 *  - `...'name` where the same row is written out in more than one place, named after the parameter it is first
 *    written under (the field holding it, for a record nested in a parameter), numbered on a clash, and `'r`, `'s`, …
 *    for a shared row no parameter holds;
 *  - nothing for a closed record: a literal, a value the program built.
 * The names are the printer's: a row variable's own name never shows, and never reaches a hash.
 */
class RecordRowPrintingTest {

    @BeforeEach fun setup() {
        ModuleResolver.clearCache()
        TypeChecker.clearCache()
    }

    private fun checked(src: String, file: String = "t.mz"): TypeChecker.TypeCheckResult.Success {
        val r = TypeChecker().checkParsedModule(MezzeParser().parseParsedModule(src.trimIndent(), file), Paths.get("."), null, true)
        return r as? TypeChecker.TypeCheckResult.Success ?: error("expected the program to typecheck, got: $r")
    }

    private fun decl(r: TypeChecker.TypeCheckResult.Success, name: String) =
        r.typedModule!!.decls.filterIsInstance<TypedLetDecl>().single { it.name == name }

    private fun typeOf(src: String, name: String): String = prettyPrintType(decl(checked(src), name).scheme.type)

    @Test fun `a row written once prints bare`() {
        assertEquals("{ r: { name: 'a, ... } } -> 'a", typeOf("let get_name = { r } -> r.name", "get_name"))
        assertEquals("{ r: { a: { b: 'a, ... }, ... } } -> 'a", typeOf("let deep = { r } -> r.a.b", "deep"))
    }

    @Test fun `a shared row is named after its parameter`() {
        assertEquals(
            "{ person: { name: 'a, ...'person }, new_name: 'a } -> { name: 'a, ...'person }",
            typeOf("let update_name = { person, new_name } -> { ...person, name = new_name }", "update_name"),
        )
    }

    @Test fun `renaming the parameter renames the printed row and nothing else`() {
        assertEquals(
            "{ r: { name: 'a, ...'r }, new_name: 'a } -> { name: 'a, ...'r }",
            typeOf("let update_name = { r, new_name } -> { ...r, name = new_name }", "update_name"),
        )
    }

    @Test fun `two parameters' rows are named each after its own`() {
        assertEquals(
            "{ a: { n: Int, ...'a }, b: { n: Int, ...'b } } -> { x: { n: Int, ...'a }, y: { n: Int, ...'b } }",
            typeOf("let two = { a, b } -> { x = { ...a, n = 1 }, y = { ...b, n = 2 } }", "two"),
        )
    }

    @Test fun `a row name a type variable prints as takes a number`() {
        assertEquals(
            "{ a: { k: 'a, ...'a2 } } with NumAdd Int 'a having 'out = 'a -> { k: 'a, ...'a2 }",
            typeOf("use std::int\nlet clash = { a } -> { ...a, k = a.k + 1 }", "clash"),
        )
    }

    @Test fun `a record nested in a parameter is named after the field holding it`() {
        assertEquals(
            "{ r: { owner: { name: 'a, ...'owner }, ...'r }, n: 'a } -> { owner: { name: 'a, ...'owner }, ...'r }",
            typeOf(
                """
                let update_name = { person, new_name } -> { ...person, name = new_name }
                let rename_owner = { r, n } -> { ...r, owner = update_name { person = r.owner, new_name = n } }
                """,
                "rename_owner",
            ),
        )
    }

    @Test fun `a shared row no parameter holds is 'r, 's in reading order`() {
        val r = checked("let wrap = { p } -> { inner = { ...p, name = \"x\" } }")
        val fn = decl(r, "wrap").scheme.type as MezzeType.FunctionType
        // The result alone, printed: the row is written twice in it and no parameter of what is printed holds it.
        val result = fn.returnType as MezzeType.RecordType
        val twice = MezzeType.RecordType(linkedMapOf("first" to result, "second" to result.fields.getValue("inner")))
        assertEquals("{ first: { inner: { name: Str, ...'r } }, second: { name: Str, ...'r } }", prettyPrintType(twice))
    }

    @Test fun `a closed record prints closed`() {
        assertEquals("{ name: Str, age: Int }", typeOf("let lit = { name = \"a\", age = 1 }", "lit"))
        assertEquals("{ r: 'a } -> 'a", typeOf("let pass = { r } -> r", "pass"))
        assertEquals("{ name: Str, age: Int }", typeOf("let f = { r } -> { ...r, name = \"x\" }\nlet v = f { r = { name = \"a\", age = 1 } }", "v"))
    }

    @Test fun `hover shows the same type, its rows named`() {
        val src = "let update_name = { person, new_name } -> { ...person, name = new_name }"
        val tm = checked(src).typedModule!!
        val hit = TypedAstLookup.findAtPosition(tm, 1, 6)
        val shown = when (hit) {
            is TypedAstLookup.LookupResult.Binding -> prettyPrintType(hit.type)
            is TypedAstLookup.LookupResult.Expr -> prettyPrintType(hit.expr.type)
            else -> error("nothing at 1:6: $hit")
        }
        assertEquals("{ person: { name: 'a, ...'person }, new_name: 'a } -> { name: 'a, ...'person }", shown)
    }

    @Test fun `an error message prints an inferred record open`() {
        val r = TypeChecker().checkParsedModule(
            MezzeParser().parseParsedModule("let get_name = { r } -> r.name\nlet x: Int = [get_name]", "t.mz"), Paths.get("."), null, true,
        )
        val message = (r as TypeChecker.TypeCheckResult.Failure).errors.single().message
        assertTrue("{ r: { name: 'a, ... } } -> 'a" in message, message)
    }

    @Test fun `a row the program names keeps its name, written once or twice`() {
        assertEquals(
            "{ r: { name: Str, ...'person } } -> { name: Str, ...'person }",
            typeOf("let f: { r: { name: Str, ...'person } } -> { name: Str, ...'person } = { r } -> { ...r, name = \"x\" }", "f"),
        )
        assertEquals("{ r: { name: Str, ...'only } } -> Str", typeOf("let g: { r: { name: Str, ...'only } } -> Str = { r } -> r.name", "g"))
    }

    @Test fun `two bare rows a signature writes are two rows, each printed bare, and a use sees the result's fields alone`() {
        // USER 2026-12-13: a bare `...` in a result is fields the caller cannot see, so a spread of the parameter goes there.
        val src = """
            let two: { r: { name: Str, ... } } -> { name: Str, ... } = { r } -> { ...r, name = "x" }
            let used = two { r = { name = "a", age = 1 } }
        """
        val r = checked(src)
        assertEquals("{ r: { name: Str, ... } } -> { name: Str, ... }", prettyPrintType(decl(r, "two").scheme.type))
        assertEquals("{ name: Str, ... }", prettyPrintType(decl(r, "used").scheme.type))
        val read = TypeChecker().checkParsedModule(MezzeParser().parseParsedModule(src.trimIndent() + "\nlet age = used.age", "t.mz"), Paths.get("."), null, true)
        val e = (read as TypeChecker.TypeCheckResult.Failure).errors.single()
        assertEquals(com.mezze.language.parsedast.diagnostics.ErrorCode.T0303_OPEN_RECORD_FIELD_MISSING, e.code)
    }

    @Test fun `an open record type's name whose row is carried is written out with the row named`() {
        // USER 2026-12-13: `Named`'s own `...` is fields no one sees; carried to the result, the row is the caller's.
        val src = """
            type Named = { name: Str, ... }
            let carried = { r: Named } -> { ...r, name = "x" }
            let used = carried { r = { name = "n", age = 1 } }
            let hidden: { r: Named } -> Named = { r } -> { ...r, name = "x" }
            let only_read: { r: Named } -> Str = { r } -> r.name
        """
        val r = checked(src)
        assertEquals("{ r: { name: Str, ...'r } } -> { name: Str, ...'r }", prettyPrintType(decl(r, "carried").scheme.type))
        assertEquals("{ name: Str, age: Int }", prettyPrintType(decl(r, "used").scheme.type))
        assertEquals("{ r: Named } -> Named", prettyPrintType(decl(r, "hidden").scheme.type))
        assertEquals("{ r: Named } -> Str", prettyPrintType(decl(r, "only_read").scheme.type))
        val used = decl(r, "used")
        val hover = TypedAstLookup.findAtPosition(r.typedModule!!, 3, 5)
        assertEquals("{ name: Str, age: Int }", prettyPrintType((hover as TypedAstLookup.LookupResult.Binding).type), "hover on $used")
    }

    @Test fun `a printed row name reaches no stored type and no hash`() {
        val src = "let update_name = { person, new_name } -> { ...person, name = new_name }"
        val one = decl(checked(src, "one.mz"), "update_name")
        val again = decl(checked(src, "two.mz"), "update_name")
        val rows = HashSet<String>()
        fun walk(t: MezzeType) {
            if (t is MezzeType.RecordType) t.rowVar?.let { rows += it.name }
            t.anyChild { walk(it); false }
        }
        walk(one.scheme.type)
        assertEquals(1, rows.size, "one row, the parameter's, on both sides: $rows")
        assertTrue(rows.none { "person" in it }, "the row variable is not the name it prints as: $rows")
        assertEquals(one.hash, again.hash, "the declaration's identity does not depend on how its rows print")
    }
}
