#!/usr/bin/env python3
"""Generate perf/mechanisms.md from perf/mechanisms.tsv and the interpreter.

THE CORE PEER OF perf-status.py. That script's denominator is the stdlib's own
`pub let` declarations, so the stdlib page cannot drift from the code. This one's
denominator is the Bytecode DSL's `@Operation` classes — every core operation
the compiler can emit — read out of the interpreter source for the same reason:
an operation added to the language shows up here as UNMEASURED without anyone
having to remember it, and one that is deleted stops being counted.

Three states per operation, as in the stdlib pages: a number, `—` for an
operation some bench reaches but nobody has a number for, and **UNMEASURED**.
"""
import os
import re
from collections import defaultdict

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))

# Where the inventory comes from. Both files carry @Operation classes.
SOURCES = [
    "interpreter/src/main/java/com/mezze/interpreter/bytecode/MezzeBytecodeRootNode.java",
    "interpreter/src/main/java/com/mezze/interpreter/bytecode/YieldDispatch.java",
]

# Families, by the FIRST matching rule — ordered, because `CallNative*` has to
# win over `Call*` and `TailCall*` over both. The point of grouping is that a
# reader asking "what does a call cost" should not have to scan 143 rows.
FAMILIES = [
    ("Native call ABI", lambda n: n.startswith("CallNative")),
    ("Tail calls", lambda n: n.startswith("TailCall")),
    ("Calls", lambda n: n.startswith("Call") or n in ("MonomorphicCall",)),
    ("Effects and handlers", lambda n: n.startswith("Perform")
        or "Handler" in n or n in ("EffectBinding", "UnwrapAbortValue")),
    ("Suspension and continuations", lambda n: "Suspend" in n
        or n in ("AutoForceIfSuspended", "DriveParked")),
    ("Records", lambda n: "Record" in n or n == "ReadFieldByName"),
    ("Variants", lambda n: "Variant" in n or n == "UnwrapSinglePayload"),
    ("Fused loops and pipelines", lambda n: n.startswith("Fused")
        or n == "CompiledForRange"),
    ("Inline container operations", lambda n: n.startswith("Inline")
        and not n.startswith("InlineString") and not n.startswith("InlineScalar")),
    ("Inline string operations", lambda n: n.startswith("InlineString")),
    ("Seq and list building", lambda n: "Builder" in n or n.startswith("MakeSeq")
        or n.startswith("Seq") or n.startswith("List")),
    ("Constants and locals", lambda n: n.startswith("Load")
        or n.startswith("Read") or n == "RegisterGlobal"),
    ("Lambdas and closures", lambda n: "Lambda" in n or "Closure" in n),
    ("Strings and interpolation", lambda n: "Interpolate" in n
        or n == "MatchStringInterp" or n == "ArrayGetString"),
    ("Everything else", lambda n: True),
]


def operations():
    """The @Operation classes, which is the inventory."""
    out = []
    for rel in SOURCES:
        p = os.path.join(ROOT, rel)
        if not os.path.exists(p):
            continue
        with open(p, encoding="utf-8") as fh:
            src = fh.read()
        # @Operation, any further annotations, then the class name. Non-greedy
        # and brace-free so it cannot run past the class it belongs to.
        out += re.findall(r"@Operation\b(?:[^{};]*?)\bclass\s+([A-Za-z0-9_]+)",
                          src, re.S)
        # AND THE PROXIES, which the first version of this missed — twenty of
        # them, including every arithmetic and comparison operation in the
        # language. `@OperationProxy(value = DirectAddNode.class, name =
        # "DirectAdd")` declares an operation just as surely as an inner class
        # does, and `a + b` is lowered through DirectAdd while the AddLong inner
        # class is superseded and emitted nowhere. Leaving them out put the
        # denominator at 143 when it is 163, and briefly had the generated page
        # showing AddLong with five numbers AND listed as having no emit site —
        # a contradiction that was the mapping's fault and the scan's together.
        for m in re.finditer(r"@OperationProxy\s*\(([^)]*)\)", src, re.S):
            body = m.group(1)
            named = re.search(r'name\s*=\s*"([A-Za-z0-9_]+)"', body)
            if named:
                out.append(named.group(1))
            else:
                cls = re.search(r"value\s*=\s*([A-Za-z0-9_.]+?)(?:Node)?\.class", body)
                if cls:
                    out.append(cls.group(1).split(".")[-1])
    return sorted(set(out))


def measured():
    out = defaultdict(list)
    p = os.path.join(ROOT, "perf/mechanisms.tsv")
    if not os.path.exists(p):
        return out
    with open(p, encoding="utf-8") as fh:
        for line in fh:
            line = line.rstrip("\n")
            if not line.strip() or line.startswith("#"):
                continue
            f = line.split("\t")
            if len(f) < 7:
                continue
            out[f[0]].append({"regime": f[1], "ps": int(f[2]), "n": f[3],
                              "per": f[4], "bench": f[5], "date": f[6]})
    return out


