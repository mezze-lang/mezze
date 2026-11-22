package com.mezze.language.typechecker

import com.mezze.language.stdlib.LazyFunctionMap
import com.mezze.language.stdlib.SnapshotContainer
import com.mezze.language.stdlib.StdlibRuntimeSnapshot
import com.mezze.language.typechecker.module.CachedModule
import com.mezze.language.typechecker.module.ModuleTypeChecker
import com.mezze.language.typedast.TypedModule
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/**
 * The snapshot written in sections reads back, section by section, as the one object it was split from:
 * typed modules, stamped modules, lowered functions, ability impls, the modules an importer reads,
 * and what the core carries.
 *
 * The object is the stdlib as the compiler builds it from source in THIS JVM (what the precompiler
 * writes the shipped file from); reading it back through the lazy readers must give equal values.
 */
class StdlibSnapshotSectionsTest {

    private fun fromSource(): StdlibSnapshot {
        val p = PrecompiledStdlib
        val typed = p.stdlibTypedModules
        check(typed.isNotEmpty()) { "no stdlib typed modules to write — the from-source build gave nothing" }
        val cached = ModuleTypeChecker.getAllCachedModules()
            .filterKeys { it.startsWith("std::") }.values
            .filter { it.typedModule != null }
            .mapNotNull { CachedModule.of(it) }
            .filter { it.typedModule in typed }
        check(cached.isNotEmpty()) { "no checked stdlib modules to write" }
        return StdlibSnapshot(
            importContext = p.preludeImportContext,
            functions = p.preloweredFunctions,
            performers = p.preloweredPerformerRecords.map { it.toList() },
            dependencyGraph = p.stdlibDependencyGraph,
            abilityImpls = p.stdlibAbilityImpls,
            declHashes = p.stdlibDeclHashes,
            moduleHashes = p.stdlibModuleHashes,
            typedModules = typed,
            identities = StdlibIdentities.table(),
            modules = cached,
            dictMethods = p.preloweredDictMethods,
            stamped = ModuleResolver.getAllStampedSources().filter { it.modulePath.startsWith("std::") },
        )
    }

    private val original by lazy { fromSource() }
    private val file by lazy { StdlibSnapshot.encode(original) }
    private val container by lazy { SnapshotContainer.parse(file) }

    @Test
    fun `every part reads back as it was written`() {
        val back = StdlibSnapshot.readEager(container)
        assertEquals(original.importContext, back.importContext)
        assertEquals(original.declHashes, back.declHashes)
        assertEquals(original.moduleHashes, back.moduleHashes)
        assertEquals(original.identities, back.identities)
        assertEquals(original.performers, back.performers)
        assertEquals(original.dependencyGraph, back.dependencyGraph)
        assertEquals(original.dictMethods, back.dictMethods)
        assertEquals(original.abilityImpls, back.abilityImpls)
        assertEquals(original.functions, back.functions)
        assertEquals(original.typedModules.keys.toList(), back.typedModules.keys.toList(), "typed modules, in order")
        for ((h, t) in original.typedModules) assertEquals(t, back.typedModules[h], "typed module ${t.path}")
        assertEquals(original.stamped, back.stamped)
        assertEquals(original.modules, back.modules, "modules, with their parsed bodies put back")
    }

    @Test
    fun `typed modules are each their own section, read on their own`() {
        val reader = SectionMap(container.decode(StdlibSnapshot.CORE, SnapshotCore.serializer()).typedOrder) { h ->
            container.decode(StdlibSnapshot.typedSection(h), TypedModule.serializer())
        }
        SnapshotContainer.resetDecodeLog()
        val some = original.typedModules.entries.last()
        assertEquals(some.value, reader[some.key])
        assertEquals(setOf(StdlibSnapshot.typedSection(some.key)), SnapshotContainer.decodeLog().keys, "one module read, nothing else")
        assertEquals(1, reader.readCount())
    }

    @Test
    fun `lowered functions are chunked by source file and read lazily`() {
        val core = container.decode(StdlibRuntimeSnapshot.CORE_SECTION, StdlibRuntimeSnapshot.coreSerializer)
        val map = LazyFunctionMap(container, core.functionChunks)
        assertEquals(original.functions.keys, map.keys)
        SnapshotContainer.resetDecodeLog()
        val one = original.functions.values.first()
        assertEquals(one, map[one.hash])
        assertEquals(1, SnapshotContainer.decodeLog().keys.count { it.startsWith("functions/") })
        assertTrue(core.functionChunks.size > 1, "more than one chunk, or there is no laziness to test")
    }

    @Test
    fun `the core carries what a check needs without reading a module`() {
        val core = container.decode(StdlibSnapshot.CORE, SnapshotCore.serializer())
        val ctors = HashSet<String>()
        for (m in original.typedModules.values) for (d in m.decls) {
            if (d is com.mezze.language.typedast.TypedTypeDecl) when (val def = d.definition) {
                is com.mezze.language.typedast.TypedVariantDef -> ctors.addAll(def.constructors.keys)
                is com.mezze.language.typedast.TypedNewtypeDef -> ctors.add(def.constructor)
                else -> {}
            }
        }
        assertTrue(ctors.isNotEmpty())
        assertEquals(ctors, core.constructorNames, "the constructors an anonymous constructor is checked against")
        val stampedDecls = original.stamped.flatMap { it.module.decls }
        assertEquals(stampedDecls.filterIsInstance<com.mezze.language.parsedast.ParsedAbilityDecl>().map { it.name }.toSet(), core.abilityNames)
        assertEquals(stampedDecls.filterIsInstance<com.mezze.language.parsedast.ParsedEffectDecl>().map { it.name }.toSet(), core.effectNames)
        assertEquals(original.modules.map { it.modulePath }, core.modules.map { it.path })
    }

    @Test
    fun `the file's schema fingerprint is the build's and the layout is part of it`() {
        assertEquals(StdlibSnapshot.schemaFingerprint, container.index.schema)
        assertTrue(SnapshotContainer.FORMAT >= 2)
    }
}
