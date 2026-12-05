plugins {
    kotlin("jvm")
    kotlin("plugin.serialization")
}

dependencies {
    implementation(project(":ast"))
    implementation(project(":store"))
    implementation(project(":parser"))
    implementation(project(":stdlib"))

    implementation("org.jetbrains.kotlin:kotlin-stdlib")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.6.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-cbor:1.6.2")

    testImplementation("org.junit.jupiter:junit-jupiter-api:5.9.2")
    testRuntimeOnly("org.junit.jupiter:junit-jupiter-engine:5.9.2")
    testImplementation("org.junit.jupiter:junit-jupiter-params:5.9.2")

    // Test-only: several typechecker tests use HoverInfo / the diagnostic
    // formatters (now in :langservice) as a "type-at-cursor" probe or to assert
    // rendered diagnostics. This reaches "up" from the test source set only —
    // typechecker:main never depends on :langservice, so the graph stays acyclic
    // (compileTestKotlin -> :langservice:jar -> :typechecker:jar -> main).
    testImplementation(project(":langservice"))
}

tasks.test {
    useJUnitPlatform {
        excludeTags("benchmark")
    }
    // The stress suites run in a JVM of their own (`stressTest`, below), right after.
    filter { excludeTestsMatching("*StressScalingTest") }
    finalizedBy("stressTest")

    testLogging {
        events("passed", "skipped", "failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        showStandardStreams = false
    }

    // Parallel forks (#379). Each fork is a SEPARATE JVM with an ISOLATED heap,
    // so the Truffle-engine CallTarget retention that drives cumulative heap
    // growth is now spread across N forks, each running only ~1/N of the suite.
    // That lets per-fork heap DROP below the old single-fork 3g. N is capped
    // well under ncpu (16 GB machine): 4 forks × 1.5g = 6g fits with headroom
    // for the OS + Gradle client, and avoids oversubscribing the CPU with heavy
    // Truffle JVMs.
    // MEASURED 2026-11-17 (27 GB, 16 cores, --rerun): 4 forks 193s, 8 forks 230s,
    // 12 forks 270s. More forks INFLATE the work rather than divide it — the summed
    // test time went 10.1 → 40 min at 12, every JVM loading the stdlib at once. The
    // suite is ~10 min of test time, ~151s balanced over 4: already near its floor.
    maxParallelForks = (System.getenv("MEZZE_TEST_FORKS")?.toIntOrNull() ?: 4)
    maxHeapSize = "1500m"

    // 120s (was 60s): ExhaustivenessFuzzTest's runSweep(seed, 300) sits right at
    // the old 60s bound under 4-fork parallel load and flakes on a TimeoutException
    // (passes comfortably in isolation). This module-level property overrides the
    // root default, so it must be bumped here too, not only in the root build.
    systemProperty("junit.jupiter.execution.timeout.default", "120s")
    systemProperty("junit.jupiter.execution.timeout.mode", "disabled_on_debug")

    systemProperty("mezze.project.root", rootProject.projectDir.absolutePath)
    // Typechecker phase-boundary invariants ON in the test gate so a regression
    // that re-introduces a structural fault (self-map / occurs / non-idempotent
    // substitution / leaked internal tyvar) fails an assertion at the boundary
    // instead of surfacing as a runtime miscompile. See the TC re-layering plan.
    systemProperty("mezze.invariants", "true")
}

tasks.register<Test>("bench") {
    description = "Typechecker performance benchmarks (excluded from :test)."
    group = "verification"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform {
        includeTags("benchmark")
    }
    testLogging {
        events("passed", "skipped", "failed")
        showStandardStreams = true
    }
    systemProperty("mezze.project.root", rootProject.projectDir.absolutePath)
    outputs.upToDateWhen { false }
}
// The worst-case shape suites (StressScalingTest, ProjectStressScalingTest): each size of each shape is checked
// in full, up to a 100,000-element literal and a 10,000-declaration file. In a fork that has run hundreds of
// other classes they outgrew its heap; here they have a JVM to themselves, every time `test` runs.
val stressTest = tasks.register<Test>("stressTest") {
    description = "Worst-case program shapes, measured at n..8n for linear growth."
    group = "verification"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform()
    // Only these class files are handed to the forks (a filter alone would fork a JVM for every class scanned).
    include("**/StressScalingTest.class", "**/ProjectStressScalingTest.class")
    maxParallelForks = 1
    // Each class in a JVM of its own: what one class's projects leave cached is no part of the next one's heap.
    forkEvery = 1
    maxHeapSize = "3g"
    systemProperty("mezze.project.root", rootProject.projectDir.absolutePath)
    systemProperty("mezze.invariants", "true")
    systemProperty("junit.jupiter.execution.timeout.default", "600s")
}
