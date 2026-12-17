package com.mezze.language.cli.config

import com.akuleshov7.ktoml.TomlInputConfig
import com.akuleshov7.ktoml.parsers.TomlParser
import com.akuleshov7.ktoml.tree.nodes.TomlArrayOfTablesElement
import com.akuleshov7.ktoml.tree.nodes.TomlKeyValueArray
import com.akuleshov7.ktoml.tree.nodes.TomlKeyValuePrimitive
import com.akuleshov7.ktoml.tree.nodes.TomlNode
import com.akuleshov7.ktoml.tree.nodes.TomlStubEmptyNode
import com.akuleshov7.ktoml.tree.nodes.TomlTable
import com.akuleshov7.ktoml.tree.nodes.TableType
import com.akuleshov7.ktoml.tree.nodes.pairs.values.TomlArray
import com.akuleshov7.ktoml.tree.nodes.pairs.values.TomlBasicString
import com.akuleshov7.ktoml.tree.nodes.pairs.values.TomlLiteralString
import com.akuleshov7.ktoml.tree.nodes.pairs.values.TomlLong
import com.akuleshov7.ktoml.tree.nodes.pairs.values.TomlValue

/**
 * The strict pass over Mezze.toml.
 *
 * The data-class decode (`Toml.decodeFromString(MezzeToml…)`) stops at the FIRST
 * unknown key, names no line, and suggests nothing. This pass walks the parsed
 * TOML tree instead — every node carries its line — and:
 *
 *  - reports EVERY key the schema does not know, with a did-you-mean
 *    (`entyr` → `entry`), and
 *  - reads the keys the configuration layer owns (`[[app]]`, `[paths]`) with
 *    their lines, so each value and each problem can name `Mezze.toml:<line>`.
 *
 * The schema mirrors [com.mezze.language.cli.`package`.MezzeToml]; a section
 * whose keys are the user's own (`[dependencies]`, `[maven]`, an `options`
 * table …) is [Schema.Free].
 */
object ManifestScan {

    /** A raw value as written, with its line. */
    sealed interface Raw {
        val line: kotlin.Int
        data class Str(val value: String, override val line: kotlin.Int) : Raw
        data class Num(val value: Long, override val line: kotlin.Int) : Raw
        data class StrList(val values: List<String>, override val line: kotlin.Int) : Raw
        /** A table (`native = { … }` or `[app.native]`): its keys in file order. */
        data class Table(val entries: Map<String, Raw>, override val line: kotlin.Int) : Raw
        /** Anything else (a boolean, a float, a mixed or nested array …): [kind] names it. */
        data class Other(val kind: String, val rendered: String, override val line: kotlin.Int) : Raw
    }

    /** One `[[app]]` block: its header line and its keys. */
    data class AppBlock(val line: Int, val keys: Map<String, Raw>)

    data class Result(
        val apps: List<AppBlock>,
        /** `[paths]` keys, or null when there is no `[paths]` table. */
        val paths: Map<String, Raw>?,
        val pathsLine: Int?,
        val problems: List<ConfigProblem>,
        /** `[tool]` keys, or null when there is no `[tool]` table. */
        val tool: Map<String, Raw>? = null,
    )

    // ─── schema ────────────────────────────────────────────────────────────

    sealed interface Schema {
        /** A table with exactly these keys — and, when [rest] is set, any other key with that shape. */
        data class Table(val keys: Map<String, Schema>, val rest: Schema? = null) : Schema
        /** An array of tables (`[[x]]`), each with this shape. */
        data class Tables(val element: Table) : Schema
        /** A table whose keys are the user's own. */
        data object Free : Schema
        /** A plain value. */
        data object Value : Schema
    }

    private fun table(vararg keys: Pair<String, Schema>) = Schema.Table(mapOf(*keys))
    private val V = Schema.Value
    private val F = Schema.Free

    /** The keys of one `[[app]]`. Public so `mez config explain` and the did-you-mean share one list. */
    val APP_KEYS = listOf("name", "path", "entry", "jvm", "native", "engine")
    val NATIVE_KEYS = listOf("build", "options")
    val PATHS_KEYS = listOf("store", "out", "deps", "home")
    val TOOL_KEYS = listOf("options")

