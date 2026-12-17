package com.mezze.language.lsp

import com.mezze.language.parsedast.Loc
import com.mezze.language.parsedast.ParsedLetDecl
import com.mezze.language.parsedast.ParsedModule
import com.mezze.language.parsedast.ParsedVariablePattern
import com.mezze.language.typedast.*
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range

/**
 * What a name written in a module stands for: one top-level declaration (by hash, the same in every module that
 * uses it) or one local binder (by where its name is written).
 */
internal sealed interface SymbolKey {
    data class Top(val hash: Hash) : SymbolKey
    data class Local(val line: Int, val col: Int) : SymbolKey
    /** A declared type, by its declaration's identity. */
    data class TypeName(val type: Hash) : SymbolKey
    /** A constructor [tag] of the declared variant [type]. */
    data class Ctor(val type: Hash, val tag: String) : SymbolKey
    /** Field [name] of the declared record [owner] — or of its constructor [ctor]'s payload. */
    data class Field(val owner: Hash, val ctor: String?, val name: String) : SymbolKey
    /** Operation [name] of the effect or ability [owner]. */
    data class Op(val owner: Hash, val name: String) : SymbolKey
}

/** A key naming a declared type, constructor, field or operation — what [NamedSymbols] finds. */
internal val SymbolKey.isNamed: Boolean
    get() = this is SymbolKey.TypeName || this is SymbolKey.Ctor || this is SymbolKey.Field || this is SymbolKey.Op

/** How the binder of a local was introduced — what a rename of it has to respect. */
internal enum class BinderKind { TOP_LET, LET, PARAM, PATTERN }

/**
 * One place a symbol's NAME is written: [range] covers the name and nothing else (the `greet` of `t::greet`).
 * [punned] is a name standing for both a record field and the variable (`{ msg }`, `Some { val }`): renaming the
 * variable there has to keep the field — `msg = new`.
 */
internal data class Occurrence(
    val name: String,
    val range: Range,
    val key: SymbolKey,
    val isDef: Boolean,
    val binderKind: BinderKind?,
    val punned: Boolean,
    /** Why this place cannot be renamed with the rest (a `use` item that imports other things of the name too). */
    val note: String? = null,
)

/**
 * Every occurrence of a top-level or local binding in one module, resolved by scope: a use is the binder of that
 * name innermost around it, never another binding that happens to share the name. The ranges come from the source
 * text, so a qualified use (`t::greet`) or a decl whose span starts at `pub let` still names just the name.
 */
internal object Occurrences {

    fun of(typed: TypedModule, parsed: ParsedModule?, source: String): List<Occurrence> {
        val lines = source.split('\n')
        val out = mutableListOf<Occurrence>()
        val w = Walker(lines, out)
        val topNames = parsed?.decls?.filterIsInstance<ParsedLetDecl>()
            ?.mapNotNull { d -> (d.pattern as? ParsedVariablePattern)?.let { it.name to it.loc } }?.toMap().orEmpty()
        for (decl in typed.decls) {
            if (decl !is TypedLetDecl) continue
            val nameLoc = topNames[decl.name]
            val r = nameLoc?.let { w.nameRange(it, decl.name, last = false) }
            if (r != null) out += Occurrence(decl.name, r, SymbolKey.Top(decl.hash), isDef = true, binderKind = BinderKind.TOP_LET, punned = false)
            w.walkRoot(decl.value)
        }
        for (impl in typed.abilityImpls) for (body in impl.operations.values) w.walkRoot(body)
        for (perf in typed.performerDecls) for (body in perf.operations.values) w.walkRoot(body)
        return out.distinctBy { Triple(it.range, it.key, it.isDef) }
    }

    /** The occurrence whose name range holds [pos] (an end-touching cursor counts: `greet|`). */
    fun at(occs: List<Occurrence>, pos: Position): Occurrence? =
        occs.firstOrNull { contains(it.range, pos, inclusiveEnd = false) }
            ?: occs.firstOrNull { contains(it.range, pos, inclusiveEnd = true) }

    private fun contains(r: Range, p: Position, inclusiveEnd: Boolean): Boolean =
        r.start.line == p.line && p.character >= r.start.character &&
            (p.character < r.end.character || (inclusiveEnd && p.character == r.end.character))

    private class Walker(val lines: List<String>, val out: MutableList<Occurrence>) {
        // Innermost last. Each frame maps a name to the key of its binder.
        private val scopes = ArrayDeque<MutableMap<String, SymbolKey>>()

        fun walkRoot(e: TypedExpr) {
            scopes.clear()
            visit(e)
        }

        private fun lookup(name: String): SymbolKey? {
            for (i in scopes.indices.reversed()) scopes[i][name]?.let { return it }
            return null
        }

        private fun bind(frame: MutableMap<String, SymbolKey>, name: String, loc: Loc, kind: BinderKind, within: Loc? = null) {
            if (name.startsWith("__")) return
            // A typed parameter's own span does not always hold its name; the lambda's does, first.
            val r = nameRange(loc, name, last = false) ?: within?.let { nameRange(it, name, last = false) } ?: return
            val key = SymbolKey.Local(r.start.line, r.start.character)
            frame[name] = key
            out += Occurrence(name, r, key, isDef = true, binderKind = kind, punned = isPunned(r))
        }

