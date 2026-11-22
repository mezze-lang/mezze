package com.mezze.language.typechecker.infer

import com.mezze.language.parsedast.ParsedLetDecl
import com.mezze.language.parsedast.ParsedModule
import com.mezze.language.parsedast.ParsedVariablePattern
import com.mezze.language.typechecker.context.DeclarationRegistry
import com.mezze.language.typechecker.context.TypingContext
import com.mezze.language.typedast.TypedLetDecl
import com.mezze.language.typedast.TypedModule

/**
 * The new core against the current one, binding by binding.
 *
 * With `MEZZE_INFER_DIFF` set, every module the current core checks is checked
 * again by [Infer], and each top-level `let`'s type is compared: the same
 * (agree), different (disagree), an error the current core did not report, or
 * outside what the new core handles yet (unsupported, by reason). A summary is
 * printed when the process ends; `MEZZE_INFER_DIFF=verbose` prints each
 * disagreement as it is found.
 *
 * Types are compared as [Canonical] text: values only, variables by order.
 */
object Differential {
    val on: Boolean = System.getenv("MEZZE_INFER_DIFF") != null
    private val verbose: Boolean = System.getenv("MEZZE_INFER_DIFF") == "verbose"

    private val inferNanos = java.util.concurrent.atomic.AtomicLong()
    private var bindings = 0
    private var agree = 0
    private var disagree = 0
    private var newErrors = 0
    private var crashes = 0
    private val unsupported = HashMap<String, Int>()
    private val disagreements = ArrayList<String>()

    init {
        if (on) Runtime.getRuntime().addShutdownHook(Thread { synchronized(this) { report() } })
    }

    /** Never lets the new core — a bug in it, or in comparing — break the check it runs beside. */
    fun compare(
        module: ParsedModule, context: TypingContext, registry: DeclarationRegistry, typed: TypedModule?, path: String?,
        performerToEffect: Map<String, String> = emptyMap(),
    ) {
        try {
            compareModule(module, context, registry, typed, path, performerToEffect)
        } catch (e: Throwable) {
            note("$path — the comparison CRASHED: $e\n    at ${e.stackTrace.take(6).joinToString("\n    at ")}")
            record("crash", null)
        }
    }

    private fun compareModule(
        module: ParsedModule, context: TypingContext, registry: DeclarationRegistry, typed: TypedModule?, path: String?,
        performerToEffect: Map<String, String>,
    ) {
        val old = typed?.decls?.filterIsInstance<TypedLetDecl>()?.associateBy { it.name } ?: return
        val infer = Infer(context, registry, performerToEffect)
        try {
            infer.beginModule(module, path)
            compareWith(infer, module, registry, old, path)
        } finally {
            infer.close()
        }
    }

