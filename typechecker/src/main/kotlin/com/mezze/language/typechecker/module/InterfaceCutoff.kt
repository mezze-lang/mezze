package com.mezze.language.typechecker.module

import com.mezze.language.ast.MezzeType
import com.mezze.language.ast.hashing.HashScheme
import com.mezze.language.parsedast.ParsedAbilityDecl
import com.mezze.language.parsedast.ParsedDecl
import com.mezze.language.parsedast.ParsedEffectDecl
import com.mezze.language.parsedast.ParsedImplAbilityDecl
import com.mezze.language.parsedast.ParsedLetDecl
import com.mezze.language.parsedast.ParsedModule
import com.mezze.language.parsedast.ParsedPerformerDecl
import com.mezze.language.parsedast.ParsedPubUseDecl
import com.mezze.language.parsedast.ParsedTopLevelExpr
import com.mezze.language.parsedast.ParsedTypeAnnotation
import com.mezze.language.parsedast.ParsedTypeDecl
import com.mezze.language.parsedast.ParsedUseDecl
import com.mezze.language.parsedast.Visibility
import com.mezze.language.typedast.Hash
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import java.security.MessageDigest

/*
 * Early cutoff by interface.
 *
 * A declaration's identity covers what it references, transitively, so editing
 * one body changes the identity of everything above it. What a module's CHECK
 * reads of another module is less: the other module's interface — exported
 * types, declarations' headers, impls and performers as written, the summaries
 * it carries. A module whose own source is unchanged and whose imports'
 * interfaces are unchanged checks the same way, up to the identities it names.
 *
 * So a checked module keeps a [CheckTrace]: its source hash, and for every
 * project module it imports that module's [ModuleIface] as it was — the shape
 * (everything but exported values' types) of it and of everything it imports in
 * turn, as one digest, and the types of its exported values whose names the
 * module's source mentions. While the trace holds, its
 * result is taken; the identities it holds are re-pointed ([Repoint]) to what
 * stamping gives them now. Identities are compared nowhere in the trace: an
 * interface names a declaration whose identity can change without its
 * interface changing (a `let`, an impl, a performer — all with bodies) by a
 * symbol, never by its hash ([DeclSymbols]).
 */

/** A declaration's name for the cutoff: what stays the same when only what it references changes. */
internal object DeclSymbols {
    /**
     * Every declaration of a stamped [tree], symbol -> identity, in order; each
     * impl's and performer's operation hashes ([Hash.computeOpHash]) too.
     */
    fun of(tree: ParsedModule): Map<String, Hash> {
        val out = LinkedHashMap<String, Hash>()
        var lets = 0; var impls = 0; var exprs = 0
        for (d in tree.decls) when (d) {
            is ParsedLetDecl -> {
                val n = lets++
                val id = d.contentHash ?: continue
                out.putIfAbsent(if (d.isSimpleBinding) "let:${d.variableName}" else "let#$n", id)
            }
            is ParsedTypeDecl -> d.contentHash?.let { out.putIfAbsent("type:${d.name}", it) }
            is ParsedAbilityDecl -> d.contentHash?.let { out.putIfAbsent("ability:${d.name}", it) }
            is ParsedEffectDecl -> d.contentHash?.let { out.putIfAbsent("effect:${d.name}", it) }
            is ParsedPerformerDecl -> d.contentHash?.let { id ->
                val s = "performer:${d.performerName}"
                if (out.putIfAbsent(s, id) == null) for (op in d.operations) out.putIfAbsent("$s.op:${op.name}", Hash.computeOpHash(id, op.name))
            }
            is ParsedImplAbilityDecl -> {
                val s = "impl#${impls++}"
                val id = d.contentHash ?: continue
                out[s] = id
                for (op in d.operations) out.putIfAbsent("$s.op:${op.name}", Hash.computeOpHash(id, op.name))
            }
            is ParsedTopLevelExpr -> {
                val n = exprs++
                d.contentHash?.let { out["expr#$n"] = it }
            }
            is ParsedUseDecl, is ParsedPubUseDecl -> {}
        }
        return out
    }

    /**
     * Whether a declaration of this symbol can change identity while nothing an
     * importer reads of it does: it has a body. A type, ability or effect has
     * none — its identity is a function of what it says, and is compared as is.
     */
    fun unstable(symbol: String): Boolean =
        !(symbol.startsWith("type:") || symbol.startsWith("ability:") || symbol.startsWith("effect:"))
}

