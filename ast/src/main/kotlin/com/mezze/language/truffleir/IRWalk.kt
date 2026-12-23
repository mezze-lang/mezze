package com.mezze.language.truffleir

/**
 * The node with each DIRECT sub-expression replaced by [f] of it.
 *
 * Exhaustive over every [NodeIR] — a sealed `when` with no `else`, so a new node
 * type is a compile error here until its children are listed. That is the point:
 * a transforming pass built on this cannot silently skip what it never knew
 * existed. (A coverage instrumenter that missed a node would report the branches
 * inside it as never reached — wrong in the one direction a coverage report must
 * not err.) The parsed side has the same property in `ParsedExpr.children()`.
 *
 * Not recursive: [f] decides whether to descend, typically by calling
 * `transformChildren` on what it is handed.
 *
 * A `MakeLambdaIR` in a fused chain's stage or sink is a reference to another
 * function, with no sub-expressions of its own, and stays as it is — so the chain
 * keeps the exact lambda type it requires.
 */
fun NodeIR.transformChildren(f: (NodeIR) -> NodeIR): NodeIR = when (this) {
    is LongLitIR, is DoubleLitIR, is BoolLitIR, is StringLitIR, is UnitLitIR, is CharLitIR, is FracLitIR,
    is ReadLocalIR, is ReadCaptureIR, is ReadArgIR, is ReadGlobalByHashIR, is ReadGlobalFnByHashIR,
    is EffectBindingIR, is MakeLambdaIR -> this

    // Every arm below hands back THIS node when [f] returned each child as it
    // was — the same node, not an equal copy — and copies only what changed.
    // Read-only walks ([forEachChildIR]) go through here, and copying every node
    // they visited (with a fresh list per child list) was most of what lowering
    // a project allocated. Children are still passed to [f] in the same order.
    is InterpolatedStringIR -> parts.mapShared { p ->
        when (p) {
            is StringPartIR.Lit -> p
            is StringPartIR.Expr -> f(p.node).let { n -> if (n === p.node) p else StringPartIR.Expr(n) }
        }
    }.let { ps -> if (ps === parts) this else copy(parts = ps) }
    is WriteLocalIR -> f(value).let { v -> if (v === value) this else copy(value = v) }
    is CallDirectIR -> args.mapShared(f).let { a -> if (a === args) this else copy(args = a) }
    is PartialApplyDirectIR -> partialFields.mapShared { it.withValue(f(it.value)) }
        .let { pf -> if (pf === partialFields) this else copy(partialFields = pf) }
    is CallLocalIR -> f(arg).let { a -> if (a === arg) this else copy(arg = a) }
    is CallNativeIR -> {
        val a = f(arg); val xs = args.mapShared(f)
        if (a === arg && xs === args) this else copy(arg = a, args = xs)
    }
    is CallIndirectIR -> {
        val fn = f(function); val a = f(arg)
        if (fn === function && a === arg) this else copy(function = fn, arg = a)
    }
    is InspectIR -> f(value).let { v -> if (v === value) this else copy(value = v) }
    is CallIndirectScalarIR -> {
        val fn = f(function); val xs = args.mapShared(f)
        if (fn === function && xs === args) this else copy(function = fn, args = xs)
    }
    is DictMethodCallIR -> f(arg).let { a -> if (a === arg) this else copy(arg = a) }
    is InlineBinaryOpIR -> {
        val l = f(left); val r = f(right)
        if (l === left && r === right) this else copy(left = l, right = r)
    }
    is SpecializedCallIR -> args.mapShared(f).let { a -> if (a === args) this else copy(args = a) }
    is MakeRecordIR -> fields.mapShared { it.withValue(f(it.value)) }.let { fs -> if (fs === fields) this else copy(fields = fs) }
    is ReadFieldIR -> f(record).let { r -> if (r === record) this else copy(record = r) }
    is RecordUpdateIR -> {
        val r = f(record); val us = updates.mapShared { it.withValue(f(it.value)) }
        if (r === record && us === updates) this else copy(record = r, updates = us)
    }
    is MakeVariantIR -> {
        val p = payload?.let(f)
        if (p === payload) this else copy(payload = p)
    }
    is MatchIR -> {
        val sc = f(scrutinee)
        val cs = cases.mapShared { c ->
            val pattern = c.pattern.transformChildren(f)
            val guard = c.guard?.let(f)
            val body = f(c.body)
            val bindings = c.ifLetBindings.mapShared { b ->
                val e = f(b.expr); val pt = b.pattern.transformChildren(f)
                if (e === b.expr && pt === b.pattern) b else b.copy(expr = e, pattern = pt)
            }
            if (pattern === c.pattern && guard === c.guard && body === c.body && bindings === c.ifLetBindings) c
            else c.copy(pattern = pattern, guard = guard, body = body, ifLetBindings = bindings)
        }
        if (sc === scrutinee && cs === cases) this else copy(scrutinee = sc, cases = cs)
    }
    is MakeSeqIR -> elements.mapShared { e ->
        when (e) {
            is SeqElementIR.Regular -> f(e.node).let { n -> if (n === e.node) e else SeqElementIR.Regular(n) }
            is SeqElementIR.Spread -> f(e.node).let { n -> if (n === e.node) e else SeqElementIR.Spread(n) }
        }
    }.let { es -> if (es === elements) this else copy(elements = es) }
    is SeqGetIR -> {
        val sq = f(seq); val i = f(index)
        if (sq === seq && i === index) this else copy(seq = sq, index = i)
    }
    is IfIR -> {
        val c = f(cond); val t = f(thenBr); val e = f(elseBr)
        if (c === cond && t === thenBr && e === elseBr) this else copy(cond = c, thenBr = t, elseBr = e)
    }
    is BlockIR -> {
        val ss = stmts.mapShared { s ->
            when (s) {
                is StmtIR.Let -> f(s.value).let { v -> if (v === s.value) s else s.copy(value = v) }
                is StmtIR.Expr -> f(s.node).let { n -> if (n === s.node) s else s.copy(node = n) }
            }
        }
        val r = f(result)
        if (ss === stmts && r === result) this else copy(stmts = ss, result = r)
    }
    is FusedChainIR -> {
        val src = mapSourceIR(source, f)
        val sts = stages.mapShared { st ->
            when (st) {
                is StageIR.Take -> f(st.n).let { n -> if (n === st.n) st else StageIR.Take(n) }
                is StageIR.Drop -> f(st.n).let { n -> if (n === st.n) st else StageIR.Drop(n) }
                // THE SECOND SOURCE IS REWRITTEN TOO. A walker that skipped it
                // would hand later passes nodes it had not visited, and
                // `DeadLetEliminator` walks through here — a `let` referenced
                // only by the second source would look dead.
                is StageIR.Zip -> mapSourceIR(st.second, f).let { s2 -> if (s2 === st.second) st else StageIR.Zip(s2) }
                // The INNER source is rewritten for the same reason the
                // zip's second one is: it holds NodeIRs no other walk
                // reaches. The lambda is a hash, like Map's and Filter's.
                is StageIR.FlatMap -> mapSourceIR(st.inner, f).let { i -> if (i === st.inner) st else StageIR.FlatMap(st.f, i) }
                is StageIR.Map, is StageIR.Filter, is StageIR.TakeWhile, is StageIR.DropWhile -> st
                StageIR.Enumerate -> st
            }
        }
        val snk = when (val k = sink) {
            is SinkIR.Fold -> f(k.init).let { i -> if (i === k.init) k else k.copy(init = i) }
            is SinkIR.Scan -> f(k.init).let { i -> if (i === k.init) k else k.copy(init = i) }
            is SinkIR.ForEach, SinkIR.Sum, SinkIR.SumFloat, SinkIR.Product, SinkIR.ProductFloat, SinkIR.Count,
            is SinkIR.Reduce, is SinkIR.Any, is SinkIR.All, is SinkIR.Find, is SinkIR.FindIndex,
            SinkIR.ToSeq, SinkIR.ToList, is SinkIR.None, SinkIR.First, SinkIR.Last, SinkIR.Min, SinkIR.Max,
            is SinkIR.MinBy, is SinkIR.MaxBy, is SinkIR.Partition -> k
        }
        val fb = fallback?.let(f)
        if (src === source && sts === stages && snk === sink && fb === fallback) this
        else copy(source = src, stages = sts, sink = snk, fallback = fb)
    }
    is HandleIR -> {
        val b = f(body)
        val hs = handlers.mapShared { h ->
            val ps = h.params?.let(f)
            if (ps === h.params) h else h.copy(params = ps)
        }
        if (b === body && hs === handlers) this else copy(body = b, handlers = hs)
    }
    is PerformOpIR -> f(arg).let { a -> if (a === arg) this else copy(arg = a) }
}

