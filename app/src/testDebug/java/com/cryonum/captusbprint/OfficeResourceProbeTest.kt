package com.cryonum.captusbprint

import com.cryonum.captusbprint.office.OfficeConversionFailure
import com.cryonum.captusbprint.office.OfficeFailure
import com.cryonum.captusbprint.office.OfficeObservation
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class OfficeResourceProbeTest {
    @Test fun matchingReasonInTheWrongPhaseIsStillAFailure() {
        for (reason in listOf(OfficeFailure.NO_SPACE, OfficeFailure.MEMORY_LIMIT, OfficeFailure.FILE_LIMIT)) {
            val error = OfficeConversionFailure(reason)
            for (started in listOf(false, true)) {
                verifyResourceFailure(reason, error, started, started)
                assertThrows(ResourceProbeMismatch::class.java) {
                    verifyResourceFailure(reason, error, !started, started)
                }
            }
        }
    }

    @Test fun failedProbeRetainsReasonAndObservationWithoutPrivateExceptionText() {
        fun mismatch(error: Throwable?) = assertThrows(ResourceProbeMismatch::class.java) {
            verifyResourceFailure(OfficeFailure.NO_SPACE, error, expectDispatch = true, dispatched = true)
        }.detail
        val detail = mismatch(OfficeConversionFailure(OfficeFailure.RESOURCE_OBSERVATION,
            observation = OfficeObservation.CLEANUP))
        assertTrue(detail.contains("expected=NO_SPACE actual=RESOURCE_OBSERVATION observation=CLEANUP"))
        assertTrue(mismatch(null).contains("actual=NO_FAILURE"))
        assertFalse(mismatch(IllegalStateException("private file path")).contains("private file path"))
    }
}
