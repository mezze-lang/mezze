// THE HOST BASELINE FOR INTEROP. Mezze's target is the HOST doing the same
// crossing itself, not another guest (user, 2026-12-16: "i mean running jvm interop
// vs pure jvm ... same running js interop js graaljs directly").
//
// perf/areas/polyglot.md compared Mezze-to-JVM against Mezze-to-JS, which prices
// one guest against another and says nothing about OUR layer's tax. This file
// supplies the two comparands that do:
//
//   FLOOR     — plain Java doing the work directly (k1, k2). The total interop tax.
//   PROTOCOL  — Java driving the SAME Truffle interop protocol through the polyglot
//               API (k3-k6). The gap between this and Mezze is OURS; the gap between
//               this and the floor is Truffle's and not ours to remove.
//
// Run through run_polyglot.sh, which assembles the classpath (GraalJS is not in the
// gradle cache — its jars are bundled in bench/cases/polyglot_interop/.build/lib)
// and passes the same JVM options the Mezze launcher uses, INCLUDING
// truffle-runtime: without it Truffle falls back to an interpreted runtime with no
// JIT, which would hand the baseline a loss it has not earned.
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Value;

public final class PolyglotBaseline {

    // The floors must DEPEND ON THE LOOP VARIABLE or C2 folds them: the first
    // version read 0.0 ns/iter for both, which is the "it was deleted" floor.
    /** 1. FLOOR — a static field read in plain Java. */
    static long directField(long n) {
        long acc = 0;
        for (long i = n; i > 0; i--) acc += (Integer.MAX_VALUE - i) / 1000000;
        return acc;
    }

    /** 2. FLOOR — a static method call in plain Java. */
    static long directInvoke(long n) {
        long acc = 0;
        for (long i = n; i > 0; i--) acc += Math.abs((int) -i);
        return acc;
    }

    private static Context ctx;
    private static Value hostInteger, hostMath, jsObj, jsFn, jsArr;
    private static Value pyObj, pyGetattr, pyName;
    private static Value np, npX;

    private static void setup() {
        // NUMPY_PATH: the directory `mez sync` installed pip packages into
        // (<case>/.deps/python). Set for the numpy rows only, so the other rows run in
        // exactly the context they always did.
        String numpyPath = System.getenv("NUMPY_PATH");
        Context.Builder cb = Context.newBuilder().allowAllAccess(true);
        if (numpyPath != null && !numpyPath.isEmpty()) {
            cb.allowExperimentalOptions(true).option("python.PythonPath", numpyPath);
        }
        ctx = cb.build();
        // `asValue(Class)` exposes the INSTANCE members plus a `static` view; the
        // statics live under that view. Mezze's `Jvm.class` calls
        // `env.lookupHostSymbol`, which returns exactly this static symbol, so
        // this is the matched receiver and the per-iteration cost is ONE member
        // read, not two.
        hostInteger = ctx.asValue(Integer.class).getMember("static");
        hostMath = ctx.asValue(Math.class).getMember("static");
        try {
            jsObj = ctx.eval("js", "({ x: 42 })");
            jsFn = ctx.eval("js", "(function (v) { return v + 1; })");
            jsArr = ctx.eval("js", "(function(){ const a = []; for (let i=0;i<1000;i++) a.push(i); return a; })()");
        } catch (Exception e) {
            jsObj = null; jsFn = null; jsArr = null;   // no JS language on the classpath
        }
        try {
            // THE HOST COMPARAND FOR PYTHON. Mezze's python interop had no baseline at
            // all: it was only ever compared against mezze's OWN jvm interop, which says
            // nothing about how fast GraalPy can go. This is Java driving GraalPy through
            // the same polyglot API.
            //
            // CAVEAT, recorded because it flatters us: `getMember` here is interop
            // readMember, while mezze-python's `attr` deliberately routes through
            // `getattr` so it also resolves on primitives (a python str has no interop
            // members but does have methods). So this is the FLOOR for an attribute read,
            // not a like-for-like of the same semantics.
            pyObj = ctx.eval("python", "type('O',(object,),{'v':7,'get':lambda s: 7})()");
            // THE PROVIDER'S OWN ROUTE, host-side. mezze-python's `attr` does not use
            // interop readMember at all: it executes `lambda o, n: getattr(o, n)` so the
            // read also resolves on primitives. Row 8 (getMember) is therefore NOT
            // like-for-like. This row runs the IDENTICAL lambda from Java, so row 10
            // against mezze's hoisted row says whether the cost is the provider's design
            // or our wrapper — the only comparison that can apportion the 594 ns left
            // after eval_in (441) and box_str (72) are hoisted out.
            pyGetattr = ctx.eval("python", "lambda o, n: getattr(o, n)");
            pyName = ctx.eval("python", "'v'");
            if (numpyPath != null && !numpyPath.isEmpty()) {
                // The host side of bench/cases/polyglot_numpy: the same numpy, driven
                // from Java through the polyglot API.
                np = ctx.eval("python", "__import__('numpy')");
                npX = ctx.eval("python", "16.0");
            }
        } catch (Throwable t) {
            pyObj = null;                            // no GraalPy on the classpath
        }
    }

    /** 3. PROTOCOL — host member read, the peer of Mezze's `get` + `int` (174 ns). */
    static long hostMember(long n) {
        long acc = 0;
        for (long i = n; i > 0; i--) acc += hostInteger.getMember("MAX_VALUE").asInt() / 1000000;
        return acc;
    }

