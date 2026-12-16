package com.mezze.language.typechecker.module

import com.mezze.language.parsedast.IdentityGroup
import com.mezze.language.parsedast.IdentityScope
import com.mezze.language.parsedast.Loc
import com.mezze.language.parsedast.ParsedAbilityDecl
import com.mezze.language.parsedast.ParsedDecl
import com.mezze.language.parsedast.ParsedEffectDecl
import com.mezze.language.parsedast.ParsedImplAbilityDecl
import com.mezze.language.parsedast.ParsedLetDecl
import com.mezze.language.parsedast.ParsedModule
import com.mezze.language.parsedast.ParsedNamedType
import com.mezze.language.parsedast.ParsedNewtypeDef
import com.mezze.language.parsedast.ParsedPerformerDecl
import com.mezze.language.parsedast.ParsedPubUseDecl
import com.mezze.language.parsedast.ParsedQualifiedType
import com.mezze.language.parsedast.ParsedTopLevelExpr
import com.mezze.language.parsedast.ParsedTypeAnnotation
import com.mezze.language.parsedast.ParsedTypeApp
import com.mezze.language.parsedast.ParsedTypeDecl
import com.mezze.language.parsedast.ParsedUseDecl
import com.mezze.language.parsedast.ParsedVariantDef
import com.mezze.language.parsedast.Referent
import com.mezze.language.parsedast.RefKind
import com.mezze.language.parsedast.extractBindings
import com.mezze.language.typechecker.TypeChecker
import com.mezze.language.typedast.Hash

/**
 * Which of a module's declarations failed to check, read off its own errors: each error is its enclosing
 * top-level declaration's — a `let`, a type, an ability, an effect, an impl, a performer or an expression —
 * and a declaration that uses one that failed (directly or through others) is as good as failed: what it
 * was checked against is not known.
 *
 * What "uses" means is what a declaration's identity is computed from ([IdentityGroup.references]): the
 * values, types, constructors, abilities, effects and performers it names, and the abilities and effects
 * whose operations it calls. A `let` whose signature or body mentions a failed type, an impl for it or of a
 * failed ability, a performer of a failed effect: each fails with it. An impl that failed is not followed
 * that way — a method call names no impl — and what needed it is found by checking the module again
 * without it ([and]).
 *
 * An error that names no place in the module's file, or one in a `use`, and the module failed as a whole
 * ([of] is null).
 */
