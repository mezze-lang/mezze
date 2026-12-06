package com.mezze.language.typechecker.module

import com.mezze.language.ast.CompactBinary
import com.mezze.language.ast.LargeTypes
import com.mezze.language.ast.MezzeType
import com.mezze.language.ast.MezzeTypeSerializer
import com.mezze.language.ast.TypeSharing
import com.mezze.language.ast.prettyPrintType
import com.mezze.language.parsedast.Loc
import com.mezze.language.parsedast.ParsedAbilityDecl
import com.mezze.language.parsedast.ParsedDecl
import com.mezze.language.parsedast.ParsedEffectDecl
import com.mezze.language.parsedast.ParsedLetDecl
import com.mezze.language.parsedast.ParsedModule
import com.mezze.language.parsedast.ParsedPerformerDecl
import com.mezze.language.parsedast.ParsedTypeDecl
import com.mezze.language.parsedast.Visibility
import com.mezze.language.store.CheckedDecl
import com.mezze.language.store.DeclKind
import com.mezze.language.store.DeclRow
import com.mezze.language.typedast.BindingRef
import com.mezze.language.typedast.Hash
import com.mezze.language.typedast.TypedCall
import com.mezze.language.typedast.TypedExpr
import com.mezze.language.typedast.TypedLambda
import com.mezze.language.typedast.TypedLetDecl
import com.mezze.language.typedast.TypedModule
import com.mezze.language.typedast.TypedPerform
import com.mezze.language.typedast.TypedPerformOp
import com.mezze.language.typedast.TypedTypeDecl
import com.mezze.language.typedast.TypedVar
import com.mezze.language.typedast.forEachChild

/**
 * A checked module's declarations as rows ([CheckedDecl]): what a reader that only needs facts — a
 * declaration's kind, identity, place, printed type, doc, what it depends on — reads instead of a
 * checked module. Checking is their one writer ([CheckedModuleCache.save]); a store that keeps no
 * checked modules (the stdlib's, a test's) has them written by indexing, through this same function.
 */
object DeclFacts {
    /**
     * The rows of [module], checked from [text] (null when not known: no offsets, no per-declaration
     * source hash) and [tree] (its parsed declarations: docs, metadata, visibility).
     */
    fun of(modulePath: String, module: TypedModule, text: String?, tree: ParsedModule?): List<CheckedDecl> {
        val lines = text?.let { LineStarts(it) }
        val parsed = parsedByName(tree)
        val out = ArrayList<CheckedDecl>()
        fun add(name: String, kind: DeclKind, hash: Hash, loc: Loc, type: MezzeType?, depends: Set<Hash>) {
            val p = parsed[kind to name]
            val start = lines?.offset(loc.startLine, loc.startCol) ?: -1
            // The end column is the last character's: the offset after it.
            val end = lines?.offset(loc.endLine, loc.endCol + 1) ?: -1
            val sliceHash = if (text != null && start in 0..end && end <= text.length) sha256Hex(text.substring(start, end)) else ""
            val printed = type?.let { prettyPrintType(it) }
            val large = printed != null && LargeTypes.holds(printed)
            out += CheckedDecl(
                DeclRow(
                    modulePath = modulePath, declName = name, declKind = kind, sourceHash = sliceHash, hash = hash,
                    startLine = loc.startLine, startCol = loc.startCol, endLine = loc.endLine, endCol = loc.endCol,
                    doc = p?.docComment, metadata = p?.metadata?.takeIf { it.fields.isNotEmpty() }?.toJsonText(),
                    startOffset = start, endOffset = end,
                    // A type that written out would be huge is not written out here: its binary form is the graph it is.
                    type = if (large) null else printed, typeTooLarge = large,
                    exported = p?.visibility == Visibility.PUBLIC,
                ),
                typeBin = type?.let { encodeType(it) },
                depends = depends - hash,
            )
        }
        for (d in module.decls) when (d) {
            is TypedLetDecl -> {
                // A bare top-level expression is a synthetic `let` nobody declared and no program can name.
                if (d.name.startsWith(com.mezze.language.ast.MagicParams.TOPLEVEL_EXPR_PREFIX)) continue
                add(d.name, DeclKind.LET, d.hash, d.loc, d.scheme.type, dependsOf(listOf(d.value)))
            }
            is TypedTypeDecl -> add(d.name, DeclKind.TYPE, d.hash, d.loc, null, emptySet())
            else -> {}
        }
        for (d in module.abilityDecls) add(d.name, DeclKind.ABILITY, d.hash, d.loc, null, emptySet())
        for (d in module.effectDecls) add(d.name, DeclKind.EFFECT, d.hash, d.loc, null, emptySet())
        for (d in module.performerDecls) add(d.name, DeclKind.PERFORMER, d.hash, d.loc, null, dependsOf(d.operations.values) + d.effectHash)
        // An impl has no name of its own: one from its identity keeps (module, kind, name) unique.
        for (i in module.abilityImpls) add("impl_${i.hash.hex.take(12)}", DeclKind.IMPL, i.hash, i.loc, null, dependsOf(i.operations.values) + i.abilityHash)
        return out
    }

