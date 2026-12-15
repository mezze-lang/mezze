package com.mezze.interpreter.standalone

import com.mezze.language.store.StoreSerialization

/**
 * Build-time-only loader: native-image's `--initialize-at-build-time`
 * flag for this class causes its `init {}` block to run **in the build
 * JVM**, not at runtime. The deserialized object graph the init produces
 * is then snapshotted into the image heap by native-image. At runtime,
 * the executable just reads [EmbeddedApp]'s static fields as
 * already-initialized values — no resource decode, no IO.
 *
 * The CBOR resource (`META-INF/mezze/embedded-app.cbor`) only needs to
 * exist on the build classpath, not in the final binary; we don't pass
 * `-H:IncludeResources` for it, so it's discarded after build init.
 *
 * In a JVM app jar (`mez build`) the init runs at the app's start, on
 * [MezzeAppMain]'s [touch]: the IR entry is STORED (no deflate), so it is
 * read straight into one array of its size ([readEntry]) — no inflate — and
 * only indexed: each function is decoded when it is first called.
 */
object EmbeddedAppLoader {
    init {
        loadIfPresent()
    }

    private fun loadIfPresent() {
        try {
            val cl = javaClass.classLoader
            val fnBytes = readEntry(cl, "META-INF/mezze/embedded-app.cbor")
                ?: return  // no embedded app: nothing to do
            val descBytes = readEntry(cl, "META-INF/mezze/embedded-app.meta")
                ?: return  // resource present but descriptor missing — abort

            val desc = StoreSerialization.deserializeEmbeddedAppMeta(descBytes, RuntimeBuild.version)
            if (System.getProperty("org.graalvm.nativeimage.imagecode") == "buildtime") {
                // A native image keeps what is decoded here, in its heap: decode it all.
                EmbeddedApp.functions = StoreSerialization.deserializeFunctionIRList(fnBytes)
            } else {
                // A JVM decodes a function when it is first called (ClosedProgram), finding it
                // by the element sizes the build wrote (else by reading through the list); a
                // list not laid out as `mez build` writes it is decoded whole, as before.
                EmbeddedApp.program = com.mezze.interpreter.runtime.ClosedProgram.fromEncodedList(fnBytes, desc.irElementSizes) {
                    StoreSerialization.deserializeFunctionIRElement(it)
                } ?: com.mezze.interpreter.runtime.ClosedProgram.of(StoreSerialization.deserializeFunctionIRList(fnBytes))
            }

            // Descriptor format (CBOR map): {
            //   "appName": String,
            //   "entryHash": String,   // entry-point identity (content hash)
            //   "entryName": String?,  // display-only
            //   "performers": List<List<String>>
            // }
            EmbeddedApp.appName = desc.appName
            EmbeddedApp.entryHash = desc.entryHash
            EmbeddedApp.entryName = desc.entryName
            EmbeddedApp.performerRecords = desc.performerRecords
            EmbeddedApp.engineOptions = desc.engineOptions
            EmbeddedApp.engineOverrides = desc.engineOverrides

            EmbeddedApp.present = true
        } catch (e: Throwable) {
            // Build-time init failures should be loud — we don't want to
            // ship a binary that silently fell back to SQLite when the
            // user asked for native-embedded. Re-throw so native-image
            // aborts with a clear error.
            throw RuntimeException(
                "EmbeddedAppLoader: failed to load embedded app at build time: ${e.message}", e
            )
        }
    }

    /**
     * A resource's bytes, read into one array of its size: for a STORED jar entry
     * the stream's [java.io.InputStream.available] is exactly what is left, so
     * this is one read of the file into the array — no inflate, no growing of
     * buffers (`readBytes` collects 16 KB pieces and joins them: twice the entry).
     * A stream that holds more than it said is read on to its end.
     */
    internal fun readEntry(cl: ClassLoader, name: String): ByteArray? {
        val stream = cl.getResourceAsStream(name) ?: return null
        return stream.use { s ->
            val n = s.available()
            val head = ByteArray(maxOf(n, 0))
            val got = s.readNBytes(head, 0, head.size)
            val first = s.read()
            if (got == head.size && first < 0) head
            else {
                val out = java.io.ByteArrayOutputStream(maxOf(got, 0) + 8192)
                out.write(head, 0, got)
                if (first >= 0) { out.write(first); s.transferTo(out) }
                out.toByteArray()
            }
        }
    }

    /**
     * Public no-op entry to force class loading. Native-image's reachability
     * analysis needs SOMETHING to reference this class for `init {}` to
     * run; otherwise the class would be considered dead code and stripped.
     * [MezzeAppMain] calls [touch] from its `main` so the linkage holds.
     */
    @JvmStatic
    fun touch() { /* init has already run by the time we get here */ }
}
