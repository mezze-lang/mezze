package com.mezze.language.typechecker.module

import com.mezze.language.ast.ModulePathConventions
import com.mezze.language.typechecker.Module
import com.mezze.language.typechecker.ModuleResolver
import com.mezze.language.typechecker.PhaseTiming
import com.mezze.language.typechecker.StampRecords
import com.mezze.language.typechecker.TypeChecker
import com.mezze.language.typechecker.World
import java.nio.file.Path
import java.security.MessageDigest

/**
 * A program checked again after an edit to modules it imports, by what the edit
 * changed rather than by what the program is.
 *
 * A check that passes leaves a [Project]: every project module the program
 * reaches, with what it imports, what a module importing it was stamped with,
 * and the interface it was checked to have. With the same modules in the same
 * files, a later check that finds some of their sources changed need only:
 *
 *  - stamp the changed modules, and — while what importers are stamped with
 *    keeps changing — the modules that import those, and so on up;
 *  - check each module so reached, as an import of the program would: read back
 *    where its [CheckTrace] holds, checked where it does not;
 *  - compare the interface each now has with the one it had.
 *
 * Where every one of them checks and has the interface it had, every other
 * module — and the program itself, whose source is unchanged — would check as
 * it did: what a module's check reads of its imports is their interfaces
 * ([CheckTrace]), and none changed. The program's result is then what it was.
 * Anything else — a module that fails, an interface that moved, an import
 * added or dropped — and [recheck] answers null: the program is checked as
 * always, in the same view of the sources, so nothing found here is found again.
 *
 * Nothing here decides what a module is or whether it checks: stamping and
 * checking are the resolver's and the module checker's, asked for fewer modules.
 * Every module so asked for brings what it needs — the records of the modules
 * it imports, transitively, and their checked interfaces — and no other
 * module's is read.
 */
object EditCheck {
    /**
     * One project module of a check that passed. [token], [iface] and [against]
     * are digests: of what a module importing it is stamped with, of the
     * interface it was checked to have, and of which modules it was stamped
     * against. [imports] are the project modules among those, and [absent] what
     * it names that is no module of the standard library and was not there.
     */
    class Node(
        val path: String, val file: String, val token: String, val iface: String, val against: String,
        val imports: List<String>, val absent: List<String>,
        /** Its deep interface shape: its own and, transitively, those of what it imports, as one digest ([ModuleTypeChecker]'s). */
        val deep: String,
    ) {
        internal fun with(token: String, iface: String = this.iface) = Node(path, file, token, iface, against, imports, absent, deep)
    }

    /**
     * The project modules a passing check reached, and the stdlib modules they were stamped against.
     * [entry] are the project modules the program itself names, where that is known: a module whose
     * interface an edit changes is read by the program's check only if it is one of them.
     */
    class Project(
        val stdlib: List<String>, val nodes: Map<String, Node>, val entry: List<String>? = null,
        /**
         * The modules [recheck] checked to answer (not kept by [encode]): their results in this run are
         * what checking them now gives — their diagnostics among it — and every other module's are as
         * the last check left them.
         */
        val rechecked: Set<String> = emptySet(),
    ) {
        /** As lines of text; [decode] reads them back. */
        fun encode(): String = buildString {
            append(FORMAT).append('\n')
            append(stdlib.joinToString(" ")).append('\n')
            append(entry?.let { "+" + it.joinToString(" ") } ?: "-").append('\n')
            for (n in nodes.values) {
                append(n.path).append('\t').append(n.file).append('\t').append(n.token).append('\t').append(n.iface).append('\t')
                    .append(n.against).append('\t').append(n.imports.joinToString(" ")).append('\t').append(n.absent.joinToString(" "))
                    .append('\t').append(n.deep).append('\n')
            }
        }

        companion object {
            private const val FORMAT = "edit-check 3"

            /** The project [text] holds, or null for text that is not one this build wrote. */
            fun decode(text: String): Project? {
                val lines = text.split('\n')
                if (lines.size < 3 || lines[0] != FORMAT) return null
                fun names(s: String) = if (s.isEmpty()) emptyList() else s.split(' ')
                val entry = when {
                    lines[2] == "-" -> null
                    lines[2].startsWith("+") -> names(lines[2].substring(1))
                    else -> return null
                }
                val nodes = LinkedHashMap<String, Node>()
                for (i in 3 until lines.size) {
                    val line = lines[i]
                    if (line.isEmpty()) continue
                    val f = line.split('\t')
                    if (f.size != 8) return null
                    nodes[f[0]] = Node(f[0], f[1], f[2], f[3], f[4], names(f[5]), names(f[6]), f[7])
                }
                if (nodes.values.any { n -> n.imports.any { it !in nodes } }) return null
                return Project(if (lines[1].isEmpty()) emptyList() else lines[1].split(' '), nodes, entry)
            }
        }
    }