    /** [type] in the checker's compact binary form: shared parts once, so a doubling type is as small as its graph. */
    fun encodeType(type: MezzeType): ByteArray = TypeSharing.write { CompactBinary.encode(MezzeTypeSerializer, type, rawHashes = true, preset = CASES) }

    /** What [encodeType] wrote. */
    fun decodeType(bytes: ByteArray): MezzeType = TypeSharing.read { CompactBinary.decode(MezzeTypeSerializer, bytes, preset = CASES) }

    /**
     * Every case name a type's encoding can hold, known to both sides so none is written: one type a row,
     * each spelled out in full was most of its bytes. Fixed by the compiler's classes (the store is
     * wiped when another compiler opens it).
     */
    private val CASES: List<String> by lazy {
        val out = LinkedHashSet<String>()
        val seen = HashSet<String>()
        fun walk(d: kotlinx.serialization.descriptors.SerialDescriptor) {
            if (!seen.add(d.serialName)) return
            if (d.kind is kotlinx.serialization.descriptors.PolymorphicKind) {
                // A sealed descriptor: its second element lists the cases.
                if (d.elementsCount > 1) d.getElementDescriptor(1).let { cs -> for (i in 0 until cs.elementsCount) cs.getElementDescriptor(i).let { c -> out += c.serialName; walk(c) } }
                return
            }
            for (i in 0 until d.elementsCount) walk(d.getElementDescriptor(i))
        }
        walk(MezzeTypeSerializer.descriptor)
        out.toList()
    }

    /** Every declaration identity [bodies] name: values by hash, impls a call uses, effects and performers. */
    private fun dependsOf(bodies: Collection<TypedExpr>): Set<Hash> {
        val out = LinkedHashSet<Hash>()
        val stack = ArrayDeque<TypedExpr>(bodies)
        while (stack.isNotEmpty()) {
            val e = stack.removeLast()
            when (e) {
                is TypedVar -> (e.binding as? BindingRef.ByHash)?.let { out += it.hash }
                is TypedCall -> e.instantiation?.abilityImpls?.forEach { out += it.implHash; out += it.abilityHash }
                is TypedLambda -> for (c in e.captures) (c.source as? BindingRef.ByHash)?.let { out += it.hash }
                is TypedPerform -> for (h in e.handlers) { out += h.performerHash; out += h.effectHash }
                is TypedPerformOp -> out += e.effectHash
                else -> {}
            }
            e.forEachChild { stack.addLast(it) }
        }
        return out
    }

    private fun parsedByName(tree: ParsedModule?): Map<Pair<DeclKind, String>, ParsedDecl> {
        if (tree == null) return emptyMap()
        val out = HashMap<Pair<DeclKind, String>, ParsedDecl>()
        for (d in tree.decls) when (d) {
            is ParsedLetDecl -> if (d.isSimpleBinding) out.putIfAbsent(DeclKind.LET to d.variableName, d)
            is ParsedTypeDecl -> out.putIfAbsent(DeclKind.TYPE to d.name, d)
            is ParsedAbilityDecl -> out.putIfAbsent(DeclKind.ABILITY to d.name, d)
            is ParsedEffectDecl -> out.putIfAbsent(DeclKind.EFFECT to d.name, d)
            is ParsedPerformerDecl -> out.putIfAbsent(DeclKind.PERFORMER to d.performerName, d)
            else -> {}
        }
        return out
    }

    /** Character offsets of 1-based (line, column) positions in one text. */
    private class LineStarts(private val text: String) {
        private val starts: IntArray = run {
            val s = ArrayList<Int>().apply { add(0) }
            for (i in text.indices) if (text[i] == '\n') s.add(i + 1)
            s.toIntArray()
        }

        fun offset(line: Int, col: Int): Int {
            if (line < 1 || line > starts.size) return -1
            return minOf(starts[line - 1] + maxOf(col - 1, 0), text.length)
        }
    }

    private fun sha256Hex(s: String): String {
        val d = java.security.MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(64)
        for (b in d) { sb.append(HEX[(b.toInt() shr 4) and 0xf]); sb.append(HEX[b.toInt() and 0xf]) }
        return sb.toString()
    }

    private val HEX = "0123456789abcdef".toCharArray()
}