    /** 4. PROTOCOL — host invoke, the peer of Mezze's `method` + `int` (410 ns). */
    static long hostInvoke(long n) {
        long acc = 0;
        for (long i = n; i > 0; i--) acc += hostMath.invokeMember("abs", -7).asInt();
        return acc;
    }

    /** 5. PROTOCOL — JS member read, the peer of Mezze's read (176 ns). */
    static long jsMember(long n) {
        long acc = 0;
        for (long i = n; i > 0; i--) acc += jsObj.getMember("x").asInt();
        return acc;
    }

    /** 6. PROTOCOL — JS function call, the peer of Mezze's invoke (286 ns). */
    static long jsInvoke(long n) {
        long acc = 0;
        for (long i = n; i > 0; i--) acc += jsFn.execute(7).asInt();
        return acc;
    }

    /** 7. PROTOCOL — JS array element read, per element; peer of Mezze's FINE row. */
    static long jsArrayFine(long n) {
        long acc = 0;
        for (long r = n; r > 0; r--)
            for (int i = 0; i < 1000; i++) acc += jsArr.getArrayElement(i).asInt();
        return acc;
    }

    static long pyMember(long n) {
        if (pyObj == null) return -1;
        long acc = 0;
        for (long i = n; i > 0; i--) acc += pyObj.getMember("v").asInt();
        return acc;
    }

    static long pyInvoke(long n) {
        if (pyObj == null) return -1;
        long acc = 0;
        for (long i = n; i > 0; i--) acc += pyObj.invokeMember("get").asInt();
        return acc;
    }

    static long pyGetattrLambda(long n) {
        if (pyGetattr == null) return -1;
        long acc = 0;
        for (long i = n; i > 0; i--) acc += pyGetattr.execute(pyObj, pyName).asInt();
        return acc;
    }

    /** numpy row 1: one call, a million-element reduction inside numpy. */
    static long npBig(long n) {
        if (np == null) return -1;
        long acc = 0;
        for (long i = n; i > 0; i--) acc += (long) np.invokeMember("arange", 1000000).invokeMember("sum").invokeMember("item").asDouble() / 1000000;
        return acc;
    }

    /** numpy row 2: a scalar ufunc per iteration — the crossing is the cost. */
    static long npSqrt(long n) {
        if (np == null) return -1;
        long acc = 0;
        for (long i = n; i > 0; i--) acc += (long) np.invokeMember("sqrt", npX).invokeMember("item").asDouble();
        return acc;
    }

    /** numpy row 3: 1000 ints into an array in one crossing, reduced, one long back. */
    static long npBulk(long n) {
        if (np == null) return -1;
        long[] xs = new long[1000];
        for (int i = 0; i < 1000; i++) xs[i] = i;
        Value hostArr = ctx.asValue(xs);
        long acc = 0;
        for (long i = n; i > 0; i--) acc += (long) np.invokeMember("array", hostArr).invokeMember("sum").invokeMember("item").asDouble();
        return acc;
    }

    public static void main(String[] args) {
        int k = args.length > 0 ? Integer.parseInt(args[0]) : 1;
        long n = args.length > 1 ? Long.parseLong(args[1]) : 2_000_000L;
        setup();
        String label;
        java.util.function.LongUnaryOperator f;
        switch (k) {
            case 1 -> { label = "1 FLOOR  direct field "; f = PolyglotBaseline::directField; }
            case 2 -> { label = "2 FLOOR  direct invoke"; f = PolyglotBaseline::directInvoke; }
            case 3 -> { label = "3 PROTO  host getMember"; f = PolyglotBaseline::hostMember; }
            case 4 -> { label = "4 PROTO  host invokeMember"; f = PolyglotBaseline::hostInvoke; }
            case 5 -> { label = "5 PROTO  js getMember "; f = PolyglotBaseline::jsMember; }
            case 6 -> { label = "6 PROTO  js execute   "; f = PolyglotBaseline::jsInvoke; }
            case 7 -> { label = "7 PROTO  js array FINE"; f = PolyglotBaseline::jsArrayFine; }
            case 8 -> { label = "8 PROTO  py getMember "; f = PolyglotBaseline::pyMember; }
            case 9 -> { label = "9 PROTO  py invokeMemb"; f = PolyglotBaseline::pyInvoke; }
            case 10 -> { label = "10 PROTO py getattr λ "; f = PolyglotBaseline::pyGetattrLambda; }
            case 11 -> { label = "11 numpy arange.sum   "; f = PolyglotBaseline::npBig; }
            case 12 -> { label = "12 numpy sqrt scalar  "; f = PolyglotBaseline::npSqrt; }
            case 13 -> { label = "13 numpy 1000->array  "; f = PolyglotBaseline::npBulk; }
            default -> { System.out.println("usage: PolyglotBaseline <1-7> <n>"); return; }
        }
        if (k >= 5 && jsObj == null) {
            System.out.println(label + "  SKIPPED — no JS language on the classpath");
            return;
        }
        long checksum = 0;
        for (int w = 0; w < 3; w++) checksum = f.applyAsLong(n);
        long best = Long.MAX_VALUE;
        for (int r = 0; r < 3; r++) {
            long t0 = System.nanoTime();
            checksum = f.applyAsLong(n);
            long dt = System.nanoTime() - t0;
            if (dt < best) best = dt;
        }
        // ns/iter, the unit polyglot.md reports, so the two are comparable without
        // arithmetic at the reader's end. k7 divides by elements, not iterations.
        long units = (k == 7) ? n * 1000 : n;
        System.out.printf("%s %8.1f ns/iter  sum=%d%n", label, (double) best / units, checksum);
    }
}