    /** `[polyglot.<id>]` — any language id; mez knows none. */
    private val polyglotLanguage = table("packages" to V, "options" to F)

    /** `[polyglot.provider]` — the provider contract (see `MezzeToml.ProviderSection`). */
    val PROVIDER_KEYS = listOf(
        "language", "install", "runtime_env", "runtime_dir", "min_toolchain",
        "keep_context_on", "native_runtime_compilation", "shared_context",
        "options", "options_if_installed", "launchers", "eval", "install_hints",
    )
    private val polyglotProvider = Schema.Table(
        PROVIDER_KEYS.associateWith { V } + mapOf(
            "options" to F, "options_if_installed" to F, "install_hints" to F,
            "launchers" to Schema.Table(emptyMap(), rest = table("main" to V, "self" to V)),
            "eval" to table("wrap" to V, "result" to V),
        ),
    )
    private val ROOT: Schema.Table = table(
        "package" to table("name" to V, "version" to V),
        "lib" to table("path" to V),
        "app" to Schema.Tables(table(
            "name" to V, "path" to V, "entry" to V, "jvm" to V,
            "native" to table("build" to V, "options" to V),
            "engine" to F,
        )),
        "paths" to Schema.Table(PATHS_KEYS.associateWith { V }),
        "tool" to Schema.Table(TOOL_KEYS.associateWith { V }),
        "dependencies" to F,
        "dev-dependencies" to F,
        "path-dependencies" to F,
        "toolchain" to table("channel" to V),
        "polyglot" to Schema.Table(
            mapOf(
                "jvm" to table("packages" to V, "classpath" to V),
                "provider" to polyglotProvider,
            ),
            rest = polyglotLanguage,
        ),
        "contributes" to Schema.Tables(table("section" to V, "values" to F, "subsections" to F)),
        "jars" to F,
        "maven" to F,
        "maven-repo" to Schema.Tables(table("id" to V, "url" to V)),
    )

    /** Sections that were removed, with what replaced them. */
    private val MOVED = mapOf(
        "build" to "`[build] out` moved to `[paths] out`",
    )

    // ─── scan ──────────────────────────────────────────────────────────────

    fun scan(text: String): Result {
        val tree = try {
            TomlParser(TomlInputConfig()).parseString(text)
        } catch (e: Exception) {
            val detail = e.message ?: e.javaClass.simpleName
            val line = Regex("""[Ll]ine:? ?<?(\d+)""").find(detail)?.groupValues?.get(1)?.toIntOrNull() ?: 1
            return Result(emptyList(), null, null, listOf(ConfigProblem(
                key = "Mezze.toml", source = Source.Toml(line), value = null,
                message = "not valid TOML: ${detail.lineSequence().first()}",
                fix = "check for an unmatched bracket, a missing `=`, or an unquoted string",
            )))
        }
        val problems = mutableListOf<ConfigProblem>()
        walk(tree, ROOT, path = "", problems)

        val apps = mutableListOf<AppBlock>()
        var paths: Map<String, Raw>? = null
        var pathsLine: Int? = null
        var tool: Map<String, Raw>? = null
        for (child in tree.children) {
            if (child !is TomlTable) continue
            when (child.name) {
                "app" -> if (child.type == TableType.ARRAY) {
                    for (el in child.children.filterIsInstance<TomlArrayOfTablesElement>()) {
                        apps += AppBlock(el.lineNo, readEntries(el))
                    }
                } else {
                    problems += ConfigProblem(
                        key = "app", source = Source.Toml(child.lineNo), value = null,
                        message = "apps are an array of tables",
                        fix = "write `[[app]]` (two brackets), not `[app]`",
                    )
                }
                "paths" -> { paths = readEntries(child); pathsLine = child.lineNo }
                "tool" -> tool = readEntries(child)
            }
        }
        return Result(apps, paths, pathsLine, problems, tool)
    }

