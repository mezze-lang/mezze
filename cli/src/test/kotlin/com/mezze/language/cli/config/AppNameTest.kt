package com.mezze.language.cli.config

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class AppNameTest {

    @Test fun `plain lowercase names with single separators are valid`() {
        for (ok in listOf("a", "web", "api-v2", "todo_list", "a1", "my-app_2", "x".repeat(AppName.MAX)))
            assertNull(AppName.problem(ok), ok)
    }

    @Test fun `each broken rule is named`() {
        val cases = mapOf(
            "" to "is empty",
            "2fa" to "must start with a lowercase letter (a-z)",
            "-web" to "must start with a lowercase letter (a-z)",
            "_web" to "must start with a lowercase letter (a-z)",
            "Web" to "must start with a lowercase letter (a-z)",
            "webApp" to "must be lowercase",
            "my app" to "can't contain spaces; use `-` or `_` between words",
            "web.api" to "can't contain `.`: only lowercase letters, digits, `-` and `_`",
            "café" to "can't contain `é`: only lowercase letters, digits, `-` and `_`",
            "web-" to "must end with a letter or digit",
            "web_" to "must end with a letter or digit",
            "web--api" to "has `--`: use a single `-` or `_` between words",
            "web_-api" to "has `_-`: use a single `-` or `_` between words",
            "x".repeat(AppName.MAX + 1) to "is 65 characters long; an app name is at most 64",
        )
        for ((name, why) in cases) assertEquals(why, AppName.problem(name), name)
    }

    @Test fun `a suggestion is always itself valid`() {
        val bad = listOf("My App", "web-", "web--api", "2fa web", "__", "café-bar", "x".repeat(100) + "-", "-_-")
        for (b in bad) {
            val s = AppName.suggest(b)
            assertNull(AppName.problem(s), "$b → $s")
        }
        assertEquals("my-app", AppName.suggest("My App"))
        assertEquals("web", AppName.suggest("web-"))
        assertEquals("web-api", AppName.suggest("web--api"))
    }

    @Test fun `- and _ are the same separator`() {
        assertEquals(AppName.key("my-app"), AppName.key("my_app"))
    }
}