/** Unstable identities -> "module|symbol", over a module and its import closure: one map per module. */
internal class Normalizer(private val parts: List<Part>) {
    /**
     * One module's names. Over a module's whole import closure, asking every part's map for every identity
     * named — most of them types, which no part holds — was a lookup per part per identity, quadratic in the
     * project's depth (MEASURED: a sixth of the writer's time keeping a 1,601-module project). The parts are
     * indexed together instead ([Index]): an identity is looked up once, in the index, and the part that
     * answers is the first of this normalizer's that holds it, as the walk over them found it.
     */
    class Part internal constructor(internal val names: Map<String, String>) {
        /** The [Index] this part was last entered in. */
        @Volatile internal var index: Index? = null
    }

    /**
     * Every part's identities, each with the parts that hold it: shared by every normalizer made while it is
     * the current one ([current]). A normalizer keeps the index it entered its parts in.
     */
    internal class Index {
        /** Identity -> the one [Part] that holds it, or an array of them. */
        val holders = java.util.concurrent.ConcurrentHashMap<String, Any>()

        fun enter(part: Part) {
            if (part.index === this) return
            synchronized(this) {
                if (part.index === this) return
                for (hex in part.names.keys) {
                    val held = holders[hex]
                    holders[hex] = when (held) {
                        null -> part
                        is Part -> if (held === part) held else arrayOf(held, part)
                        else -> @Suppress("UNCHECKED_CAST") (held as Array<Part>).let { if (it.any { p -> p === part }) it else it + part }
                    }
                }
                part.index = this
            }
        }
    }

    private val index: Index = current()
    /** Each of [parts]' place in the walk; the first place where a part is listed twice. */
    private val position = java.util.IdentityHashMap<Part, Int>(parts.size * 2).also { m ->
        parts.forEachIndexed { i, p -> index.enter(p); m.putIfAbsent(p, i) }
    }

    fun name(hex: String): String? {
        when (val held = index.holders[hex] ?: return null) {
            is Part -> return if (position.containsKey(held)) held.names[hex] else null
            else -> {
                var best: Part? = null
                var at = Int.MAX_VALUE
                @Suppress("UNCHECKED_CAST")
                for (p in held as Array<Part>) { val i = position[p] ?: continue; if (i < at) { at = i; best = p } }
                return best?.names?.get(hex)
            }
        }
    }

    fun norm(hex: String): String = name(hex) ?: hex

    val isEmpty: Boolean get() = parts.all { it.names.isEmpty() }

    companion object {
        /** Each module's part, by its table (the object): the same for every module that imports it. */
        private val parts = java.util.IdentityHashMap<Map<String, Hash>, Pair<String, Part>>()

        @Volatile private var index = Index()

        private fun current(): Index = index

        /** One module's part: its unstable declarations' identities, named. */
        fun part(path: String, table: Map<String, Hash>): Part {
            synchronized(parts) { parts[table]?.takeIf { it.first == path }?.let { return it.second } }
            val names = if (table is com.mezze.language.typechecker.RecordDecls) table.unstableNames(path) else HashMap<String, String>().also { m ->
                for ((sym, id) in table) if (DeclSymbols.unstable(sym)) m[id.hex] = "$path|$sym"
            }
            val part = Part(names)
            synchronized(parts) {
                // A new index with the parts kept: what held on to the old one keeps it.
                if (parts.size > 4096) { parts.clear(); index = Index() }
                parts[table] = path to part
            }
            return part
        }
    }
}

/**
 * Canonical text of a serializable value, for hashing: source locations and
 * comments left out, identities named through a [Normalizer], and type and row
 * variables numbered by first appearance (a variable is its id — two of one
 * name are still two).
 */
internal object Canon {
    private val dropped = setOf("loc", "leadingComments", "trailingComment", "docComment", "doc")
    private val rowName = Regex("^(userOpen_)?row\\d+$")

    fun <T> of(serializer: KSerializer<T>, value: T, n: Normalizer): String {
        val sb = StringBuilder()
        Text(n, sb).encodeSerializableValue(serializer, value)
        return sb.toString()
    }

