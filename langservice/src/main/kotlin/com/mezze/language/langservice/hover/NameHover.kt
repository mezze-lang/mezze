package com.mezze.language.langservice.hover

import com.mezze.language.ast.BuiltinTypeDocs
import com.mezze.language.ast.ModulePath
import com.mezze.language.ast.TypeDeclText
import com.mezze.language.parsedast.*
import com.mezze.language.typechecker.TypeCheckResult
import com.mezze.language.typedast.TypedLetDecl
import com.mezze.language.typedast.TypedModule
import com.mezze.language.typedast.TypedTypeDecl
import com.mezze.language.typedast.TypedVariantDef

/**
 * Hover for the names that are not values: a type written in an annotation (`Int`, `Option`, `Shape`, `'a`), a
 * module (`l` of `use std::effects::log as l`, `seq` in `seq::map`, a segment of a `use` path) and a name reached
 * through a module (`l::Log`, `l::LogLevel`, `l::Info`).
 *
 * None of these has a typed expression under it, so the typed lookup finds the declaration or expression around them,
 * and hover — which shows the token, never what encloses it — had nothing to show.
 */
internal object NameHover {

    private fun code(s: String) = "```mezze\n$s\n```"

    /** The token at [char0] on [text]: its start and end (exclusive). */
    private fun span(text: String, char0: Int): Pair<Int, Int> {
        var s = char0.coerceIn(0, text.length)
        while (s > 0 && HoverInfo.isIdentifierChar(text[s - 1])) s--
        var e = char0.coerceIn(0, text.length)
        while (e < text.length && HoverInfo.isIdentifierChar(text[e])) e++
        return s to e
    }

    /** The `a::b::` written right before [start] on [text], as its segments (`[a, b]`), or empty. */
    private fun qualifierBefore(text: String, start: Int): List<String> {
        val out = ArrayList<String>()
        var at = start
        while (at >= 2 && text[at - 1] == ':' && text[at - 2] == ':') {
            var s = at - 2
            while (s > 0 && (text[s - 1].isLetterOrDigit() || text[s - 1] == '_')) s--
            if (s == at - 2) break
            out.add(0, text.substring(s, at - 2))
            at = s
        }
        return out
    }

    // ── modules ─────────────────────────────────────────────────────────────

    /** Every module this check knows of: the standard library's and those it loaded. */
    // The project's own modules are known too: those the checker parsed for this module's imports. Only the
    // standard library's were, so hovering `t` of `use util::text as t`, or `model` of `use model::{ … }`, showed nothing.
    private fun knownModules(result: TypeCheckResult?): Set<String> =
        runCatching { com.mezze.language.typechecker.module.ModuleCatalog.stdlibModules }.getOrDefault(emptySet()) +
            result?.loadedModules?.keys?.map { it.fullPath }.orEmpty() +
            parsedModules().keys

    private fun parsedModules(): Map<String, ParsedModule> =
        runCatching { com.mezze.language.typechecker.ModuleResolver.getAllParsedModules() }.getOrDefault(emptyMap())

    /** The module [segments] names here: an alias or a module's last segment that a `use` brought, else the path as written. */
    fun moduleOf(pm: ParsedModule?, segments: List<String>): String {
        if (segments.isEmpty()) return ""
        val head = segments.first()
        for (d in pm?.decls.orEmpty()) {
            val (path, alias) = when (d) {
                is ParsedUseDecl -> d.path to d.alias
                is ParsedPubUseDecl -> d.path to d.alias
                else -> continue
            }
            val m = (path as? ParsedUsePath.Module)?.path?.segments ?: continue
            if ((alias ?: m.last()) == head) return (m + segments.drop(1)).joinToString("::")
        }
        return segments.joinToString("::")
    }

    /** The alias [name] gives a module in a `use … as name`, with the module, or null. */
    private fun aliasOf(pm: ParsedModule?, name: String): String? {
        for (d in pm?.decls.orEmpty()) {
            val (path, alias) = when (d) {
                is ParsedUseDecl -> d.path to d.alias
                is ParsedPubUseDecl -> d.path to d.alias
                else -> continue
            }
            if (alias == name) (path as? ParsedUsePath.Module)?.let { return it.path.toString() }
        }
        return null
    }

    /** The names a module declares `pub`, in order of name. */
    private fun publicNames(pm: ParsedModule): List<String> = pm.decls.mapNotNull { d ->
        if (d.visibility != com.mezze.language.parsedast.Visibility.PUBLIC) return@mapNotNull null
        when (d) {
            is com.mezze.language.parsedast.ParsedLetDecl -> (d.pattern as? com.mezze.language.parsedast.ParsedVariablePattern)?.name
            is com.mezze.language.parsedast.ParsedTypeDecl -> d.name
            is ParsedEffectDecl -> d.name
            is ParsedAbilityDecl -> d.name
            else -> null
        }
    }.sorted()

