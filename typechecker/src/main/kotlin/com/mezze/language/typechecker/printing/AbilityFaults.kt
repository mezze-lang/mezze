package com.mezze.language.typechecker.printing

import com.mezze.language.ast.*
import com.mezze.language.parsedast.*
import com.mezze.language.parsedast.diagnostics.FixHint
import com.mezze.language.typechecker.ModuleResolver
import com.mezze.language.typechecker.context.DeclarationRegistry
import com.mezze.language.typechecker.context.TypingContext
import com.mezze.language.typechecker.util.TypeAnnotationMatcher
import com.mezze.language.typechecker.util.WellKnownTypeApp
import com.mezze.language.typedast.Hash

/** The impls of [abilityName] a use of it may be met by: by the ability's identity, and by name where an impl says nothing else. */
internal fun abilityImplsFor(
    context: TypingContext,
    registry: DeclarationRegistry,
    abilityName: String,
    abilityHash: Hash? = null,
): List<TypingContext.AbilityImplInfo> {
    val hash = abilityHash ?: registry.resolveAbilityHash(abilityName)
    val byName = context.getAbilityImpls(abilityName)
    if (hash == null) return byName
    val byHash = context.getAbilityImplsByDeclHash(hash)
    // The name channel stays — impls whose module merely IMPORTED the ability
    // are untagged and it is the only key they have — but it may not supply an
    // impl that says it is for a DIFFERENT ability. That is the impl's own
    // testimony, so excluding it cannot lose a real answer, and admitting it is
    // how `show_b::Show`'s impl discharged a demand for `show_a::Show`.
    //
    // Narrowing this further was tried and reverted twice: dropping the name
    // channel entirely, and admitting only untagged impls while ignoring byHash
    // when non-empty. Both broke `Default.default` at Int and at Bool.
    val nameAdmissible = byName.filter { it.abilityDeclHash == null || it.abilityDeclHash == hash }
    if (byHash.isEmpty()) return nameAdmissible
    val seen = HashSet<Hash>()
    return (byHash + nameAdmissible).filter { seen.add(it.contentHash) }
}

/**
 * True when some position of [typeArgs] holds a concrete [MezzeType.FunctionType]
 * that no impl of [abilityName] can accept at THAT index — i.e. the obligation is
 * already unsatisfiable regardless of how the other (possibly still-var) positions
 * resolve. A function value is monotonic and can never implement an ability whose
 * impls target concrete named types, so this verdict is stable.
 *
 * Positionally exact: an impl with a generic type-var slot at the function's index
 * (`impl A for 'a`) MATCHES (TypeAnnotationMatcher returns true for a var slot), so
 * this correctly does NOT fire — a function passed where a fully-generic slot is
 * declared is legal. Var positions in [typeArgs] are skipped, mirroring
 * [tryBidirectionalInference]. Returns false if there is no function operand.
 */
internal fun functionOperandHasNoImpl(
    context: TypingContext,
    registry: DeclarationRegistry,
    abilityName: String,
    typeArgs: List<MezzeType>,
    abilityHash: Hash? = null,
): Boolean {
    val fnIndices = typeArgs.indices.filter { typeArgs[it] is MezzeType.FunctionType }
    if (fnIndices.isEmpty()) return false

    val impls = if (abilityHash != null) {
        val byHash = context.getAbilityImplsByDeclHash(abilityHash)
        if (byHash.isNotEmpty()) byHash else context.getAbilityImpls(abilityName)
    } else {
        context.getAbilityImpls(abilityName)
    }

    // Reject if EVERY function position fails to match EVERY arity-compatible impl at
    // its own index. (A single function operand that matches no impl at its slot is
    // enough to make the whole obligation unsatisfiable.)
    return fnIndices.any { i ->
        impls.none { implInfo ->
            val annotations = implInfo.targetTypeAnnotations ?: return@none false
            if (annotations.size != typeArgs.size) return@none false
            TypeAnnotationMatcher.typeMatchesAnnotation(
                typeArgs[i], annotations[i], registry.typeDeclarations, implInfo.typeVars
            )
        }
    }
}

