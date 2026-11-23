package com.mezze.language.typechecker.phase

import com.mezze.language.ast.BindingKey
import com.mezze.language.ast.MezzeType
import com.mezze.language.parser.MezzeParser
import com.mezze.language.typechecker.ModuleResolver
import com.mezze.language.typechecker.TypeChecker
import com.mezze.language.typechecker.context.TypingContext
import com.mezze.language.typechecker.context.TypingContext.Binding
import com.mezze.language.typechecker.context.TypingContext.InherentMethodInfo
import com.mezze.language.typechecker.core.TypeText
import com.mezze.language.typechecker.module.ModuleImportContext
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.nio.file.Paths

/**
 * A context with its imports deferred answers as the context with them merged:
 * every key of every map, and every map walked whole, in the same order.
 */
class DeferredImportsTest {
    @BeforeEach
    fun setUp() {
        ModuleResolver.clearCache()
        TypeChecker.clearCache()
    }

    private fun importsOf(src: String): ModuleImportContext {
        val ast = MezzeParser().parseParsedModule(src.trimIndent(), "test.mz")
        val result = TypeChecker().checkParsedModule(ast, Paths.get("."), enablePrelude = true)
        return (result as TypeChecker.TypeCheckResult.Success).importContext!!
    }

    private val collections = """
        use std::collections::map
        use std::collections::set
        use std::collections::sorted_map
        let m = 1
    """

    private val effects = """
        use std::effects::log::{ Log }
        use std::effects::exception::{ Exception }
        use std::effects::async::{ Async }
        use std::abilities::arbitrary::{ Arbitrary }
        use std::datetime
        let m = 1
    """

    // Variables are numbered as they are met: two conversions of one signature mint different ones.
    private val variable = Regex("<derived>:[0-9:-]+|@[A-Za-z_!~0-9.:]*#[0-9a-f]{1,6}|[A-Za-z_'~0-9]*#\\d+|(?:userOpen_)?row\\d+")

    private fun text(v: Any?): String = when (v) {
        is MezzeType -> TypeText.of(v)
        is Binding.Monomorphic -> "mono ${text(v.type)} ${v.sourceModule} ${v.contentHash}"
        is Binding.Polymorphic -> "poly ${v.scheme.quantifiedVars.map { it.name + "#" + it.id }} " +
            "${v.scheme.constraints.map { c -> "${c.abilityName} ${c.abilityHash} ${c.typeParam} ${c.typeVar?.let { it.name + "#" + it.id }} ${c.typeArgs.map { text(it) }}" }} " +
            "${text(v.scheme.type)} ${v.sourceModule} ${v.contentHash}"
        is InherentMethodInfo -> "${v.copy(methodType = MezzeType.IntType, targetType = null)} ${text(v.methodType)} ${v.targetType?.let { text(it) }}"
        is List<*> -> v.map { text(it) }.toString()
        else -> v.toString()
    }

    private fun shape(v: Any?): String {
        val seen = HashMap<String, Int>()
        return variable.replace(text(v)) { m ->
            when {
                m.value.startsWith("@") -> m.value
                m.value.startsWith("<") -> "<derived>"
                else -> {
                    val name = m.value.substringBefore('#', "")
                    // A fresh variable's name is as arbitrary as its number.
                    val written = if (name.isEmpty() || name.startsWith("'") || name.any { it.isDigit() }) "" else name
                    written + "~" + seen.getOrPut(m.value) { seen.size }
                }
            }
        }
    }

    private fun assertSame(base: TypingContext, imports: ModuleImportContext, names: Set<String>) {
        val merged = mergeImportContext(base, imports, names).levelMaps()
        // One key at a time, last first: an answer may not depend on what was asked before it.
        val asked = deferImportContext(base, imports, names).levelMaps().toMap()
        for ((name, map) in merged) {
            @Suppress("UNCHECKED_CAST") val deferred = asked.getValue(name) as Map<Any?, Any?>
            for ((key, value) in map.entries.reversed()) assertEquals(shape(value), shape(deferred[key]), "$name[$key]")
        }
        // A key no import answers to is the context's own to answer.
        for (key in listOf("Int::abs", "::", "abs", "", "0::abs", "zz::abs")) {
            for (name in listOf("anonymousImplMethods", "anonymousImplMethodsByName", "anonymousImplMethodsByType", "abilityOperationTypes", "effectOperationTypes")) {
                @Suppress("UNCHECKED_CAST") val deferred = asked.getValue(name) as Map<Any?, Any?>
                @Suppress("UNCHECKED_CAST") val whole = merged.toMap().getValue(name) as Map<Any?, Any?>
                assertEquals(shape(whole[key]), shape(deferred[key]), "$name[$key]")
            }
        }
        // Walked whole.
        val walked = deferImportContext(base, imports, names).levelMaps().toMap()
        for ((name, map) in merged) {
            val deferred = walked.getValue(name)
            assertEquals(map.keys.toList(), deferred.keys.toList(), "$name, its keys in order")
            assertEquals(map.values.map { shape(it) }, deferred.values.map { shape(it) }, "$name, its values in order")
        }
    }

    @Test
    fun `imports deferred over an empty context answer as imports merged into it`() {
        for (src in listOf(collections, effects)) {
            val imports = importsOf(src)
            assertTrue(imports.importedAbilityImpls.isNotEmpty() && imports.importedBindings.isNotEmpty())
            assertSame(TypingContext.empty, imports, emptySet())
            assertSame(TypingContext.empty, imports, imports.explicitlyImportedTypeNames + "Option")
            assertSame(TypingContext.empty, imports, imports.importedTypes.keys)
        }
    }

    @Test
    fun `imports deferred over a context that already has them answer as imports merged into it`() {
        // Every impl and method is registered a second time: the lists by name grow, a method replaces its entry.
        val first = importsOf(collections)
        val base = mergeImportContext(TypingContext.empty, first, emptySet())
        assertSame(base, first, emptySet())
        assertSame(base, importsOf(effects), emptySet())
    }

    @Test
    fun `a binding added over deferred imports hides the import it names and no other`() {
        val imports = importsOf(collections)
        val context = deferImportContext(TypingContext.empty, imports, emptySet())
        fun bound(c: TypingContext, name: String) = (c.lookup(BindingKey.parse(name)) as TypingContext.LookupResult.Found).binding
        fun identity(b: Binding) = when (b) {
            is Binding.Monomorphic -> b.contentHash
            is Binding.Polymorphic -> b.contentHash
        }
        val (hidden, kept) = imports.importedBindings.keys.take(2)
        val extended = context.extendMono(BindingKey.parse(hidden), MezzeType.IntType)
        assertEquals(Binding.Monomorphic(MezzeType.IntType), bound(extended, hidden))
        assertEquals(imports.importedBindings.getValue(kept).contentHash, identity(bound(extended, kept)))
        assertEquals(imports.importedBindings.getValue(hidden).contentHash, identity(bound(context, hidden)))
    }
}
