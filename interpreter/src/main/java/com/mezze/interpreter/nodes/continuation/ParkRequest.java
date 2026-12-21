package com.mezze.interpreter.nodes.continuation;

import com.oracle.truffle.api.interop.TruffleObject;

/**
 * What {@code cont.park { on }} hands the task machine: {@code ContBinding}'s park
 * function builds one and passes it to {@code TaskMachine.park}, which blocks the calling
 * carrier until the request is satisfied and returns the {@code ParkOutcome} as the value
 * of the {@code park} call. Nothing is captured or propagated: the op body simply resumes
 * on the same carrier.
 *
 * <p>{@code on} is the {@code ParkOn} (promises, predicates, or immediately), or a host
 * wait. Wake order is the primitive's, not the machine's: a channel or mutex keeps its own
 * {@code WaitQueue} and parks on {@code wait_on}.
 *
 * <p>Userland never sees this object.
 */
public final class ParkRequest implements TruffleObject {
    public final Object on;

    public ParkRequest(Object on) {
        this.on = on;
    }

    @Override
    public String toString() {
        return "ParkRequest(on=" + on + ")";
    }
}
