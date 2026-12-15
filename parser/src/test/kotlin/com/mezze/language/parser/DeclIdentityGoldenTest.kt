package com.mezze.language.parser

import com.mezze.language.ast.hashing.HashScheme
import com.mezze.language.parsedast.DeclIdentity
import com.mezze.language.parsedast.IdentityScope
import com.mezze.language.parsedast.ParsedAbilityDecl
import com.mezze.language.parsedast.ParsedDecl
import com.mezze.language.parsedast.ParsedEffectDecl
import com.mezze.language.parsedast.ParsedImplAbilityDecl
import com.mezze.language.parsedast.ParsedLetDecl
import com.mezze.language.parsedast.ParsedModule
import com.mezze.language.parsedast.ParsedPerformerDecl
import com.mezze.language.parsedast.ParsedTypeDecl
import com.mezze.language.parsedast.ParsedVariablePattern
import com.mezze.language.parsedast.RefKind
import com.mezze.language.parsedast.Referent
import com.mezze.language.parsedast.ParsedImplTarget
import com.mezze.language.parsedast.ParsedNamedType
import com.mezze.language.parsedast.ParsedTopLevelExpr
import com.mezze.language.typedast.Hash
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.Test

/**
 * GOLDEN values of the declaration identity ([DeclIdentity]) — the hash a
 * declaration is stored, shipped and looked up by.
 *
 * Every other identity test compares two hashes computed by the same build, so
 * an accidental change to the encoding (a tag byte, the order fields are walked
 * in, how a string is written) passes them all while it silently makes every
 * hash already in a store, a built app or on another node name nothing. These
 * pin the FULL hex of real hashes: such a change fails here, and only here is it
 * decided whether it was meant.
 *
 * Meant: bump [HashScheme.VERSION] — the one number stores, built apps and the
 * wire handshake compare — and paste the values the failure prints.
 */
class DeclIdentityGoldenTest {

    private val parser = MezzeParser()

    /** What outside names mean to the golden program: one qualified function, one outside performer of `greet`. */
    private val scope = object : IdentityScope {
        override fun resolve(kind: RefKind, qualifier: List<String>?, name: String): Referent? =
            if (kind == RefKind.VALUE && qualifier == listOf("list") && name == "map") Referent.Known(LIST_MAP) else null
        override fun providers(name: String): Set<Referent> =
            if (name == "greet") setOf(Referent.Known(OUTSIDE_GREETER)) else emptySet()
    }

    private fun parse(source: String, file: String = "golden.mz"): ParsedModule {
        return parser.parseParsedModule(source, file)
    }

    private fun stamp(source: String, file: String = "golden.mz", modulePath: String = "golden", scope: IdentityScope = this.scope) =
        DeclIdentity.stamp(parse(source, file), scope, modulePath).decls

    /** `<kind> <name>` for each declaration, in the order written. */
    private fun label(d: ParsedDecl): String = when (d) {
        is ParsedLetDecl -> "let " + ((d.pattern as? ParsedVariablePattern)?.name ?: d.pattern.toString())
        is ParsedTypeDecl -> "type " + d.name
        is ParsedAbilityDecl -> "ability " + d.name
        is ParsedEffectDecl -> "effect " + d.name
        is ParsedPerformerDecl -> "performer " + d.performerName
        is ParsedImplAbilityDecl -> "impl " + ((d.target as? ParsedImplTarget.Named)?.ability?.localName ?: "inherent") +
            " for " + d.targetTypes.joinToString(" ") { (it as? ParsedNamedType)?.name ?: it.toString() }
        else -> d::class.simpleName ?: "decl"
    }

    private fun hashes(source: String): Map<String, String> =
        stamp(source).mapNotNull { d -> d.identity?.let { label(d) to it.hex } }.toMap()

    private fun List<ParsedDecl>.identityOf(label: String): Hash? = first { label(it) == label }.identity