/**
 * What a use of an ability that no impl meets is worded with — the message, the
 * impls there are, and the import that would bring one. Both cores word an unmet
 * ability with it; [abilityImpls] is the impls of an ability by its name, as the
 * asking core finds them.
 */
internal class AbilityFaults(
    private val registry: DeclarationRegistry,
    private val abilityImpls: (String) -> List<TypingContext.AbilityImplInfo>,
) {
    /**
     * Render the `impl … where { ... }` skeleton suggested in an ability error,
     * keyed on the ability's DECLARED SHAPE (never on hard-coded names):
     *
     *  - Non-class-param ability (no params before `for`, no `having`) →
     *    `impl <Ability> for <receiver> where { ... }` (Ord, Eq, Show, …).
     *  - Class-param / having ability (e.g. `NumMul 'r for 'l having 'out`) →
     *    `impl <Ability> <class-args…> for <receiver> having <assoc> = ... where { ... }`,
     *    with `...` as the placeholder for each associated type's value. Class
     *    args are omitted from the head when there are none; the `having` clause
     *    is omitted when the ability declares no associated types.
     *
     * [receiverRendered] is the `for` target; [classArgsRendered] are the
     * ability's class-args (the params before `for`), already pretty-printed and
     * in declared order. [withBody] appends the ` where { ... }` tail (used for
     * the actionable "implement:" suggestion; the terser "Available impls" list
     * omits it).
     */
    private fun renderImplSkeleton(
        abilityName: String,
        receiverRendered: String,
        classArgsRendered: List<String>,
        withBody: Boolean = true,
    ): String {
        val decl = registry.lookupAbility(abilityName)
        // typeParams = class-args + receiver (receiver last); associatedTypes = the
        // `having` names as written (e.g. "'out"). A missing decl falls back to the
        // observed args so a class-param impl still renders its class-args + having.
        val declaredClassArgCount = decl?.let { it.typeParams.size - 1 }?.takeIf { it >= 0 }
        val assocTypes = decl?.associatedTypes ?: emptyList()

        val classArgs = if (declaredClassArgCount != null) {
            classArgsRendered.take(declaredClassArgCount)
        } else {
            classArgsRendered
        }

        val body = if (withBody) " where { ... }" else ""

        val isClassParam = classArgs.isNotEmpty() || assocTypes.isNotEmpty()
        if (!isClassParam) {
            return "impl $abilityName for $receiverRendered$body"
        }

        val head = if (classArgs.isEmpty()) {
            "impl $abilityName for $receiverRendered"
        } else {
            "impl $abilityName ${classArgs.joinToString(" ")} for $receiverRendered"
        }
        val having = if (assocTypes.isEmpty()) "" else " having " + assocTypes.joinToString(", ") { "$it = ..." }
        return "$head$having$body"
    }

    /** Where a blanket impl lives, and what it targets — for an import hint. */
    private data class AbilityHome(val modulePath: String, val implTarget: String)

    /**
     * The module holding a BLANKET impl of [abilityName] — `impl X for 'a`, which
     * covers every type — when nothing here implements it.
     *
     * A blanket impl is matched where the constraint is DISCHARGED: the call site,
     * not where the function carrying the constraint was written. So a caller of
     * `with_query`, which is constrained on `ToQuery`, was told "`{ q: Str }` does
     * not implement 'ToQuery'. To enable this, implement: impl ToQuery for
     * { q: Str }". Every word true, and the advice points the wrong way — the impl
     * exists, it is simply not imported, and writing a second one is the last
     * thing anybody should do.
     *
     * Only a BLANKET impl earns this message. For `Ord`, where impls are written
     * per type, a type with no impl really does need one, and saying "import
     * std::abilities::compare" would send the reader somewhere useless. The
     * blanket case is the only one where "your type is already covered" is
     * provable, and it is exactly the case the old message got wrong.
     *
     * Read off the resolver's parsed modules, keyed by module path, because the
     * answer has to come from OUTSIDE the visible context by definition of the
     * problem — and because that map is the only complete one:
     * `PrecompiledStdlib.stdlibAbilityImpls` holds the 203 impls derivation needs
     * and no codec Tier-4 sugar at all, and `stdlibTypedModules` has 27 of the 75.
     */
    private fun blanketImplHome(abilityName: String): AbilityHome? {
        for ((modulePath, module) in ModuleResolver.getAllParsedModules()) {
            for (decl in module.decls) {
                if (decl !is ParsedImplAbilityDecl || decl.derived) continue
                val target = decl.target
                if (target !is ParsedImplTarget.Named || target.ability.localName != abilityName) continue
                val receiver = decl.targetTypes.lastOrNull() ?: continue
                if (receiver !is ParsedNamedType || !receiver.name.startsWith("'")) continue
                return AbilityHome(modulePath, renderAnnotation(receiver))
            }
        }
        return null
    }

    /**
     * BUG 49a: the module holding a CONCRETE impl of [abilityName] whose target
     * [receiver] provably IS — the case [blanketImplHome]'s rationale does not
     * cover. "Provably" is kept strict: a record receiver must have exactly the
     * target record's field names and field types, or a nominal receiver must
     * print as the target's name. Anything looser stays the skeleton, because
     * telling someone their type is covered when it is not is the worse error.
     */
    private fun concreteImplHome(abilityName: String, receiver: MezzeType?): AbilityHome? {
        if (receiver == null || receiver is MezzeType.VarType) return null
        val shown = prettyPrintType(receiver)
        for ((modulePath, module) in ModuleResolver.getAllParsedModules() + unloadedProjectModules()) {
            for (decl in module.decls) {
                // A module nothing loaded is a RAW parse, where `impl Bump for Box`
                // is still a performer-shaped decl — only resolution converts it.
                val targetName: String = when {
                    decl is ParsedImplAbilityDecl && !decl.derived -> {
                        val target = decl.target
                        if (target !is ParsedImplTarget.Named || target.ability.localName != abilityName) continue
                        (decl.targetTypes.lastOrNull() as? ParsedNamedType)?.name ?: continue
                    }
                    decl is ParsedPerformerDecl && decl.effect.localName == abilityName && decl.params.isEmpty() ->
                        decl.performerName
                    else -> continue
                }
                val named = ParsedNamedType(targetName, decl.loc)
                if (named.name.startsWith("'")) continue
                if (shown == named.name) return AbilityHome(modulePath, named.name)
                val rec = receiver as? MezzeType.RecordType ?: continue
                val def = module.decls.filterIsInstance<ParsedTypeDecl>()
                    .firstOrNull { it.name == named.name && it.typeParams.isEmpty() }
                    ?.definition as? ParsedRecordDef ?: continue
                if (def.isOpen || rec.rowVar != null) continue
                if (def.fields.map { it.name }.toSet() != rec.fields.keys) continue
                val same = def.fields.all { f ->
                    rec.fields[f.name]?.let { prettyPrintType(it) } == renderAnnotation(f.type)
                }
                if (same) return AbilityHome(modulePath, named.name)
            }
        }
        return null
    }

    /**
     * BUG 49a: the project modules nothing has loaded — by definition where an
     * UNIMPORTED impl lives. The root is recovered from a loaded project module:
     * module `a::b` at `<root>/a/b.mz`. Error path only, and capped.
     */
    private fun unloadedProjectModules(): Map<String, com.mezze.language.parsedast.ParsedModule> {
        val loaded = ModuleResolver.getAllStampedSources()
        val known = loaded.map { it.modulePath }.toSet()
        val roots = loaded.filterNot { com.mezze.language.ast.ModulePathConventions.isStdlib(it.modulePath) }
            .mapNotNullTo(LinkedHashSet()) { m ->
                val rel = m.modulePath.replace("::", "/") + ".mz"
                m.filePath.takeIf { it.endsWith(rel) }?.removeSuffix(rel)
            }
        val out = LinkedHashMap<String, com.mezze.language.parsedast.ParsedModule>()
        for (root in roots) {
            val base = java.nio.file.Paths.get(root.ifEmpty { "." })
            if (!java.nio.file.Files.isDirectory(base)) continue
            java.nio.file.Files.walk(base, 4).use { paths ->
                for (f in paths.filter { it.toString().endsWith(".mz") }.limit(200)) {
                    val mp = base.relativize(f).toString().removeSuffix(".mz").replace(java.io.File.separatorChar.toString(), "::")
                    if (mp in known || mp in out || mp.startsWith(".")) continue
                    runCatching {
                        com.mezze.language.parser.MezzeParser().parseParsedModule(java.nio.file.Files.readString(f), file = f.toString())
                    }.getOrNull()?.let { out[mp] = it }
                }
            }
        }
        return out
    }

    /**
     * The advice that goes with [generateAbilityErrorMessage] when the ability is
     * only missing an import: a `= hint:` line each, plus an `Import` fix hint so
     * an editor can offer one click.
     *
     * Separate from the message on purpose. A message says what went wrong, in one
     * line, in the reader's own terms; a hint says what to do about it. Merging the
     * two gave a sentence nobody could read to the end of.
     */
    internal fun abilityImportAdvice(
        abilityName: String,
        typeArgs: List<MezzeType>,
        loc: Loc?,
    ): Pair<List<String>, List<FixHint>> {
        if (abilityImpls(abilityName).isNotEmpty()) return emptyList<String>() to emptyList()
        val home = blanketImplHome(abilityName) ?: return emptyList<String>() to emptyList()
        val typeNames = typeArgs.map { prettyPrintType(it) }.joinToString(", ")
        val hints = listOf(
            "`${home.modulePath}` implements `$abilityName` for every type, " +
                "so `$typeNames` needs no impl of its own",
            "add `use ${home.modulePath}::{ $abilityName }` at the top of this file",
        )
        val fixes = if (loc == null) emptyList()
            else listOf(FixHint.Import(loc, abilityName, listOf(home.modulePath)))
        return hints to fixes
    }

    /** The fact that no impl of [abilityName] takes [typeArgs], worded as the [operator] the program wrote where the use is one. */
    internal fun generateAbilityErrorMessage(abilityName: String, typeArgs: List<MezzeType>, operator: String? = null): String {
        val hasFunctionType = typeArgs.any { it is MezzeType.FunctionType }
        val typeNames = typeArgs.map { prettyPrintType(it) }.joinToString(", ")
        // An ability's arguments come in its declaration's order, `NumAdd 'r for 'l` as `[r, l]`: the receiver is the LAST.
        val primaryType = typeArgs.lastOrNull()?.let { prettyPrintType(it) } ?: typeNames

        if (hasFunctionType) {
            return if (operator != null) {
                "Cannot use '$operator' with a function. Functions cannot implement $abilityName."
            } else {
                "Functions cannot implement '$abilityName'."
            }
        }

        if (operator != null) {
            val implExistsForType = abilityImplExistsForType(abilityName, typeArgs)
            return if (implExistsForType) {
                "Cannot use '$operator' with $typeNames. An `impl $abilityName for $primaryType` exists but is not " +
                    "visible at this call site — most likely the operator's stdlib helper isn't imported. " +
                    "Try adding `use std::${stdModuleForType(primaryType)}::{ * }` (or import the specific symbol used)." +
                    formatAbilityCandidates(abilityName)
            } else {
                // The class-args are the ones before the receiver.
                val classArgsRendered = typeArgs.dropLast(1).map { prettyPrintType(it) }
                val skeleton = renderImplSkeleton(abilityName, primaryType, classArgsRendered)
                val advice = registry.lookupAbility(abilityName)?.metadata?.missing
                    ?: "To enable this, implement: $skeleton"
                "Cannot use '$operator' with $typeNames. $advice${formatAbilityCandidates(abilityName)}"
            }
        }

        // The fact is the compiler's; the advice is the ability author's when they
        // wrote one (`#{ missing: "…" }` on the declaration), else a skeleton impl.
        fun notImplemented(): String {
            val classArgsRendered = typeArgs.dropLast(1).map { prettyPrintType(it) }
            val skeleton = renderImplSkeleton(abilityName, primaryType, classArgsRendered)
            // Nothing visible implements it: before saying "write an impl",
            // check whether one already exists and is merely unimported.
            val home = if (abilityImpls(abilityName).isEmpty()) blanketImplHome(abilityName) else null
            if (home != null) return "`$abilityName` isn't imported here, so `$typeNames` can't use it"
            // BUG 49a: an impl for exactly this type exists, in a module nothing
            // here imports. Writing the suggested skeleton would be V0407 or V0406.
            // Only for an ability over one type: the home found matches the receiver alone, not the class-args.
            if (typeArgs.size == 1) concreteImplHome(abilityName, typeArgs.single())?.let { h ->
                return "$typeNames does not implement '$abilityName' here: `${h.modulePath}` has " +
                    "`impl $abilityName for ${h.implTarget}`, and `$typeNames` is `${h.implTarget}`, but " +
                    "nothing in this module imports `${h.modulePath}`. Add " +
                    "`use ${h.modulePath}::{ ${h.implTarget} }` — do not write a second impl."
            }
            val candidates = formatAbilityCandidates(abilityName)
            // A candidate that asks for something is the likely fix, and the
            // skeleton is the likely MISTAKE: writing `impl Show for W U`
            // alongside a generic `impl Show for W 'a` is V0407 "Overlapping
            // ability impls", so the advice as written costs a compile cycle
            // and lands on a second error. `formatAbilityCandidates` has
            // already worked out which candidates carry requirements.
            val someCandidateRequires = candidates.contains("(requires ")
            val advice = registry.lookupAbility(abilityName)?.metadata?.missing
                ?: if (someCandidateRequires) {
                    "An impl below applies to this shape but requires more — implement what it " +
                        "asks for on the type argument. Only if none applies, write: $skeleton"
                } else {
                    "To enable this, implement: $skeleton"
                }
            return "$typeNames does not implement '$abilityName'. $advice$candidates"
        }

        return when (abilityName) {
            // Codec Tier 3 (docs/codec/redesign-2026-09.md): `Decode 'config 'a for 'in`.
            // Positional args are [config, data, in]; data is the target type,
            // often driven by a LHS type annotation or inherent-method syntax
            // (`Type.from_json { it = raw }`).
            "Decode" -> {
                val dataType = typeArgs.getOrNull(1)
                if (dataType is MezzeType.VarType) {
                    """Cannot infer decode target type. Add a type annotation:
  let result: MyType = it.decode { config = config }
  # or use inherent-method syntax:
  MyType.from_json { it = raw }"""
                } else notImplemented()
            }
            // Codec Tier 3: `Encode 'config for 'a`. Positional args are [config, data].
            "Encode" -> {
                val dataType = typeArgs.getOrNull(1)
                if (dataType is MezzeType.VarType) {
                    "Cannot infer encode source type. Add a type annotation to the value being encoded."
                } else notImplemented()
            }
            else -> notImplemented()
        }
    }

    /**
     * Does an impl of [abilityName] TARGET this type — setting aside whether the
     * impl's own `with` constraints can be discharged from HERE?
     *
     * That last clause is the entire purpose. [checkAbilityImplementation] answers
     * the strict question, and for a generic impl it also recurses into the impl's
     * `operationConstraints`: `impl Eq for List 'a … with Eq 'a` binds `'a = N` and
     * then demands `Eq N`, which an ISOLATED impl-body solve may simply not have in
     * scope. Deferring THAT to the top-level solve, where the imports are, is what
     * [deferExistingAbilityImpls] exists for. A type with no impl at all still
     * fails, because no target matches it.
     *
     * It used to be answered by rendering both sides to STRINGS and comparing them,
     * with a fallback comparing only the first space-separated word. It asks the
     * real question now, with the same matcher the strict check uses: bind the
     * target's type variables and compare the arguments positionally.
     *
     * MEASURED, because the reason to change it was a rule and not a failing case,
     * and the difference between those two matters here:
     *  - the exact string compare decided NOTHING — 0 firings across both suites;
     *  - the first-word fallback decided 5, every one a generic impl target against
     *    a concrete instantiation (`List 'a` vs `List N`, `Opt 'a` vs `Opt Color`),
     *    which it got right by accident;
     *  - it could not see through brackets — `['a]` vs `[N]` reads as `"['a]"` vs
     *    `"[N]"` — so it answered NO 4 times where a generic seq impl does cover
     *    the concrete query. Those 4 are the only divergences on `:typechecker:test`
     *    and there are none on `:interpreter:test`; both suites are green under
     *    either answer.
     *
     * NOT a fix for a reachable wrong answer, and the note that claimed otherwise
     * was wrong: the first-word hack cannot confuse `Seq Int` with `Seq Str`,
     * because the surface syntax cannot express an impl for a concretely-applied
     * type at all — `impl Show for Box Int` parses as TWO target slots and is
     * rejected on arity, and the stdlib has zero such impls. The justification is
     * the standing rule instead: a resolution path does not compare rendered type
     * names (see the `prettyPrintType`-is-lossy rule), and this predicate should
     * agree with its strict sibling rather than approximate it.
     */

    internal fun abilityImplExistsForType(abilityName: String, typeArgs: List<MezzeType>): Boolean {
        if (typeArgs.isEmpty()) return false
        return abilityImpls(abilityName).any { info ->
            val annotations = info.targetTypeAnnotations ?: return@any false
            if (annotations.size != typeArgs.size) return@any false
            val typeVarBindings = mutableMapOf<String, MezzeType>()
            typeArgs.zip(annotations).all { (actualType, annotation) ->
                TypeAnnotationMatcher.typeMatchesAnnotation(
                    actualType, annotation, registry.typeDeclarations, info.typeVars, typeVarBindings,
                )
            }
        }
    }

    private fun stdModuleForType(primaryType: String): String = when {
        primaryType.startsWith("Int") -> "int"
        primaryType.startsWith("Float") -> "float"
        primaryType.startsWith("Nat") -> "nat"
        primaryType.startsWith("Bool") -> "bool"
        primaryType.startsWith("Str") -> "str"
        primaryType.startsWith("Char") -> "char"
        primaryType.startsWith("Frac") -> "frac"
        primaryType.startsWith("List") -> "collections::list"
        primaryType.startsWith("Map") -> "collections::map"
        primaryType.startsWith("Set") -> "collections::set"
        primaryType.startsWith("Seq") -> "collections::seq"
        primaryType.startsWith("Bytes") -> "collections::bytes"
        primaryType.startsWith("Option") -> "option"
        primaryType.startsWith("Result") -> "result"
        else -> "<unknown>"
    }

    private fun formatAbilityCandidates(abilityName: String): String {
        val impls = abilityImpls(abilityName)
        if (impls.isEmpty()) return ""
        // Each impl's own `with` constraints, kept beside its rendered target.
        // An impl may DEMAND something the ability never declares — the stdlib
        // relies on it (`impl Eq for List 'a` requires `Eq 'a`) — and a reader
        // told only "Available impls: impl Show for W 'a" cannot see why that
        // impl was declined. Worse, the accompanying advice says to write
        // `impl Show for W U`, which is V0407 "Overlapping ability impls"
        // against the generic one: the suggestion costs a compile cycle and
        // lands on a second error.
        val constraintsByTarget = mutableMapOf<String, List<String>>()
        val rendered = impls.mapNotNull { info ->
            val targets = info.targetTypeAnnotations
            val tuple = when {
                targets != null && targets.isNotEmpty() ->
                    targets.joinToString(", ") { renderAnnotation(it) }
                info.targetTypes.isNotEmpty() ->
                    info.targetTypes.joinToString(", ")
                else -> null
            }
            if (tuple != null) {
                val cons = info.operationConstraints
                    .map { c ->
                        val args = c.typeArgs.joinToString(" ") { renderAnnotation(it) }
                        if (args.isEmpty()) c.abilityName else "${c.abilityName} $args"
                    }
                    .distinct()
                // Several impls can render the same target tuple; the one that
                // asks for something is the informative one, so it wins.
                if (cons.isNotEmpty() || tuple !in constraintsByTarget) {
                    constraintsByTarget[tuple] = cons
                }
            }
            tuple
        }.distinct()
            // Sort before taking: the impl set's iteration order is not stable
            // (it now includes transitively-carried impls), so a fixed order
            // keeps the "Available impls" list — and its snapshots — deterministic.
            .sorted()
        if (rendered.isEmpty()) return ""
        val shown = rendered.take(5)
        val suffix = if (rendered.size > shown.size) ", … (${rendered.size - shown.size} more)" else ""
        // Each entry is the impl's rendered target tuple = `[class-args…, receiver]`
        // (`allTypeArgs = abilityTypeArgs + targetTypes`, receiver LAST). Split it
        // back into class-args + receiver so the impl form renders correctly for
        // class-param abilities (`impl NumMul Int for Int having 'out = ...`) while
        // single-target abilities stay `impl Ord for Int`. Split by the ability's
        // declared class-arg count (leading N slots = class-args, remainder =
        // receiver) so a receiver that itself contains a comma stays intact.
        val classArgCount = registry.lookupAbility(abilityName)
            ?.let { it.typeParams.size - 1 }?.takeIf { it >= 0 } ?: 0
        val implList = shown.joinToString("; ") { targetTuple ->
            val parts = targetTuple.split(", ")
            val n = classArgCount.coerceAtMost((parts.size - 1).coerceAtLeast(0))
            val classArgs = parts.take(n)
            val receiver = parts.drop(n).joinToString(", ")
            val skeleton = renderImplSkeleton(abilityName, receiver, classArgs, withBody = false)
            val requires = constraintsByTarget[targetTuple].orEmpty()
            if (requires.isEmpty()) skeleton
            else skeleton + " (requires " + requires.joinToString(", ") { "`$it`" } + ")"
        }
        return "\n  Available impls: $implList$suffix"
    }

    /** @see renderParsedAnnotation — kept as a member so the nine call sites
     *  in this class read unchanged. */
    private fun renderAnnotation(a: ParsedTypeAnnotation): String =
        renderParsedAnnotation(a)
}

