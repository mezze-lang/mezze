package com.mezze.interpreter.bytecode;

import com.mezze.interpreter.runtime.MezzeLanguage;
import com.oracle.truffle.api.CompilerDirectives;
import com.oracle.truffle.api.frame.FrameDescriptor;
import com.oracle.truffle.api.frame.VirtualFrame;
import com.oracle.truffle.api.nodes.RootNode;

/**
 * What stands in a dictionary slot the caller did not fill: a function that, when the operation is asked of it,
 * says no dictionary was supplied.
 *
 * <p>Which impl an ability operation runs is decided where the program is compiled, from the types — never here.
 * This node used to hold a table from an operation's NAME (`add`, `eq`, `lt`, `hash`, …) to arithmetic and
 * comparison on the runtime's primitives, and answered a missing dictionary from it. That was a dispatch on a name
 * string: an operation of a user's ability that happened to be called `add` got Int addition, and a value whose type
 * wrote its own `Eq` was compared by its representation, with no sign that anything had been skipped. There is no
 * table now. A slot nobody filled is a defect in the compiler, reported at the first use of the slot.
 *
 * <p>The slot is filled rather than left empty because a dictionary that is never asked for costs nothing: an impl
 * over two variables, one of which no value can have at this use, holds a slot nothing reads.
 */
public final class MissingDictionaryRootNode extends RootNode {

    /** The parameter the dictionary was to arrive in: named in the message, and for nothing else. */
    private final String slot;

    public MissingDictionaryRootNode(MezzeLanguage lang, String slot) {
        super(lang, FrameDescriptor.newBuilder().build());
        this.slot = slot;
    }

    @Override
    public Object execute(VirtualFrame frame) {
        throw missing();
    }

    @CompilerDirectives.TruffleBoundary
    private RuntimeException missing() {
        return CompilerDirectives.shouldNotReachHere(
            "no dictionary was supplied for ability operation `" + operation() + "`. "
                + "The call site should have passed one, chosen from the types there. "
                + "This is a compiler defect, not a problem with the program.");
    }

    /** The operation as a reader knows it, for the message alone. */
    private String operation() {
        String op = com.mezze.language.ast.MagicParams.INSTANCE.dictMethodOf(slot);
        return op == null ? slot : op;
    }

    @Override
    public String getName() {
        return "__missing_dictionary";
    }
}
