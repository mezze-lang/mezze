package com.mezze.language.cli.commands

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ImportsProjectModuleTest {
    @Test
    fun `a program that uses only the standard library imports no project module`() {
        assertFalse(importsProjectModule("use std::effects::log::{ println }\nuse std::collections::seq\n\nlet main = 1"))
    }

    @Test
    fun `a use of any other module is a project module`() {
        assertTrue(importsProjectModule("use std::effects::log::{ println }\nuse util\n"))
        assertTrue(importsProjectModule("  pub use shapes::{ Circle }\n"))
    }

    @Test
    fun `no use at all imports nothing`() {
        assertFalse(importsProjectModule("let main = { } -> 1\n"))
    }
}
