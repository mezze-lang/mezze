package com.mezze.interpreter.runtime;

import com.mezze.datastructures.list.MezzeList;
import com.mezze.datastructures.seq.MezzeSeq;
import com.mezze.interpreter.values.MezzeRecord;
import com.mezze.interpreter.values.MezzeVariant;
import com.mezze.language.truffleir.PrintType;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What a native's answer is held to under contract mode: each shape its declared type can have, met and broken. */
class NativeContractTest {
    private static final PrintType INT = new PrintType.Scalar(PrintType.ScalarKind.Int);
    private static final PrintType STR = new PrintType.Scalar(PrintType.ScalarKind.Str);

    private static String check(Object value, PrintType shape) {
        return NativeContract.mismatch(value, shape, java.util.Map.of(), 0);
    }

    @Test
    void scalarsAreTheirRuntimeClasses() {
        assertNull(check(5L, INT));
        assertNotNull(check("5", INT));
        assertNull(check(true, new PrintType.Scalar(PrintType.ScalarKind.Bool)));
        assertNull(check("é", new PrintType.Scalar(PrintType.ScalarKind.Char)));
        assertNotNull(check("ab", new PrintType.Scalar(PrintType.ScalarKind.Char)));
        assertNotNull(check(-1L, new PrintType.Scalar(PrintType.ScalarKind.Nat)), "a Nat is never negative");
    }

    @Test
    void aRecordHasExactlyItsFieldsAtTheirTypes() {
        PrintType shape = new PrintType.Record(List.of(new PrintType.Field("path", new PrintType.MzSeq(STR)), new PrintType.Field("n", INT)));
        assertNull(check(MezzeRecord.fromFields(new String[]{"path", "n"}, new Object[]{MezzeSeq.empty(), 1L}), shape));
        String why = check(MezzeRecord.fromFields(new String[]{"path", "n"}, new Object[]{MezzeList.empty(), 1L}), shape);
        assertNotNull(why, "a List where a Seq is declared");
        assertTrue(why.startsWith("field path"), why);
        assertNotNull(check(MezzeRecord.fromFields(new String[]{"path"}, new Object[]{MezzeSeq.empty()}), shape), "a field missing");
    }

    @Test
    void aSeqIsEitherRepresentationAndItsElementsAreChecked() {
        PrintType shape = new PrintType.MzSeq(INT);
        assertNull(check(new Object[]{1L, 2L}, shape));
        assertNull(check(MezzeSeq.fromArray(new Object[]{1L}), shape));
        assertNotNull(check(new Object[]{"one"}, shape));
    }

    @Test
    void aVariantIsOneOfItsConstructorsWithItsPayload() {
        PrintType option = new PrintType.Variant(List.of(
            new PrintType.Arm("Some", new PrintType.Record(List.of(new PrintType.Field("val", INT)))),
            new PrintType.Arm("None", null)));
        assertNull(check(MezzeVariant.none(), option));
        assertNull(check(MezzeVariant.some(3L), option));
        assertNotNull(check(MezzeVariant.some("3"), option));
        assertNotNull(check(MezzeVariant.ok(3L), option), "Ok is not one of Option's constructors");
    }

    @Test
    void whatTheTypeLeavesOpenIsNotChecked() {
        assertNull(check("anything", PrintType.Dynamic.INSTANCE));
    }
}