    /** A module or a folder of modules, as hover shows it, with [alias] when the reader wrote one. */
    private fun moduleText(path: String, result: TypeCheckResult?, alias: String?): String? {
        val known = knownModules(result)
        val aliasLine = alias?.takeIf { it != path.substringAfterLast("::") }?.let { "\n\n`$it` — alias of `$path`" }.orEmpty()
        if (path in known) {
            val exports = result?.loadedModules?.get(ModulePath.parse(path))?.exports?.keys?.sorted()
                ?: runCatching { com.mezze.language.typechecker.module.ModuleCatalog.stdlibExports[path]?.map { it.name }?.sorted() }.getOrNull()
                ?: parsedModules()[path]?.let { pm -> publicNames(pm) }
                ?: emptyList()
            val listed = if (exports.isEmpty()) "" else "\n\nexports " + exports.take(12).joinToString(", ") { "`$it`" } +
                (if (exports.size > 12) ", … (${exports.size} in all)" else "")
            return code("module $path") + aliasLine + listed
        }
        val prefix = "$path::"
        val inside = known.filter { it.startsWith(prefix) }.map { it.removePrefix(prefix).substringBefore("::") }.distinct().sorted()
        if (inside.isEmpty()) return null
        return code("folder $path") + aliasLine + "\n\nmodules " + inside.take(12).joinToString(", ") { "`$it`" } +
            (if (inside.size > 12) ", … (${inside.size} in all)" else "")
    }

    /**
     * A module named under the cursor: a segment of a `use` path, the alias a `use … as` gives, or a qualifier written
     * before `::` (`l` in `l::println`, `seq` in `std::collections::seq::map`).
     */
    fun module(ctx: HoverInfo.Context, line0: Int, char0: Int): String? {
        val text = ctx.content.lines().getOrNull(line0) ?: return null
        val (s, e) = span(text, char0)
        if (s >= e) return null
        val word = text.substring(s, e)
        val pm = ctx.parsedModule
        val result = ctx.typeCheckResult ?: ctx.lastSuccessful
        val line = line0 + 1
        val col = char0 + 1
        // A `use` line: a segment of its path is the module or folder that far along it; its alias is the module.
        for (d in pm?.decls.orEmpty()) {
            val (path, alias) = when (d) {
                is ParsedUseDecl -> d.path to d.alias
                is ParsedPubUseDecl -> d.path to d.alias
                else -> continue
            }
            if (line < d.loc.startLine || line > d.loc.endLine) continue
            val segments = when (path) {
                is ParsedUsePath.Module -> path.path.segments
                is ParsedUsePath.Selective -> path.modulePath.segments
            }
            val i = path.segmentLocs.indexOfFirst { it.startLine == line && col >= it.startCol && col <= it.endCol }
            if (i >= 0 && i < segments.size) return moduleText(segments.take(i + 1).joinToString("::"), result, null)
            if (alias != null && word == alias && path is ParsedUsePath.Module) return moduleText(path.path.toString(), result, alias)
        }
        // A qualifier: the name is followed by `::`.
        if (!text.startsWith("::", e)) return null
        val written = qualifierBefore(text, s) + word
        val path = moduleOf(pm, written)
        return moduleText(path, result, if (written.size == 1) aliasOf(pm, word)?.let { word } else null)
    }

    // ── a name reached through a module ─────────────────────────────────────

    /** `q::Name` under the cursor on `Name`: the declaration [Name] is in the module `q` names. */
    fun qualifiedMember(ctx: HoverInfo.Context, line0: Int, char0: Int): String? {
        val text = ctx.content.lines().getOrNull(line0) ?: return null
        val (s, e) = span(text, char0)
        if (s >= e) return null
        val word = text.substring(s, e)
        val qualifier = qualifierBefore(text, s)
        if (qualifier.isEmpty()) return null
        val result = ctx.typeCheckResult ?: ctx.lastSuccessful
        val path = moduleOf(ctx.parsedModule, qualifier)
        val from = "\n\n*from* `$path`"
        val parsed = runCatching { com.mezze.language.typechecker.ModuleResolver.getAllParsedModules()[path] }.getOrNull()
        parsed?.decls?.firstNotNullOfOrNull { d ->
            when {
                d is ParsedEffectDecl && d.name == word -> HoverInfo.effectHover(d, path)
                d is ParsedAbilityDecl && d.name == word -> HoverInfo.abilityHover(d, path)
                else -> null
            }
        }?.let { return it }
        val typed = result?.loadedModules?.get(ModulePath.parse(path))
        typed?.let { m -> declaredType(m, word)?.let { return code(TypeDeclText.of(it)) + from } }
        typed?.let { m -> constructorOf(m, word)?.let { return it + from } }
        typed?.decls?.filterIsInstance<TypedLetDecl>()?.firstOrNull { it.name == word }?.let {
            return code("$word : ${com.mezze.language.ast.prettyPrintTypeWithAliases(it.scheme.type, ctx.typeAliases)}") + from
        }
        // Not found in the module by its tree (a module of the standard library read from its snapshot): by name.
        if (word.firstOrNull()?.isUpperCase() == true) {
            HoverInfo.effectDeclByName(ctx, result, word)?.let { return HoverInfo.effectHover(it, path) }
            HoverInfo.abilityDeclByName(ctx, result, word)?.let { return HoverInfo.abilityHover(it, path) }
        }
        return null
    }

