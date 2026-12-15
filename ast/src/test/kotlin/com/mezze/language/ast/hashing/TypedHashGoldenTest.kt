package com.mezze.language.ast.hashing


import com.mezze.language.ast.MezzeType
import com.mezze.language.ast.RowVar
import com.mezze.language.ast.TypeIdentity
import com.mezze.language.ast.TypeVar
import com.mezze.language.parsedast.Loc
import com.mezze.language.typedast.AbilityImplRef
import com.mezze.language.typedast.BindingRef
import com.mezze.language.typedast.Hash
import com.mezze.language.typedast.TypeInstantiation
import com.mezze.language.typedast.TypeParam
import com.mezze.language.typedast.TypeKind
import com.mezze.language.typedast.TypeScheme
import com.mezze.language.typedast.TypedASTHasher
import com.mezze.language.typedast.TypedBlock
import com.mezze.language.typedast.TypedBoolLit
import com.mezze.language.typedast.TypedBuildTime
import com.mezze.language.typedast.TypedCall
import com.mezze.language.typedast.TypedCapture
import com.mezze.language.typedast.TypedCase
import com.mezze.language.typedast.TypedCharLit
import com.mezze.language.typedast.TypedEffectDecl
import com.mezze.language.typedast.TypedEffectOp
import com.mezze.language.typedast.TypedExpr
import com.mezze.language.typedast.TypedFieldAccess
import com.mezze.language.typedast.TypedFieldPattern
import com.mezze.language.typedast.TypedFloatLit
import com.mezze.language.typedast.TypedFracLit
import com.mezze.language.typedast.TypedHandlerRef
import com.mezze.language.typedast.TypedIf
import com.mezze.language.typedast.TypedIfLetBinding
import com.mezze.language.typedast.TypedIntLit
import com.mezze.language.typedast.TypedLambda
import com.mezze.language.typedast.TypedLetDecl
import com.mezze.language.typedast.TypedLiteralPattern
import com.mezze.language.typedast.TypedMatch
import com.mezze.language.typedast.TypedNatLit
import com.mezze.language.typedast.TypedParam
import com.mezze.language.typedast.TypedPerform
import com.mezze.language.typedast.TypedPerformOp
import com.mezze.language.typedast.TypedPerformerDecl
import com.mezze.language.typedast.TypedPerformerParam
import com.mezze.language.typedast.TypedPipe
import com.mezze.language.typedast.TypedRecord
import com.mezze.language.typedast.TypedRecordEntry
import com.mezze.language.typedast.TypedRecordPattern
import com.mezze.language.typedast.TypedRecordUpdate
import com.mezze.language.typedast.TypedSeq
import com.mezze.language.typedast.TypedSeqElement
import com.mezze.language.typedast.TypedSeqPattern
import com.mezze.language.typedast.TypedStatement
import com.mezze.language.typedast.TypedStringInterpPattern
import com.mezze.language.typedast.TypedStringLit
import com.mezze.language.typedast.TypedStringPart
import com.mezze.language.typedast.TypedStringPatternPart
import com.mezze.language.typedast.TypedVar
import com.mezze.language.typedast.TypedVarPattern
import com.mezze.language.typedast.TypedVariantConstruct
import com.mezze.language.typedast.TypedVariantPattern
import com.mezze.language.typedast.TypedWildcardPattern
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.Test

/**
 * GOLDEN values of the typed hashes — [TypedASTHasher] (a lambda's identity, a
 * performer operation's hash: both keys of shipped IR) and the canonical type
 * encoder [appendType] (impl, dispatch and specialisation hashes).
 *
 * Built from typed trees written out here rather than from checked source, so
 * what is pinned is the ENCODING alone: a change to the checker's output moves
 * nothing here, a change to a tag byte or to the order a node is walked in fails
 * here. Its sibling for declaration identities is `DeclIdentityGoldenTest`
 * (parser tests), and for real stdlib declarations `StdlibHashGoldenTest`
 * (typechecker tests).
 *
 * Meant: bump [HashScheme.VERSION] and paste the values the failure prints.
 */
class TypedHashGoldenTest {

    private val loc = Loc("golden.mz", 1, 1, 1, 9)
    private val locElsewhere = Loc("other/place.mz", 40, 3, 41, 7)
    private val int = MezzeType.IntType
    private fun h(c: String) = Hash(c.repeat(64 / c.length))
    private fun v(name: String, b: BindingRef, at: Loc = loc) = TypedVar(name, b, int, at)
    private fun i(n: Long) = TypedIntLit(n, int, loc)

