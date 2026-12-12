package com.mezze.language.cli.config

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ConfigFlagsTest {

    @Test fun `config flags are taken out of the args, --app stays for the command`() {
        val f = ConfigFlags.parse(listOf("--native", "-O2", "--jvm-opt", "-Xmx2g", "--app", "server", "--out-dir=dist", "--no-watch"))
        assertEquals(listOf("--native", "--app=server", "--no-watch"), f.rest)
        assertEquals(Sourced(2, Source.Flag("-O2")), f.nativeLevel)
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

    @Test fun `the last -O wins`() {
        assertEquals(1, ConfigFlags.parse(listOf("-O2", "-O1")).nativeLevel?.value)
    }

    @Test fun `nothing after -- is parsed - it belongs to the program`() {
        val f = ConfigFlags.parse(listOf("--app", "a", "--", "--jvm-opt", "-Xmx9g", "-O2"))
        assertTrue(f.jvmOpts.isEmpty())
        assertNull(f.nativeLevel)
        assertEquals(listOf("--app=a", "--", "--jvm-opt", "-Xmx9g", "-O2"), f.rest)
    }

    @Test fun `a path flag followed by another flag has no value`() {
        val f = ConfigFlags.parse(listOf("--store-dir", "--native"))
        assertEquals("--store-dir", f.problems.single().key)
        assertEquals(listOf("--native"), f.rest)
    }
}
