package com.mezze.language.typechecker

import com.mezze.language.ast.hashing.HashScheme
import com.mezze.language.parsedast.ParsedAbilityDecl
import com.mezze.language.parsedast.ParsedDecl
import com.mezze.language.parsedast.ParsedEffectDecl
import com.mezze.language.parsedast.ParsedImplAbilityDecl
import com.mezze.language.parsedast.ParsedImplTarget
import com.mezze.language.parsedast.ParsedLetDecl
import com.mezze.language.parsedast.ParsedNamedType
import com.mezze.language.parsedast.ParsedPerformerDecl
import com.mezze.language.parsedast.ParsedTypeApp
import com.mezze.language.parsedast.ParsedTypeDecl
import com.mezze.language.parsedast.ParsedVariablePattern
import com.mezze.language.parser.MezzeParser
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/**
 * GOLDEN identities of real standard-library declarations, as the resolver
 * stamps them for a program that imports them — the hashes every built app and
 * every store holds for the stdlib.
 *
 * Chosen to depend on nothing that changes often: each is in a module that
 * imports little, and uses little. A failure here while `DeclIdentityGoldenTest`
 * and `TypedHashGoldenTest` pass means a PINNED STDLIB DECLARATION (or one it
 * uses) was edited — update only its row. A failure in all three means the
 * encoding changed — see the message.
 */
class StdlibHashGoldenTest {

    @TempDir
    lateinit var project: Path

    @BeforeEach
    fun setUp() {
        TypeChecker.clearCache(); ModuleResolver.clearCache()
    }

    @AfterEach
    fun tearDown() {
        TypeChecker.clearCache(); ModuleResolver.clearCache()
    }

    private fun label(d: ParsedDecl): String? = when (d) {
        is ParsedLetDecl -> (d.pattern as? ParsedVariablePattern)?.name?.let { "let $it" }
        is ParsedTypeDecl -> "type " + d.name
        is ParsedAbilityDecl -> "ability " + d.name
        is ParsedEffectDecl -> "effect " + d.name
        is ParsedPerformerDecl -> "performer " + d.performerName
        is ParsedImplAbilityDecl -> "impl " + ((d.target as? ParsedImplTarget.Named)?.ability?.localName ?: "inherent") +
            " for " + d.targetTypes.joinToString(" ") { t -> (t as? ParsedNamedType)?.name ?: (t as? ParsedTypeApp)?.constructor ?: t.toString() }
        else -> null
    }

    private fun identity(d: ParsedDecl) = when (d) {
        is ParsedLetDecl -> d.contentHash
        is ParsedTypeDecl -> d.contentHash
        is ParsedAbilityDecl -> d.contentHash
        is ParsedEffectDecl -> d.contentHash
        is ParsedPerformerDecl -> d.contentHash
        is ParsedImplAbilityDecl -> d.contentHash
        else -> null
    }

    private fun actual(): Map<String, String> {
        val program = """
            use std::effects::noop::{ noop }
            use std::syntax::{ DeclKind, RequiredAbility }
            use std::option
            let main = {} -> noop {}
        """.trimIndent()
        val result = TypeChecker().checkParsedModule(MezzeParser().parseParsedModule(program, "app.mz"), project, enablePrelude = true)
        assertTrue(result is TypeChecker.TypeCheckResult.Success, "the golden program must check: $result")
        val stamped = ModuleResolver.getAllStampedSources().associateBy { it.modulePath }
        val out = LinkedHashMap<String, String>()
        for ((module, wanted) in PINNED) {
            val m = stamped[module] ?: fail("$module was not stamped; stamped: ${stamped.keys.sorted()}")
            val byLabel = m.module.decls.mapNotNull { d -> label(d)?.let { it to d } }.toMap()
            for (w in wanted) {
                val d = byLabel[w] ?: fail("$module has no `$w` any more: ${byLabel.keys}")
                out["$module $w"] = (identity(d) ?: fail("$module `$w` has no identity")).hex
            }
        }
        return out
    }