    /**
     * [of]'s text, written as the value is encoded: element by element, a location
     * or a comment left out, an identity normalized, a variable numbered by first
     * appearance. (Encoded to a JSON tree and that tree walked, it was most of what
     * working out an interface allocated.) It is only ever digested, by a build
     * that keeps it beside its own compiler tag: what matters is what it covers.
     */
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    private class Text(val n: Normalizer, val sb: StringBuilder) : kotlinx.serialization.encoding.AbstractEncoder() {
        override val serializersModule: kotlinx.serialization.modules.SerializersModule = kotlinx.serialization.modules.EmptySerializersModule()
        private val vars = HashMap<String, String>()

        override fun encodeElement(descriptor: kotlinx.serialization.descriptors.SerialDescriptor, index: Int): Boolean {
            val kind = descriptor.kind
            if (kind == kotlinx.serialization.descriptors.StructureKind.CLASS || kind == kotlinx.serialization.descriptors.StructureKind.OBJECT) {
                val name = descriptor.getElementName(index)
                if (name in dropped) return false
                sb.append(name).append(':')
            } else sb.append(',')
            return true
        }

        override fun beginStructure(descriptor: kotlinx.serialization.descriptors.SerialDescriptor): kotlinx.serialization.encoding.CompositeEncoder {
            sb.append('{'); return this
        }

        override fun beginCollection(descriptor: kotlinx.serialization.descriptors.SerialDescriptor, collectionSize: Int): kotlinx.serialization.encoding.CompositeEncoder {
            sb.append('[').append(collectionSize); return this
        }

        override fun endStructure(descriptor: kotlinx.serialization.descriptors.SerialDescriptor) { sb.append('}') }

        override fun <T> encodeSerializableValue(serializer: kotlinx.serialization.SerializationStrategy<T>, value: T) {
            when (value) {
                is com.mezze.language.parsedast.Loc -> { sb.append('L'); return }
                // A type variable: its identity is its id; its name only for what a name decides
                // (a placeholder, a foreign kind, a written `'` variable) — a fresh one's number is noise.
                is com.mezze.language.ast.TypeVar -> {
                    val name = value.name
                    val cls = when {
                        name == com.mezze.language.ast.TypeVar.UNKNOWN_NAME || name == com.mezze.language.ast.TypeVar.FOREIGN_KIND_NAME -> name
                        name.startsWith("'") -> "'"
                        else -> ""
                    }
                    sb.append("TV(").append(vars.getOrPut(name + "/" + value.id) { cls + "#" + vars.size }).append(')')
                    return
                }
                is com.mezze.language.ast.RowVar -> if (rowName.matches(value.name)) {
                    sb.append("RV(").append(vars.getOrPut("row:" + value.name) { (if (value.name.startsWith("userOpen_")) "u" else "r") + "#" + vars.size }).append(')')
                    return
                }
            }
            super.encodeSerializableValue(serializer, value)
        }

        override fun encodeNull() { sb.append('n') }
        override fun encodeNotNullMark() {}
        override fun encodeBoolean(value: Boolean) { sb.append(if (value) 't' else 'f') }
        override fun encodeByte(value: Byte) { sb.append(value.toInt()) }
        override fun encodeShort(value: Short) { sb.append(value.toInt()) }
        override fun encodeInt(value: Int) { sb.append(value) }
        override fun encodeLong(value: Long) { sb.append(value) }
        override fun encodeFloat(value: Float) { sb.append(value) }
        override fun encodeDouble(value: Double) { sb.append(value) }
        override fun encodeChar(value: Char) { sb.append('\'').append(value) }
        override fun encodeEnum(enumDescriptor: kotlinx.serialization.descriptors.SerialDescriptor, index: Int) { sb.append(enumDescriptor.getElementName(index)) }
        override fun encodeString(value: String) {
            val shown = if (isIdentity(value)) n.norm(value) else value
            sb.append('"').append(shown.length).append(':').append(shown)
        }

        /** A run of 32 or more hex digits: an identity, normalized where it is an unstable one. */
        private fun isIdentity(s: String): Boolean {
            if (s.length < 32) return false
            for (c in s) if (!(c in '0'..'9' || c in 'a'..'f')) return false
            return true
        }
    }

    /**
     * A type's canonical text, written directly (the serialized form, walked, was
     * most of what keeping an interface cost): every field of every [MezzeType]
     * case, sets sorted, maps in their order, variables as in [of].
     */
    fun type(t: MezzeType?, n: Normalizer): String =
        if (t == null) "-" else StringBuilder().also { TypeText(n).type(t, it) }.toString()

    fun constraint(c: MezzeType.FunctionAbilityConstraint, n: Normalizer): String =
        StringBuilder().also { TypeText(n).constraint(c, it) }.toString()

    private class TypeText(val n: Normalizer) {
        val vars = HashMap<String, String>()