    /** A stamped declaration's identity; null for a `use`. */
    private val ParsedDecl.identity: Hash? get() = when (this) {
        is ParsedLetDecl -> contentHash
        is ParsedTypeDecl -> contentHash
        is ParsedAbilityDecl -> contentHash
        is ParsedEffectDecl -> contentHash
        is ParsedPerformerDecl -> contentHash
        is ParsedImplAbilityDecl -> contentHash
        is ParsedTopLevelExpr -> contentHash
        else -> null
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
    fun `every declaration of the golden program hashes to its pinned value`() {
        val actual = hashes(PROGRAM)
        if (actual != GOLDEN) fail<Unit>(encodingChanged(actual, GOLDEN))
    }

    @Test
    fun `the golden program covers every recursive-group and reference shape`() {
        // Not values — that the pinned program still reaches what it is meant to:
        // a mutual-recursion group, a resolved outside name, a member-provider set.
        val labels = hashes(PROGRAM).keys
        for (l in listOf("let is_even", "let is_odd", "let greet_all", "performer Hello", "impl Describe for Point"))
            assertTrue(l in labels, "the golden program lost `$l`: $labels")
    }

    // ── what the identity is NOT a function of ─────────────────────────────

    @Test
    fun `moving a declaration to another line or file leaves its hash`() {
        val here = stamp(SMALL).identityOf("let area")
        val moved = stamp("\n\n\n" + SMALL.replace("let area", "\n\nlet area"), file = "elsewhere/other.mz").identityOf("let area")
        assertEquals(here, moved, "a declaration's place in its source is not part of what it is")
    }

    @Test
    fun `a declaration moved to another module keeps its hash unless it is nominal`() {
        val a = stamp(SMALL, modulePath = "a").associate { label(it) to it.identity }
        val b = stamp(SMALL, modulePath = "b::c").associate { label(it) to it.identity }
        assertEquals(a["let area"], b["let area"], "a function is the same function in any module")
        assertEquals(a["type Shape"], b["type Shape"], "a variant is structural: the same in any module")
        assertNotEquals(a["type UserId"], b["type UserId"], "a newtype is nominal: one per module that declares it")
    }

    @Test
    fun `CRLF line endings leave every hash`() {
        assertEquals(hashes(PROGRAM), hashes(PROGRAM.replace("\n", "\r\n")), "line endings are not content")
    }

    @Test
    fun `comments leave every hash`() {
        val commented = PROGRAM.lines().joinToString("\n") { line ->
            if (line.isNotBlank() && !line.startsWith(" ") && !line.startsWith("|")) "# a comment above\n$line" else line
        } + "\n# a trailing comment\n"
        assertEquals(hashes(PROGRAM), hashes(commented), "comments are not content")
    }

    // ── what it IS a function of ───────────────────────────────────────────

    @Test
    fun `renaming a field changes the hash`() {
        val before = stamp(SMALL).associate { label(it) to it.identity }
        val after = stamp(SMALL.replace("side", "edge")).associate { label(it) to it.identity }
        assertNotEquals(before["type Shape"], after["type Shape"], "a field's name is part of its type")
        assertNotEquals(before["let area"], after["let area"], "and of the code that reads it")
    }

    @Test
    fun `renaming a local changes the hash, because names are hashed as written`() {
        // DeclIdentity is deliberately NOT alpha-normalised (see NamesAreApiHashIdentityTest):
        // a local's name is hashed as written. The ALPHA-normalised hash is TypedASTHasher's —
        // its golden test pins that renaming a bound variable leaves it unchanged.
        val before = stamp(SMALL).identityOf("let area")
        val after = stamp(SMALL.replace("let sq = ", "let squared = ").replace("sq * 1.0", "squared * 1.0")).identityOf("let area")
        assertNotEquals(before, after)
    }

    companion object {
        /** The [HashScheme.VERSION] the values below were computed by. */
        const val PINNED_SCHEME = 2

        val LIST_MAP = Hash("a1".repeat(64))
        val OUTSIDE_GREETER = Hash("b2".repeat(64))

        /** The failure every golden hash test reports: what to do, then the values to paste. */
        fun encodingChanged(actual: Map<String, String>, pinned: Map<String, String>): String = buildString {
            append("hash encoding changed — if intended, bump HashScheme.VERSION ")
            append("(ast/src/main/kotlin/com/mezze/language/ast/hashing/MezzeHash.kt) and PINNED_SCHEME, ")
            append("and update these values. If NOT intended, the change just made every stored, built and ")
            append("shipped hash name nothing: undo it.\n")
            val changed = (actual.keys + pinned.keys).filter { actual[it] != pinned[it] }
            append("changed: ").append(changed.joinToString(", ")).append('\n')
            append("current values:\n")
            for ((k, v) in actual) append("            \"").append(k).append("\" to \"").append(v).append("\",\n")
        }

        val SMALL = """
            type Shape = | Circle { r: Float }, Square { side: Float } |
            newtype UserId = Str
            let area = { s: Shape } -> match s is
              Circle { r } -> 3.14159 * r * r
              Square { side } -> do
                let sq = side * side
                sq * 1.0
        """.trimIndent()

        /** One declaration of every kind, and between them every expression, pattern and type the walk encodes. */
        val PROGRAM = """
            type Shape = | Circle { r: Float }, Square { side: Float } |
            type Point = { x: Int, y: Int }
            type Pair 'a = { first: 'a, second: 'a }
            type Ints = [Int]
            newtype UserId = Str
            ability Describe for 'a where {
              describe: { it: 'a } -> Str
            }
            impl Describe for Point where {
              describe = { it } -> "point ${'$'}{it.x}"
            }
            effect Greet where {
              greet: { name: Str } -> Str <Greet>
            }
            impl Greet for Hello where {
              greet = { name } -> cont.resume { val = "héllo, ${'$'}{name} ✓ 日本" }
            }
            let literals = {} -> { i = 42, neg = -7, n = 5n, f = 2.5, q = 1//3, s = "naïve — ✓", b = True, u = {} }
            let area = { s: Shape } -> match s is
              Circle { r } -> 3.14159 * r * r
              Square { side } -> side * side
            let moved = { p: Point } -> { ...p, x = p.x + 1 }
            let classify = { n: Int } -> match n is
              0 -> "zero"
              1 | 2 -> "small"
              _ -> if n < 0 then "neg" else "pos"
            let first_two = { xs: [Int] } -> match xs is
              [a, b, ...rest] -> a + b
              [] -> 0
              [_] -> 1
            let greeting = { s: Str } -> match s is
              "hi ${'$'}{who}" -> who
              _ -> s
            let owner = { id: UserId } -> match id is
              UserId.(raw) -> raw
            let make_id = {} -> UserId.("u-1")
            let joined = { xs: [Int], ys: [Int] } -> [...xs, 0, 9]
            let is_even = { n: Nat } -> if n == 0n then True else is_odd { n = n - 1n }
            let is_odd = { n: Nat } -> if n == 0n then False else is_even { n = n - 1n }
            let greet_all = { names: [Str] } -> perform Hello in list::map { xs = names, f = { x } -> Greet.greet { name = x } }
            let piped = { xs: [Int] } -> xs |> list::map { xs = @, f = { x } -> x * 2 }
            let typed: { a: Int, b: Int } -> Bool = { a, b } -> a == b && a != 0 || b >= 1
            let block = { a: Int } -> do
              let b = a + 1
              let c = b * 2
              c - a
        """.trimIndent()

        /** The pinned identities of [PROGRAM]'s declarations — see [encodingChanged] for how to update. */
        val GOLDEN: Map<String, String> = linkedMapOf(
            "type Shape" to "d59e26ad31d578e6369983bf6c46a7811a4b7168d9bf5e9f4c8a7911a99112de28ba81f89dfa149ccd614fe9c20d65d93107aad5f2875d832cdfebeb827e892e",
            "type Point" to "c5a721dfbb9a91cc5988e18244bb3e5c2a6715da0c6e1f8e49e0662b6069ea9b56283b6103382d46ec1980b43736b6d8673a67d9250719bfe39c3ec7e01df722",
            "type Pair" to "1c0b8e38a4afcfd765227f31e292323023a563d6813d7926ab32514ac768d79ca89068c4046f0409d15d3bcaa79f024c17915cd14d0ac23f3e1de7de6c5fde69",
            "type Ints" to "d605f80505881349bc61c1eb131faea0b440b1ed9209375c46790907550d8eb0f19439d8abc9a3712c7be4f58eb5215c1b722cda5fd9b368375a94401cfc9cc6",
            "type UserId" to "603650233d33188c7bbed4732135ff87f8452757336727a041aa5d6d27eb012d27a562bec2c1f18da9ae4ba803c4597dcf51219f8f4f77b07eb6b6e62218fe60",
            "ability Describe" to "de3e4272c16c5377ee0b2403ba064b3e6dd9dee4b6faa9b749dde41bc6661685f7b42111bf87c399f6d6aabee544baa050af7b6f9dbe3b0fdd742da1d761f5aa",
            "impl Describe for Point" to "b59007ca7fe9e0037103fcd13ad4ae72388cca2161ba7227acc62d5b80848a901fbb4ff18dcbc4a101de2896e39a557e986ff012b4790d686a588429449a1228",
            "effect Greet" to "eb4b093dc39d3836a7b22ad681521f447efee7c232065e88390e68dc589ca283a7073202d2e5d46b88cb374144e9378f8e61d277b72be333e2c615d2d51adc7b",
            "performer Hello" to "e5a601041c4916f8afb2397ff0c514c6a39474907d15f0443eb0dae2f37e883d0cec9d99aae6d1cfada1ab29593cb19aae981912cba71d8eb96ecd2b9de5d839",
            "let literals" to "c8d21dadcd839adad4a7c9cd74a5871d025c0a7f7251e215f24928214ea421ec85a4d3a030dc3a139d8048c366b3cd92b2f0a0f1d13db8c98198eab55f3b8abd",
            "let area" to "a08fdd58074e22de48900ee720c42c8f334e1b56eeb73779b7d63f2b030ee685d8871b557f886380f502c367ad6fccfc035cc4afa87fd25cbf10b45713dd3fc4",
            "let moved" to "db3c8152027c5d3bb9be093c46d82e3dd72027955129a65904083162cb9f1431ee02d048c2597c2a4f0429d3b6ea05ee2689436a2880ea56e1862e632271a2b2",
            "let classify" to "00377caf132068d2beb911301d923536e262f10ac28dc7f042aa3d4b7331050e2b9204a7245cf07d68a3f0382ab85eb89481ebd0b545892e60b15053f098f069",
            "let first_two" to "6ac84e3cbbec54de9c7c4df1d43f828e7cf2f43baf7213b9f40876a05e3c582a824c5f19714e151961067c0e4f0551b9c1f2ccde2fac454f6fe8729e54526a6c",
            "let greeting" to "0ff7e9dec2e9884be3ee702e147cb3ae2be51b5d434a2f49d4f0b3531d70dfd8c2c0c1e70902727081d67d1b1c20e5ff16c846789d762ef9cbc867775488c09c",
            "let owner" to "c3260f902357eb3e3051a90df783cc6ace8d192ab0af05ce069135fdfad68754a737d8c0cd9fe746c06879d7f0f0af41935b65990ce933ca72165247df4a13d1",
            "let make_id" to "53ea4edaa8a36fe3e48d9838293eaf221512fe5e9793a96f941384915132cca774151c62bdcb867b39b1236009128ca8a054b322794050722e30262cf33e44be",
            "let joined" to "91e344f1294bcbd217534691d9da4709c20c0f20f610f03fe03454ea365d0bde36cff9e01244b517cad65aa5d6e2ab3569ed289f4f92417ee18d2feead2c9374",
            "let is_even" to "63ec871a20efa98b3e5fdd9eb1903fda78db5eb2b9a9372598f9c865b5dadd5ac0f778b2bfec2547c0403352d59c5abfa84cdbc29cc48f493615c78647dac1dd",
            "let is_odd" to "f6c8130c5262aa4d93ea86d2ea5014ae613ea5c2a00f092d09ef7cfe7c2053da16120f479b1c66571dcf1c0eff36491af6b1b9d8850808ac77bd9ba554497f0c",
            "let greet_all" to "f4a7169d6d5b98d05ef81792e1e37317f2b9fbf3adbb20b77de4033d9b8bb66e83c41a9e03793d5589a4518334b6af75ed315b76390cec4940167f6da2b172f5",
            "let piped" to "b5ba38ffa20431c465c89cd31d7e66e03c7d3dab8e95c07003175edef7606cf374d7a7ae8f4566d63f7355d600fd311a6a526b6e5ab4d35248f068a101fc3eb6",
            "let typed" to "f5c52efe76df9ef2835521507473c14c1acb041e83673f02194fc317692c55cf6d03e273c2139dea7f805a83484283c96bc943d661a5951b50a6a0b63afd3dfe",
            "let block" to "5058d78a788668f011a2561c4941b66018d4349f763c955421cb0d6599c7b9440030144973b37a1e3ac7cfc1013968a597c50e1ebfc273e66ced3e93df2de0a0",
        )
    }
}