    /** Every expression node and binding kind TypedASTHasher encodes, nested once. */
    private fun everything(at: Loc = loc, local: String = "tmp", field: String = "total"): TypedExpr {
        val str = TypedStringLit(listOf(TypedStringPart.Literal("héllo — ✓ 日本 "), TypedStringPart.Interpolation(v("name", BindingRef.Param(0), at))), MezzeType.StringType, at)
        val literals = TypedSeq(
            listOf(
                TypedSeqElement.Regular(TypedIntLit(-42, int, at)),
                TypedSeqElement.Regular(TypedNatLit(7, int, at)),
                TypedSeqElement.Regular(TypedFloatLit(2.5, MezzeType.FloatType, at)),
                TypedSeqElement.Regular(TypedFloatLit(-0.0, MezzeType.FloatType, at)),
                TypedSeqElement.Regular(TypedFracLit(1, 3, MezzeType.FracType, at)),
                TypedSeqElement.Regular(TypedBoolLit(true, int, at)),
                TypedSeqElement.Regular(TypedCharLit('é', MezzeType.CharType, at)),
                TypedSeqElement.Regular(str),
                TypedSeqElement.Spread(v("xs", BindingRef.Capture(1), at)),
            ),
            int, at,
        )
        val refs = TypedRecord(
            listOf(
                TypedRecordEntry.Field("by_hash", v("map", BindingRef.ByHash(h("a1")), at), at),
                TypedRecordEntry.Field("native", v("__native_len", BindingRef.Native("__native_len"), at), at),
                TypedRecordEntry.Field("op", v("eq", BindingRef.AbilityOp(h("c3"), "eq", "'a"), at), at),
                TypedRecordEntry.Field("local", v(local, BindingRef.Local(1, 2), at), at),
                TypedRecordEntry.Spread(v("base", BindingRef.Capture(0), at), at),
            ),
            int, at,
        )
        val call = TypedCall(
            v("show", BindingRef.ByHash(h("d4")), at), refs,
            TypeInstantiation(listOf(int), listOf(AbilityImplRef(h("e5"), h("f6"), int))), isTailCall = true, int, at,
        )
        val update = TypedRecordUpdate(v("p", BindingRef.Param(0), at), listOf(TypedRecordEntry.Field("x", i(1), at), TypedRecordEntry.Spread(v("q", BindingRef.Param(1), at), at)), int, at)
        val access = TypedFieldAccess(update, field, 0, int, at)
        val match = TypedMatch(
            access,
            listOf(
                TypedCase(listOf(TypedLiteralPattern(i(0), int, at)), emptyList(), null, TypedVariantConstruct("Zero", null, int, at), at),
                TypedCase(
                    listOf(TypedVariantPattern("Some", TypedRecordPattern(listOf(TypedFieldPattern("val", TypedVarPattern("x", int, at), at), TypedFieldPattern("tag", null, at)), isOpen = true, int, at), int, at)),
                    emptyList(), TypedBoolLit(false, int, at),
                    TypedVariantConstruct("Wrap", i(2), int, at), at,
                    ifLetBindings = listOf(TypedIfLetBinding(TypedWildcardPattern(int, at), i(3), emptyList(), at)),
                ),
                TypedCase(listOf(TypedSeqPattern(listOf(TypedVarPattern("a", int, at), TypedWildcardPattern(int, at)), "rest", int, at, suffixCount = 1)), emptyList(), null, i(4), at),
                TypedCase(listOf(TypedStringInterpPattern(listOf(TypedStringPatternPart.Literal("hi "), TypedStringPatternPart.Capture("who")), int, at)), emptyList(), null, i(5), at),
                TypedCase(listOf(TypedWildcardPattern(int, at)), emptyList(), null, i(6), at),
            ),
            int, at,
        )
        val block = TypedBlock(
            listOf(
                TypedStatement.Let(local, h("0a"), int, call, at),
                TypedStatement.Expr(literals, at),
            ),
            TypedIf(TypedBoolLit(true, int, at), match, TypedPipe(i(8), v(local, BindingRef.Local(0, 0), at), int, at), int, at),
            int, at,
        )
        val perform = TypedPerform(
            listOf(TypedHandlerRef(h("1b"), h("2c"), "Hello", TypedRecord(listOf(TypedRecordEntry.Field("lang", str, at)), int, at), at)),
            TypedBuildTime(TypedPerformOp(h("2c"), "greet", TypedRecord(listOf(TypedRecordEntry.Field("name", block, at)), int, at), int, at), emptyList(), int, at),
            int, at,
        )
        return TypedLambda(
            listOf(TypedParam("name", MezzeType.StringType, at), TypedParam("xs", int, at)),
            perform,
            listOf(TypedCapture("base", int, BindingRef.Param(0)), TypedCapture("xs", int, BindingRef.Param(1))),
            int, at,
        )
    }