    @Test
    fun `the hash scheme is the one these values were computed by`() {
        assertEquals(
            PINNED_SCHEME, HashScheme.VERSION,
            "HashScheme.VERSION is ${HashScheme.VERSION} but these golden values were pinned under $PINNED_SCHEME — " +
                "set PINNED_SCHEME = ${HashScheme.VERSION} and update the values the golden tests print",
        )
    }

    @Test
    fun `pinned standard-library declarations hash to their pinned values`() {
        val now = actual()
        if (now != GOLDEN) fail<Unit>(buildString {
            append("hash encoding changed — if intended, bump HashScheme.VERSION ")
            append("(ast/src/main/kotlin/com/mezze/language/ast/hashing/MezzeHash.kt) and PINNED_SCHEME, and update these values. ")
            append("If DeclIdentityGoldenTest and TypedHashGoldenTest pass, the encoding did not change: a pinned stdlib ")
            append("declaration (or one it uses) was edited — update only its row.\n")
            append("changed: ").append((now.keys + GOLDEN.keys).filter { now[it] != GOLDEN[it] }.joinToString(", ")).append('\n')
            append("current values:\n")
            for ((k, v) in now) append("            \"").append(k).append("\" to \"").append(v).append("\",\n")
        })
    }

    companion object {
        const val PINNED_SCHEME = 2

        /** Module → the declarations of it pinned: a function, an effect and its performer, an ability, an impl, a record, a variant. */
        val PINNED: Map<String, List<String>> = linkedMapOf(
            "std::effects::noop" to listOf("effect NoOp", "performer NoOpHandler", "let noop"),
            "std::abilities::compare" to listOf("ability Eq", "ability Ord"),
            "std::abilities::default" to listOf("ability Default"),
            "std::option" to listOf("impl Default for Option"),
            "std::syntax" to listOf("type DeclKind", "type RequiredAbility"),
        )

        val GOLDEN: Map<String, String> = linkedMapOf(
            "std::effects::noop effect NoOp" to "3a9fefa1fa65a96be0dd6d03d1a06403a5212c55f4bd3ef28ba7f764012dc508a8fa972f76e70ce6849a9de9bda38e1f48be3b463e7c5e0888583842cf6a68d1",
            "std::effects::noop performer NoOpHandler" to "2e0c6115a2f282c54cce1250d173ea76bddc71fdde588221c57e4582584994b9948b8a83fa52f7c2f8df1327ea80d3595ec02f25bf671a60767c0f2a98a8569c",
            "std::effects::noop let noop" to "22c11ac0d58c5426846349aa4a3dd16314ff80f31a10849e5b58f2186909c278df53c4542667a98a7fb5719b0219ca840be84e4d8ab2fa65989bdab37a94a9ee",
            "std::abilities::compare ability Eq" to "4c6684a46c6a4e197d4edfe85e61a1e5f48445b4ab2dc2b0d65c8104c4e10a58d6509771e457ab9a22a1724d80502a56dffcdb395f74fcf633f5ddb3b1d3dd1d",
            "std::abilities::compare ability Ord" to "28fbfb3759530ebcde6308ba998cba2beb5c8b350f5c6c612c1c2a1b84e2ab444509d7c7c725f572898035dd49016f6a213e41bb166c44be546fbc8d169ec64c",
            "std::abilities::default ability Default" to "41f7c12718963cb300bfb69fcd7df73e7f979071998089f96f655aa731b0722c827979e2e640e035fdfeff2600b7f2ea1e97e00e683d8960b10e2784371120d3",
            "std::option impl Default for Option" to "cec3f2028e616a010c8395b1c14ac77d02c897ea0799c23120f9ea05480f557f9136ccec06b26cdfe9116b818c590e289716217a8177cedbe14a41eafb30da9a",
            "std::syntax type DeclKind" to "ed3ff0e59a2cc5bb0e2f0244348e4952225fb81e8206416f23224019456391565a835e7683ac0951ace0340b71369c2996d3a938864f0fd45b86717f147518fa",
            "std::syntax type RequiredAbility" to "87c34650b3f1dba6b0034d28c535bfa89a46a536e44bcb53f65f2ad53e0bb743eeebf5eb776e3639f93161bb4988336279bfe4a62fa6081bbec7a07d2087e15b",
        )
    }
}
