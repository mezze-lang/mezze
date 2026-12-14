package com.mezze.language.cli.commands

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

/**
 * `Arbitrary` derives for a record or variant wherever it is declared, in an app `mez build` makes, run from its jar.
 *
 * The build goes through the precompiled stdlib, where an app sees only the impls of the modules it imports: `Option`'s
 * derived instance lives in `std::option`, which an app reaches through the prelude without importing it, so `Option
 * Int` had no impl here although it had one in the interpreter's own test harness. A type from another project module
 * (`Shape`) and a stdlib type (`FsError`) had none anywhere. Each is now made in the module that draws it.
 */
class BuiltAppDerivedArbitraryTest {

    @TempDir
    lateinit var project: Path

    private fun write(path: String, text: String) {
        project.resolve(path).also { it.parent.createDirectories() }.writeText(text.trimIndent() + "\n")
    }

    private fun java() = Path.of(System.getProperty("java.home"), "bin", "java").toString()

    private fun run(cmd: List<String>): Pair<Int, String> {
        val process = ProcessBuilder(cmd)
            .directory(project.toFile())
            .redirectErrorStream(true)
            .also { it.environment()["MEZZE_HOME"] = project.resolve(".home").toString() }
            .start()
        val output = com.mezze.testing.ChildOutput.within(process, 5, TimeUnit.MINUTES, "did not finish: $cmd")
        return process.exitValue() to output
    }

    @Test
    fun `an app draws imported, stdlib, anonymous and builtin generic types`() {
        write("Mezze.toml", """
            [package]
            name = "arb"
            version = "0.1.0"

            [[app]]
            name = "arb"
            path = "src/app.mz"
            entry = "main"
        """)
        write("src/shapes.mz", """
            pub type Shape = | Circle { r: Int }, Rect { w: Int, h: Int }, Dot |
            pub type Pair 'a = { l: 'a, r: 'a }
        """)
        write("src/app.mz", """
            use std::abilities::arbitrary::{ Arbitrary }
            use std::effects::sample::{ SeededSample }
            use std::effects::log::{ println, Console }
            use std::effects::filesystem::{ FsError }
            use std::collections::seq
            use std::str
            use shapes::{ Shape, Pair }

            let tag = { s: Shape } -> match s is
              Circle { ... } -> "c"
              Rect { ... } -> "r"
              Dot -> "d"

            let shapes = {} -> do
              let x: Shape = Arbitrary.arbitrary {}
              tag { s = x }

            let others = {} -> do
              let o: Option Int = Arbitrary.arbitrary {}
              let os: Option Shape = Arbitrary.arbitrary {}
              let e: FsError = Arbitrary.arbitrary {}
              let a: { age: Int, name: Str } = Arbitrary.arbitrary {}
              let p: Result Shape { z: Str } = Arbitrary.arbitrary {}
              let q: [Option (Pair Shape)] = Arbitrary.arbitrary {}
              let last = match p is
                Ok { val } -> tag { s = val }
                Err { error } -> error.z
              str::join { strings = [o.to_dbg {}, os.to_dbg {}, e.to_dbg {}, a.to_dbg {}, q.to_dbg {}, last], separator = ";" }

            let main = {} -> perform Console in perform SeededSample { seed = 3 } in do
              let tags = seq::map { xs = seq::range { start = 0, end = 60 }, f = { x } -> shapes {} }
              let drawn = seq::map { xs = seq::range { start = 0, end = 30 }, f = { x } -> others {} }
              println { msg = str::concat { l = "constructors=", r = (seq::size { xs = seq::distinct { xs = tags } }).to_str {} } }
              println { msg = str::concat { l = "drawn=", r = (seq::size { xs = drawn }).to_str {} } }
        """)
        // Built as `mez build` builds it and run from its jar. The jar's runtime part is a stand-in; the test's classpath
        // behind it supplies the runtime, as in StoredIrAppRunsTest.
        val rt = project.resolve(".home/lib/mezze-runtime.jar").also { it.parent.createDirectories() }
        java.util.zip.ZipOutputStream(java.nio.file.Files.newOutputStream(rt)).use { z ->
            z.putNextEntry(java.util.zip.ZipEntry("placeholder.txt")); z.write("runtime".toByteArray()); z.closeEntry()
        }
        val cp = System.getProperty("java.class.path")
        val (rc, built) = run(listOf(java(), "-cp", cp, "com.mezze.language.cli.MainKt", "build"))
        assertEquals(0, rc, "the app did not build:\n$built")
        val jar = project.resolve(".build/arb.jar").toString()
        val (appRc, output) = run(listOf(java(), "-cp", jar + java.io.File.pathSeparator + cp, "com.mezze.interpreter.standalone.MezzeAppMain"))
        assertEquals(0, appRc, "the app did not run:\n$output")
        assertTrue("constructors=3" in output, "60 draws of a 3-constructor imported variant must reach all three:\n$output")
        assertTrue("drawn=30" in output, "every draw must run:\n$output")
    }
}