    private val tv = MezzeType.VarType(TypeVar("'x", id = 991))

    /** Every type shape the canonical type encoder writes. */
    private fun types(): Map<String, MezzeType> = linkedMapOf(
        "prims" to MezzeType.RecordType(mapOf("i" to int, "f" to MezzeType.FloatType, "s" to MezzeType.StringType, "c" to MezzeType.CharType, "q" to MezzeType.FracType, "b" to MezzeType.BytesType)),
        "open record" to MezzeType.RecordType(mapOf("x" to int), rowVar = RowVar("r")),
        "declared record" to MezzeType.RecordType(mapOf("x" to int), identity = TypeIdentity.Declared(h("3d"), "Point")),
        "variant" to MezzeType.VariantType(mapOf("None" to null, "Some" to MezzeType.RecordType(mapOf("val" to tv))), identity = TypeIdentity.Builtin("Option")),
        "applied" to MezzeType.TypeApplication("List", listOf(tv), TypeIdentity.Builtin("List")),
        "newtype" to MezzeType.NewtypeType("UserId", "UserId", MezzeType.StringType, TypeIdentity.Declared(h("4e"), "UserId")),
        "arrow with effects" to MezzeType.FunctionType(
            MezzeType.RecordType(mapOf("it" to tv)), tv,
            MezzeType.EffectRow(setOf("Log", "Exception"), effectInstances = setOf(MezzeType.EffectInstance("Exception", mapOf("'error" to MezzeType.StringType))), rowVar = RowVar("e")),
        ),
        "pure arrow" to MezzeType.FunctionType(MezzeType.RecordType(mapOf("it" to int)), int),
        "row" to MezzeType.EffectRow(setOf("Async")),
    )

    private fun typeHash(t: MezzeType): String = MezzeHashBuilder().also { appendType(it, t) }.buildHash().hex

