package repro;

import com.oracle.truffle.api.bytecode.*;
import com.oracle.truffle.api.dsl.*;
import com.oracle.truffle.api.frame.FrameDescriptor;
import com.oracle.truffle.api.nodes.RootNode;

@GenerateBytecode(languageClass = ReproLang.class, 
    enableUncachedInterpreter = true, enableYield = true, enableTagInstrumentation = true,
    storeBytecodeIndexInFrame = true)
public abstract class ReproNoBE extends RootNode implements BytecodeRootNode {
    protected ReproNoBE(ReproLang l, FrameDescriptor fd) { super(l, fd); }

    @Operation static final class Add {
        @Specialization static long doLong(long a, long b) { return a + b; }
    }
    @Operation static final class Less {
        @Specialization static boolean doLong(long a, long b) { return a < b; }
    }
}
