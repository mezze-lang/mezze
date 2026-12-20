plugins {
    java
    kotlin("jvm")
    // shadowJar: produces the slim "mezze-runtime.jar" that user apps
    // bundle. Contains :interpreter + its runtime deps only — no parser,
    // typechecker, CLI, LSP, formatter, etc. See the runtimeShadowJar
    // task below.
    id("com.gradleup.shadow") version "9.4.1"
}
// GraalPy Gradle plugin (`org.graalvm.python`) intentionally NOT applied.
// GraalPy no longer ships in bare `mez` — it arrives through the `mezze-python`
// provider package, whose `[maven]` table lists the concrete graalpy jars. That
// package ships NO Java: since the two-layer polyglot redesign it drives interop
// entirely through the first-party `Polyglot` effect (`std::polyglot::core`),
// handled by `Runtime`, the sole caller of the `__native_polyglot_*` kernel here.

// Pure Java module for Truffle DSL nodes
// The converter will be in a separate Kotlin module or in the interpreter module
java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(25))
    }
}

// Enable Vector API (incubator module) — FlpSimd uses it for SIMD-accelerated
// FusedLongPipeline/FusedLongRangePipeline hot paths.
tasks.withType<JavaCompile> {
    options.compilerArgs.addAll(listOf(
        "--add-modules=jdk.incubator.vector"
    ))
}

dependencies {
    // Core project dependencies.
    //
    // :interpreter is the runtime. The :parser and :typechecker deps
    // exist for two reasons today:
    //   1. MezzeContext (a Truffle context) holds lazy per-context
    //      parser/typechecker fields. The host can re-parse/recheck
    //      sources at runtime — but `mez build --native` user binaries
    //      never do (they execute pre-compiled FunctionIR only).
    //   2. PipelineRunner references PrecompiledStdlib (which lives in
    //      :typechecker even though it's pure runtime data —
    //      pre-compiled stdlib FunctionIRs + dep graph).
    //
    // Both could be lifted: (1) by moving the lazy parser/typechecker
    // out of MezzeContext (host concern, not language concern), (2) by
    // moving PrecompiledStdlib into :store or :stdlib. Tracked under
    // #187. Until then the deps stick.
    implementation(project(":ast"))
    implementation(project(":store"))
    implementation(project(":stdlib"))
    implementation(project(":datastructures"))
    // RuntimeServer (the JVM-side wire endpoint) speaks the v1 protocol
    // defined in :wire-protocol.
    implementation(project(":wire-protocol"))

    // SQLite, for `std::effects::db`'s first driver. Same coordinates the
    // compiler's own code store already uses (:store-sqlite), so there is one
    // SQLite version in the build rather than two.
    implementation("org.xerial:sqlite-jdbc:3.51.2.0")

    // Truffle API - for language implementation
    implementation("org.graalvm.truffle:truffle-api:25.0.3")

    // Truffle optimizing runtime (HotSpotTruffleRuntime). Without this,
    // Truffle falls back to DefaultTruffleRuntime — i.e. pure interpreter,
    // no PE, no JIT. On GraalVM JDK the compiler module
    // `org.graalvm.truffle.compiler` is already a jmod in the JDK, so this
    // single artifact is sufficient — no --upgrade-module-path needed.
    implementation("org.graalvm.truffle:truffle-runtime:25.0.3")

    // Truffle DSL annotation processor - generates specialization code
    annotationProcessor("org.graalvm.truffle:truffle-dsl-processor:25.0.3")

    // GraalVM SDK - for polyglot interop
    implementation("org.graalvm.sdk:graal-sdk:25.0.3")
    implementation("org.graalvm.polyglot:polyglot:25.0.3")

    // Truffle instrumentation tools — Chrome Inspector (CDP), DAP (VS Code
    // debug protocol), CPU sampler / tracer / memtracer, coverage, Insight.
    // Without these on the classpath, Truffle reports "Could not find option"
    // for cpusampler / coverage / inspect / etc.
    implementation("org.graalvm.tools:profiler-tool:25.0.3")
    implementation("org.graalvm.tools:chromeinspector-tool:25.0.3")
    implementation("org.graalvm.tools:dap-tool:25.0.3")
    implementation("org.graalvm.tools:coverage-tool:25.0.3")
    implementation("org.graalvm.tools:insight-tool:25.0.3")

    // HTTP client — Helidon Níma WebClient. Loom-native (blocking API on
    // virtual threads), built directly on JDK NIO + SSLEngine, no Netty.
    // Replaces Vert.x: ~12 MB jar trim and proper Loom integration (the
    // old Vert.x path did `future.get(timeout)` which pinned the calling
    // fiber).
    implementation("io.helidon.webclient:helidon-webclient:4.4.1")

    // HTTP server — Helidon WebServer, the same stack inverted. One virtual
    // thread per connection, no Netty, and the same `io.helidon.http` types
    // the client half already speaks, so a Request/Response crosses the two
    // sides without a second vocabulary. Backs `HelidonHttpServer` in
    // std::effects::http_server.
    implementation("io.helidon.webserver:helidon-webserver:4.4.1")

    // WebSockets, both sides, on the same stack. The server registers its
    // endpoints up front (WsRouting); the client's WsClient runs each session on
    // a virtual thread. Both feed a per-connection inbox that the guest's
    // blocking `receive` drains on a Truffle-owned thread (see WsNatives).
    implementation("io.helidon.webserver:helidon-webserver-websocket:4.4.1")
    implementation("io.helidon.webclient:helidon-webclient-websocket:4.4.1")

    // DSL-JSON - high performance JSON library (byte-level, no reflection, GraalVM native-image compatible)
    implementation("com.dslplatform:dsl-json:2.0.2")

    // Polyglot language providers (Python, JS, WebAssembly, …) are NOT
    // bundled here. Bare `mez` ships with the language-agnostic polyglot
    // kernel (`std::polyglot::core` + Truffle InteropLibrary bridge) and
    // JVM interop; every other guest language arrives via a user-installed
    // provider package (`mezze-python`, `mezze-js`, `mezze-wasm`, …). The
    // provider package declares the concrete `graal-<lang>-language` jars
    // it needs under `[maven]` — `mez sync` fetches those into the store
    // and puts them on the wire child's classpath at boot. Providers ship
    // NO Java: since the two-layer polyglot redesign every guest op rides
    // the first-party `Polyglot` effect (`std::polyglot::core`, handled by
    // `Runtime` — the sole `__native_*` caller), so a provider is pure
    // Mezze. Result: bare `mez` has NO python/js/wasm engine on its
    // classpath and refuses to enable those languages on the Context —
    // exactly the shape a hostable runtime should have.

    // Test dependencies
    testImplementation("org.junit.jupiter:junit-jupiter:5.10.1")
    testImplementation(project(":parser"))
    testImplementation(project(":typechecker"))
    // std::codebase end-to-end: index real code, answer through the real host.
    testImplementation(project(":codebase"))
    testImplementation(testFixtures(project(":store-sqlite")))
}

