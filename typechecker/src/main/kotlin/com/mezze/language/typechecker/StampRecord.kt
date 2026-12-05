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
internal class StampRecord(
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
    val surface: ModuleIdentity.Surface,
    /**
     * The module's `use` declarations alone, serialized, and every question its
     * stamping asked of what it imports, with the answer it got: a module whose
     * imports changed is valid still when each answer is the same. Null for a
     * module stamped with others (an import cycle), which asks about their
     * declarations too — it is valid only when everything it was stamped against is unchanged.
     */
    val uses: ByteArray? = null,
    val lookups: Lookups? = null,
    /** Its declarations by symbol, with their identities (see [Module.declTable]). */
    val decls: Map<String, Hash> = emptyMap(),
    /** [token] and [treeKey] as the record was written with them: each is a digest of the record, worked out once. */
    private val stored: Pair<String, String>? = null,
) {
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
            for ((m, t) in against) { d.writeUTF(m); d.writeBoolean(t != null); if (t != null) d.writeUTF(t) }
            d.writeInt(dependencies.size)
            for (m in dependencies) d.writeUTF(m)
            d.writeUTF(identity.hex)
            writeSurface(d, surface)
            d.writeBoolean(uses != null && lookups != null)
            if (uses != null && lookups != null) {
                d.writeInt(uses.size); d.write(uses)
                writeLookups(d, lookups)
            }
            d.writeInt(decls.size)
            for ((sym, id) in decls) { d.writeUTF(sym); d.writeUTF(id.hex) }
            d.writeUTF(token)
            d.writeUTF(treeKey)
        }
        return out.toByteArray()
    }

    companion object {
        /** Bump when the layout of [bytes], or of the tree kept with it ([StampRecords]), changes. */
        const val FORMAT = 4

        /** What a module that imports [identity]'s module is stamped with. */
        fun token(identity: Hash, surface: ModuleIdentity.Surface): String =
            identity.hex + ":" + sha256(surfaceBytes(surface))

        /** A module stamped from nothing the resolver tracks (the stdlib): its fingerprint stands for all of it. */
        fun token(identity: Hash): String = identity.hex + ":"

        /** The record in [bytes] when written by this compiler with this hash scheme; null for any other. */
        fun decode(bytes: ByteArray, compiler: String): StampRecord? = try {
            DataInputStream(ByteArrayInputStream(bytes)).use { d ->
                if (d.readInt() != FORMAT || d.readInt() != HashScheme.VERSION) return null
                if (d.readUTF() != compiler) return null
                val filePath = d.readUTF()
                val sourceHash = d.readUTF()
                val group = LinkedHashMap<String, String>().also { m -> repeat(d.readInt()) { m[d.readUTF()] = d.readUTF() } }
                val against = LinkedHashMap<String, String?>().also { m ->
                    repeat(d.readInt()) { val k = d.readUTF(); m[k] = if (d.readBoolean()) d.readUTF() else null }
                }
                val dependencies = List(d.readInt()) { d.readUTF() }
                val identity = Hash(d.readUTF())
                val surface = readSurface(d)
                var uses: ByteArray? = null
                var lookups: Lookups? = null
                if (d.readBoolean()) {
                    uses = ByteArray(d.readInt()).also { d.readFully(it) }
                    lookups = readLookups(d)
                }
                val decls = LinkedHashMap<String, Hash>().also { m -> repeat(d.readInt()) { m[d.readUTF()] = Hash(d.readUTF()) } }
                val stored = d.readUTF() to d.readUTF()
                StampRecord(compiler, filePath, sourceHash, group, against, dependencies, identity, surface, uses, lookups, decls, stored)
            }
        } catch (_: Exception) {
            null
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
            for ((k, r) in m) { d.writeUTF(k.first.name); d.writeUTF(k.second); d.writeUTF(known(r).hex) }
        }

        private fun readNames(d: DataInputStream): Map<Pair<RefKind, String>, Referent> =
            LinkedHashMap<Pair<RefKind, String>, Referent>().also { m ->
                repeat(d.readInt()) { m[RefKind.valueOf(d.readUTF()) to d.readUTF()] = Referent.Known(Hash(d.readUTF())) }
            }

        private fun writeSurface(d: DataOutputStream, s: ModuleIdentity.Surface) {
            writeNames(d, s.names)
            writeNames(d, s.brought)
            d.writeInt(s.provides.size)
            for ((member, rs) in s.provides) {
                d.writeUTF(member)
                d.writeInt(rs.size)
                for (r in rs) d.writeUTF(known(r).hex)
            }
        }

        private fun readSurface(d: DataInputStream): ModuleIdentity.Surface {
            val names = readNames(d)
            val brought = readNames(d)
            val provides = LinkedHashMap<String, Set<Referent>>()
            repeat(d.readInt()) {
                val member = d.readUTF()
                provides[member] = LinkedHashSet<Referent>().also { set -> repeat(d.readInt()) { set.add(Referent.Known(Hash(d.readUTF()))) } }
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
                r.answer?.let { d.writeUTF(it.hex) }
            }
            d.writeInt(l.provides.size)
            for (p in l.provides) {
                d.writeUTF(p.name)
                d.writeInt(p.answers.size)
                p.answers.forEach { d.writeUTF(it.hex) }
            }
        }

        private fun readLookups(d: DataInputStream): Lookups {
            val resolves = List(d.readInt()) {
                val kind = RefKind.valueOf(d.readUTF())
                val qualifier = if (d.readBoolean()) List(d.readInt()) { d.readUTF() } else null
                val name = d.readUTF()
                Lookup(kind, qualifier, name, if (d.readBoolean()) Hash(d.readUTF()) else null)
            }
            val provides = List(d.readInt()) { Provided(d.readUTF(), List(d.readInt()) { Hash(d.readUTF()) }) }
            return Lookups(resolves, provides)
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