        fun visit(e: TypedExpr) {
            when (e) {
                is TypedVar -> {
                    val key: SymbolKey? = when (val b = e.binding) {
                        is BindingRef.ByHash -> SymbolKey.Top(b.hash)
                        is BindingRef.Native -> null
                        else -> lookup(e.name)
                    }
                    if (key != null) {
                        val bare = e.name.substringAfterLast("::")
                        nameRange(e.loc, bare, last = true)?.let { r ->
                            out += Occurrence(bare, r, key, isDef = false, binderKind = null, punned = isPunned(r))
                        }
                    }
                }
                is TypedLambda -> {
                    val frame = mutableMapOf<String, SymbolKey>()
                    scopes.addLast(frame)
                    for (p in e.params) bind(frame, p.name, p.loc, BinderKind.PARAM, within = e.loc)
                    visit(e.body)
                    scopes.removeLast()
                }
                is TypedBlock -> {
                    val frame = mutableMapOf<String, SymbolKey>()
                    scopes.addLast(frame)
                    for (stmt in e.statements) when (stmt) {
                        is TypedStatement.Let -> {
                            if (stmt.isRecursive) {
                                bind(frame, stmt.name, stmt.loc, BinderKind.LET)
                                visit(stmt.value)
                            } else {
                                visit(stmt.value)
                                bind(frame, stmt.name, stmt.loc, BinderKind.LET)
                            }
                        }
                        is TypedStatement.Expr -> visit(stmt.expr)
                    }
                    visit(e.result)
                    scopes.removeLast()
                }
                is TypedMatch -> {
                    visit(e.scrutinee)
                    for (case in e.cases) {
                        val frame = mutableMapOf<String, SymbolKey>()
                        scopes.addLast(frame)
                        for (b in case.bindings) bind(frame, b.name, b.loc, BinderKind.PATTERN)
                        for (ilb in case.ifLetBindings) visit(ilb.expr)
                        case.guard?.let { visit(it) }
                        visit(case.body)
                        scopes.removeLast()
                    }
                }
                is TypedIf -> { visit(e.condition); visit(e.thenBranch); visit(e.elseBranch) }
                is TypedCall -> { visit(e.function); visit(e.arg) }
                is TypedRecord -> for (entry in e.entries) when (entry) {
                    is TypedRecordEntry.Field -> visit(entry.value)
                    is TypedRecordEntry.Spread -> visit(entry.expr)
                }
                is TypedFieldAccess -> visit(e.record)
                is TypedRecordUpdate -> {
                    visit(e.record)
                    for (entry in e.updates) when (entry) {
                        is TypedRecordEntry.Field -> visit(entry.value)
                        is TypedRecordEntry.Spread -> visit(entry.expr)
                    }
                }
                is TypedVariantConstruct -> e.payload?.let { visit(it) }
                is TypedSeq -> for (el in e.elements) when (el) {
                    is TypedSeqElement.Regular -> visit(el.expr)
                    is TypedSeqElement.Spread -> visit(el.expr)
                }
                is TypedPerform -> { for (h in e.handlers) h.params?.let { visit(it) }; visit(e.body) }
                is TypedPerformOp -> visit(e.arg)
                is TypedPipe -> { visit(e.left); visit(e.right) }
                is TypedBuildTime -> visit(e.expr)
                is TypedStringLit -> for (part in e.parts) {
                    if (part is TypedStringPart.Interpolation) visit(part.expr)
                }
                else -> {}
            }
        }

        /**
         * Where [name] is written as a whole word inside [loc] — the first such place, or with [last] the last
         * (a qualified use ends with the name). Null when the span is not this file's text or does not hold it.
         */
        fun nameRange(loc: Loc, name: String, last: Boolean): Range? = nameIn(lines, loc, name, last)

        private fun isPunned(r: Range): Boolean = punnedAt(lines, r)
    }

    /**
     * Where [name] is written as a whole word inside [loc] — the first such place, or with [last] the last
     * (a qualified use ends with the name). Null when the span is not this text or does not hold it.
     */
    fun nameIn(lines: List<String>, loc: Loc, name: String, last: Boolean): Range? {
        if (name.isEmpty() || loc.startLine < 1 || loc.startLine > lines.size) return null
        val endLine = minOf(loc.endLine, lines.size)
        var hit: Range? = null
        for (ln in loc.startLine..endLine) {
            val text = lines[ln - 1]
            val from = if (ln == loc.startLine) (loc.startCol - 1).coerceAtLeast(0) else 0
            val to = if (ln == loc.endLine) minOf(loc.endCol, text.length) else text.length
            var i = text.indexOf(name, from)
            while (i >= 0 && i + name.length <= to) {
                val before = if (i > 0) text[i - 1] else ' '
                val after = if (i + name.length < text.length) text[i + name.length] else ' '
                if (!isIdent(before) && !isIdent(after) && before != '\'') {
                    hit = Range(Position(ln - 1, i), Position(ln - 1, i + name.length))
                    if (!last) return hit
                }
                i = text.indexOf(name, i + 1)
            }
        }
        return hit
    }

    /** A name alone between `{`/`,` and `,`/`}`: a record field written once for both field and variable. */
    fun punnedAt(lines: List<String>, r: Range): Boolean {
        val before = neighbour(lines, r.start.line, r.start.character - 1, -1)
        val after = neighbour(lines, r.end.line, r.end.character, +1)
        return (before == '{' || before == ',') && (after == ',' || after == '}')
    }

    /** The first non-blank character from (line, col) going in [dir], across line breaks. */
    private fun neighbour(lines: List<String>, line: Int, col: Int, dir: Int): Char? {
        var ln = line
        var c = col
        while (ln in lines.indices) {
            val text = lines[ln]
            while (c in text.indices) {
                if (!text[c].isWhitespace()) return text[c]
                c += dir
            }
            ln += dir
            c = if (dir < 0) (lines.getOrNull(ln)?.length ?: 0) - 1 else 0
        }
        return null
    }

    fun isIdent(c: Char) = c.isLetterOrDigit() || c == '_'
}