        /**
         * A long text refers back to a part it has written before, by number: a type that is a graph
         * (`x1 = { a = x0, b = x0 }`, level upon level) written out doubles at every level. A short one
         * — nearly every type — is written whole, as it always was (see [com.mezze.language.ast.SharedWalk]).
         */
        private var steps = 0
        private var written: HashMap<MezzeType, Int>? = null

        /** True when [t] was written before, and its number is now written instead. */
        private fun writtenBefore(t: MezzeType, sb: StringBuilder): Boolean {
            val w = written ?: run {
                if (++steps <= com.mezze.language.ast.SharedWalk.LONG) return false
                HashMap<MezzeType, Int>().also { written = it }
            }
            w[t]?.let { sb.append('@').append(it); return true }
            w[t] = w.size
            return false
        }

        fun tv(v: com.mezze.language.ast.TypeVar, sb: StringBuilder) {
            val cls = when {
                v.name == com.mezze.language.ast.TypeVar.UNKNOWN_NAME || v.name == com.mezze.language.ast.TypeVar.FOREIGN_KIND_NAME -> v.name
                v.name.startsWith("'") -> "'"
                else -> ""
            }
            sb.append("TV(").append(vars.getOrPut(v.name + "/" + v.id) { cls + "#" + vars.size }).append(')')
        }

        fun row(r: com.mezze.language.ast.RowVar?, sb: StringBuilder) {
            if (r == null) { sb.append("closed"); return }
            sb.append("RV(").append(vars.getOrPut("row:" + r.name) { (if (r.isUserSpecified()) "u" else "r") + "#" + vars.size }).append(')')
        }

        fun ident(i: com.mezze.language.ast.TypeIdentity, sb: StringBuilder) {
            when (i) {
                is com.mezze.language.ast.TypeIdentity.Declared -> sb.append("D(").append(n.norm(i.hash.hex)).append(',').append(i.displayName).append(')')
                is com.mezze.language.ast.TypeIdentity.Builtin -> sb.append("B(").append(i.name).append(')')
                com.mezze.language.ast.TypeIdentity.Anonymous -> sb.append("A")
            }
        }

        fun list(ts: List<MezzeType>, sb: StringBuilder) {
            sb.append('[')
            ts.forEachIndexed { i, t -> if (i > 0) sb.append(','); type(t, sb) }
            sb.append(']')
        }

        fun constraint(c: MezzeType.FunctionAbilityConstraint, sb: StringBuilder) {
            sb.append("C(").append(c.abilityName).append(',').append(c.abilityHash?.let { n.norm(it.hex) }).append(',')
            list(c.typeArgs, sb)
            for ((k, v) in c.associatedTypeBindings) { sb.append(',').append(k).append('='); type(v, sb) }
            sb.append(')')
        }

        fun type(t: MezzeType, sb: StringBuilder) {
            if ((t is MezzeType.RecordType || t is MezzeType.VariantType || t is MezzeType.FunctionType ||
                    t is MezzeType.TypeApplication || t is MezzeType.NewtypeType) && writtenBefore(t, sb)) return
            when (t) {
                is MezzeType.IntType -> sb.append("Int")
                is MezzeType.FloatType -> sb.append("Float")
                is MezzeType.StringType -> sb.append("Str")
                is MezzeType.FracType -> sb.append("Frac")
                is MezzeType.CharType -> sb.append("Char")
                is MezzeType.BytesType -> sb.append("Bytes")
                is MezzeType.VarType -> tv(t.variable, sb)
                is MezzeType.RecordType -> {
                    sb.append("Rec{")
                    for ((k, v) in t.fields) { sb.append(k).append(':'); type(v, sb); sb.append(';') }
                    sb.append('|'); row(t.rowVar, sb); sb.append('|'); ident(t.identity, sb); list(t.typeArgs, sb); sb.append('}')
                }
                is MezzeType.VariantType -> {
                    sb.append("Var{")
                    for ((k, v) in t.constructors) { sb.append(k).append(':'); if (v == null) sb.append('-') else type(v, sb); sb.append(';') }
                    sb.append('|'); row(t.rowVar, sb); sb.append('|'); list(t.typeArgs, sb); ident(t.identity, sb)
                    sb.append('|').append(t.ascriptionWall).append('}')
                }
                is MezzeType.NewtypeType -> {
                    sb.append("New{").append(t.name).append(',').append(t.constructor).append(',')
                    type(t.wrappedType, sb); sb.append(','); ident(t.identity, sb); sb.append('}')
                }
                is MezzeType.TypeApplication -> {
                    sb.append("App{").append(t.constructor).append(','); list(t.args, sb); sb.append(','); ident(t.identity, sb); sb.append('}')
                }
                is MezzeType.FunctionType -> {
                    sb.append("Fn{"); type(t.paramType, sb); sb.append("->"); type(t.returnType, sb); sb.append('<')
                    t.effects?.let { type(it, sb) } ?: sb.append("pure")
                    sb.append(">with[")
                    t.abilityConstraints.forEachIndexed { i, c -> if (i > 0) sb.append(','); constraint(c, sb) }
                    sb.append("]}")
                }
                is MezzeType.EffectRow -> {
                    sb.append("Row{").append(t.effects.sorted())
                    sb.append(t.effectInstances.map { e ->
                        StringBuilder().also { b ->
                            b.append(e.name)
                            for ((k, v) in e.associatedTypes) { b.append(',').append(k).append('='); type(v, b) }
                        }.toString()
                    }.sorted())
                    sb.append(t.effectHashes.entries.map { it.key + "=" + n.norm(it.value.hex) }.sorted())
                    sb.append('|'); row(t.rowVar, sb)
                    sb.append('|').append(t.performed).append('|').append(t.caughtByAncestor.sorted()).append('|').append(t.declaredOnCallback).append('}')
                }
            }
        }
    }