def emitted():
    """Which operations the emitter actually has a site for.

    An operation with no emit site is dead weight rather than unmeasured, and
    the two should not look the same.

    BOTH BUILDER FORMS, which the first version of this got wrong: the Bytecode
    DSL generates `beginX()`/`endX()` for an operation that takes child
    operands and a single `emitX()` for one that does not. Scanning only for
    `begin` reported `Perform`, `PushHandlerChain`, `LoadLongConstant` and
    `AddLong` as having no emit site — operations the language cannot run
    without. A generated page asserting that is worse than no page.
    """
    out = set()
    p = os.path.join(ROOT,
                     "interpreter/src/main/java/com/mezze/interpreter/bytecode/BytecodeCompiler.java")
    if os.path.exists(p):
        with open(p, encoding="utf-8") as fh:
            src = fh.read()
        for pat in (r"\bbegin([A-Z][A-Za-z0-9_]*)\s*\(",
                    r"\bemit([A-Z][A-Za-z0-9_]*)\s*\("):
            out |= set(re.findall(pat, src))
    return out


def fmt(n):
    return "{:,}".format(n).replace(",", " ")


def main():
    ops, mea, emi = operations(), measured(), emitted()
    n_num = sum(1 for o in ops if mea.get(o))
    n_emit = sum(1 for o in ops if o in emi)

    L = ["<!-- GENERATED by scripts/mech-status.py — do not edit.",
         "     Operations are the @Operation classes of the Bytecode DSL;",
         "     numbers come from perf/mechanisms.tsv. -->", "",
         "# Mechanisms — what the language's own operations cost", "",
         "The core peer of the stdlib pages. `perf/coverage.tsv` can only",
         "account for costs that belong to a module; most of what a program",
         "pays is not in a module — how a call is made, how an effect is",
         "dispatched, whether an allocation escapes. Those live here.",
         "",
         "The inventory is the interpreter's own `@Operation` classes, so it",
         "cannot drift from the code: an operation added to the language",
         "appears below as **UNMEASURED** without anyone remembering it.",
         "",
         "`%d operations · %d with an emit site · %d with a number`"
         % (len(ops), n_emit, n_num),
         "",
         "An operation's cost is not one number, so a row carries its REGIME.",
         "A record that does not escape costs 432 ps and the same record",
         "carried through a loop phi costs 3 994 — both `MakeSingleFieldRecord`.",
         ""]

    seen = set()
    for title, pred in FAMILIES:
        fam = [o for o in ops if o not in seen and pred(o)]
        seen |= set(fam)
        if not fam:
            continue
        with_num = sum(1 for o in fam if mea.get(o))
        L += ["## %s (%d of %d numbered)" % (title, with_num, len(fam)), "",
              "| operation | regime | ps/op | elems | bench |",
              "|---|---|---|---|---|"]
        for o in fam:
            rows = mea.get(o)
            if rows:
                for r in rows:
                    per = max(1, int(r["per"]))
                    L.append("| `%s` | %s | %s | %s | %s |"
                             % (o, r["regime"], fmt(r["ps"]),
                                per if per > 1 else "", r["bench"]))
            elif o in emi:
                L.append("| `%s` | — | | | emitted, no number |" % o)
            else:
                L.append("| `%s` | **UNMEASURED** | | | no emit site found |" % o)
        L.append("")

    # The ones no emit site reaches. NOT labelled dead: several are plausibly
    # superseded by a narrower sibling (`Perform` by `PerformD`,
    # `PushHandlerChain` by its Simple/Scoped forms, `CallByHash` by the
    # CallDirect family), and a few could be emitted somewhere this scan does
    # not look. Printed as a question rather than a verdict, because an
    # operation the language cannot run without appearing here would mean the
    # SCAN is wrong — which is how the first version of this file read, before
    # it learned about `emitX()`.
    orphans = [o for o in ops if o not in emi]
    if orphans:
        L += ["## No emit site found in BytecodeCompiler (%d)" % len(orphans), "",
              "Worth resolving, not worth assuming. Either these are superseded",
              "by a narrower sibling and are dead weight in the DSL, or they are",
              "reached some way this scan does not see — and the second case",
              "means the counts above are wrong.", "",
              ", ".join("`%s`" % o for o in orphans), ""]

    out = os.path.join(ROOT, "perf/mechanisms.md")
    with open(out, "w", encoding="utf-8") as fh:
        fh.write("\n".join(L))
    print("%d operations, %d with an emit site, %d with a number"
          % (len(ops), n_emit, n_num))


if __name__ == "__main__":
    main()