class FailedDeclarations private constructor(
    /** By name, every name a failed declaration declares: where its (first) error is, and the failed name it uses when it is not its own. */
    val names: Map<String, Unparsed>,
    /** Where each failed declaration is: what the module is checked again without (as read, or with its names resolved). */
    val at: Set<Loc>,
    /** The impls that failed (or use a declaration that did): what an importer that needs one is told instead of "does not implement". */
    val impls: List<FailedImpl>,
    /** Why each failed declaration failed, by where it is. */
    private val why: Map<Loc, Unparsed>,
    /**
     * Errors found only when the module was checked again without what failed ([and]), of declarations that use
     * none of that: their own, which the first check did not get to (it stopped at an earlier phase). Reported
     * with the module's, or an importer would be sent to a fault no one says.
     */
    val foundAgain: List<TypeChecker.TypeCheckError> = emptyList(),
) {
    /** [module] without the declarations that failed. */
    fun without(module: ParsedModule): ParsedModule = module.copy(decls = module.decls.filter { it.loc !in at })

    /**
     * These, and the declarations that failed when [module] was checked again without these ([errors], that
     * check's): each because of one of these — named in [errors]' metadata, or one these failed that it uses —
     * or, using none of these, by its own fault ([foundAgain]). Null when an error has no place in a declaration.
     */
    fun and(module: ParsedModule, errors: List<TypeChecker.TypeCheckError>, imported: Map<String, Unparsed>): FailedDeclarations? =
        of(module, errors, imported, prior = this)

    companion object {
        /** Of an error, metadata key: the [Unparsed] it is the use of (`lib::two`, which a module imported whole does not have). */
        const val UNAVAILABLE = "unavailable"

        /** Of an error, metadata key: the [MissingImpl] it says no impl fits — which a failed impl may be why of. */
        const val MISSING_IMPL = "missingImpl"

        /**
         * [module]'s declarations that failed, by its own [errors], and [imported]: the names it imports that the
         * module it imports them from does not have (by the name they are imported as), each with why.
         */
        fun of(
            module: ParsedModule,
            errors: List<TypeChecker.TypeCheckError>,
            imported: Map<String, Unparsed> = emptyMap(),
        ): FailedDeclarations? = of(module, errors, imported, prior = null)

        private fun of(
            module: ParsedModule,
            errors: List<TypeChecker.TypeCheckError>,
            imported: Map<String, Unparsed>,
            prior: FailedDeclarations?,
        ): FailedDeclarations? {
            val decls = module.decls
            // Why each declaration failed, by index; null while it has not.
            val failed = arrayOfNulls<Unparsed>(decls.size)
            prior?.let { p -> decls.forEachIndexed { i, d -> p.why[d.loc]?.let { failed[i] = it } } }
            val priorImpls = prior?.impls.orEmpty()
            val foundAgain = ArrayList(prior?.foundAgain.orEmpty())

            // What each declaration uses of the others, and of what it imports.
            val asked = List(decls.size) { HashSet<String>() }
            val refs = IdentityGroup(listOf(module)).references(module.path) { n ->
                object : IdentityScope {
                    override fun resolve(kind: RefKind, qualifier: List<String>?, name: String): Referent? {
                        if (qualifier == null && name in imported) asked[n] += name
                        return null
                    }
                    override fun providers(name: String): Set<Referent> = emptySet()
                }
            }

            fun nameOf(i: Int): String = when (val d = decls[i]) {
                is ParsedLetDecl -> bindings(d).firstOrNull() ?: "let"
                is ParsedTypeDecl -> d.name
                is ParsedAbilityDecl -> d.name
                is ParsedEffectDecl -> d.name
                is ParsedPerformerDecl -> d.performerName
                is ParsedImplAbilityDecl -> implLabel(d)
                else -> "line ${d.loc.startLine}"
            }
            // Named after the declaration at the root, with its error.
            fun rootOf(i: Int): Unparsed = failed[i]!!.let { it.copy(dependsOn = it.dependsOn ?: nameOf(i)) }

            for (e in errors) {
                val loc = e.loc ?: return null
                val i = decls.indexOfFirst { within(loc, it.loc) }.takeIf { it >= 0 } ?: return null
                val d = decls[i]
                if (d is ParsedUseDecl || d is ParsedPubUseDecl) return null
                if (failed[i] != null) continue
                // The use of a name another module does not have: why that name is missing is why this is.
                (e.metadata[UNAVAILABLE] as? Unparsed)?.let { failed[i] = it; continue }
                // No impl fits where a failed one would have: that impl is why.
                (e.metadata[MISSING_IMPL] as? MissingImpl)?.let { m ->
                    priorImpls.firstOrNull { it.answers(m) }?.let { f -> failed[i] = f.why.copy(dependsOn = f.why.dependsOn ?: f.label); continue }
                }
                if (prior == null) { failed[i] = Unparsed(loc, typeError = true); continue }
                // Checked again without what failed, it fails: by what it uses of that, or by a fault of its own.
                val by = (refs.named[i].stream().toArray() + refs.members[i].stream().toArray()).firstOrNull { failed[it] != null && it != i }
                if (by != null) { failed[i] = rootOf(by); continue }
                failed[i] = Unparsed(loc, typeError = true)
                foundAgain += e
            }

            // What uses a failed declaration fails with it.
            var changed = true
            while (changed) {
                changed = false
                for (j in decls.indices) {
                    if (failed[j] != null || decls[j] is ParsedUseDecl || decls[j] is ParsedPubUseDecl) continue
                    val by = refs.named[j].stream().filter { failed[it] != null }.findFirst()
                        .orElse(refs.members[j].stream().filter { failed[it] != null && decls[it].let { d -> d is ParsedAbilityDecl || d is ParsedEffectDecl } }.findFirst().orElse(-1))
                    val root = if (by >= 0) rootOf(by) else asked[j].firstOrNull { it in imported }?.let { imported[it] } ?: continue
                    failed[j] = root
                    changed = true
                }
            }

            if (failed.all { it == null }) return null
            val names = LinkedHashMap<String, Unparsed>()
            val impls = ArrayList<FailedImpl>()
            val why = HashMap<Loc, Unparsed>()
            for (i in decls.indices) {
                val w = failed[i] ?: continue
                why[decls[i].loc] = w
                when (val d = decls[i]) {
                    // As first found: read off the module with its names resolved, its target is the declaration it means.
                    is ParsedImplAbilityDecl -> impls += priorImpls.firstOrNull { it.at == d.loc } ?: FailedImpl.of(d, w)
                    else -> for (n in declaredNames(d)) names.putIfAbsent(n, w)
                }
            }
            return FailedDeclarations(names, why.keys, impls, why, foundAgain)
        }

        private fun bindings(d: ParsedLetDecl): List<String> =
            if (d.isSimpleBinding) listOf(d.variableName) else d.pattern.extractBindings()

        /** The names [d] declares, as an importer names them. */
        private fun declaredNames(d: ParsedDecl): List<String> = when (d) {
            is ParsedLetDecl -> bindings(d)
            is ParsedTypeDecl -> listOf(d.name) + when (val def = d.definition) {
                is ParsedVariantDef -> def.constructors.map { it.name }
                is ParsedNewtypeDef -> listOf(def.constructor)
                else -> emptyList()
            }
            is ParsedAbilityDecl -> listOf(d.name) + d.operations.map { it.name }
            is ParsedEffectDecl -> listOf(d.name)
            is ParsedPerformerDecl -> listOf(d.performerName)
            else -> emptyList()
        }

        /** Whether [at] is inside [decl], in the same file. */
        private fun within(at: Loc, decl: Loc): Boolean {
            if (at.file != decl.file) return false
            val starts = at.startLine > decl.startLine || (at.startLine == decl.startLine && at.startCol >= decl.startCol)
            val ends = at.startLine < decl.endLine || (at.startLine == decl.endLine && at.startCol <= decl.endCol)
            return starts && ends
        }

        /** `impl Measure for Box`, `impl Box`: an impl as written. */
        internal fun implLabel(d: ParsedImplAbilityDecl): String {
            val targets = d.targetTypes.joinToString(" ") { com.mezze.language.typechecker.printing.renderParsedAnnotation(it) }
            return if (d.isInherent) "impl $targets" else "impl ${d.abilityRef!!.qualifier?.let { "${it.segments.joinToString("::")}::" }.orEmpty()}${d.abilityName} for $targets"
        }
    }
}

