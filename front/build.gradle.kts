plugins {
    kotlin("jvm")
}

repositories {
    mavenCentral()
}

// The new front end: interned names, sources and spans, and the interned type
// table. Depends on :ast only for `Hash` and, while the old pipeline exists, for
// the converters to and from its types.
dependencies {
    implementation("org.jetbrains.kotlin:kotlin-stdlib")
    api(project(":ast"))

    // The stdlib's checked types: the corpus the converters are tested on.
    testImplementation(project(":typechecker"))
    testImplementation("org.junit.jupiter:junit-jupiter-api:5.9.2")
    testRuntimeOnly("org.junit.jupiter:junit-jupiter-engine:5.9.2")
}

kotlin {
    jvmToolchain(25)
}

tasks.test {
    useJUnitPlatform()
    maxHeapSize = "1g"
    // The checked stdlib the converters are tested on is :cli's generated snapshot.
    dependsOn(":cli:compileStdlib")
    classpath += files(project(":cli").layout.buildDirectory.dir("generated/resources"))
}