// Shared config applied to both the default `test` task and the
// opt-in `bench` task below. Keeps env-passthrough, JVM args, heap, and
// logging in one place — the only difference between the two is which
// test classes they include.
fun org.gradle.api.tasks.testing.Test.applyCommonTestConfig() {
    useJUnitPlatform()

    testLogging {
        events("started", "passed", "skipped", "failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        showStandardStreams = true
    }

    // Single fork by default (#379): wall-clock assertions (e.g.
    // VirtualThreadEffectIntegrationTest "parallel faster than sequential",
    // < 200ms) assume exclusive CPU access and flake under fork contention.
    // `tasks.test` overrides this for everything EXCEPT @TimingSensitive classes,
    // which run alone afterwards in `testTiming`.
    maxParallelForks = 1

    systemProperty("mezze.project.root", rootProject.projectDir.absolutePath)
    systemProperty("junit.jupiter.execution.timeout.default", "120s")
    systemProperty("polyglot.engine.WarnInterpreterOnly", "false")
    // Typechecker phase-boundary invariants ON — the interpreter suite type-checks
    // real programs (incl. the whole stdlib), so this is the broadest coverage of
    // the invariants. See the TC re-layering plan (Stage 0).
    systemProperty("mezze.invariants", "true")

    // Pass through MEZZE_DEBUG env var into the test JVM so the deferred
    // catches in TypeChecker print exception traces.
    System.getenv("MEZZE_DEBUG")?.let { environment("MEZZE_DEBUG", it) }
    System.getenv("MEZZE_PATHD_TRACE")?.let { environment("MEZZE_PATHD_TRACE", it) }
    System.getenv("MEZZE_BDSL_STATS")?.let { environment("MEZZE_BDSL_STATS", it) }
    System.getenv("MEZZE_BDSL_STRICT")?.let { environment("MEZZE_BDSL_STRICT", it) }
    System.getenv("MEZZE_HANDLE_LOOM")?.let { environment("MEZZE_HANDLE_LOOM", it) }
    System.getenv("MEZZE_BDSL_ENTRY")?.let { environment("MEZZE_BDSL_ENTRY", it) }
    System.getenv("MEZZE_INLINE_WRAPPERS")?.let { environment("MEZZE_INLINE_WRAPPERS", it) }
    System.getenv("MEZZE_LAZY_EFFECTS")?.let { environment("MEZZE_LAZY_EFFECTS", it) }
    System.getenv("MEZZE_LEGACY_SUSPENDED")?.let { environment("MEZZE_LEGACY_SUSPENDED", it) }
    System.getenv("MEZZE_MONO_STATS")?.let { environment("MEZZE_MONO_STATS", it) }
    System.getenv("MEZZE_MONO_TRACE")?.let { environment("MEZZE_MONO_TRACE", it) }
    System.getenv("MEZZE_DISPATCH_CENSUS")?.let { environment("MEZZE_DISPATCH_CENSUS", it) }
    System.getenv("MEZZE_DISABLE_SCALAR")?.let { environment("MEZZE_DISABLE_SCALAR", it) }
    System.getenv("MEZZE_DEBUG_TYPED")?.let { environment("MEZZE_DEBUG_TYPED", it) }
    System.getenv("MEZZE_DEBUG_INLINE")?.let { environment("MEZZE_DEBUG_INLINE", it) }
    System.getenv("MEZZE_DISABLE_INLINE")?.let { environment("MEZZE_DISABLE_INLINE", it) }
    System.getenv("MEZZE_DISABLE_DSWIRE")?.let { environment("MEZZE_DISABLE_DSWIRE", it) }
    // Diagnostic traces (task #384 investigation).
    System.getenv("MEZZE_TRAMPOLINE_TRACE")?.let { environment("MEZZE_TRAMPOLINE_TRACE", it) }
    System.getenv("MEZZE_INDIRECT_TRACE")?.let { environment("MEZZE_INDIRECT_TRACE", it) }
    System.getenv("MEZZE_CALL_TRACE")?.let { environment("MEZZE_CALL_TRACE", it) }
    // Allow opt-in to Truffle JIT for perf measurement (bench task).
    System.getenv("MEZZE_JIT")?.let { environment("MEZZE_JIT", it) }

    jvmArgs(
        "--enable-native-access=ALL-UNNAMED",
        "--add-opens=java.base/java.lang=ALL-UNNAMED",
        "--add-opens=java.base/sun.misc=ALL-UNNAMED",
        "--add-modules=jdk.incubator.vector",
        "-Djava.lang.invoke.MethodHandle.CUSTOMIZE_THRESHOLD=-1"   // BUG 78, see cli/build.gradle.kts
    )

    maxHeapSize = "2g"
}

// Names that mark a JUnit class as a benchmark / profiler / stress test
// rather than a correctness test. Filename convention — any class whose
// simple name matches one of these is routed to `:interpreter:bench`,
// not the default `test` task.
val benchClassPatterns = listOf(
    "**/*Benchmark*",
    "**/*Bench*",
    "**/*PerfTest*",
    "**/*ProfileTest*",
    "**/StdlibHofSoSurveyTest*",
    "**/MicroBenchmarkTest*",
)

// ==================== generated ops index ====================
// `META-INF/mezze/native-ops.txt` maps each native to the *Ops.kt file that
// declares it, so NativeBootstrap can load one declaration file instead of all
// of them. It used to be CHECKED IN AND HAND-EDITED — adding a declaration file
// meant copying every one of its native names into a resource, and
// NativeOpsIndexTest existed to notice when that drifted, writing the correct
// file to `build/native-ops.txt` for a human to copy over. The generator was
// always there; it was wearing a test and being applied by hand. Now it runs.
val generatedOpsIndexDir: Provider<Directory> =
    layout.buildDirectory.dir("generated/mezze-resources")

val generateNativeOpsIndex by tasks.registering(JavaExec::class) {
    description = "Writes META-INF/mezze/native-ops.txt from the NativeOp declarations."
    dependsOn(tasks.named("compileKotlin"), tasks.named("compileJava"))
    // DELIBERATELY NOT runtimeClasspath: that contains this project's own
    // processResources output, and processResources depends on this task, so
    // using it would close a cycle. The generator needs compiled CLASSES plus
    // external and sibling-project jars, which is exactly this.
    classpath = sourceSets.main.get().output.classesDirs +
        configurations.named("runtimeClasspath").get()
    mainClass.set("com.mezze.interpreter.nodes.builtin.dsl.NativeOpsIndexWriter")
    val indexFile = generatedOpsIndexDir.map { it.file("META-INF/mezze/native-ops.txt") }
    outputs.file(indexFile)
    argumentProviders.add(CommandLineArgumentProvider {
        listOf(indexFile.get().asFile.absolutePath)
    })
}

sourceSets.named("main") { resources.srcDir(generatedOpsIndexDir) }
tasks.named("processResources") { dependsOn(generateNativeOpsIndex) }

tasks.test {
    applyCommonTestConfig()
    // Everything that does not read the clock runs in parallel forks; each fork
    // is its own JVM with its own shared Engine, so the isolation below holds.
    maxParallelForks = (System.getenv("MEZZE_TEST_FORKS")?.toIntOrNull() ?: 4)
    // `MEZZE_TEST_FORK_EVERY=1`: every class in a fresh JVM — each checked cold, so a
    // verdict that depends on what an earlier class left behind shows.
    System.getenv("MEZZE_TEST_FORK_EVERY")?.toLongOrNull()?.let { forkEvery = it }
    // Classes annotated @TimingSensitive (tag "timing") read the clock and need
    // the machine to themselves: they run alone afterwards, in `testTiming`.
    useJUnitPlatform { excludeTags("timing") }
    finalizedBy("testTiming")
    // Test-isolation: the correctness suite shares one Engine
    // (MezzeTestHelper.sharedEngine) across every test, so Language-level
    // CallTarget caches + the BDSL compiler's compiled-caller cache persist and a
    // caller cached in one test can hold a baked stub to a callee whose IR only
    // lived in a now-closed Context → order-dependent "no MezzeFunction registered
    // for hash" flakes. This flips MezzeLanguage into per-parse cache clearing.
    // Set ONLY here, never on `bench`: benches share the jitEngine ACROSS Contexts
    // specifically to warm CallTargets, and per-parse clearing would force every
    // bench iteration cold and wreck the measurements.
    systemProperty("mezze.test.isolation", "true")
    // Default `test` excludes benches so `./gradlew :interpreter:test`
    // stays a fast feedback loop. Benches live in :interpreter:bench.
    benchClassPatterns.forEach { exclude(it) }
    // WireProtocolIntegrationTest spawns a JVM against the runtime shadow
    // jar; without this dep, the test runs before the jar exists and fails
    // its locateRuntimeJar precondition.
    dependsOn("runtimeShadowJar")
}

// The @TimingSensitive classes, alone in one fork, after the parallel run
// finishes. Runs whenever `test` does.
val testTiming by tasks.registering(Test::class) {
    description = "Interpreter tests that assert on wall-clock time, run serially after `test`."
    group = "verification"
    applyCommonTestConfig()
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    systemProperty("mezze.test.isolation", "true")
    System.getenv("MEZZE_TEST_FORK_EVERY")?.toLongOrNull()?.let { forkEvery = it }
    useJUnitPlatform { includeTags("timing") }
    benchClassPatterns.forEach { exclude(it) }
    mustRunAfter(tasks.test)
    dependsOn("runtimeShadowJar")
}

// The CARRIER path (MEZZE_BDSL_PARK=0): the suites that park, spawn and fold, with a parked
// CoopAsync task held on a blocked carrier thread instead of as a chain of BDSL continuations.
// BDSL suspension is the default, so `test` covers it; the carrier path is still what runs when a
// task cannot be suspended (a pinned native between the park and its boundary), so keep it green:
// run this beside any change to the task machine, the suspension wrapper or the pin rule.
val testCarrierPark by tasks.registering(Test::class) {
    description = "Continuation, async and iterator suites on the carrier path (MEZZE_BDSL_PARK=0)."
    group = "verification"
    applyCommonTestConfig()
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    systemProperty("mezze.test.isolation", "true")
    environment("MEZZE_BDSL_PARK", "0")
    maxParallelForks = (System.getenv("MEZZE_TEST_FORKS")?.toIntOrNull() ?: 4)
    filter {
        includeTestsMatching("com.mezze.interpreter.continuation.*")
        includeTestsMatching("*Async*")
        includeTestsMatching("*Promise*")
        includeTestsMatching("*Scoped*")
        includeTestsMatching("*Cancel*")
        includeTestsMatching("*IterCursor*")
        includeTestsMatching("*FoldFusion*")
        includeTestsMatching("*FusionTest*")
    }
    useJUnitPlatform()
    benchClassPatterns.forEach { exclude(it) }
    dependsOn("runtimeShadowJar")
}

// ─── Native contracts ──────────────────────────────────────────────────
//
// The type checker proves Mezze code uses each native as its declared type says;
// this proves the Java handlers answer so. `nativeContract` runs the correctness
// suite with every native call held to its checked result type
// (`-Dmezze.nativeContract=fail`, see NativeContract) and records which natives
// ran; `nativeContractVerify` then fails on any broken contract, and on any
// change to the natives the stdlib uses that no test calls: the checked-in list
// `native-uncalled.txt` may only shrink, and must be shrunk when a test starts
// calling one. `native-replaced.txt` lists, the same way, the natives tests reach
// only through a chain the build fused (`seq::sum` is one loop): their answers
// were checked, their handlers never ran.
val nativeContractDir = layout.buildDirectory.dir("native-contract")

val nativeContract by tasks.registering(Test::class) {
    description = "The interpreter suite with every native's answer held to its declared type."
    group = "verification"
    applyCommonTestConfig()
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    maxParallelForks = (System.getenv("MEZZE_TEST_FORKS")?.toIntOrNull() ?: 4)
    systemProperty("mezze.test.isolation", "true")
    systemProperty("mezze.nativeContract", "fail")
    val dir = nativeContractDir.get().asFile
    systemProperty("mezze.nativeContract.dir", dir.absolutePath)
    systemProperty("mezze.nativeContract.known", project.file("native-contract-known.txt").absolutePath)
    useJUnitPlatform { excludeTags("timing") }
    benchClassPatterns.forEach { exclude(it) }
    dependsOn("runtimeShadowJar")
    // What the run records is the point of the run: never restored from a cache, never skipped as up to date.
    outputs.dir(dir)
    outputs.cacheIf { false }
    outputs.upToDateWhen { false }
    doFirst { dir.deleteRecursively() }
    finalizedBy("nativeContractVerify")
}

val nativeContractVerify by tasks.registering {
    description = "Fails on a broken native contract, or a change to the natives no test calls."
    group = "verification"
    mustRunAfter(nativeContract)
    doLast {
        val dir = nativeContractDir.get().asFile
        val files = dir.listFiles().orEmpty()
        val violations = files.filter { it.name.startsWith("violations-") }.flatMap { it.readLines() }.filter { it.isNotBlank() }.toSortedSet()
        val called = files.filter { it.name.startsWith("called-") }.flatMap { it.readLines() }.toSet()
        if (called.isEmpty()) throw GradleException("native contract: no record of any native called under ${dir}: run :interpreter:nativeContract")
        // What a fused chain stood for: the build replaced the call, the handler never ran.
        val replacedAny = files.filter { it.name.startsWith("replaced-") }.flatMap { it.readLines() }.filter { it.isNotBlank() }.toSet()
        val used = sortedSetOf<String>()
        val native = Regex("__native_[a-z0-9_]+")
        // A native NAMED in a comment is not used: read each line up to a `#` outside a string.
        fun code(line: String): String {
            var inString = false
            var i = 0
            while (i < line.length) {
                val c = line[i]
                if (inString && c == '\\') i++
                else if (c == '"') inString = !inString
                else if (c == '#' && !inString) return line.substring(0, i)
                i++
            }
            return line
        }
        rootProject.projectDir.resolve("stdlib").walkTopDown().filter { it.isFile && it.extension == "mz" }
            .forEach { f -> f.readLines().forEach { l -> native.findAll(code(l)).forEach { used += it.value } } }
        val replaced = (used intersect replacedAny) - called
        val uncalled = used - called - replaced
        fun baselineOf(name: String): Pair<Set<String>, Set<String>> {
            val f = project.file(name)
            val listed = if (f.exists()) f.readLines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") } else emptyList()
            // `name ?`: in the list or not depending on how a concurrent test interleaves — neither way is a change.
            val either = listed.filter { it.endsWith("?") }.map { it.removeSuffix("?").trim() }.toSet()
            return (listed.filterNot { it.endsWith("?") }.toSet() + either) to either
        }
        project.layout.buildDirectory.file("native-contract-uncalled.txt").get().asFile.writeText(uncalled.joinToString("\n", postfix = "\n"))
        project.layout.buildDirectory.file("native-contract-replaced.txt").get().asFile.writeText(replaced.joinToString("\n", postfix = "\n"))
        val knownFile = project.file("native-contract-known.txt")
        val known = if (knownFile.exists()) knownFile.readLines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.map { it.split(Regex("\\s+"))[0] }.toSet() else emptySet()
        val broken = violations.map { it.substringBefore('\t') }.toSet()
        val problems = ArrayList<String>()
        val unknown = violations.filter { it.substringBefore('\t') !in known }
        if (unknown.isNotEmpty()) problems += "${unknown.size} native answer(s) outside the declared type:\n  " + unknown.joinToString("\n  ")
        val mended = known - broken
        if (mended.isNotEmpty()) problems += "${mended.size} native(s) in native-contract-known.txt no longer break their contract — remove them:\n  " + mended.sorted().joinToString("\n  ")
        for ((file, actual, what) in listOf(
            Triple("native-uncalled.txt", uncalled, "the stdlib uses that no test calls"),
            Triple("native-replaced.txt", replaced, "whose every tested call the build fused away"),
        )) {
            val (baseline, either) = baselineOf(file)
            val fresh = actual - baseline
            if (fresh.isNotEmpty()) problems += "${fresh.size} native(s) $what — add a test that runs the handler:\n  " + fresh.sorted().joinToString("\n  ")
            val now = baseline.filter { it !in actual && it !in either }
            if (now.isNotEmpty()) problems += "${now.size} native(s) in $file no longer so — remove them:\n  " + now.sorted().joinToString("\n  ")
        }
        println("native contract: ${used.size} natives used by the stdlib, ${used.size - uncalled.size - replaced.size} called, ${replaced.size} only through fused chains, ${uncalled.size} uncalled, ${violations.size} violation(s)")
        if (problems.isNotEmpty()) throw GradleException(problems.joinToString("\n"))
    }
}

// ─── Runtime shadowJar ──────────────────────────────────────────────────
//
// Produces `mezze-runtime.jar` — the slim runtime that user-app JVM
// jars bundle (and that `mez build --native` feeds to native-image).
//
// Contains: :interpreter + its runtime transitive deps (truffle, polyglot,
// helidon-webclient, kotlin-stdlib, kotlinx-serialization-cbor). Crucially NOT:
// :parser, :typechecker, :formatter, :lsp, :store-sqlite, :cli, lsp4j,
// logback, ktor. DOES include sqlite-jdbc (trimmed to the release platforms)
// so `std::effects::db`'s SqliteDb works with no install — see below.
//
// User-app build path (BuildCommand.createStandaloneJar): clones this
// jar, appends META-INF/mezze/embedded-app.cbor + .meta, sets Main-Class
// to com.mezze.interpreter.standalone.NativeMain. Same artifact works on
// JVM (`java -jar app.jar`) and as the staging input to native-image.
val runtimeShadowJar = tasks.register<com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar>("runtimeShadowJar") {
    group = "build"
    description = "Slim runtime fat-jar that user apps bundle (no CLI/LSP/parser/typechecker)."

    // The CLI's compileStdlib task produces stdlib.sqlite +
    // META-INF/mezze/stdlib-snapshot.cbor under cli/build/generated/resources/.
    // Pull those into the runtime jar so PrecompiledStdlib's
    // tryLoadFromSnapshot finds the CBOR (no sources fallback) and the
    // SQLite path still works on JVM-jar boots that prefer it.
    dependsOn(":cli:compileStdlib")

    archiveBaseName.set("mezze-runtime")
    archiveClassifier.set("")
    archiveVersion.set("")

    // Truffle API is a multi-release JAR — the JDK 21+ overlay of
    // JDKAccessor implements virtual threads (Loom). Without this
    // manifest entry, the pre-21 base class is loaded at runtime and
    // immediately throws "VirtualThread is not supported on this JDK"
    // the moment Async.spawn fires. Matches cli/build.gradle.kts's
    // mezze-lang.jar (which already sets this).
    manifest {
        attributes("Multi-Release" to "true")
    }

    from(sourceSets.main.get().output)
    from(project(":cli").layout.buildDirectory.dir("generated/resources")) {
        // Skip the per-library zip — that's CLI-only (for `mez build --native`).
        exclude("META-INF/mezze/native-classpath.zip")
        // Drop the 30 MB stdlib.sqlite blob — runtime loads stdlib from
        // META-INF/mezze/stdlib-snapshot.cbor (PrecompiledStdlib's primary
        // path). The .sqlite was only needed by the legacy code that
        // round-tripped through JDBC; with #220's wire path the runtime
        // never opens SQLite.
        exclude("stdlib.sqlite")
    }
    // Stdlib .mz sources for go-to-definition + the prelude bootstrap
    // fallback (when the CBOR snapshot is somehow missing).
    from(rootProject.projectDir.resolve("stdlib")) {
        include("**/*.mz")
        into("stdlib")
    }
    configurations = listOf(project.configurations.runtimeClasspath.get())

    // Drop tools that exist only for dev (mez dev, mez run --profile etc).
    // These live in :interpreter's runtime classpath because we want them
    // available when the CLI shells out to a JVM with this same classpath,
    // but a deployed user binary doesn't need them.
    dependencies {
        exclude(dependency("org.graalvm.tools:profiler-tool"))
        exclude(dependency("org.graalvm.tools:chromeinspector-tool"))
        exclude(dependency("org.graalvm.tools:dap-tool"))
        exclude(dependency("org.graalvm.tools:coverage-tool"))
        exclude(dependency("org.graalvm.tools:insight-tool"))
        // sqlite-jdbc STAYS. The comment here used to read "the runtime never
        // opens SQLite" and dropped the whole dependency for 26 MB — true when
        // sqlite was only the stdlib cache, which the CBOR snapshot replaced.
        // `std::effects::db`'s `SqliteDb` performer changed that: an embedded
        // database with no install step is the point, the way Python ships
        // `sqlite3` in its own stdlib, so the driver has to be here or the
        // performer is a lie. Before this it worked ONLY in the gradle test
        // JVM — `mez dev` answered "no JDBC driver on the classpath".
        //
        // What is dropped instead is the 19 platforms we do not release for.
        // The jar carries 24.5 MB of natives across 24 platform/arch pairs; the
        // five in .github/workflows/release.yml need 5.33 MB of that, so the
        // runtime grows ~3 MB compressed rather than ~14 MB.
        //
        // A user on an unlisted platform (FreeBSD, musl/Alpine, 32-bit, riscv)
        // gets sqlite-jdbc's own "no native library found" at the first `Db`
        // operation — which is accurate and actionable, and they have no `mez`
        // binary for that platform either. Add a platform here when the release
        // matrix adds one; these two lists must agree.
    }
    // Keep: Linux/x86_64, Linux/aarch64, Mac/x86_64, Mac/aarch64, Windows/x86_64.
    exclude("org/sqlite/native/FreeBSD/**")
    exclude("org/sqlite/native/Linux-Android/**")
    exclude("org/sqlite/native/Linux-Musl/**")
    exclude("org/sqlite/native/Linux/x86/**")
    exclude("org/sqlite/native/Linux/arm/**")
    exclude("org/sqlite/native/Linux/armv6/**")
    exclude("org/sqlite/native/Linux/armv7/**")
    exclude("org/sqlite/native/Linux/ppc64/**")
    exclude("org/sqlite/native/Linux/riscv64/**")
    exclude("org/sqlite/native/Windows/x86/**")
    exclude("org/sqlite/native/Windows/armv7/**")
    exclude("org/sqlite/native/Windows/aarch64/**")

    // Truffle discovers languages/instruments via ServiceLoader —
    // META-INF/services/com.oracle.truffle.api.provider.TruffleLanguageProvider
    // lists every language impl. Every contributing jar (mezze,
    // regex, nfi, …) ships its own copy of that file; the runtime jar
    // has to contain every line the merged classpath contributes.
    // Bare `mez` only bundles :interpreter's own service files —
    // language provider jars (`python-language`, `js-language`, …) are
    // absent here and only land on the wire child's classpath when a
    // user installs `mezze-python` / `mezze-js` etc. `mergeServiceFiles`
    // still runs because Truffle tools (profiler, coverage, …) also
    // contribute service files and their entries must round-trip.
    mergeServiceFiles()

    // Helidon's service registry enumerates its modules through
    // `META-INF/helidon/manifest` — a line list ("#HELIDON MANIFEST#" header
    // then each module's service-registry.json / service.loader paths). Every
    // Helidon jar ships its own; in a fat jar they collapse to ONE readable
    // entry under that fixed path, so the registry sees a single module and
    // everything else — e.g. MapperManager from io.helidon.common.mapper —
    // goes missing, and a request fails mid-route with a ServiceRegistryException.
    // Append them so the merged manifest lists every module's descriptors. The
    // repeated header lines are harmless: they are not resource paths, so the
    // loader skips them. Without this, a real Helidon server binds but cannot
    // answer a request under `mez dev` / any jar boot.
    transform(com.github.jengelman.gradle.plugins.shadow.transformers.AppendingTransformer::class.java) {
        resource.set("META-INF/helidon/manifest")
        separator.set("\n")
    }

    duplicatesStrategy = DuplicatesStrategy.INCLUDE

    // Exclude module-info.class so the merged fat-jar doesn't claim to be
    // a module (would conflict on the classpath).
    exclude("module-info.class")
    exclude("META-INF/*.SF")
    exclude("META-INF/*.DSA")
    exclude("META-INF/*.RSA")

    // No manual com/mezze/language/{parser,typechecker}/** excludes here:
    // :interpreter no longer depends on :parser or :typechecker (#222), so
    // those classes aren't on the runtime classpath at all. If a regression
    // accidentally re-introduces the dep, the shadowJar will start
    // including those packages again — the fix is to remove the dep, not to
    // pile excludes back here.
}

tasks.register<Test>("bench") {
    group = "verification"
    description = "Performance benchmarks and profiling harnesses (excluded from :test)."
    applyCommonTestConfig()
    // Wire the custom Test task to the `test` source set explicitly.
    // A registered custom Test task doesn't inherit testClassesDirs/
    // classpath the way the default `test` task does, which is why bench
    // was reporting NO-SOURCE. #70.
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    // Bench tests need longer per-test timeout — they're allowed to run
    // for tens of seconds. Override the strict 120s default applied above.
    systemProperty("junit.jupiter.execution.timeout.default", "600s")
    // Bench needs more heap than the 2g test default — the 1M-spawn
    // probe alone needs ~5GB for virtual-thread stacks.
    maxHeapSize = "10g"
    benchClassPatterns.forEach { include(it) }
    // Always re-run; bench output is informational, never up-to-date.
    outputs.upToDateWhen { false }
}

// ─── Runtime build identity ─────────────────────────────────────────────
//
// `META-INF/mezze/runtime-build.properties`: which mez built this runtime, as
// `VERSION+GIT_SHA` — the form the CLI gives its own (ProjectStore.binaryIdentity).
// The runtime reports it in WELCOME, so a refused handshake can name the build
// the runtime came from (RuntimeBuild.kt).
val runtimeBuildDir = layout.buildDirectory.dir("generated/runtime-build")
val generateRuntimeBuild by tasks.registering {
    description = "Write the runtime's build identity (version + git SHA) as a resource."
    val versionString = project.version.toString()
    val gitSha = try {
        val proc = ProcessBuilder("git", "rev-parse", "--short", "HEAD")
            .directory(rootDir)
            .redirectErrorStream(true)
            .start()
        proc.inputStream.bufferedReader().readLine()?.trim() ?: "unknown"
    } catch (_: Exception) { "unknown" }
    inputs.property("version", versionString)
    inputs.property("gitSha", gitSha)
    val out = runtimeBuildDir
    outputs.dir(out)
    doLast {
        val dir = out.get().asFile.resolve("META-INF/mezze")
        dir.mkdirs()
        dir.resolve("runtime-build.properties").writeText("version=$versionString+$gitSha\n")
    }
}
sourceSets["main"].resources.srcDir(runtimeBuildDir)
tasks.named("processResources") { dependsOn(generateRuntimeBuild) }