    /**
     * What the check that just passed in [world] reached, for a later [recheck]:
     * [fileName] names each module's file as the caller will name it then, or
     * null for a file it cannot. Null where the project has what [recheck] does
     * not follow: a module stamped with others, one a macro or a frontend
     * produced, a dependency package's, or one with no checked interface.
     */
    fun capture(world: World = World.DEFAULT, entry: com.mezze.language.parsedast.ParsedModule? = null, fileName: (String) -> String?): Project? {
        val modules = ModuleResolver.snapshotUnread(world).filterKeys { !ModulePathConventions.isStdlib(it) }
        if (modules.isEmpty()) return null
        val stdlib = sortedSetOf<String>()
        class Stamped(val path: String, val file: String, val token: String, val against: String, val imports: List<String>, val absent: List<String>)
        val stamped = ArrayList<Stamped>()
        for ((path, m) in modules) {
            if (!eligible(m)) return null
            val file = fileName(m.filePath)?.takeIf { '\t' !in it && '\n' !in it } ?: return null
            val token = ModuleResolver.stampToken(m) ?: return null
            val imports = ArrayList<String>()
            val absent = ArrayList<String>()
            for ((dep, was) in m.stampedAgainst) {
                // A name that holds a space or a tab is no module's: nothing of this project is kept.
                if (dep.any { it == ' ' || it == '\t' || it == '\n' }) return null
                if (ModulePathConventions.isStdlib(dep)) { if (was != null) stdlib.add(dep) }
                else if (was == null) absent.add(dep)
                else if (dep in modules) imports.add(dep)
                else return null
            }
            stamped += Stamped(path, file, digest(token), againstDigest(m), imports, absent)
        }
        // Each interface is worked out for keeping the module, beside this thread: asked for many at a time.
        val ifaces = stamped.parallelStream().map { ModuleTypeChecker.interfaceOf(world, it.path)?.let(::ifaceDigest) }.toList()
        val deeps = stamped.parallelStream().map { ModuleTypeChecker.deepShapeOf(world, it.path) }.toList()
        val nodes = LinkedHashMap<String, Node>()
        stamped.forEachIndexed { i, s -> nodes[s.path] = Node(s.path, s.file, s.token, ifaces[i] ?: return null, s.against, s.imports, s.absent, deeps[i] ?: return null) }
        val named = entry?.let { e -> ModuleIdentity.dependencies(e).map { it.joinToString("::") }.filter { it in nodes }.distinct().sorted() }
        return Project(stdlib.toList(), nodes, named)
    }

    /**
     * Check [project] again now that the sources of [changed] — modules of it —
     * are other than they were, every other file and the program's own being as
     * it was. The project as it now is, when the program's result stands: every
     * module the change reaches checks and has the interface it had. Null when
     * the program must be checked; the next check [checker]'s thread runs
     * continues this one ([TypeChecker.beginContinued]).
     */
    fun recheck(root: Path, project: Project, changed: Set<String>, checker: TypeChecker): Project? {
        val world = World.DEFAULT
        if (changed.isEmpty() || !project.nodes.keys.containsAll(changed)) return null
        if (ModuleResolver.cacheStore == null || ModuleResolver.cacheStoreIsNew) return null
        TypeChecker.beginContinued(world)
        StampRecords.readOneByOne(ModuleResolver.checkEpoch(world))
        ModuleResolver.closuresByRow(world, true)
        val now = try {
            TypeChecker.asPartOfCheck { PhaseTiming.phase("<edit>", "edit-check") { recheckNow(root, world, project, changed, checker) } }
        } catch (e: ModuleError) {
            null    // the program's check meets it again, and reports it
        } catch (e: com.mezze.language.typechecker.ModuleError) {
            null
        } catch (e: com.mezze.language.typechecker.TypeCheckError) {
            null
        } catch (e: com.mezze.language.parser.ParseException) {
            null
        } catch (e: Exception) {
            // Nothing the edit check expects: the program is checked whole, and the fault said.
            com.mezze.language.typechecker.InternalFailure.report("the edit check", e)
            null
        } catch (e: StackOverflowError) {
            null
        } finally {
            StampRecords.readTogether()
            ModuleResolver.closuresByRow(world, false)
        }
        if (now != null) TypeChecker.endContinued()
        // The program's check that continues this one plans what it checks from the modules it finds stamped or
        // restored: it verifies them itself. Trusted, a module this check never restored (its closure read from
        // its row) was checked by nothing there, and its warnings went unreported.
        else ModuleResolver.trustUnchanged(world, emptySet())
        return now
    }

