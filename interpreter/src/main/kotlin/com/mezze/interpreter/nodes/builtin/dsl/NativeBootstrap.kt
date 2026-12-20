package com.mezze.interpreter.nodes.builtin.dsl

import com.mezze.language.truffleir.NativeSignatures

/**
 * Loads the `*Ops.kt` declarations — each object's `NativeOp` vals register
 * themselves into [NativeHandlers], [TypedNativeHandlers] and [NativeSignatures]
 * when the object initialises.
 *
 * A file at a time, when one of its natives is first asked for
 * ([ensureLoadedFor]): every declaration is a lambda, a class the JVM spins
 * when its line runs, and loading all thirteen files at the language's class
 * init spun ~450 of them before a program's first output (about 50 ms). The
 * file a name is declared in comes from `META-INF/mezze/native-ops.txt`, which
 * NativeOpsIndexTest keeps equal to what each file declares. A name it does not
 * list is not a DSL op (most natives are not: they are NativeDispatch's), so a
 * lookup of it loads nothing.
 *
 * [ensureLoaded] still loads everything, for the whole-table queries
 * ([NativeSignatures.knownNames], `export`).
 */
object NativeBootstrap {
    /** The declaration files, by object name. Add a line per new *Ops.kt file. */
    internal val FILES = listOf(
        "FloatOps", "BoolOps", "IntOps", "NatOps", "CharOps", "StringOps", "MapOps",
        "SeqOps", "ListOps", "SetOps", "BytesOps", "DequeOps", "MutOps", "RandomOps",
        "DateTimeOps", "FracOps", "SortedMapOps", "ConcurrencyOps",
    )

    private fun touch(file: String) {
        when (file) {
            "RandomOps" -> RandomOps.MARKER
            "FloatOps" -> FloatOps.MARKER
            "BoolOps" -> BoolOps.MARKER
            "IntOps" -> IntOps.MARKER
            "NatOps" -> NatOps.MARKER
            "CharOps" -> CharOps.MARKER
            "StringOps" -> StringOps.MARKER
            "MapOps" -> MapOps.MARKER
            "SeqOps" -> SeqOps.MARKER
            "ListOps" -> ListOps.MARKER
            "SetOps" -> SetOps.MARKER
            "BytesOps" -> BytesOps.MARKER
            "DequeOps" -> DequeOps.MARKER
            "MutOps" -> MutOps.MARKER
            "DateTimeOps" -> DateTimeOps.MARKER
            "FracOps" -> FracOps.MARKER
            "SortedMapOps" -> SortedMapOps.MARKER
            "ConcurrencyOps" -> ConcurrencyOps.MARKER
            else -> throw IllegalArgumentException("no native declaration file $file")
        }
    }

    private val loaded = HashSet<String>()
    @Volatile private var allLoaded = false
    /** Which file is initialising on this thread — what [registered] attributes a name to. */
    private val loading = ThreadLocal<String?>()
    /** name → the file that declared it, as observed: what the index test compares the index with. */
    private val declaredBy = java.util.concurrent.ConcurrentHashMap<String, String>()

    const val INDEX = "META-INF/mezze/native-ops.txt"

    private val index: Map<String, String> by lazy {
        val m = HashMap<String, String>(1024)
        NativeBootstrap::class.java.classLoader.getResourceAsStream(INDEX)?.use { s ->
            for (line in s.readBytes().toString(Charsets.UTF_8).split('\n')) {
                val parts = line.trim().split(' ')
                if (parts.size < 2 || parts[0] !in FILES) continue
                for (i in 1 until parts.size) m[parts[i]] = parts[0]
            }
        }
        m
    }

    init {
        NativeSignatures.setBootstrap(Runnable { ensureLoaded() })
        NativeSignatures.setNameBootstrap { ensureLoadedFor(it) }
    }

    /** Installs the loader into [NativeSignatures] (the object's init); loads nothing. */
    fun install() {}

    /** Load every declaration file. */
    fun ensureLoaded() {
        if (allLoaded) return
        synchronized(this) {
            if (allLoaded) return
            for (f in FILES) load(f)
            allLoaded = true
        }
    }

    /** Load the file that declares [name], if a file does. */
    fun ensureLoadedFor(name: String) {
        if (allLoaded) return
        val file = index[name] ?: return
        synchronized(this) { load(file) }
    }

    private fun load(file: String) {
        if (!loaded.add(file)) return
        val outer = loading.get()
        loading.set(file)
        try { touch(file) } finally { loading.set(outer) }
    }

    /** Called as each declaration registers. */
    internal fun registered(name: String) {
        declaredBy[name] = loading.get() ?: "?"
    }

    /** How many declaration files are loaded: the start-up guard's counter. */
    fun loadedFileCount(): Int = synchronized(this) { loaded.size }

    /** name → declaring file, for every declaration registered so far. For the index test. */
    internal fun declarations(): Map<String, String> = HashMap(declaredBy)
}
