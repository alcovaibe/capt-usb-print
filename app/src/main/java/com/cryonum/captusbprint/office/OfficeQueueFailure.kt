package com.cryonum.captusbprint.office

import java.util.concurrent.CancellationException

/** Map only known queue contract codes. Never echo the original exception text. */
internal fun queueFailure(error: Throwable): OfficeFailure {
    if (error is CancellationException) return OfficeFailure.CANCELLED
    if (error is IllegalStateException) when (error.message) {
        "Queue full", "QUEUE_FULL" -> return OfficeFailure.QUEUE_FULL
        "QUEUE_HISTORY_FULL" -> return OfficeFailure.QUEUE_HISTORY_FULL
        "QUEUE_STORAGE_LIMIT" -> return OfficeFailure.QUEUE_STORAGE_LIMIT
        "DUPLICATE_PRINT_INTENT", "DUPLICATE_SUBMISSION" -> return OfficeFailure.QUEUE_DUPLICATE
        "INTAKE_INTERRUPTED" -> return OfficeFailure.CANCELLED
    }
    return when (val reason = OfficeWorkerProtocol.failure(error)) {
        OfficeFailure.NO_SPACE, OfficeFailure.QUEUE_STORAGE_LIMIT -> OfficeFailure.QUEUE_STORAGE_LIMIT
        OfficeFailure.CANCELLED, OfficeFailure.MEMORY_LIMIT, OfficeFailure.RESOURCE_OBSERVATION,
        OfficeFailure.QUEUE_DUPLICATE, OfficeFailure.QUEUE_FULL -> reason
        else -> OfficeFailure.QUEUE_FAILED
    }
}