    private fun walk(node: TomlNode, schema: Schema, path: String, problems: MutableList<ConfigProblem>) {
        when (schema) {
            is Schema.Free, is Schema.Value -> return
            is Schema.Tables -> for (el in node.children) {
                if (el is TomlArrayOfTablesElement) walk(el, schema.element, path, problems)
            }
            is Schema.Table -> for (child in node.children) {
                if (child is TomlStubEmptyNode) continue
                val name = child.name
                val sub = schema.keys[name] ?: schema.rest
                if (sub == null) {
                    problems += unknownKey(name, path, schema.keys.keys, child.lineNo)
                    continue
                }
                if (child is TomlTable || child is TomlArrayOfTablesElement) walk(child, sub, join(path, name), problems)
            }
        }
    }

    private fun join(path: String, name: String) = if (path.isEmpty()) name else "$path.$name"

    private fun unknownKey(name: String, path: String, known: Set<String>, line: Int): ConfigProblem {
        val where = when {
            path.isEmpty() -> "at the top level"
            path == "app" -> "in [[app]]"
            else -> "in [$path]"
        }
        MOVED[join(path, name)]?.let { moved ->
            return ConfigProblem(key = join(path, name), source = Source.Toml(line), value = null,
                message = "unknown section [$name]", fix = moved)
        }
        val suggestion = Suggest.closest(name, known)
        return ConfigProblem(
            key = join(path, name), source = Source.Toml(line), value = null,
            message = "unknown key `$name` $where",
            fix = if (suggestion != null) "did you mean `$suggestion`?"
                else "known keys: ${known.sorted().joinToString(", ")}",
        )
    }

    /** A table's direct keys as [Raw] values, in file order. */
    private fun readEntries(node: TomlNode): Map<String, Raw> {
        val out = LinkedHashMap<String, Raw>()
        for (child in node.children) {
            if (child is TomlStubEmptyNode) continue
            out[child.name] = readNode(child) ?: continue
        }
        return out
    }

    private fun readNode(node: TomlNode): Raw? = when (node) {
        is TomlKeyValuePrimitive -> readValue(node.value, node.lineNo)
        is TomlKeyValueArray -> readValue(node.value, node.lineNo)
        is TomlTable -> Raw.Table(readEntries(node), node.lineNo)
        else -> null
    }

    private fun readValue(v: TomlValue, line: Int): Raw = when (v) {
        is TomlBasicString -> Raw.Str(v.content as String, line)
        is TomlLiteralString -> Raw.Str(v.content as String, line)
        is TomlLong -> Raw.Num(v.content as Long, line)
        is TomlArray -> {
            @Suppress("UNCHECKED_CAST")
            val items = v.content as List<Any?>
            val strings = items.map { item ->
                when (item) {
                    is TomlBasicString -> item.content as String
                    is TomlLiteralString -> item.content as String
                    else -> null
                }
            }
            if (strings.all { it != null }) Raw.StrList(strings.map { it!! }, line)
            else Raw.Other("an array that is not all strings", render(items), line)
        }
        else -> Raw.Other(kindOf(v), v.content.toString(), line)
    }

    private fun kindOf(v: TomlValue): String {
        val n = v::class.simpleName.orEmpty().removePrefix("Toml").lowercase()
        return when (n) {
            "boolean" -> "a boolean"
            "double" -> "a float"
            "datetime" -> "a date"
            else -> "a $n"
        }
    }

    private fun render(items: List<Any?>): String =
        items.joinToString(", ", "[", "]") { (it as? TomlValue)?.content?.toString() ?: it.toString() }
}

/** Did-you-mean over a small candidate set. */
object Suggest {
    fun closest(word: String, candidates: Collection<String>): String? {
        val w = word.lowercase()
        val best = candidates.minByOrNull { distance(w, it.lowercase()) } ?: return null
        val d = distance(w, best.lowercase())
        val limit = maxOf(1, minOf(3, (maxOf(w.length, best.length) + 2) / 3))
        return best.takeIf { d <= limit && d < maxOf(w.length, best.length) }
    }

    fun distance(a: String, b: String): Int {
        val dp = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            var prev = dp[0]
            dp[0] = i
            for (j in 1..b.length) {
                val tmp = dp[j]
                dp[j] = minOf(dp[j] + 1, dp[j - 1] + 1, prev + if (a[i - 1] == b[j - 1]) 0 else 1)
                prev = tmp
            }
        }
        return dp[b.length]
    }
}
