package com.mezze.interpreter.nodes.continuation;

import com.oracle.truffle.api.interop.TruffleObject;

/**
 * What {@code cont.park { on, set }} hands the task machine: {@code ContBinding}'s park
 * function builds one and passes it to {@code TaskMachine.park}, which blocks the calling
 * carrier until the request is satisfied and returns the {@code ParkOutcome} as the value
 * of the {@code park} call. Nothing is captured or propagated: the op body simply resumes
 * on the same carrier.
 *
 * <p>{@code on} is the {@code ParkOn} (promises, predicates, or immediately). {@code set}
 * (the {@code WaitSet}) is carried but not yet read by the machine; per-primitive wake
 * order is kept by {@code WaitQueue} + {@code wait_on} instead.
 *
 * <p>Userland never sees this object.
 */
public final class ParkRequest implements TruffleObject {
    public final Object on;
    public final Object set;

    public ParkRequest(Object on, Object set) {
        this.on = on;
        this.set = set;
    }

    @Override
    public String toString() {
        return "ParkRequest(on=" + on + ", set=" + set + ")";
    }
}