    fun sha256(s: String): String =
        java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.toByteArray()))

    /**
     * [sha256] of lines joined by newlines, each digested as it is added: a line of [of] is written into one
     * buffer kept for the next, never made a string.
     */
    class Digest {
        private val md = MessageDigest.getInstance("SHA-256")
        private var first = true
        private val sb = StringBuilder(256)
        private val encoder = Charsets.UTF_8.newEncoder()
            .onMalformedInput(java.nio.charset.CodingErrorAction.REPLACE)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPLACE)
        private val bytes = java.nio.ByteBuffer.allocate(8192)

        operator fun plusAssign(line: String) {
            if (!first) md.update('\n'.code.toByte())
            first = false
            md.update(line.toByteArray())
        }

        /** [prefix] and [Canon.of]'s text of [value], as one line. */
        fun <T> of(serializer: KSerializer<T>, value: T, n: Normalizer, prefix: String = "") {
            sb.setLength(0)
            sb.append(prefix)
            Text(n, sb).encodeSerializableValue(serializer, value)
            if (!first) md.update('\n'.code.toByte())
            first = false
            // As String.toByteArray encodes: UTF-8, a lone surrogate as `?`.
            encoder.reset()
            val chars = java.nio.CharBuffer.wrap(sb)
            while (true) {
                val r = encoder.encode(chars, bytes, true)
                bytes.flip(); md.update(bytes); bytes.clear()
                if (r.isUnderflow) break
            }
            while (true) {
                val r = encoder.flush(bytes)
                bytes.flip(); md.update(bytes); bytes.clear()
                if (r.isUnderflow) break
            }
            // A very long one is not kept for the next.
            if (sb.length > 1 shl 16) { sb.setLength(0); sb.trimToSize() }
        }

        fun hex(): String = java.util.HexFormat.of().formatHex(md.digest())
    }

    /** [sha256] of [lines] joined by newlines, without joining them. */
    fun sha256(lines: List<String>): String {
        val md = MessageDigest.getInstance("SHA-256")
        lines.forEachIndexed { i, l -> if (i > 0) md.update('\n'.code.toByte()); md.update(l.toByteArray()) }
        return java.util.HexFormat.of().formatHex(md.digest())
    }
}

/**
 * What a module that imports this one can observe of it at type-check time.
 *
 * [lets] holds each exported value's hash: its name, visibility, annotation as
 * written, metadata, and its type — inferred and exported, ability constraints
 * and effect row included, variables numbered by first appearance. [shape]
 * covers everything else an importer reads (see [Interfaces.of]).
 */
@Serializable
data class ModuleIface(val shape: String, val lets: Map<String, String>) {
    /** [lets] as a trace lists them, by name: sorted once, however many importers' traces take them. */
    internal val sortedLets: List<CheckTrace.Let> by lazy { lets.map { (k, v) -> CheckTrace.Let(k, v) }.sortedBy { it.name } }
}

/**
 * See the file comment. [deps] are the project modules the module imports itself, by path: each with
 * its deep shape (its own interface shape and, transitively, those of what it imports — one digest)
 * and the types of the values of it that the module's source names.
 */
