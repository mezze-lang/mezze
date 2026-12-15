package com.mezze.language.langservice.completion

import com.mezze.language.parser.MezzeParser
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/**
 * The edit that imports one name always writes a `use` that resolves: into the
 * file's existing `use` of that module, or as `use m::{ name }` — never
 * `use m::name`, which names a module `m::name` that does not exist.
 */
class ImportEditsTest {
    private fun parse(src: String) = MezzeParser().parseParsedModule(src, "app.mz")

    @Test
    fun `a name is added to the use of its module the file has`() {
        val edit = ImportEdits.addImport(parse("use std::effects::log::{ info, error }\n\nlet main = {} -> 1\n"), "std::effects::log", "warn")
        assertEquals(NeutralTextEdit(0, 36, 0, 36, ", warn"), edit)
    }

    @Test
    fun `an aliased last item keeps its alias`() {
        val edit = ImportEdits.addImport(parse("use std::effects::log::{ info as i }\nlet main = {} -> 1\n"), "std::effects::log", "warn")
        assertEquals(NeutralTextEdit(0, 34, 0, 34, ", warn"), edit)
    }

    @Test
    fun `a module the file does not import gets a new selective use after the last`() {
        val edit = ImportEdits.addImport(parse("use std::collections::seq\nuse std::int\n\nlet main = {} -> 1\n"), "std::effects::log", "warn")
        assertEquals(NeutralTextEdit(2, 0, 2, 0, "use std::effects::log::{ warn }\n"), edit)
    }

    @Test
    fun `a whole-module use is not a list to add to`() {
        val edit = ImportEdits.addImport(parse("use std::effects::log\nlet main = {} -> 1\n"), "std::effects::log", "warn")
        assertEquals(NeutralTextEdit(1, 0, 1, 0, "use std::effects::log::{ warn }\n"), edit)
    }

    @Test
    fun `a file with no use gets one above its first declaration`() {
        val edit = ImportEdits.addImport(parse("let main = {} -> 1\n"), "std::effects::log", "warn")
        assertEquals(NeutralTextEdit(0, 0, 0, 0, "use std::effects::log::{ warn }\n\n"), edit)
    }

    @Test
    fun `a name the list already has is no edit`() {
        assertNull(ImportEdits.addImport(parse("use std::effects::log::{ warn }\nlet main = {} -> 1\n"), "std::effects::log", "warn"))
    }
}