    private fun compareWith(infer: Infer, module: ParsedModule, registry: DeclarationRegistry, old: Map<String, TypedLetDecl>, path: String?) {
        val expand = { app: com.mezze.language.ast.MezzeType.TypeApplication ->
            when (val r = com.mezze.language.typechecker.solving.expandTypeApplication(app, registry)) {
                is com.mezze.language.typechecker.solving.TypeExpansionResult.Record -> r.recordType
                is com.mezze.language.typechecker.solving.TypeExpansionResult.Variant -> r.variantType
                else -> null
            }
        }
        var env = Infer.Env(emptyMap(), null)
        // A monomorphic top-level binding (`let xs = []`) is settled by its later
        // uses, as in the current core: it is compared once the module is done.
        val deferred = ArrayList<Triple<String, Scheme, String>>()
        val lets = module.decls.filterIsInstance<ParsedLetDecl>().filter { it.pattern is ParsedVariablePattern }
        for (group in infer.groups(lets)) {
            val names = group.map { (it.pattern as ParsedVariablePattern).name }
            val expected = names.associateWith { old[it] }
            var outcome = "unsupported"
            var reason = "?"
            var message = ""
            val t0 = System.nanoTime()
            val schemes: Map<String, Scheme>? = try {
                infer.inferGroup(group, env).also { inferNanos.addAndGet(System.nanoTime() - t0) }
            } catch (e: Unsupported) {
                reason = e.message ?: "?"; null
            } catch (e: UnifyError) {
                outcome = "error"; message = "the new core reports: ${e.message}"; null
            } catch (e: Throwable) {
                // A bug in the new core, not a verdict: counted and shown, never
                // allowed to break the current core's check it runs beside.
                outcome = "crash"; message = "the new core CRASHED: $e\n    at ${e.stackTrace.take(4).joinToString("\n    at ")}"; null
            }
            val seen = LinkedHashMap<String, Scheme>()
            for (name in names) {
                val exp = expected[name] ?: continue
                val oldText = Canonical.of(exp.scheme.type, expand)
                var o = outcome
                if (schemes != null && schemes.getValue(name).settled == Terms.NONE) {
                    deferred += Triple(name, schemes.getValue(name), oldText)
                    seen[name] = schemes.getValue(name)
                    continue
                }
                if (schemes != null) {
                    val newText = Canonical.of(com.mezze.front.Front.old.fromTable(infer.settled(schemes.getValue(name))), expand)
                    o = if (newText == oldText) "agree" else "disagree"
                    if (o == "disagree") note("$path.$name\n  current: $oldText\n  new:     $newText")
                } else if (o != "unsupported") note("$path.$name — $message\n  current: $oldText")
                record(o, if (o == "unsupported") reason else null)
                // Later bindings see this one as the new core typed it only where the
                // two agree: one wrong type must not count against every binding after it.
                seen[name] = if (o == "agree") schemes!!.getValue(name) else {
                    val id = com.mezze.front.Front.old.toTable(exp.scheme.type)
                    if (exp.scheme.abilityConstraints.isNotEmpty() || hasConstraints(exp.scheme.type)) Scheme.constrained(id)
                    else Scheme.settled(id)
                }
            }
            env = env.with(seen, local = false)
        }
        for ((name, scheme, oldText) in deferred) {
            val newText = Canonical.of(com.mezze.front.Front.old.fromTable(infer.settled(scheme)), expand)
            val o = if (newText == oldText) "agree" else "disagree"
            if (o == "disagree") note("$path.$name\n  current: $oldText\n  new:     $newText")
            record(o, null)
        }
    }

    private fun hasConstraints(t: com.mezze.language.ast.MezzeType): Boolean =
        t is com.mezze.language.ast.MezzeType.FunctionType && t.abilityConstraints.isNotEmpty() ||
            t.anyChild { hasConstraints(it) }

    @Synchronized
    private fun record(outcome: String, reason: String?) {
        bindings++
        when (outcome) {
            "agree" -> agree++
            "disagree" -> disagree++
            "error" -> newErrors++
            "crash" -> crashes++
            "unsupported" -> unsupported.merge(reason!!, 1, Int::plus)
        }
    }

    @Synchronized
    private fun note(text: String) {
        if (verbose) System.err.println("INFER-DIFF $text")
        if (disagreements.size < 200) disagreements += text
    }

    private fun report() {
        val covered = agree + disagree + newErrors
        val out = StringBuilder()
        out.append("INFER-DIFF: inferGroup time ${inferNanos.get() / 1_000_000} ms (successful groups only)\n")
        out.append("INFER-DIFF: $bindings bindings — $covered covered (${if (bindings == 0) 0 else 100 * covered / bindings}%): ")
            .append("$agree agree, $disagree disagree, $newErrors new-only errors, $crashes crashes\n")
        for ((reason, n) in unsupported.entries.sortedByDescending { it.value }.take(40)) out.append("  unsupported $n× $reason\n")
        if (!verbose) for (d in disagreements.take(60)) out.append("  $d\n")
        System.err.print(out)
        // `MEZZE_INFER_DIFF_OUT`: appended to a file too — a test JVM's stderr is not kept.
        System.getenv("MEZZE_INFER_DIFF_OUT")?.let { java.io.File(it).appendText(out.toString()) }
    }
}
