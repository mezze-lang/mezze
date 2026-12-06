package com.mezze.language.typechecker

import com.mezze.language.ast.hashing.HashScheme
import com.mezze.language.parsedast.IdentityScope
import com.mezze.language.parsedast.ParsedModule
import com.mezze.language.parsedast.RefKind
import com.mezze.language.parsedast.Referent
import com.mezze.language.typechecker.module.ModuleIdentity
import com.mezze.language.typedast.Hash
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.security.MessageDigest

/**
 * What stamping a module left, kept across runs so an unchanged module is neither
 * parsed nor stamped again.
 *
 * It says what the module was stamped FROM — its source, the sources of the
 * modules stamped with it, and each module it was stamped against with that
 * module's [token] then — and what came out: its fingerprint, and the
 * [ModuleIdentity.Surface] a module that imports it is stamped with. The record
 * is valid exactly when stamping the module now would read the same inputs; the
 * tree itself is kept apart and read only when something needs it.
 */
internal class StampRecord private constructor(
    /** The compiler that wrote it ([ModuleResolver.compilerTag]). */
    val compiler: String,
    val filePath: String,
    val sourceHash: String,
    /** Modules stamped together with this one, with their source hashes. */
    val groupSources: Map<String, String>,
    /** Each module stamped against, with its [token] at the time; null: it was absent. */
    val against: Map<String, String?>,
    /** The modules it imports, as [ModuleDependency.modulePath] names them. */
    val dependencies: List<String>,
    /** The module's fingerprint. */
    val identity: Hash,
    /**
     * Its surface, `use` declarations, lookups and declarations: most of the record, read when first asked
     * for. A module restored only to be walked past (its imports, its impls) never asks.
     */
    private val tail: Lazy<Tail>,
    /** Whether it keeps its `use` declarations and [lookups]: see there. */
    val hasLookups: Boolean,
    /** Its declarations, read apart from the rest of the tail: see [decls] and [unstableNames]. */
    private val declsOf: Lazy<Map<String, Hash>>,
    /** Its unstable declarations' identities, each named `path|symbol`, read without making a [Hash] of each. */
    private val unstableOf: Lazy<Map<String, String>>?,
    /** [token] and [treeKey] as the record was written with them: each is a digest of the record, worked out once. */
    private val stored: Pair<String, String>? = null,
    /** Each ability impl the module declares, by identity, with its ability's name: see [ClosureInfo.implNames]. */
    val implNames: Map<Hash, String?> = emptyMap(),
) {
    constructor(
        compiler: String, filePath: String, sourceHash: String, groupSources: Map<String, String>, against: Map<String, String?>,
        dependencies: List<String>, identity: Hash, surface: ModuleIdentity.Surface,
        uses: ByteArray? = null, lookups: Lookups? = null, decls: Map<String, Hash> = emptyMap(),
        implNames: Map<Hash, String?> = emptyMap(),
    ) : this(
        compiler, filePath, sourceHash, groupSources, against, dependencies, identity,
        lazyOf(Tail(surface, uses.takeIf { lookups != null }, lookups.takeIf { uses != null })), uses != null && lookups != null,
        lazyOf(decls), null, null, implNames,
    )

    private class Tail(val surface: ModuleIdentity.Surface, val uses: ByteArray?, val lookups: Lookups?)

    val surface: ModuleIdentity.Surface get() = tail.value.surface

    /**
     * The module's `use` declarations alone, serialized, and every question its
     * stamping asked of what it imports, with the answer it got: a module whose
     * imports changed is valid still when each answer is the same. Null for a
     * module stamped with others (an import cycle), which asks about their
     * declarations too — it is valid only when everything it was stamped against is unchanged.
     */
    val uses: ByteArray? get() = tail.value.uses
    val lookups: Lookups? get() = tail.value.lookups

    /** Its declarations by symbol, with their identities (see [Module.declTable]). */
    val decls: Map<String, Hash> get() = declsOf.value

    /**
     * Its unstable declarations' identities ([com.mezze.language.typechecker.module.DeclSymbols.unstable]), each
     * named `[path]|symbol` — what an interface's normalizer asks of every module of an import closure.
     */
    fun unstableNames(path: String): Map<String, String> {
        unstableOf?.let { return it.value }
        val out = HashMap<String, String>()
        for ((sym, id) in decls) if (com.mezze.language.typechecker.module.DeclSymbols.unstable(sym)) out[id.hex] = "$path|$sym"
        return out
    }

    /** What a module that imports this one is stamped with, as one string. */
    val token: String by lazy { stored?.first ?: token(identity, surface) }

    /**
     * The key its tree is kept under: what the tree was built from — the source,
     * and what its names meant — so a record rewritten for other tokens of the
     * same answers still finds it.
     */
    val treeKey: String by lazy { stored?.second ?: sha256(
        sourceHash + ":" + identity.hex + ":" +
            (lookups?.let { l -> ByteArrayOutputStream().also { o -> DataOutputStream(o).use { writeLookups(it, l) } }.toByteArray() }
                ?.let { sha256(it) } ?: against.entries.joinToString(",") { it.key + "=" + it.value })
    ) }

    fun bytes(): ByteArray {
        val out = ByteArrayOutputStream()
        DataOutputStream(out).use { d ->
            d.writeInt(FORMAT)
            d.writeInt(HashScheme.VERSION)
            d.writeUTF(compiler)
            d.writeUTF(filePath)
            d.writeUTF(sourceHash)
            d.writeInt(groupSources.size)
            for ((m, h) in groupSources) { d.writeUTF(m); d.writeUTF(h) }
            d.writeInt(against.size)
            for ((m, t) in against) { d.writeUTF(m); d.writeBoolean(t != null); if (t != null) writeHex(d, t) }
            d.writeInt(dependencies.size)
            for (m in dependencies) d.writeUTF(m)
            writeHex(d, identity.hex)
            writeHex(d, token)
            writeHex(d, treeKey)
            d.writeInt(implNames.size)
            for ((h, name) in implNames) { writeHex(d, h.hex); d.writeBoolean(name != null); if (name != null) d.writeUTF(name) }
            // Its declarations, then the tail: each read only when asked for.
            val declBytes = ByteArrayOutputStream().also { o -> DataOutputStream(o).use { dd ->
                dd.writeInt(decls.size)
                for ((sym, id) in decls) { dd.writeUTF(sym); writeHex(dd, id.hex) }
            } }.toByteArray()
            d.writeInt(declBytes.size); d.write(declBytes)
            writeSurface(d, surface)
            d.writeBoolean(hasLookups)
            if (hasLookups) {
                val u = uses!!
                d.writeInt(u.size); d.write(u)
                writeLookups(d, lookups!!)
            }
        }
        return out.toByteArray()
    }

    companion object {
        /** Bump when the layout of [bytes], or of the tree kept with it ([StampRecords]), changes. */
        const val FORMAT = 8

        /** What a module that imports [identity]'s module is stamped with. */
        fun token(identity: Hash, surface: ModuleIdentity.Surface): String =
            identity.hex + ":" + sha256(surfaceBytes(surface))

        /** A module stamped from nothing the resolver tracks (the stdlib): its fingerprint stands for all of it. */
        fun token(identity: Hash): String = identity.hex + ":"

        /** The record in [bytes] when written by this compiler with this hash scheme; null for any other. [path] is its module's, which names its declarations. */
        fun decode(bytes: ByteArray, compiler: String, path: String? = null): StampRecord? = try {
            val input = ByteArrayInputStream(bytes)
            DataInputStream(input).use { d ->
                if (d.readInt() != FORMAT || d.readInt() != HashScheme.VERSION) return null
                if (d.readUTF() != compiler) return null
                val filePath = d.readUTF()
                val sourceHash = d.readUTF()
                val group = LinkedHashMap<String, String>().also { m -> repeat(d.readInt()) { m[d.readUTF()] = d.readUTF() } }
                val against = LinkedHashMap<String, String?>().also { m ->
                    repeat(d.readInt()) { val k = d.readUTF(); m[k] = if (d.readBoolean()) readHex(d) else null }
                }
                val dependencies = List(d.readInt()) { d.readUTF() }
                val identity = Hash(readHex(d))
                val stored = readHex(d) to readHex(d)
                val implNames = LinkedHashMap<Hash, String?>().also { m ->
                    repeat(d.readInt()) { val h = Hash(readHex(d)); m[h] = if (d.readBoolean()) d.readUTF() else null }
                }
                val declsLength = d.readInt()
                val declsAt = bytes.size - input.available()
                val at = declsAt + declsLength
                val declsOf = lazy {
                    DataInputStream(ByteArrayInputStream(bytes, declsAt, declsLength)).use { t ->
                        LinkedHashMap<String, Hash>().also { m -> repeat(t.readInt()) { m[t.readUTF()] = Hash(readHex(t)) } }
                    }
                }
                val tail = lazy {
                    // The record was read whole once already: a part that cannot be read now is a broken store.
                    DataInputStream(ByteArrayInputStream(bytes, at, bytes.size - at)).use { t ->
                        val surface = readSurface(t)
                        var uses: ByteArray? = null
                        var lookups: Lookups? = null
                        if (t.readBoolean()) {
                            uses = ByteArray(t.readInt()).also { t.readFully(it) }
                            lookups = readLookups(t)
                        }
                        Tail(surface, uses, lookups)
                    }
                }
                val unstable = lazy {
                    val out = HashMap<String, String>()
                    if (declsOf.isInitialized()) {
                        for ((sym, id) in declsOf.value) if (com.mezze.language.typechecker.module.DeclSymbols.unstable(sym)) out[id.hex] = "$path|$sym"
                    } else DataInputStream(ByteArrayInputStream(bytes, declsAt, declsLength)).use { t ->
                        repeat(t.readInt()) {
                            val sym = t.readUTF(); val hex = readHex(t)
                            if (com.mezze.language.typechecker.module.DeclSymbols.unstable(sym)) out[hex] = "$path|$sym"
                        }
                    }
                    out
                }
                // Whether it keeps its lookups: the first byte after the surface, found without reading the surface's names.
                StampRecord(compiler, filePath, sourceHash, group, against, dependencies, identity, tail, hasLookupsAfterSurface(bytes, at), declsOf,
                    unstable.takeIf { path != null }, stored, implNames)
            }
        } catch (e: java.io.EOFException) {
            null    // a record cut short: none, and the module is stamped
        } catch (e: Exception) {
            // One this compiler wrote, in this format: a record it cannot read is a fault. The module is stamped instead.
            InternalFailure.report("decoding the stamp record of ${path ?: "a module"}", e)
            null
        }

        /** The flag written after the surface that starts at [at]: whether lookups follow. Skips the surface without decoding it. */
        private fun hasLookupsAfterSurface(bytes: ByteArray, at: Int): Boolean {
            var p = at
            fun int(): Int { val v = ((bytes[p].toInt() and 0xff) shl 24) or ((bytes[p + 1].toInt() and 0xff) shl 16) or ((bytes[p + 2].toInt() and 0xff) shl 8) or (bytes[p + 3].toInt() and 0xff); p += 4; return v }
            fun utf() { val n = ((bytes[p].toInt() and 0xff) shl 8) or (bytes[p + 1].toInt() and 0xff); p += 2 + n }
            fun hex() { val tag = bytes[p].toInt() and 0xff; p += 1; if (tag == HEX_TEXT) utf() else repeat(tag) { p += 1 + (bytes[p].toInt() and 0xff) } }
            repeat(2) { repeat(int()) { utf(); utf(); hex() } }
            repeat(int()) { utf(); repeat(int()) { hex() } }
            return bytes[p].toInt() != 0
        }

        private fun surfaceBytes(s: ModuleIdentity.Surface): ByteArray {
            val out = ByteArrayOutputStream()
            DataOutputStream(out).use { writeSurface(it, s) }
            return out.toByteArray()
        }

        private fun known(r: Referent): Hash = (r as? Referent.Known)?.hash
            ?: error("internal: a stamped module's surface names a declaration that has no identity")

        // Written in the order the surface holds it: a name that two imports both
        // bring is taken from whichever comes first, so the order is part of it.
        private fun writeNames(d: DataOutputStream, m: Map<Pair<RefKind, String>, Referent>) {
            d.writeInt(m.size)
            for ((k, r) in m) { d.writeUTF(k.first.name); d.writeUTF(k.second); writeHex(d, known(r).hex) }
        }

        private fun readNames(d: DataInputStream): Map<Pair<RefKind, String>, Referent> =
            LinkedHashMap<Pair<RefKind, String>, Referent>().also { m ->
                repeat(d.readInt()) { m[RefKind.valueOf(d.readUTF()) to d.readUTF()] = Referent.Known(Hash(readHex(d))) }
            }

        private fun writeSurface(d: DataOutputStream, s: ModuleIdentity.Surface) {
            writeNames(d, s.names)
            writeNames(d, s.brought)
            d.writeInt(s.provides.size)
            for ((member, rs) in s.provides) {
                d.writeUTF(member)
                d.writeInt(rs.size)
                for (r in rs) writeHex(d, known(r).hex)
            }
        }

        private fun readSurface(d: DataInputStream): ModuleIdentity.Surface {
            val names = readNames(d)
            val brought = readNames(d)
            val provides = LinkedHashMap<String, Set<Referent>>()
            repeat(d.readInt()) {
                val member = d.readUTF()
                provides[member] = LinkedHashSet<Referent>().also { set -> repeat(d.readInt()) { set.add(Referent.Known(Hash(readHex(d)))) } }
            }
            return ModuleIdentity.Surface(names, brought, provides)
        }

        private fun writeLookups(d: DataOutputStream, l: Lookups) {
            d.writeInt(l.resolves.size)
            for (r in l.resolves) {
                d.writeUTF(r.kind.name)
                d.writeBoolean(r.qualifier != null)
                r.qualifier?.let { q -> d.writeInt(q.size); q.forEach { d.writeUTF(it) } }
                d.writeUTF(r.name)
                d.writeBoolean(r.answer != null)
                r.answer?.let { writeHex(d, it.hex) }
            }
            d.writeInt(l.provides.size)
            for (p in l.provides) {
                d.writeUTF(p.name)
                d.writeInt(p.answers.size)
                p.answers.forEach { writeHex(d, it.hex) }
            }
        }

        private fun readLookups(d: DataInputStream): Lookups {
            val resolves = List(d.readInt()) {
                val kind = RefKind.valueOf(d.readUTF())
                val qualifier = if (d.readBoolean()) List(d.readInt()) { d.readUTF() } else null
                val name = d.readUTF()
                Lookup(kind, qualifier, name, if (d.readBoolean()) Hash(readHex(d)) else null)
            }
            val provides = List(d.readInt()) { Provided(d.readUTF(), List(d.readInt()) { Hash(readHex(d)) }) }
            return Lookups(resolves, provides)
        }

        /** [writeHex]'s tag for text that is not lowercase hex in `:`-separated parts: written as text. */
        private const val HEX_TEXT = 0xff

        private val HEX = java.util.HexFormat.of()

        private fun isHexPart(s: String, from: Int, to: Int): Boolean {
            if ((to - from) % 2 != 0 || to - from > 2 * 254) return false
            for (i in from until to) { val c = s[i]; if (c !in '0'..'9' && c !in 'a'..'f') return false }
            return true
        }

        /**
         * A hash, or a token of hashes (`identity:surface`), as raw bytes: its `:`-separated parts, each its
         * length and bytes, after their count — half the size of the text, which was most of a record. Any
         * other text is kept as text, after [HEX_TEXT].
         */
        private fun writeHex(d: DataOutputStream, s: String) {
            var parts = 1
            for (c in s) if (c == ':') parts++
            var from = 0
            var ok = parts < HEX_TEXT
            while (ok) {
                val to = s.indexOf(':', from).let { if (it < 0) s.length else it }
                ok = isHexPart(s, from, to)
                if (to == s.length) break
                from = to + 1
            }
            if (!ok) { d.writeByte(HEX_TEXT); d.writeUTF(s); return }
            d.writeByte(parts)
            from = 0
            repeat(parts) {
                val to = s.indexOf(':', from).let { if (it < 0) s.length else it }
                d.writeByte((to - from) / 2)
                if (to > from) d.write(HEX.parseHex(s, from, to))
                from = to + 1
            }
        }

        private fun readHex(d: DataInputStream): String {
            val tag = d.readUnsignedByte()
            if (tag == HEX_TEXT) return d.readUTF()
            val out = StringBuilder()
            repeat(tag) { i ->
                if (i > 0) out.append(':')
                val n = d.readUnsignedByte()
                if (n > 0) out.append(HEX.formatHex(ByteArray(n).also { d.readFully(it) }))
            }
            return out.toString()
        }

        fun sha256(bytes: ByteArray): String =
            java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

        private fun sha256(s: String): String = sha256(s.toByteArray())
    }
}

