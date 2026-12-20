package com.mezze.interpreter.bytecode

import com.mezze.interpreter.MezzeTestHelper
import com.mezze.interpreter.nodes.builtin.NativeDispatch
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * B-24: a ZERO-PARAMETER native declared scalar-ABI must run scalar.
 *
 * `CallNativeIR.isScalarABI` was read off `argKinds`, which is empty for a native with no
 * parameters, so `datetime::utc {}` (`__native_zone_utc`) — like every zero-parameter native —
 * ran on the record ABI, a MezzeRecord per call behind CallNativeRecord, whatever its
 * declaration said. The record-ABI census found it per element in 16 datetime kernels
 * (2026-12-20). Fixed by `CallNativeIR.scalarNoArgs`, set where the call is lowered.
 *
 * Observed where it matters: `NativeCallCensus.TEST_RECORD_HITS` collects every record-ABI
 * handler invoked, and zone_utc's must not be among them.
 */
class ZeroParamNativeScalarAbiTest {

    @BeforeEach
    fun setUp() {
        com.mezze.language.typechecker.ModuleResolver.clearCache()
        NativeCallCensus.TEST_RECORD_HITS = java.util.concurrent.ConcurrentHashMap.newKeySet()
    }

    @AfterEach
    fun tearDown() {
        NativeCallCensus.TEST_RECORD_HITS = null
    }

    @Test
    fun `datetime utc does not take the record ABI`() {
        val id = MezzeTestHelper.run(
            """
            use std::datetime
            datetime::zone_id { z = datetime::utc {} }
            """.trimIndent())
        assertTrue(id is String && id.isNotEmpty(), "zone id of utc: $id")
        val recordHandler = assertNotNull(NativeDispatch.recordHandlerOf("__native_zone_utc"))
        assertTrue(recordHandler !in NativeCallCensus.TEST_RECORD_HITS!!,
            "datetime::utc {} called __native_zone_utc through the record ABI (B-24)")
    }
}