@Serializable
data class CheckTrace(
    val format: Int,
    val compiler: String,
    val scheme: Int,
    val sourceHash: String,
    val deps: List<Dep>,
    /** Every unstable identity the module's interface holds, with the declaration it is. */
    val repoint: List<Repoint>,
) {
    @Serializable
    data class Dep(val path: String, val shape: String, val lets: List<Let>)

    @Serializable
    data class Let(val name: String, val hash: String)

    @Serializable
    data class Repoint(val hex: String, val module: String, val symbol: String)

    /** The CHECK KEY: what the module's checking depends on, as one hash. */
    val key: String get() = Canon.sha256(buildString {
        append(format).append('|').append(compiler).append('|').append(scheme).append('|').append(sourceHash)
        for (d in deps) {
            append('\n').append(d.path).append(' ').append(d.shape)
            for (l in d.lets) append(' ').append(l.name).append('=').append(l.hash)
        }
    })

    companion object {
        /** Bump when what a trace covers, or how an interface is hashed, changes. */
        const val FORMAT = 4
    }
}

/**
 * What the cutoff keeps of a checked module: its interface for importers, and
 * the trace its own reuse is decided by — null when it is reused only while
 * its identity is unchanged (stamped with others, macro-expanded, or a
 * frontend's file: inputs the trace does not follow).
 */
class Cutoff internal constructor(
    val iface: ModuleIface,
    trace: CheckTrace?,
    cachedBytes: Lazy<ByteArray>,
    /** The module's effect and ability declarations, as its [cached] holds them. */
    internal val headers: List<ParsedDecl> = emptyList(),
) {
    internal constructor(iface: ModuleIface, trace: CheckTrace?, cached: ByteArray, headers: List<ParsedDecl> = emptyList()) :
        this(iface, trace, lazyOf(cached), headers)

    /** The trace and the encoding, as held: in memory, or read back from where they were kept ([release]). One field, read whole. */
    private class Held(val trace: Lazy<CheckTrace?>, val cached: Lazy<ByteArray>)

    @Volatile
    private var held = Held(lazyOf(trace), cachedBytes)

    val trace: CheckTrace? get() = held.trace.value

    /** The module's [CachedModule] (no parsed tree), encoded: what is kept, and what a re-pointing rewrites. */
    internal val cached: ByteArray get() = held.cached.value

    /**
     * Let go of the trace and the encoding once they are kept: read back with [reload] — the
     * encoding and the trace as kept — the first time something asks. The interface stays:
     * importers read it.
     */
    internal fun release(reload: () -> Pair<ByteArray, CheckTrace?>) {
        val both = lazy(reload)
        held = Held(lazy { both.value.second }, lazy { both.value.first })
    }
}

internal object Interfaces {
    /** The words of a module's source — every value name its check can look up is one of them: each `[A-Za-z_][A-Za-z0-9_]*`. */
    fun words(text: String): Set<String> {
        val out = HashSet<String>()
        val n = text.length
        var i = 0
        while (i < n) {
            val c = text[i]
            if (c == '_' || c in 'A'..'Z' || c in 'a'..'z') {
                val start = i
                i++
                while (i < n) {
                    val d = text[i]
                    if (d == '_' || d in 'A'..'Z' || d in 'a'..'z' || d in '0'..'9') i++ else break
                }
                out.add(text.substring(start, i))
            } else i++
        }
        return out
    }

    /**
     * The interface of a checked module: [result] and its resolved [tree].
     *
     * The shape covers, in order: the module's imports as written; every
     * declaration — a type, ability or effect by identity (they have no bodies)
     * with visibility and metadata; a performer or impl in full as written,
     * bodies included (an importer reads their operations' parameter lists,
     * `cont` uses and suspension payloads), locations and comments left out; a
     * value by name and visibility; its export table (keys, kinds, names,
     * visibility, identities, and every non-value export's type); the type
     * context of its exported non-values; its inherent impls' operation types,
     * effects and constraints; its build-time and performer summaries; and its
     * type, ability and effect declarations as importers' registries read them.
     */
    // Made once: a sealed interface's `serializer()` builds a new serializer at every call.
    private val ANNOTATION = ParsedTypeAnnotation.serializer()
    private val METADATA = com.mezze.language.parsedast.ParsedMetadata.serializer()
    private val DECL = ParsedDecl.serializer()