/**
 * A parsed type annotation, rendered as the SOURCE a reader would write.
 *
 * Lifted out of [AbilityChecker] so a diagnostic anywhere can name a type the
 * way the author spelled it. The alternative was a second renderer, and the one
 * that existed was already correct about the awkward cases — a record's
 * openness, a variant's arms, a function's arrow.
 */
internal fun renderParsedAnnotation(a: ParsedTypeAnnotation): String = when (a) {
    is ParsedNamedType -> a.name
    is ParsedQualifiedType -> {
        val prefix = a.modulePath.joinToString("::")
        val head = if (prefix.isEmpty()) a.typeName else "$prefix::${a.typeName}"
        if (a.args.isEmpty()) head else "$head ${a.args.joinToString(" ") { renderParsedAnnotation(it) }}"
    }
    is ParsedTypeApp ->
        if (a.args.isEmpty()) a.constructor else "${a.constructor} ${a.args.joinToString(" ") { renderParsedAnnotation(it) }}"
    is ParsedRecordType -> {
        val fields = a.entries.joinToString(", ") { "${it.name}: ${renderParsedAnnotation(it.type)}" }
        if (a.isOpen) "{ $fields, ... }" else "{ $fields }"
    }
    is ParsedVariantType -> {
        val ctors = a.constructors.joinToString(", ") { c ->
            val dt = c.dataType
            if (dt == null) c.name else "${c.name} ${renderParsedAnnotation(dt)}"
        }
        "| $ctors |"
    }
    is ParsedFunctionType ->
        "${renderParsedAnnotation(a.paramType)} -> ${renderParsedAnnotation(a.returnType)}"
    is ParsedSeqType -> "[${renderParsedAnnotation(a.elementType)}]"
    else -> a::class.simpleName?.removePrefix("Parsed")?.removeSuffix("Type") ?: "?"
}

