package com.cryonum.captusbprint.office

/** Only the currently visible, successfully rendered first selected page may be acknowledged. */
internal enum class OfficeReview {
    WAIT, RETRY_CONVERSION, RETRY_RENDER, INVALID_PLAN, SHOW_FIRST, ACKNOWLEDGE, READY;

    companion object {
        fun state(busy: Boolean, converted: Boolean, renderFailed: Boolean, rendered: Boolean,
                  firstSelected: Int?, current: Int, checked: Boolean): OfficeReview = when {
            busy -> WAIT
            !converted -> RETRY_CONVERSION
            renderFailed -> RETRY_RENDER
            !rendered -> WAIT
            firstSelected == null -> INVALID_PLAN
            current != firstSelected -> SHOW_FIRST
            !checked -> ACKNOWLEDGE
            else -> READY
        }
    }
}
