package repro;

import com.oracle.truffle.api.*;
import com.oracle.truffle.api.bytecode.*;
import com.oracle.truffle.api.frame.VirtualFrame;
import com.oracle.truffle.api.nodes.RootNode;
import com.oracle.truffle.api.instrumentation.ProvidedTags;

@TruffleLanguage.Registration(id = "repro", name = "repro")
@ProvidedTags({com.oracle.truffle.api.instrumentation.StandardTags.StatementTag.class, com.oracle.truffle.api.instrumentation.StandardTags.RootTag.class, com.oracle.truffle.api.instrumentation.StandardTags.RootBodyTag.class})
public final class ReproLang extends TruffleLanguage<Object> {
    @Override protected Object createContext(Env env) { return new Object(); }

    /** Source text: "be N" or "nobe N". Program: sum=0; i=0; while (i<N) { t = i*2; sum = sum + t; yield i; i = i+1 } return sum */
    @Override protected CallTarget parse(ParsingRequest request) {
        String[] p = request.getSource().getCharacters().toString().trim().split(" ");
        boolean be = p[0].equals("be");
        long n = Long.parseLong(p[1]);
        BytecodeParser<?> parser = null;
        RootNode inner;
        if (be) {
            ReproBE rb = ReproBEGen.create(this, BytecodeConfig.DEFAULT, b -> build(b, n)).getNode(0);
            if (System.getProperty("thr0") != null) rb.getBytecodeNode().setUncachedThreshold(0);
            inner = rb;
        } else {
            inner = ReproNoBEGen.create(this, BytecodeConfig.DEFAULT, b -> build(b, n)).getNode(0);
        }
        CallTarget innerTarget = inner.getCallTarget();
        return new Driver(this, innerTarget).getCallTarget();
    }

    static void build(Object bo, long n) {
        if (bo instanceof ReproBEGen.Builder b) {
            b.beginRoot();
            BytecodeLocal sum = b.createLocal(), i = b.createLocal(), t = b.createLocal();
            b.beginStoreLocal(sum); b.emitLoadConstant(0L); b.endStoreLocal();
            b.beginStoreLocal(i); b.emitLoadConstant(0L); b.endStoreLocal();
            b.beginWhile();
              b.beginLess(); b.emitLoadLocal(i); b.emitLoadConstant(n); b.endLess();
              b.beginBlock();
                b.beginStoreLocal(t); b.beginAdd(); b.emitLoadLocal(i); b.emitLoadLocal(i); b.endAdd(); b.endStoreLocal();
                b.beginStoreLocal(sum); b.beginAdd(); b.emitLoadLocal(sum); b.emitLoadLocal(t); b.endAdd(); b.endStoreLocal();
                b.beginYield(); b.emitLoadLocal(i); b.endYield();
                b.beginStoreLocal(i); b.beginAdd(); b.emitLoadLocal(i); b.emitLoadConstant(1L); b.endAdd(); b.endStoreLocal();
              b.endBlock();
            b.endWhile();
            b.beginReturn(); b.emitLoadLocal(sum); b.endReturn();
            b.endRoot();
        } else {
            ReproNoBEGen.Builder b = (ReproNoBEGen.Builder) bo;
            b.beginRoot();
            BytecodeLocal sum = b.createLocal(), i = b.createLocal(), t = b.createLocal();
            b.beginStoreLocal(sum); b.emitLoadConstant(0L); b.endStoreLocal();
            b.beginStoreLocal(i); b.emitLoadConstant(0L); b.endStoreLocal();
            b.beginWhile();
              b.beginLess(); b.emitLoadLocal(i); b.emitLoadConstant(n); b.endLess();
              b.beginBlock();
                b.beginStoreLocal(t); b.beginAdd(); b.emitLoadLocal(i); b.emitLoadLocal(i); b.endAdd(); b.endStoreLocal();
                b.beginStoreLocal(sum); b.beginAdd(); b.emitLoadLocal(sum); b.emitLoadLocal(t); b.endAdd(); b.endStoreLocal();
                b.beginYield(); b.emitLoadLocal(i); b.endYield();
                b.beginStoreLocal(i); b.beginAdd(); b.emitLoadLocal(i); b.emitLoadConstant(1L); b.endAdd(); b.endStoreLocal();
              b.endBlock();
            b.endWhile();
            b.beginReturn(); b.emitLoadLocal(sum); b.endReturn();
            b.endRoot();
        }
    }

    /** Resumes the inner root until it returns: the Mezze YieldDriver shape. */
    static final class Driver extends RootNode {
        final CallTarget inner;
        Driver(TruffleLanguage<?> l, CallTarget inner) { super(l); this.inner = inner; }
        @Override public Object execute(VirtualFrame f) { return drive(inner); }
        @CompilerDirectives.TruffleBoundary
        static Object drive(CallTarget inner) {
            Object r = inner.call();
            while (r instanceof ContinuationResult c) r = c.continueWith(null);
            return r;
        }
    }
}