/**
 * Strip open-row holes (`rowVar`) from records/variants recursively, yielding the
 * closed shape written by the programmer. Used both by codec (which serializes the
 * closed shape) and by [validateAbilityConstraints] (which must test a structural
 * ability against the closed shape rather than defer on the open row — HOLE C).
 */
internal fun closeOpenRecords(type: MezzeType): MezzeType {
    return when (type) {
        is MezzeType.RecordType -> {
            val needsClosing = type.rowVar != null || type.fields.values.any { needsRowClosing(it) }
            if (!needsClosing) {
                return type
            }
            val closedFields = type.fields.mapValues { (_, fieldType) ->
                closeOpenRecords(fieldType)
            }
            MezzeType.RecordType(
                fields = closedFields,
                rowVar = null,
                identity = type.identity,
                // Carried: these are how a generic alias was instantiated and
                // are what makes the type print `Box Int` rather than `Box`.
                // A positional rebuild that omits them silently un-prints it.
                typeArgs = type.typeArgs.map { closeOpenRecords(it) },
            )
        }
        is MezzeType.TypeApplication -> {
            if (type.args.none { needsRowClosing(it) }) {
                return type
            }
            val closedArgs = type.args.map { closeOpenRecords(it) }
            WellKnownTypeApp.of(type.constructor, closedArgs, (type.identity as? TypeIdentity.Declared)?.hash)
        }
        is MezzeType.VariantType -> {
            val needsClosing = type.rowVar != null || type.constructors.values.any { it != null && needsRowClosing(it) }
            if (!needsClosing) {
                return type
            }
            val closedConstructors = type.constructors.mapValues { (_, payload) ->
                payload?.let { closeOpenRecords(it) }
            }
            MezzeType.VariantType(closedConstructors, rowVar = null, identity = type.identity)
        }
        is MezzeType.FunctionType -> {
            if (!needsRowClosing(type.paramType) && !needsRowClosing(type.returnType)) return type
            MezzeType.FunctionType(
                paramType = closeOpenRecords(type.paramType),
                returnType = closeOpenRecords(type.returnType),
                effects = type.effects,
                abilityConstraints = type.abilityConstraints
            )
        }
        is MezzeType.VarType -> type
        is MezzeType.EffectRow -> type
        is MezzeType.IntType,
        is MezzeType.FloatType,
        is MezzeType.StringType,
        is MezzeType.FracType,
        is MezzeType.CharType,
        is MezzeType.BytesType,
        is MezzeType.NewtypeType -> type
    }
}

private fun needsRowClosing(type: MezzeType): Boolean {
    return when (type) {
        is MezzeType.RecordType -> type.rowVar != null
        is MezzeType.VariantType -> type.rowVar != null
        else -> false
    } || type.anyChild { needsRowClosing(it) }
}

/** Whether [type] holds nothing left to infer: no variable, no open row. */
internal fun isConcreteType(type: MezzeType): Boolean = isConcreteType(type, com.mezze.language.ast.SharedWalk())

/** A part met again was concrete the first time (a part that is not ends the walk). */
private fun isConcreteType(type: MezzeType, walk: com.mezze.language.ast.SharedWalk<Unit>): Boolean {
    if (type !is MezzeType.VarType && type !is MezzeType.EffectRow && !walk.first(type)) return true
    return when (type) {
        is MezzeType.VarType, is MezzeType.EffectRow -> false
        is MezzeType.RecordType -> type.rowVar == null && !type.anyChild { !isConcreteType(it, walk) }
        is MezzeType.VariantType -> type.rowVar == null && !type.anyChild { !isConcreteType(it, walk) }
        else -> !type.anyChild { !isConcreteType(it, walk) }
    }
}