    private fun declaredType(m: TypedModule, name: String): TypedTypeDecl? =
        m.decls.filterIsInstance<TypedTypeDecl>().firstOrNull { it.name == name }

    /** `Info : LogLevel`, for a constructor [m] declares. */
    private fun constructorOf(m: TypedModule, name: String): String? {
        for (td in m.decls.filterIsInstance<TypedTypeDecl>()) {
            val def = td.definition as? TypedVariantDef ?: continue
            if (!def.constructors.containsKey(name)) continue
            val payload = def.constructors[name]?.let { " " + com.mezze.language.ast.prettyPrintType(it) }.orEmpty()
            val owner = (listOf(td.name) + td.typeParams.map { "'" + it.name.trimStart('\'') }).joinToString(" ")
            return code("$name$payload : $owner")
        }
        return null
    }

    // ── types ───────────────────────────────────────────────────────────────

    /** A built-in type's name: its shape, what it is, and where its functions are. */
    fun builtinType(word: String): String? {
        val doc = BuiltinTypeDocs.of(word) ?: return null
        val module = doc.module?.let { " Its functions are in `$it`." }.orEmpty()
        val where = if (com.mezze.language.ast.BuiltinTypes.isReservedTypeName(word)) "Built into the language and always in scope."
            else "The standard library's, always in scope."
        return code(doc.shape) + "\n\n${doc.what}\n\n$where$module"
    }

    /** A type another module declares, named here (imported by name, or the standard library's): its one-line declaration. */
    fun importedType(ctx: HoverInfo.Context, word: String): String? {
        if (word.firstOrNull()?.isUpperCase() != true) return null
        val result = ctx.typeCheckResult ?: ctx.lastSuccessful ?: return null
        val imported = result.resolvedImports.firstOrNull { it.localName == word && it.kind == com.mezze.language.typechecker.ImportKind.TYPE }
        val modules = result.loadedModules
        imported ?: return null
        val typed = modules[ModulePath.parse(imported.modulePath)]?.let { m -> declaredType(m, imported.originalName) }
        if (typed != null) {
            val shown = if (typed.name == word) TypeDeclText.of(typed) else "$word = ${TypeDeclText.of(typed)}"
            return code(shown) + "\n\n*from* `${imported.modulePath}`"
        }
        // A type of one of the project's own modules: as that module declares it (the checker's loaded modules are
        // the standard library's, so this read `type User : User` — the name, twice).
        // The import of a project module carries no module path: the `use` naming the type says which module it is.
        val path = imported.modulePath.ifEmpty {
            ctx.parsedModule?.decls?.firstNotNullOfOrNull { d ->
                val p = (d as? ParsedUseDecl)?.path as? ParsedUsePath.Selective ?: return@firstNotNullOfOrNull null
                if (p.items.any { (it.alias ?: it.name) == word }) p.modulePath.toString() else null
            } ?: return null
        }
        val decl = (ctx.parsedModuleOf?.invoke(path) ?: parsedModules()[path])?.decls?.filterIsInstance<ParsedTypeDecl>()
            ?.firstOrNull { it.name == imported.originalName } ?: return null
        val header = HoverInfo.typeDeclHeader(decl.name, decl.typeParams, decl.definition)
        val shown = if (decl.name == word) header else "$word = $header"
        return code(shown) + "\n\n*from* `$path`"
    }