    fun of(result: TypedModuleResult, tree: ParsedModule, n: Normalizer, inherent: InherentImplOps? = null): ModuleIface {
        // Digested as written: an impl's text is its whole body, and was most of what working out an interface allocated.
        val lines = Canon.Digest()
        // A type's text depends on the type alone: the same object, met again (an export's type is
        // usually its context's), is printed once.
        val texts = java.util.IdentityHashMap<MezzeType, String>()
        fun type(t: MezzeType?): String = if (t == null) Canon.type(null, n) else texts.getOrPut(t) { Canon.type(t, n) }
        val letNames = HashSet<String>()
        val lets = LinkedHashMap<String, String>()
        for (d in tree.decls) when (d) {
            // A value that is not `pub` is nothing an importer whose check holds can see:
            // naming it in a `use` is an error, and a module that fails keeps no trace.
            is ParsedLetDecl -> if (!d.isSimpleBinding) {
                if (d.visibility == Visibility.PUBLIC) lines += "let-pattern ${d.visibility}"
            } else {
                letNames += d.variableName
                if (d.visibility == Visibility.PUBLIC) {
                    val name = d.variableName
                    lines += "let $name ${d.visibility}"
                    lets[name] = Canon.sha256(listOf(
                        name, d.visibility.name,
                        d.typeAnnotation?.let { Canon.of(ANNOTATION, it, n) } ?: "-",
                        d.metadata?.let { Canon.of(METADATA, it, n) } ?: "-",
                        result.exports[name]?.let { "${it.type} ${it.originalName} ${it.visibility} ${n.norm(it.contentHash.hex)} ${type(it.mezzeType)}" +
                            // A value whose type keeps a constraint: what each importer's use asks is part of what it sees.
                            it.valueConstraints.joinToString("") { c -> " with ${n.norm(c.abilityHash.hex)} ${c.typeArgs.joinToString(" ") { a -> type(a) }}" } } ?: "-",
                        type(result.typeContext[name]),
                    ).joinToString("\n"))
                }
            }
            is ParsedTypeDecl -> lines += "type ${d.name} ${d.visibility} ${d.contentHash?.hex} ${meta(d, n)}"
            is ParsedAbilityDecl -> lines += "ability ${d.name} ${d.visibility} ${d.contentHash?.hex} ${meta(d, n)}"
            is ParsedEffectDecl -> lines += "effect ${d.name} ${d.visibility} ${d.contentHash?.hex} ${meta(d, n)}"
            is ParsedPerformerDecl, is ParsedImplAbilityDecl, is ParsedUseDecl, is ParsedPubUseDecl ->
                lines.of(DECL, d, n)
            is ParsedTopLevelExpr -> lines += "expr"
        }
        for ((key, e) in result.exports.entries.sortedBy { it.key }) {
            lines += "export $key ${e.name} ${e.type} ${e.originalName} ${e.visibility} ${n.norm(e.contentHash.hex)}" +
                if (e.type == ExportedItemType.FUNCTION && e.originalName in letNames) "" else " " + type(e.mezzeType)
            if (!(e.type == ExportedItemType.FUNCTION && e.originalName in letNames))
                lines += "context ${e.originalName} " + type(result.typeContext[e.originalName])
        }
        val ops = inherent ?: result.inherentOps ?: result.typedModule?.let { harvestInherentImplOps(it, result.exports) }
        if (ops != null) {
            fun <V> table(tag: String, m: Map<Hash, Map<String, V>>, show: (V) -> String) {
                for ((k, v) in m.entries.map { n.norm(it.key.hex) to it.value }.sortedBy { it.first })
                    for ((op, t) in v.entries.sortedBy { it.key }) lines += "$tag $k $op ${show(t)}"
            }
            table("op-return", ops.returnTypes) { type(it) }
            table("op-param", ops.paramTypes) { type(it) }
            table("op-effects", ops.effects) { type(it) }
            table("op-constraints", ops.constraints) { cs -> cs.joinToString(";") { Canon.constraint(it, n) } }
        } else lines += "op-none"
        result.buildTimeSummary?.let { s ->
            lines += "comptime " + s.compileTime.map { n.norm(it.hex) }.sorted()
            lines += "leaves " + s.leaves.map { n.norm(it.hex) }.sorted()
            lines += "asking " + s.asking.map { n.norm(it.hex) }.sorted()
        } ?: run { lines += "comptime-none" }
        result.performerEffects?.let { s ->
            lines += "effect-names " + s.effectNames.entries.map { n.norm(it.key.hex) + "=" + it.value }.sorted()
            lines += "added " + s.added.entries.map { n.norm(it.key.hex) + "=" + it.value.sorted() }.sorted()
            lines += "by-name " + s.byName.entries.map { it.key + "=" + it.value.sorted() }.sorted()
        } ?: run { lines += "performer-effects-none" }
        for (h in result.declarationHeaders) lines.of(DECL, h, n, "header ")
        return ModuleIface(lines.hex(), lets)
    }

