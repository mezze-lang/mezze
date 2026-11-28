package com.mezze.interpreter

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * The `std::datetime` operations no other test ran, each with its answer
 * checked — `:interpreter:nativeContract` listed their natives as never called
 * (`native-uncalled.txt`).
 */
class DateTimeNativeCoverageTest {
    @BeforeEach
    fun setUp() { com.mezze.language.typechecker.ModuleResolver.clearCache() }

    /** 2024-03-05T06:07:08.000000009Z */
    private val t = "datetime::instant_from_seconds { s = 1709618828, n = 9 }"

    /** [body] evaluates to [expected], an expression of the same type compared with `==`. */
    private fun same(body: String, expected: String) =
        assertEquals(true, MezzeTestHelper.run("use std::datetime\nlet got = ($body)\ngot == ($expected)"), "$body should equal $expected")

    @Test fun `an instant's parts in a zone`() {
        val z = "datetime::utc {}"
        same("datetime::month { i = $t, z = $z }", "3")
        same("datetime::day { i = $t, z = $z }", "5")
        same("datetime::hour { i = $t, z = $z }", "6")
        same("datetime::minute { i = $t, z = $z }", "7")
        same("datetime::second { i = $t, z = $z }", "8")
        same("datetime::nanos { i = $t, z = $z }", "9")
        same("datetime::instant_nano_of_second { i = $t }", "9")
    }

    @Test fun `durations from minutes and days compare as durations`() {
        same("datetime::duration_minutes { n = 2 }", "datetime::duration_seconds { n = 120 }")
        same("datetime::duration_days { n = 1 }", "datetime::duration_hours { n = 24 }")
        same("datetime::duration_minutes { n = 1 } < datetime::duration_minutes { n = 2 }", "True")
        same("datetime::add_seconds { i = $t, n = 1 } > $t", "True")
    }

    @Test fun `encodings round trip`() {
        same("datetime::instant_decode { s = datetime::instant_encode { i = $t } }", "Ok { val = $t }")
        same("datetime::duration_decode { s = datetime::duration_encode { d = datetime::duration_minutes { n = 3 } } }",
            "Ok { val = datetime::duration_minutes { n = 3 } }")
        same("datetime::zone_encode { z = datetime::utc {} }", "datetime::zone_id { z = datetime::utc {} }")
        same("match datetime::zone_decode { s = datetime::zone_encode { z = datetime::utc {} } } is\n  Ok { val = z } -> datetime::zone_id { z = z }\n  Err { error = e } -> e",
            "datetime::zone_id { z = datetime::utc {} }")
        same("datetime::zone_offset_at { z = datetime::utc {}, at = $t }", "datetime::duration_zero {}")
    }

    @Test fun `a test clock is set and read monotonically`() {
        same("""do
              let c = datetime::test_clock_at { i = datetime::epoch {} }
              datetime::test_clock_set { c = c, i = $t }
              datetime::test_clock_now { c = c }""", t)
        same("""do
              let c = datetime::test_clock_at { i = datetime::epoch {} }
              let a = datetime::test_clock_monotonic { c = c }
              datetime::test_clock_advance { c = c, d = datetime::duration_seconds { n = 5 } }
              datetime::sub_duration { a = datetime::test_clock_monotonic { c = c }, b = a }""",
            "datetime::duration_seconds { n = 5 }")
    }
}