/**
 * An impl that failed to check, or uses a declaration that did ([why]): the ability it implements and the
 * type it implements it for, as [MissingImpl]s are matched against it.
 */
data class FailedImpl(
    /** Where it is. */
    val at: Loc,
    val label: String,
    val ability: String?,
    val receiver: String?,
    val receiverHash: Hash?,
    val why: Unparsed,
    /** The operations it declares: of an inherent impl, the methods it would add. */
    val methods: Set<String> = emptySet(),
) {
    /** Whether this impl would have been the one [m] asks for. */
    fun answers(m: MissingImpl): Boolean {
        if (ability != m.ability) return false
        if (ability == null && (m.method == null || m.method !in methods)) return false
        if (receiverHash != null && m.receiverHash != null) return receiverHash == m.receiverHash
        return receiver != null && receiver == m.receiver
    }

    companion object {
        fun of(d: ParsedImplAbilityDecl, why: Unparsed): FailedImpl {
            val target = d.targetTypes.lastOrNull()
            return FailedImpl(
                at = d.loc,
                label = FailedDeclarations.implLabel(d),
                ability = d.abilityName,
                receiver = target?.let(::head),
                receiverHash = d.targetTypeHashes?.lastOrNull(),
                why = why,
                methods = d.operations.mapTo(HashSet()) { it.name },
            )
        }

        private fun head(t: ParsedTypeAnnotation): String? = when (t) {
            is ParsedNamedType -> t.name
            is ParsedTypeApp -> t.constructor
            is ParsedQualifiedType -> t.typeName
            else -> null
        }
    }
}

/**
 * What an error that says no impl fits asked for: the [ability] (null for a method no inherent impl has, [method]),
 * and the head of the type it asked it of.
 */
data class MissingImpl(val ability: String?, val receiver: String?, val receiverHash: Hash?, val method: String? = null) {
    companion object {
        /** [ability] (or, null, the inherent [method]) asked of [receiver]. */
        fun of(ability: String?, receiver: com.mezze.language.ast.MezzeType?, method: String? = null): MissingImpl {
            val identity = when (receiver) {
                is com.mezze.language.ast.MezzeType.RecordType -> receiver.identity
                is com.mezze.language.ast.MezzeType.VariantType -> receiver.identity
                is com.mezze.language.ast.MezzeType.NewtypeType -> receiver.identity
                is com.mezze.language.ast.MezzeType.TypeApplication -> receiver.identity
                else -> null
            }
            val head = when (identity) {
                is com.mezze.language.ast.TypeIdentity.Declared -> identity.displayName
                is com.mezze.language.ast.TypeIdentity.Builtin -> identity.name
                else -> (receiver as? com.mezze.language.ast.MezzeType.NewtypeType)?.name ?: (receiver as? com.mezze.language.ast.MezzeType.TypeApplication)?.constructor
            }
            return MissingImpl(ability, head, (identity as? com.mezze.language.ast.TypeIdentity.Declared)?.hash, method)
        }
    }
}