    /** A record field named in an annotation (`n` in `{ n: Int } -> …`): the field and its type. */
    fun annotationField(pm: ParsedModule?, word: String, line: Int, col: Int): String? {
        var found: ParsedRecordTypeEntry? = null
        fun on(l: Loc) = l.startLine == line && col >= l.startCol && col < l.startCol + word.length
        fun walk(t: ParsedTypeAnnotation?) {
            if (t == null || found != null) return
            when (t) {
                is ParsedRecordType -> t.entries.forEach { en -> if (en.name == word && on(en.loc)) found = en else walk(en.type) }
                is ParsedFunctionType -> { walk(t.paramType); walk(t.returnType) }
                is ParsedTypeApp -> t.args.forEach(::walk)
                is ParsedSeqType -> walk(t.elementType)
                is ParsedVariantType -> t.constructors.forEach { walk(it.dataType) }
                is ParsedQualifiedType -> t.args.forEach(::walk)
                is ParsedNamedType -> {}
            }
        }
        for (d in pm?.decls.orEmpty()) {
            if (line < d.loc.startLine || line > d.loc.endLine) continue
            when (d) {
                is ParsedLetDecl -> walk(d.typeAnnotation)
                is ParsedEffectDecl -> d.operations.forEach { walk(it.paramType); walk(it.returnType) }
                is ParsedAbilityDecl -> d.operations.forEach { walk(it.paramType); walk(it.returnType) }
                is ParsedTypeDecl -> when (val def = d.definition) {
                    is ParsedRecordDef -> def.fields.forEach { walk(it.type) }
                    is ParsedVariantDef -> def.constructors.forEach { walk(it.dataType) }
                    is ParsedNewtypeDef -> walk(def.wrappedType)
                    is ParsedTypeAliasDef -> walk(def.aliasedType)
                }
                else -> {}
            }
        }
        return found?.let { code("${it.name} : ${HoverInfo.formatTypeAnnotation(it.type)}") }
    }

    private val typeVar = Regex("^'[A-Za-z_][A-Za-z0-9_]*$")

    /**
     * A type variable (`'a`) where it is written: what it stands for there — a type declaration's parameter, a
     * signature's variable with what it must implement, an ability's receiver, a handler's or impl's binding.
     */
    fun typeVariable(pm: ParsedModule?, word: String, line: Int): String? {
        if (!typeVar.matches(word)) return null
        val bare = word.trimStart('\'')
        fun same(n: String) = n.trimStart('\'') == bare
        val decl = pm?.decls?.firstOrNull { line >= it.loc.startLine && line <= it.loc.endLine } ?: return code(word) + "\n\nA type variable: it stands for any type."
        val what: String = when (decl) {
            is ParsedTypeDecl -> if (decl.typeParams.any(::same))
                "A type parameter of `${decl.name}`: each use of `${decl.name}` gives the type it stands for."
            else "A type variable."
            is ParsedLetDecl -> {
                val name = if (decl.isSimpleBinding) decl.variableName else "this declaration"
                val needs = (decl.typeAnnotation as? ParsedFunctionType)?.abilityConstraints.orEmpty()
                    .filter { c -> c.typeArgs.any { (it as? ParsedNamedType)?.name?.let(::same) == true } }
                    .map { it.abilityName }
                val must = if (needs.isEmpty()) "" else " It must implement ${needs.joinToString(", ") { "`$it`" }}."
                "A type variable of `$name`: any type, the same one everywhere `$word` is written in its signature; each use of `$name` chooses it.$must"
            }
            is ParsedAbilityDecl -> when {
                decl.receiverTypeParam?.let(::same) == true -> "The type an `impl ${decl.name} for …` is for."
                decl.associatedTypes.any(::same) -> "An associated type of ability `${decl.name}`: each impl binds it (`having $word = …`)."
                else -> "A type parameter of ability `${decl.name}`."
            }
            is ParsedEffectDecl -> if (decl.associatedTypes.any(::same))
                "An associated type of effect `${decl.name}`: each handler binds it (`having $word = …`)."
            else "A type variable of effect `${decl.name}`."
            is ParsedPerformerDecl -> decl.associatedTypeBindings.entries.firstOrNull { same(it.key) }?.let {
                return code("$word = ${HoverInfo.formatTypeAnnotation(it.value)}") +
                    "\n\nAn associated type of effect `${decl.effect.localName}`, bound by this handler."
            } ?: "A type variable of this handler."
            is ParsedImplAbilityDecl -> decl.associatedTypeBindings.entries.firstOrNull { same(it.key) }?.let {
                return code("$word = ${HoverInfo.formatTypeAnnotation(it.value)}") +
                    "\n\nAn associated type of ability `${decl.abilityName}`, bound by this impl."
            } ?: if (decl.forallVars.any(::same)) "Any type: this impl is for every `$word`." else "A type variable of this impl."
            else -> "A type variable: it stands for any type."
        }
        return code(word) + "\n\n$what"
    }
}
