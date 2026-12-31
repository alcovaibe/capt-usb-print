package com.cryonum.captusbprint.office

/** Only the currently visible, successfully rendered first selected page may be acknowledged. */
internal enum class OfficeReview {
    WAIT, RETRY_CONVERSION, RETRY_RENDER, INVALID_PLAN, SHOW_FIRST, ACKNOWLEDGE, READY;

    companion object {
        /** Preserve actual order, including reverse and filtered selections. */
        fun selectedPages(indices: List<Int>): String {
            require(indices.isNotEmpty())
            val parts = mutableListOf<String>()
            var start = 0
            while (start < indices.size) {
                var end = start
                val delta = indices.getOrNull(start + 1)?.minus(indices[start])
                if (delta == 1 || delta == -1) {
                    while (end < indices.lastIndex && indices[end + 1] - indices[end] == delta) end++
                }
                parts += if (end == start) (indices[start] + 1).toString()
                    else "${indices[start] + 1}–${indices[end] + 1}"
                start = end + 1
            }
            return parts.joinToString(", ")
        }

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
