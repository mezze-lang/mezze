package com.mezze.language.cli.config

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ConfigFlagsTest {

    @Test fun `config flags are taken out of the args, --app stays for the command`() {
        val f = ConfigFlags.parse(listOf("--native=full", "--jvm-opt", "-Xmx2g", "--app", "server", "--out-dir=dist", "--no-watch"))
        assertEquals(listOf("--native", "--app=server", "--no-watch"), f.rest, "--native=full still asks for a native build")
        assertEquals(Sourced("full", Source.Flag("--native")), f.nativeBuild)
        assertEquals(listOf("-Xmx2g"), f.jvmOpts.map { it.value })
        assertEquals("dist", f.outDir?.value)
        assertEquals("server", f.app?.value)
        assertTrue(f.problems.isEmpty())
    }

    @Test fun `repeated option flags all count, in order`() {
        val f = ConfigFlags.parse(listOf("--jvm-opt=-Xmx1g", "--jvm-opt=-Xmx2g", "--native-opt", "-march=native", "--engine-opt", "engine.Mode=latency"))
        assertEquals(listOf("-Xmx1g", "-Xmx2g"), f.jvmOpts.map { it.value })
        assertEquals(listOf("-march=native"), f.nativeOpts.map { it.value })
        assertEquals(listOf("engine.Mode=latency"), f.engineOpts.map { it.value })
    }

    @Test fun `the last --native=build wins, and a plain --native names none`() {
        assertEquals("quick", ConfigFlags.parse(listOf("--native=full", "--native=quick")).nativeBuild?.value)
        assertNull(ConfigFlags.parse(listOf("--native")).nativeBuild)
        assertNull(ConfigFlags.parse(listOf("--native-opt=-Ob")).nativeBuild, "--native-opt is not --native=")
    }

    @Test fun `the old level flags are errors that name the new spelling`() {
        val f = ConfigFlags.parse(listOf("-O1", "-O2"))
        assertNull(f.nativeBuild, "no alias: -O2 does not select a full build")
        assertTrue(f.rest.isEmpty())
        assertEquals(listOf("-O1", "-O2"), f.problems.map { it.key })
        assertEquals("use `--native=full`", f.problems[1].fix)
        assertEquals("use `--native` (quick is the default)", f.problems[0].fix)
    }

    @Test fun `nothing after -- is parsed - it belongs to the program`() {
        val f = ConfigFlags.parse(listOf("--app", "a", "--", "--jvm-opt", "-Xmx9g", "--native=full"))
        assertTrue(f.jvmOpts.isEmpty())
        assertNull(f.nativeBuild)
        assertEquals(listOf("--app=a", "--", "--jvm-opt", "-Xmx9g", "--native=full"), f.rest)
    }

    @Test fun `a path flag followed by another flag has no value`() {
        val f = ConfigFlags.parse(listOf("--store-dir", "--native"))
        assertEquals("--store-dir", f.problems.single().key)
        assertEquals(listOf("--native"), f.rest)
    }
}
