package com.mezze.language.store

import com.mezze.language.ast.hashing.HashScheme
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * A built app's metadata says which hash encoding its code was compiled under,
 * and a runtime reading another refuses it at load — before a single function
 * is looked up by a hash that would name something else here.
 */
class EmbeddedAppHashEncodingTest {

    private fun meta(scheme: Int?, mez: String? = "nightly-old+abc1234") = StoreSerialization.serializeEmbeddedAppMeta(
        StoreSerialization.EmbeddedAppMeta(
            appName = "app", entryHash = "ab".repeat(32), entryName = "main", performerRecords = emptyList(),
            hashScheme = scheme, mezVersion = mez,
        ),
    )

    @Test
    fun `an app of this runtime's encoding loads`() {
        assertEquals("app", StoreSerialization.deserializeEmbeddedAppMeta(meta(HashScheme.VERSION)).appName)
    }

    @Test
    fun `the encoding is written into the metadata`() {
        // Not dropped as a default: a reader must see what the WRITER used.
        val text = meta(HashScheme.VERSION).toString(Charsets.ISO_8859_1)
        assertTrue("hashScheme" in text && "mezVersion" in text, "both fields are in the bytes")
    }

    @Test
    fun `an app of another encoding is refused with both encodings and both versions named`() {
        val e = assertThrows(StoreSerialization.HashEncodingMismatchException::class.java) {
            StoreSerialization.deserializeEmbeddedAppMeta(meta(HashScheme.VERSION + 1), runtimeVersion = "nightly-new+def5678")
        }
        val m = e.message!!
        assertTrue("nightly-old+abc1234" in m && "hash encoding ${HashScheme.VERSION + 1}" in m, m)
        assertTrue("nightly-new+def5678" in m && "hash encoding ${HashScheme.VERSION}" in m, m)
        assertTrue("Rebuild the app" in m, m)
    }

    @Test
    fun `an app from before the check is refused`() {
        val e = assertThrows(StoreSerialization.HashEncodingMismatchException::class.java) {
            StoreSerialization.deserializeEmbeddedAppMeta(meta(null, mez = null))
        }
        assertTrue("predates the check" in e.message!!, e.message)
    }
}
