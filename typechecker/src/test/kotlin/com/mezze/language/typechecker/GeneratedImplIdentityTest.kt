package com.mezze.language.typechecker

import com.mezze.language.parser.MezzeParser
import com.mezze.language.typechecker.tree.DecodeTargetResolver
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.nio.file.Paths

/**
 * An impl the checker generates (a format's decoder for a shape the program decodes into) is one
 * declaration under one identity: what it is stored as does not depend on the rest of the module.
 * Its locals took their identities from whichever declaration of the module was built last, so an
 * edit to that declaration stored the same impl, under the same identity, with other contents — what
 * the store's one-hash-one-form check refused in the server fixture after a one-word edit.
 */
class GeneratedImplIdentityTest {
    @BeforeEach fun s() { ModuleResolver.clearCache(); TypeChecker.clearCache() }

    private fun decoders(last: String): Map<String, String> {
        val src = """
            use std::codec::query::{ FromQuery }
            use std::codec::core::{ DecodeError }
            let f = {} -> do
              let q: Result { times: Int } DecodeError = "times=3".from_query {}
              0
            let last = {} -> "$last"
        """.trimIndent()
        val r = TypeChecker().checkParsedModule(MezzeParser().parseParsedModule(src, "t.mz"), Paths.get("."), enablePrelude = true)
        val typed = (r as? TypeChecker.TypeCheckResult.Success)?.typedModule ?: error("did not check: $r")
        val json = kotlinx.serialization.json.Json { allowStructuredMapKeys = true; classDiscriminator = "#k" }
        return typed.abilityImpls.filter(DecodeTargetResolver::isCodecDecodeImpl).associate {
            it.hash.hex to json.encodeToString(com.mezze.language.typedast.TypedAbilityImpl.serializer(), it)
                // Its type variables numbered as this process numbered them: the store keeps them renumbered.
                .replace(Regex("\"id\":-?\\d+"), "\"id\":_")
        }
    }

    @Test
    fun `a generated decoder is the same whatever the module's last declaration is`() {
        val one = decoders("one")
        TypeChecker.clearCache()
        val two = decoders("two")
        assertTrue(one.isNotEmpty(), "the decode derives a decoder")
        assertEquals(one.keys, two.keys, "one identity")
        for ((hash, form) in one) assertEquals(form, two[hash], "the impl under $hash")
    }
}
