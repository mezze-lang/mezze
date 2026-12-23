package com.mezze.interpreter.nodes.continuation;

/**
 * What a suspended root is resumed with when the root it was waiting on THREW instead of returning.
 *
 * <p>A parked task is a chain of suspended roots, each waiting at the call that suspended. The resume
 * driver runs the innermost and hands its value to the next one up. An exception has no such path: it
 * left the driver, so the `perform` blocks and catch branches of every root above the innermost were
 * skipped. An abort raised in an op body after a park (an inherited handler re-performed at `await`)
 * never reached the block it ends, and any failure there passed its enclosing handlers by.
 *
 * <p>So the driver resumes the next root with this, and that root's call site throws {@link #thrown}
 * where the call is ({@code RethrowIfResumeThrow} after each propagating Yield), inside its own blocks.
 * Never reaches user code: the only site that receives it rethrows.
 */
public final class ResumeThrow {
    public final Throwable thrown;
    public ResumeThrow(Throwable thrown) { this.thrown = thrown; }
}