    private fun actual(): Map<String, String> {
        val all = LinkedHashMap<String, String>()
        all["expr everything"] = TypedASTHasher.hashExpr(everything()).hex
        all["let generic"] = TypedASTHasher.hashLetDecl(
            TypedLetDecl(h("00"), "apply", listOf(TypeParam("'a", TypeKind.Star)), everything(), TypeScheme(emptyList(), emptyList(), int), true, loc),
        ).hex
        val effect = TypedEffectDecl(
            h("5f"), "Greet",
            listOf(
                TypedEffectOp("greet", 0, MezzeType.RecordType(mapOf("name" to MezzeType.StringType)), MezzeType.StringType, loc),
                TypedEffectOp("bye", 1, MezzeType.RecordType(emptyMap()), MezzeType.RecordType(emptyMap()), loc),
            ),
            emptyList(), loc,
        )
        all["effect Greet"] = TypedASTHasher.hashEffectDecl(effect).hex
        val performer = TypedASTHasher.hashPerformerDecl(
            TypedPerformerDecl(
                h("1b"), h("5f"), "Hello", listOf(TypedPerformerParam("lang", MezzeType.StringType, loc)), emptyMap(),
                linkedMapOf("greet" to everything(), "bye" to TypedRecord(emptyList(), int, loc)), loc = loc,
            ),
        )
        all["performer Hello"] = performer.performerHash.hex
        for ((op, hash) in performer.operationHashes.toSortedMap()) all["performer Hello.$op"] = hash.hex
        for ((name, t) in types()) all["type $name"] = typeHash(t)
        return all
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
    fun `every typed hash is its pinned value`() {
        val now = actual()
        if (now != GOLDEN) fail<Unit>(encodingChanged(now, GOLDEN))
    }

    @Test
    fun `a typed hash is not a function of where the code is, nor of a bound name`() {
        val base = TypedASTHasher.hashExpr(everything())
        assertEquals(base, TypedASTHasher.hashExpr(everything(at = locElsewhere)), "source locations are not content")
        assertEquals(base, TypedASTHasher.hashExpr(everything(local = "renamed")), "a local is its position, not its name")
    }

    @Test
    fun `renaming a field changes a typed hash`() {
        assertNotEquals(TypedASTHasher.hashExpr(everything()), TypedASTHasher.hashExpr(everything(field = "sum")), "a field's name is API")
    }

    companion object {
        /** The [HashScheme.VERSION] the values below were computed by. */
        const val PINNED_SCHEME = 2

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

        val GOLDEN: Map<String, String> = linkedMapOf(
            "expr everything" to "9ad2076f16c0a13c8ce4658cf1ec9b72f44411579c4f37c13c4937d6bd375a43af16da881a0f65a51bbd94a6c2b72eed177452f586ff8c32082be80e1e519626",
            "let generic" to "267911553982d3006a761c3b98f9e9b4cd16c70e7e55339e57471374f51ece13eb8bf69907bd67a8e9c4ce116e4d569385604ff5f233c4e34e2038c74a278f8d",
            "effect Greet" to "4b0a28155d700f760678e84401faeede4d13ce2574c64de7370a50acaa0051559ac11447f041acc2e609f3a886a45e5417cff9354f94b8d413d13d694f8f0d19",
            "performer Hello" to "ce6b60f8ae876c6c86b28938973acbbe997060d5e4851b0368f67fec1c531e569727aaa05c05b91d2d52aac3d883b2ad9f34a58e5f289cd74007ec1bf10a80ac",
            "performer Hello.bye" to "fcbaccb207c118a001d0a51e9b0da12073e6a562446544309ea4e470c656e200dbdc3a75ac3235bb079a1078d3340d05b8a1817c96fdd1adde6e0115d13eb643",
            "performer Hello.greet" to "5e8bd1e60c6edd818efff709afa356cdbfd0602a021723ac376cf2fb6bf0ac66131b15ea2e4f32a4fa151fa4e0db9657e3597af0e7e13be43d5f48018ea8e094",
            "type prims" to "8fd9914fe4612d8a67ddaa4a8afbb0de0a55e4fb8d8e0d29d0f7cd6caffef479c1f1603f27dd4ea6d266aeca8f163eec1fc23b0d883c22ced59dc25e4e088f85",
            "type open record" to "3834ef0ad0aac358ad6cf24cb9abe566667861e21a2290f231d800beefcd51187f48686ddaea00bdd65e7540e087f32bb1bb685bd7919c749fb60b2854bf3adb",
            "type declared record" to "1740688bedcd94f7a1ac8c39bf4920515479bf7a430ff72dd37df46e5d3c56dacf8fc05358ceab96503dbc41795aa43f1ef042745812ab595fb1e9275b764fcc",
            "type variant" to "f01a69a70d444685f90dccebb3c2ddc67d88c398d169fc4f217849969c0be0e89dfaaf62ae116e10b3d36167908b62ffbacdfdcdc9af7a15796de60cbcb050f0",
            "type applied" to "abfb115c2c87e4c7715571b465a40b021f9861029563e24dd64db1d371b122b09d2335de8db5ed398635c5b6882b60edd22e4326e8c654b45c5acb7555ba9fba",
            "type newtype" to "78a027bc485f9d26849ac313812169d5f5f959b5ce9ee33e3aae6ef94a47852f5a7600dcc31a7cc665dd66cded8de946987ac5b8f011059163a3aa2e339440cf",
            "type arrow with effects" to "dc764bc15876ccca23c2adc6a51be2064fcd6588e2abd1f7817ea4992464c33cfac762df7f3c77a5c880318d177f50e82422186d16889745fddc1068f8d6b6e0",
            "type pure arrow" to "5a814d11926c62a30574011975d13371d44b71302861c1c81326db84d3f7fa0ca4dcd850c55de71ba3c1ddb06c2c63ed8731d8977a3a72fda50c027ebd4a0039",
            "type row" to "cec6a6005e47de69e6b380b7d236f30f5602098e3a88f66fcf883a43085fd62cf26830c25687a352b9610de44245ae32e3819ea4e587612c3753b0a04665b25d",
        )
    }
}