/** This field with [v] as its value: itself when [v] is the value it has. */
private fun FieldIR.withValue(v: NodeIR): FieldIR = if (v === value) this else copy(value = v)

/**
 * [f] of each element in order, as `map` — but the list itself when [f] returned
 * every element unchanged (the same object), so a walk that rewrites nothing
 * allocates nothing.
 */
private inline fun <T> List<T>.mapShared(f: (T) -> T): List<T> {
    var out: ArrayList<T>? = null
    for (i in indices) {
        val x = this[i]
        val y = f(x)
        if (out == null) {
            if (y === x) continue
            out = ArrayList(size)
            for (j in 0 until i) out.add(this[j])
        }
        out.add(y)
    }
    return out ?: this
}

/** A pattern's sub-expressions: only a literal pattern has one. */
fun PatternIR.transformChildren(f: (NodeIR) -> NodeIR): PatternIR = when (this) {
    is PatternIR.Literal -> f(value).let { v -> if (v === value) this else PatternIR.Literal(v) }
    is PatternIR.Variant, is PatternIR.Wildcard, is PatternIR.Record, is PatternIR.Seq, is PatternIR.StringInterp -> this
}

/** Visit each DIRECT sub-expression — [transformChildren] read-only. */
inline fun NodeIR.forEachChildIR(crossinline visit: (NodeIR) -> Unit) {
    transformChildren { visit(it); it }
}