/** One question a module's stamping asked of its scope, with the identity it was told (null: nothing). */
internal class Lookup(val kind: RefKind, val qualifier: List<String>?, val name: String, val answer: Hash?)

/** The declarations a scope offered for a member or operation name, in the order it offered them. */
internal class Provided(val name: String, val answers: List<Hash>)

/** Everything a module's stamping asked of its scope: stamping is a function of the source and these answers. */
internal class Lookups(val resolves: List<Lookup>, val provides: List<Provided>) {
    /** Whether [scope] gives every one of these questions the answer it was given. */
    fun hold(scope: IdentityScope): Boolean =
        resolves.all { r -> (scope.resolve(r.kind, r.qualifier, r.name) as? Referent.Known)?.hash == r.answer } &&
            provides.all { p -> scope.providers(p.name).map { (it as? Referent.Known)?.hash } == p.answers }
}

/**
 * A scope that remembers what it was asked. Null from [lookups] when an answer
 * named a declaration with no identity yet — one of the group being stamped —
 * which cannot be asked again later.
 */
internal class RecordingScope(private val inner: IdentityScope) : IdentityScope {
    private val resolves = LinkedHashMap<Triple<RefKind, List<String>?, String>, Hash?>()
    private val provides = LinkedHashMap<String, List<Hash>>()
    private var pending = false

    override fun resolve(kind: RefKind, qualifier: List<String>?, name: String): Referent? {
        val r = inner.resolve(kind, qualifier, name)
        if (r is Referent.Pending) pending = true
        resolves.putIfAbsent(Triple(kind, qualifier, name), (r as? Referent.Known)?.hash)
        return r
    }

    override fun providers(name: String): Set<Referent> {
        val rs = inner.providers(name)
        if (rs.any { it is Referent.Pending }) pending = true
        provides.putIfAbsent(name, rs.mapNotNull { (it as? Referent.Known)?.hash })
        return rs
    }

    fun lookups(): Lookups? = if (pending) null else Lookups(
        resolves.map { (k, a) -> Lookup(k.first, k.second, k.third, a) },
        provides.map { (n, a) -> Provided(n, a) },
    )
}