    private fun recheckNow(root: Path, world: World, project: Project, changed: Set<String>, checker: TypeChecker): Project? {
        val loader = ModuleLoader.fromPath(root.toString(), world)
        val resolver = loader.getResolver()
        resolver.decodeAhead(project.stdlib)
        val importers = HashMap<String, MutableList<String>>()
        for (n in project.nodes.values) for (d in n.imports) importers.getOrPut(d) { ArrayList() } += n.path

        // A changed module that names a module it did not is another project's — one that may import
        // itself, which only the program's check reports: found from its source, before anything is stamped.
        for (path in changed.sorted()) {
            val node = project.nodes.getValue(path)
            val named = resolver.importsNow(path) ?: return null
            // A name stamping never asked about (`m::Item` of `use m::{ Item }`, which may have been a module) is
            // one only where it has a source; the project's set of files is what it was, so it had none then either.
            if (named.any { !ModulePathConventions.isStdlib(it) && it !in node.imports && it !in node.absent && resolver.hasSource(it) }) return null
        }

        // Every module the edit cannot reach — neither changed nor importing, transitively, one that did — is
        // as the last check left it, and so is everything it imports: restored from its record, not verified again.
        val upward = HashSet(changed)
        val climb = ArrayDeque(changed)
        while (climb.isNotEmpty()) for (i in importers[climb.removeFirst()].orEmpty()) if (upward.add(i)) climb.addLast(i)
        val trusted = project.nodes.keys - upward
        ModuleResolver.trustUnchanged(world, trusted, trusted.associateWith { project.nodes.getValue(it).deep })

        // What stamping and checking a module ask for is the record of every module it imports, transitively —
        // the walk for impls past its imports reads each one's, and its impls: read beside this thread, for each
        // module about to be stamped, before the first asks. (Only what restoring needs is decoded.)
        val ahead = HashSet<String>()
        fun recordsAhead(paths: Collection<String>) {
            val wanted = ArrayList<String>()
            val walk = ArrayDeque(paths)
            while (walk.isNotEmpty()) {
                val p = walk.removeFirst()
                if (!ahead.add(p)) continue
                wanted += p
                walk.addAll(project.nodes[p]?.imports.orEmpty())
            }
            resolver.recordsAhead(wanted)
        }
        recordsAhead(changed.flatMap { listOf(it) + importers[it].orEmpty() })

        // Stamped: each changed module, and upwards for as long as what importers are stamped with changes.
        val tokens = HashMap<String, String>()
        val reached = LinkedHashSet<String>()
        val queue = ArrayDeque(changed.sorted())
        val seen = HashSet(changed)
        PhaseTiming.phase("<edit>", "edit-stamp") {
            while (queue.isNotEmpty()) {
                val path = queue.removeFirst()
                val node = project.nodes.getValue(path)
                val m = resolver.resolveStamped(path)
                // Other imports, or another file: the project is not the one that was checked.
                if (!eligible(m) || againstDigest(m) != node.against) return null
                val token = digest(ModuleResolver.stampToken(m) ?: return null)
                if (token == node.token && path !in changed) continue
                tokens[path] = token
                reached += path
                if (token != node.token) {
                    val next = importers[path].orEmpty().filter(seen::add)
                    queue += next
                    recordsAhead(next.flatMap { listOf(it) + importers[it].orEmpty() })
                }
            }
        }
        // Checked: each module so reached. One whose exported values' types moved — and nothing else of its
        // interface — is read differently only by the modules that import it themselves (a trace takes the
        // types of the values a module names from what it imports, and the shapes of all it reaches): those
        // are checked in turn, each read back where its trace still holds, and so on up while types move.
        val ifaces = HashMap<String, String>()
        val checked = HashSet<String>()
        var wave: Set<String> = reached
        while (wave.isNotEmpty()) {
            checked += wave
            val these = wave
            val passed = PhaseTiming.phase("<edit>", "edit-modules") {
                ParallelModuleChecker.checkThese(these, world, loader) {
                    ModuleTypeChecker.withContextAndResolver(checker.parentContext, resolver, world)
                }
            }
            if (!passed) return null
            val next = LinkedHashSet<String>()
            for (path in these) {
                val node = project.nodes.getValue(path)
                val iface = ifaceDigest(ModuleTypeChecker.interfaceOf(world, path) ?: return null)
                if (iface == node.iface) continue
                // Its shape moved, or the program reads it (it is not followed): the program is checked.
                if (ModuleTypeChecker.deepShapeOf(world, path) != node.deep) return null
                val entry = project.entry ?: return null
                if (path in entry) return null
                ifaces[path] = iface
                for (i in importers[path].orEmpty()) if (i !in checked) next += i
            }
            wave = next
        }
        return Project(project.stdlib, project.nodes.mapValues { (path, n) ->
            if (path in tokens || path in ifaces) n.with(tokens[path] ?: n.token, ifaces[path] ?: n.iface) else n
        }, project.entry, checked)
    }

    /** A module [recheck] follows: stamped alone, from its source and what its imports answer, and nothing else. */
    private fun eligible(m: Module): Boolean =
        m.keyable && m.groupSources.isEmpty() && m.identity != null && "/.deps/" !in m.filePath.replace('\\', '/')

    private fun againstDigest(m: Module): String =
        digest(m.stampedAgainst.entries.map { (dep, was) -> dep + if (was == null) "=0" else "=1" }.sorted().joinToString("\n"))

    private fun ifaceDigest(iface: ModuleIface): String =
        digest(iface.shape + "\u0000" + iface.lets.entries.sortedBy { it.key }.joinToString("\n") { it.key + "=" + it.value })

    /** 128 bits of SHA-256, as hex: what a project keeps of each thing it compares. */
    private fun digest(text: String): String =
        java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.toByteArray()), 0, 16)
}