    private fun meta(d: ParsedDecl, n: Normalizer): String =
        d.metadata?.let { Canon.of(METADATA, it, n) } ?: "-"

    private fun isHex(b: Byte): Boolean = b in '0'.code.toByte()..'9'.code.toByte() || b in 'a'.code.toByte()..'f'.code.toByte()

    /**
     * Each occurrence in [bytes] of a key of [known] — looked for in every window
     * of a run of 32 or more hex digits, since a neighbouring byte of an encoding
     * may itself read as one: (start, key).
     */
    private fun occurrences(bytes: ByteArray, known: Map<String, *>): List<Pair<Int, String>> =
        occurrences(bytes, known.keys.mapTo(HashSet()) { it.length }) { if (it in known) it else null }

    private fun occurrences(bytes: ByteArray, known: (String) -> String?): List<Pair<Int, String>> =
        occurrences(bytes, setOf(HASH_LENGTH)) { known(it) }

    private fun occurrences(bytes: ByteArray, lengthSet: Set<Int>, known: (String) -> String?): List<Pair<Int, String>> {
        val lengths = lengthSet.sortedDescending()
        val out = ArrayList<Pair<Int, String>>()
        val size = bytes.size
        var at = 0
        while (at < size) {
            if (!isHex(bytes[at])) { at++; continue }
            var end = at + 1
            while (end < size && isHex(bytes[end])) end++
            if (end - at >= 32) {
                var i = at
                while (i < end) {
                    var hit: String? = null
                    for (l in lengths) {
                        if (i + l > end) continue
                        val window = String(bytes, i, l, Charsets.ISO_8859_1)
                        if (known(window) != null) { hit = window; break }
                    }
                    if (hit != null) { out += i to hit; i += hit.length } else i++
                }
            }
            at = end
        }
        return out
    }

    /** The length of an identity's hex — every hash this scheme makes. */
    private val HASH_LENGTH = com.mezze.language.ast.hashing.MezzeHashBuilder().buildHash().hex.length

    /**
     * The unstable identities in [bytes] (a module's interface as kept), each
     * with the declaration [n] says it is: what to re-point when they change.
     */
    fun repoints(bytes: ByteArray, n: Normalizer): List<CheckTrace.Repoint> {
        if (n.isEmpty) return emptyList()
        val out = LinkedHashMap<String, CheckTrace.Repoint>()
        for ((_, hex) in occurrences(bytes, n::name)) {
            val name = n.name(hex)!!
            out.getOrPut(hex) { CheckTrace.Repoint(hex, name.substringBefore('|'), name.substringAfter('|')) }
        }
        return out.values.toList()
    }

    /** [bytes] with every identity in [map] replaced by its new one — same length, so the encoding holds. */
    fun replace(bytes: ByteArray, map: Map<String, String>): ByteArray {
        if (map.isEmpty()) return bytes
        require(map.all { (a, b) -> a.length == b.length }) { "internal: an identity re-pointed to one of another length" }
        val out = bytes.copyOf()
        for ((at, hex) in occurrences(bytes, map)) {
            val to = map.getValue(hex)
            for (k in to.indices) out[at + k] = to[k].code.toByte()
        }
        return out
    }

    /** The interface blob as kept: the [CachedModule]'s encoding, then the cutoff's. */
    fun envelope(cached: ByteArray, cutoff: ByteArray): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        java.io.DataOutputStream(out).use { d ->
            d.writeInt(ENVELOPE); d.writeInt(cached.size); d.write(cached); d.writeInt(cutoff.size); d.write(cutoff)
        }
        return out.toByteArray()
    }

    /** The two parts of an [envelope]; null for anything else. */
    fun open(bytes: ByteArray): Pair<ByteArray, ByteArray>? = try {
        java.io.DataInputStream(java.io.ByteArrayInputStream(bytes)).use { d ->
            if (d.readInt() != ENVELOPE) return null
            val a = ByteArray(d.readInt()).also { d.readFully(it) }
            val b = ByteArray(d.readInt()).also { d.readFully(it) }
            a to b
        }
    } catch (_: Exception) { null }

    private const val ENVELOPE = 0x4d5a4331

    fun compilerMatches(t: CheckTrace, compiler: String): Boolean =
        t.format == CheckTrace.FORMAT && t.compiler == compiler && t.scheme == HashScheme.VERSION
}