/** Rewrite every node, children first. */
fun NodeIR.transformBottomUp(f: (NodeIR) -> NodeIR): NodeIR = f(transformChildren { it.transformBottomUp(f) })

/**
 * Rewrite every [NodeIR] a [SourceIR] holds.
 *
 * Shared by a chain's own source and by a [StageIR.Zip]'s second source, so the
 * two cannot drift. Two hand-spelled copies of a `when` over the same sealed
 * type is how `isFoldOp`'s predecessor let a name be added to one list and not
 * the other.
 */
fun mapSourceIR(s: SourceIR, f: (NodeIR) -> NodeIR): SourceIR = when (s) {
    // [s] itself when nothing in it changed, as [transformChildren] does.
    is SourceIR.RangeSeq -> {
        val a = f(s.start); val b = f(s.end)
        if (a === s.start && b === s.end) s else SourceIR.RangeSeq(a, b)
    }
    is SourceIR.RangeStepSeq -> {
        val a = f(s.start); val b = f(s.end); val c = f(s.step)
        if (a === s.start && b === s.end && c === s.step) s else SourceIR.RangeStepSeq(a, b, c)
    }
    is SourceIR.RawSeq -> f(s.xs).let { x -> if (x === s.xs) s else SourceIR.RawSeq(x) }
    is SourceIR.RawList -> f(s.xs).let { x -> if (x === s.xs) s else SourceIR.RawList(x) }
    is SourceIR.RawBytes -> f(s.xs).let { x -> if (x === s.xs) s else SourceIR.RawBytes(x) }
    is SourceIR.RawCursor -> f(s.xs).let { x -> if (x === s.xs) s else SourceIR.RawCursor(x) }
    is SourceIR.Opaque -> f(s.expr).let { x -> if (x === s.expr) s else SourceIR.Opaque(x) }
}

/**
 * Visit every [NodeIR] a [SourceIR] holds, for passes that READ rather than
 * rewrite — reachability, for one.
 *
 * Defined through [mapSourceIR] so there is still exactly one `when` over
 * `SourceIR`'s variants: a walker that forgot a variant would silently skip
 * whatever it holds, which for reachability means a pruned FunctionIR.
 */
fun forEachSourceNode(s: SourceIR, f: (NodeIR) -> Unit) {
    mapSourceIR(s) { n -> f(n); n }
}
