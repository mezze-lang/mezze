package com.mezze.language.typechecker.mono

import com.mezze.language.ast.MezzeType
import com.mezze.language.ast.TypeVar
import com.mezze.language.parsedast.Loc
import com.mezze.language.typedast.AbilityImplRef
import com.mezze.language.typedast.BindingRef
import com.mezze.language.typedast.Hash
import com.mezze.language.typedast.TypeInstantiation
import com.mezze.language.typedast.TypeParam
import com.mezze.language.typedast.TypeKind
import com.mezze.language.typedast.TypeScheme
import com.mezze.language.typedast.TypedAbilityConstraint
import com.mezze.language.typedast.TypedCall
import com.mezze.language.typedast.TypedIntLit
import com.mezze.language.typedast.TypedLambda
import com.mezze.language.typedast.TypedLetDecl
import com.mezze.language.typedast.TypedParam
import com.mezze.language.typedast.TypedVar
import com.mezze.language.typedast.forEachChild
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MonomorphizerTest {

    private val loc = Loc("test.mz", 1, 1, 1, 1)
    private val a = TypeVar("'a", 0, 1)
    private val b = TypeVar("'b", 0, 2)
    private val varA = MezzeType.VarType(a)
    private val varB = MezzeType.VarType(b)
    private val intT = MezzeType.IntType
    private val strT = MezzeType.StringType

    /** Identity 'a → 'a generic decl: `let id = {x: 'a} -> x` */
    private fun makeIdentityDecl(hash: Hash, typeParamName: String = "'a"): TypedLetDecl {
        val tv = TypeVar(typeParamName, 0, 1)
        val varT = MezzeType.VarType(tv)
        val body = TypedLambda(
            params = listOf(TypedParam("x", varT, loc)),
            body = TypedVar("x", BindingRef.Param(0), varT, loc),
            captures = emptyList(),
            type = MezzeType.FunctionType(varT, varT),
            loc = loc
        )
        return TypedLetDecl(
            hash = hash,
            name = "id",
            typeParams = listOf(TypeParam(typeParamName, TypeKind.Star)),
            value = body,
            scheme = TypeScheme(
                typeParams = listOf(TypeParam(typeParamName, TypeKind.Star)),
                abilityConstraints = emptyList(),
                type = MezzeType.FunctionType(varT, varT)
            ),
            isPublic = true,
            loc = loc
        )
    }

    // ---------- specializedHash ----------

    @Test
    fun `specializedHash deterministic across runs`() {
        val gh = Hash("a".repeat(64))
        val h1 = Monomorphizer.specializedHash(gh, listOf(intT), emptyList())
        val h2 = Monomorphizer.specializedHash(gh, listOf(intT), emptyList())
        assertEquals(h1, h2)
    }

    @Test
    fun `specializedHash differs by generic hash`() {
        val gh1 = Hash("a".repeat(64))
        val gh2 = Hash("b".repeat(64))
        val h1 = Monomorphizer.specializedHash(gh1, listOf(intT), emptyList())
        val h2 = Monomorphizer.specializedHash(gh2, listOf(intT), emptyList())
        assertNotEquals(h1, h2)
    }

    @Test
    fun `specializedHash differs by type args`() {
        val gh = Hash("a".repeat(64))
        val h1 = Monomorphizer.specializedHash(gh, listOf(intT), emptyList())
        val h2 = Monomorphizer.specializedHash(gh, listOf(strT), emptyList())
        assertNotEquals(h1, h2)
    }

    @Test
    fun `specializedHash differs by impl bindings`() {
        val gh = Hash("a".repeat(64))
        val ah = Hash("c".repeat(64))
        val h1 = Monomorphizer.specializedHash(gh, listOf(intT), emptyList())
        val h2 = Monomorphizer.specializedHash(
            gh, listOf(intT),
            listOf(AbilityImplRef(ah, Hash("d".repeat(64)), intT))
        )
        assertNotEquals(h1, h2)
    }

    @Test
    fun `specializedHash differs from generic hash itself`() {
        val gh = Hash("a".repeat(64))
        val sh = Monomorphizer.specializedHash(gh, listOf(intT), emptyList())
        assertNotEquals(gh, sh)
    }

    // ---------- run ----------

    @Test
    fun `run specializes a single seed`() {
        val gh = Hash("a".repeat(64))
        val decl = makeIdentityDecl(gh)
        val mono = Monomorphizer(resolveDecl = { if (it == gh) decl else null })

        val req = Monomorphizer.SpecRequest(gh, listOf(intT), emptyList())
        val result = mono.run(listOf(req))

        assertEquals(1, result.specializations.size)
        val sh = result.callSiteRewrites[req]
        assertTrue(sh != null)
        val spec = result.specializations[sh]!!
        assertEquals(gh, spec.genericHash)
        assertEquals(listOf(intT), spec.typeArgs)
        // The specialized lambda should have its 'a → Int substituted.
        assertEquals(MezzeType.FunctionType(intT, intT), spec.specializedType)
    }

    @Test
    fun `run dedupes identical requests`() {
        val gh = Hash("a".repeat(64))
        val decl = makeIdentityDecl(gh)
        val mono = Monomorphizer(resolveDecl = { if (it == gh) decl else null })

        val req1 = Monomorphizer.SpecRequest(gh, listOf(intT), emptyList())
        val req2 = Monomorphizer.SpecRequest(gh, listOf(intT), emptyList())
        val result = mono.run(listOf(req1, req2))

        assertEquals(1, result.specializations.size)
        assertEquals(result.callSiteRewrites[req1], result.callSiteRewrites[req2])
    }

    @Test
    fun `run produces distinct specializations for distinct type args`() {
        val gh = Hash("a".repeat(64))
        val decl = makeIdentityDecl(gh)
        val mono = Monomorphizer(resolveDecl = { if (it == gh) decl else null })

        val rInt = Monomorphizer.SpecRequest(gh, listOf(intT), emptyList())
        val rStr = Monomorphizer.SpecRequest(gh, listOf(strT), emptyList())
        val result = mono.run(listOf(rInt, rStr))

        assertEquals(2, result.specializations.size)
        assertNotEquals(result.callSiteRewrites[rInt], result.callSiteRewrites[rStr])
    }

    @Test
    fun `run skips non-resolvable hashes silently`() {
        val gh = Hash("a".repeat(64))
        val mono = Monomorphizer(resolveDecl = { null })

        val req = Monomorphizer.SpecRequest(gh, listOf(intT), emptyList())
        val result = mono.run(listOf(req))

        assertEquals(0, result.specializations.size)
        assertNull(result.callSiteRewrites[req])
        assertTrue(result.fallbacks.isEmpty()) // Not a fallback — just not specializable
    }

    @Test
    fun `run skips non-generic decls (no type params)`() {
        val gh = Hash("a".repeat(64))
        val monoDecl = TypedLetDecl(
            hash = gh,
            name = "x",
            typeParams = emptyList(),
            value = TypedIntLit(42, intT, loc),
            scheme = TypeScheme(emptyList(), emptyList(), intT),
            isPublic = true,
            loc = loc
        )
        val mono = Monomorphizer(resolveDecl = { if (it == gh) monoDecl else null })

        val req = Monomorphizer.SpecRequest(gh, emptyList(), emptyList())
        val result = mono.run(listOf(req))

        assertEquals(0, result.specializations.size)
    }

    @Test
    fun `run drops to fallback on arity mismatch`() {
        val gh = Hash("a".repeat(64))
        val decl = makeIdentityDecl(gh) // 1 type param
        val mono = Monomorphizer(resolveDecl = { if (it == gh) decl else null })

        val req = Monomorphizer.SpecRequest(gh, listOf(intT, strT), emptyList()) // 2 args
        val result = mono.run(listOf(req))

        assertEquals(0, result.specializations.size)
        assertEquals(listOf(req), result.fallbacks)
    }

    @Test
    fun `run enqueues transitive generic calls`() {
        // outer 'a → calls inner with 'a
        val innerHash = Hash("a".repeat(64))
        val outerHash = Hash("b".repeat(64))
        val innerDecl = makeIdentityDecl(innerHash)
        val tv = TypeVar("'a", 0, 1)
        val varT = MezzeType.VarType(tv)
        // outer body: { x: 'a } -> inner(x) with instantiation typeArgs=['a]
        val outerLambda = TypedLambda(
            params = listOf(TypedParam("x", varT, loc)),
            body = TypedCall(
                function = TypedVar("inner", BindingRef.ByHash(innerHash), MezzeType.FunctionType(varT, varT), loc),
                arg = TypedVar("x", BindingRef.Param(0), varT, loc),
                instantiation = TypeInstantiation(typeArgs = listOf(varT), abilityImpls = emptyList()),
                isTailCall = false,
                type = varT,
                loc = loc
            ),
            captures = emptyList(),
            type = MezzeType.FunctionType(varT, varT),
            loc = loc
        )
        val outerDecl = TypedLetDecl(
            hash = outerHash,
            name = "outer",
            typeParams = listOf(TypeParam("'a", TypeKind.Star)),
            value = outerLambda,
            scheme = TypeScheme(
                typeParams = listOf(TypeParam("'a", TypeKind.Star)),
                abilityConstraints = emptyList(),
                type = MezzeType.FunctionType(varT, varT)
            ),
            isPublic = true,
            loc = loc
        )
        val mono = Monomorphizer(resolveDecl = {
            when (it) { innerHash -> innerDecl; outerHash -> outerDecl; else -> null }
        })

        val req = Monomorphizer.SpecRequest(outerHash, listOf(intT), emptyList())
        val result = mono.run(listOf(req))

        // Two specializations: outer<Int> and inner<Int> (transitively
        // discovered after substitution rewrote the call instantiation).
        assertEquals(2, result.specializations.size)
        assertTrue(result.callSiteRewrites[req] != null)
    }

    @Test
    fun `run hits depth limit and drops to fallback`() {
        // A self-recursive decl that always re-instantiates itself with
        // its own type variable (artificial polymorphic recursion).
        val gh = Hash("a".repeat(64))
        val tv = TypeVar("'a", 0, 1)
        val varT = MezzeType.VarType(tv)
        val listOfA = MezzeType.TypeApplication("List", listOf(varT))
        val recDecl = TypedLetDecl(
            hash = gh,
            name = "rec",
            typeParams = listOf(TypeParam("'a", TypeKind.Star)),
            // body: { x: 'a } -> rec[List 'a](x)  — i.e. call self with a strictly larger type
            value = TypedLambda(
                params = listOf(TypedParam("x", varT, loc)),
                body = TypedCall(
                    // The callee typed at its instantiation, as the type checker writes it: a site
                    // whose type contradicts its instantiation is not trusted (instantiationFitsSite).
                    function = TypedVar("rec", BindingRef.ByHash(gh), MezzeType.FunctionType(listOfA, listOfA), loc),
                    arg = TypedVar("x", BindingRef.Param(0), varT, loc),
                    instantiation = TypeInstantiation(
                        typeArgs = listOf(listOfA),
                        abilityImpls = emptyList()
                    ),
                    isTailCall = false,
                    type = varT,
                    loc = loc
                ),
                captures = emptyList(),
                type = MezzeType.FunctionType(varT, varT),
                loc = loc
            ),
            scheme = TypeScheme(
                typeParams = listOf(TypeParam("'a", TypeKind.Star)),
                abilityConstraints = emptyList(),
                type = MezzeType.FunctionType(varT, varT)
            ),
            isPublic = true,
            loc = loc
        )
        // depth limit 3 so the test runs fast.
        val mono = Monomorphizer(resolveDecl = { if (it == gh) recDecl else null }, maxDepth = 3)

        val req = Monomorphizer.SpecRequest(gh, listOf(intT), emptyList())
        val result = mono.run(listOf(req))

        // Should specialize for Int, List Int, List(List Int), List(List(List Int))
        // (depths 0..3, 4 specializations) and fallback at depth 4.
        assertTrue(result.specializations.size <= 4)
        assertTrue(result.fallbacks.isNotEmpty())
    }

    // ─── #424 closure identity ───────────────────────────────────

    /** Build `{a, x} -> a + <suffix>` — the shape of a fold folder.
     *  Body is deliberately simple, we just need distinguishable
     *  structural content. */
    private fun makeFolderLambda(suffix: Long): TypedLambda {
        val intFn = MezzeType.FunctionType(intT, MezzeType.FunctionType(intT, intT))
        return TypedLambda(
            params = listOf(
                TypedParam("a", intT, loc),
                TypedParam("x", intT, loc),
            ),
            // body = a + <suffix>. We don't need the actual +
            // dispatch to be resolved — a bare literal or a
            // param read is enough to make hashes stable.
            body = TypedIntLit(suffix, intT, loc),
            captures = emptyList(),
            type = intFn,
            loc = loc,
        )
    }

    @Test
    fun `hashClosure equal for structurally identical lambdas`() {
        val a = makeFolderLambda(1)
        val b = makeFolderLambda(1)
        assertEquals(Monomorphizer.hashClosure(a), Monomorphizer.hashClosure(b))
    }

    @Test
    fun `hashClosure differs for different bodies`() {
        val a = makeFolderLambda(1)
        val b = makeFolderLambda(2)
        assertNotEquals(Monomorphizer.hashClosure(a), Monomorphizer.hashClosure(b))
    }

    @Test
    fun `closureArgsAt extracts lambda-literal fields`() {
        // Simulate `fold {init=0, f={a,x}->1}` — one lambda field.
        val recTy = MezzeType.RecordType(
            linkedMapOf(
                "init" to intT,
                "f" to MezzeType.FunctionType(intT, MezzeType.FunctionType(intT, intT)),
            ),
            rowVar = null,
        )
        val arg = com.mezze.language.typedast.TypedRecord(
            entries = listOf(
                com.mezze.language.typedast.TypedRecordEntry.Field("init", TypedIntLit(0, intT, loc), loc),
                com.mezze.language.typedast.TypedRecordEntry.Field("f", makeFolderLambda(1), loc),
            ),
            type = recTy,
            loc = loc,
        )
        val call = TypedCall(
            function = TypedVar("fold", BindingRef.ByHash(Hash("f".repeat(64))), MezzeType.FunctionType(recTy, intT), loc),
            arg = arg,
            instantiation = null,
            isTailCall = false,
            type = intT,
            loc = loc,
        )
        val closures = Monomorphizer.closureArgsAt(call)
        // `init` is an IntLit, not a lambda — skipped. `f` is a lambda.
        assertEquals(setOf("f"), closures.keys)
        assertEquals(Monomorphizer.hashClosure(makeFolderLambda(1)), closures["f"])
    }

    @Test
    fun `closureArgsAt empty for non-record arg`() {
        val call = TypedCall(
            function = TypedVar("id", BindingRef.ByHash(Hash("f".repeat(64))), MezzeType.FunctionType(intT, intT), loc),
            arg = TypedIntLit(42, intT, loc),
            instantiation = null,
            isTailCall = false,
            type = intT,
            loc = loc,
        )
        assertTrue(Monomorphizer.closureArgsAt(call).isEmpty())
    }

    // ─── #424 Piece 2: closureArgs in SpecRequest / Specialization ─

    @Test
    fun `specializedHash differs by closure args`() {
        val gh = Hash("a".repeat(64))
        val h1 = Monomorphizer.specializedHash(gh, listOf(intT), emptyList(), emptyMap())
        val h2 = Monomorphizer.specializedHash(
            gh, listOf(intT), emptyList(),
            mapOf("f" to Hash("e".repeat(64)))
        )
        assertNotEquals(h1, h2)
    }

    @Test
    fun `specializedHash dedupes on same closure hash`() {
        val gh = Hash("a".repeat(64))
        val cHash = Hash("c".repeat(64))
        val h1 = Monomorphizer.specializedHash(
            gh, listOf(intT), emptyList(), mapOf("f" to cHash)
        )
        val h2 = Monomorphizer.specializedHash(
            gh, listOf(intT), emptyList(), mapOf("f" to cHash)
        )
        assertEquals(h1, h2)
    }

    // ─── #424 Piece 3: LambdaSubstitution splices closure body ─

    /** Build a minimal "fold-like" generic decl: `{acc, f} -> f({acc = acc})`.
     *  Not real fold, but exercises the two closure-param usage sites:
     *  a direct call `f({...})` and (elsewhere) a passthrough. */
    private fun makeFoldLikeDecl(hash: Hash): TypedLetDecl {
        val ta = TypeVar("'a", 0, 100)
        val varA = MezzeType.VarType(ta)
        val folderType = MezzeType.FunctionType(
            MezzeType.RecordType(linkedMapOf("acc" to varA), rowVar = null),
            varA
        )
        val recTy = MezzeType.RecordType(
            linkedMapOf("acc" to varA, "f" to folderType),
            rowVar = null
        )
        // body: f { acc = acc } — a direct call to the closure param
        val fVar = TypedVar("f", BindingRef.Param(1), folderType, loc)
        val accVar = TypedVar("acc", BindingRef.Param(0), varA, loc)
        val callArg = com.mezze.language.typedast.TypedRecord(
            entries = listOf(
                com.mezze.language.typedast.TypedRecordEntry.Field("acc", accVar, loc),
            ),
            type = MezzeType.RecordType(linkedMapOf("acc" to varA), rowVar = null),
            loc = loc,
        )
        val call = TypedCall(
            function = fVar,
            arg = callArg,
            instantiation = null,
            isTailCall = false,
            type = varA,
            loc = loc,
        )
        val outer = TypedLambda(
            params = listOf(
                TypedParam("acc", varA, loc),
                TypedParam("f", folderType, loc),
            ),
            body = call,
            captures = emptyList(),
            type = MezzeType.FunctionType(recTy, varA),
            loc = loc,
        )
        return TypedLetDecl(
            hash = hash,
            name = "fold_like",
            typeParams = listOf(TypeParam("'a", TypeKind.Star)),
            value = outer,
            scheme = TypeScheme(
                typeParams = listOf(TypeParam("'a", TypeKind.Star)),
                abilityConstraints = emptyList(),
                type = MezzeType.FunctionType(recTy, varA)
            ),
            isPublic = true,
            loc = loc
        )
    }

    /** A folder `{acc} -> <suffix>`, mirroring how fold's `f` gets called. */
    private fun makeSingleParamFolder(suffix: Long): TypedLambda {
        val fnTy = MezzeType.FunctionType(
            MezzeType.RecordType(linkedMapOf("acc" to intT), rowVar = null),
            intT
        )
        return TypedLambda(
            params = listOf(TypedParam("acc", intT, loc)),
            body = TypedIntLit(suffix, intT, loc),
            captures = emptyList(),
            type = fnTy,
            loc = loc,
        )
    }

    @Test
    fun `Piece 3 splices lambda body inline — no closure-param call left`() {
        // Simulate a Piece-2 seed with closureArgs populated. Piece 3
        // rewrites `f({acc = acc})` inside the specialized body to a
        // `let acc = acc; <folder body>` block — no TypedVar("f") and
        // no TypedCall on `f` should remain.
        val prev = System.getProperty("mezze.mono.closures.override")
        try {
            System.setProperty("mezze.mono.closures.override", "1")
            // Feature flag reads env var (lazy). To test, we call the
            // splice directly rather than going through run().
            val fold = makeFoldLikeDecl(Hash("f".repeat(64)))
            val folder = makeSingleParamFolder(42)
            val body = fold.value // the outer TypedLambda
            val spliced = LambdaSubstitution.substituteClosures(
                (body as TypedLambda).body,
                mapOf("f" to folder),
            )
            // The spliced body must NOT contain a TypedCall where fn is
            // TypedVar("f"), NOR a bare TypedVar("f").
            fun hasClosureRef(e: com.mezze.language.typedast.TypedExpr): Boolean {
                if (e is TypedVar && e.name == "f") return true
                if (e is TypedCall) {
                    val fn = e.function
                    if (fn is TypedVar && fn.name == "f") return true
                }
                var found = false
                e.forEachChild { if (hasClosureRef(it)) found = true }
                return found
            }
            assertTrue(!hasClosureRef(spliced), "spliced body still references closure param `f`: $spliced")
            // Sanity: the folder's literal 42 should appear.
            fun containsIntLit(e: com.mezze.language.typedast.TypedExpr, v: Long): Boolean {
                if (e is TypedIntLit && e.value == v) return true
                var found = false
                e.forEachChild { if (containsIntLit(it, v)) found = true }
                return found
            }
            assertTrue(containsIntLit(spliced, 42), "spliced body missing folder body literal 42: $spliced")
        } finally {
            if (prev != null) System.setProperty("mezze.mono.closures.override", prev)
        }
    }

    @Test
    fun `specializedHash differs by different closures for same field`() {
        val gh = Hash("a".repeat(64))
        val h1 = Monomorphizer.specializedHash(
            gh, listOf(intT), emptyList(), mapOf("f" to Hash("c".repeat(64)))
        )
        val h2 = Monomorphizer.specializedHash(
            gh, listOf(intT), emptyList(), mapOf("f" to Hash("d".repeat(64)))
        )
        assertNotEquals(h1, h2)
    }

    @Test
    fun `closureArgsAt skips non-lambda record fields`() {
        // A record with no lambda fields → empty map.
        val recTy = MezzeType.RecordType(linkedMapOf("x" to intT, "y" to intT), rowVar = null)
        val arg = com.mezze.language.typedast.TypedRecord(
            entries = listOf(
                com.mezze.language.typedast.TypedRecordEntry.Field("x", TypedIntLit(1, intT, loc), loc),
                com.mezze.language.typedast.TypedRecordEntry.Field("y", TypedIntLit(2, intT, loc), loc),
            ),
            type = recTy,
            loc = loc,
        )
        val call = TypedCall(
            function = TypedVar("f", BindingRef.ByHash(Hash("a".repeat(64))), MezzeType.FunctionType(recTy, intT), loc),
            arg = arg,
            instantiation = null,
            isTailCall = false,
            type = intT,
            loc = loc,
        )
        assertTrue(Monomorphizer.closureArgsAt(call).isEmpty())
    }
}
