package com.cryonum.captusbprint.document

import com.cryonum.captusbprint.core.JobSpecification

/** A layout appears once, regardless of how many copies will be printed.
 * The spool and both navigation arrows use the same group keys. */
internal data class PreviewSheet(
    val pages: List<Int>, val position: Int, val total: Int,
    val previous: Int?, val next: Int?
) {
    val pageNumbers get() = if (pages.size > 1 && pages.zipWithNext().all { (a, b) -> b == a + 1 })
        "${pages.first() + 1}–${pages.last() + 1}"
        else pages.joinToString(", ") { (it + 1).toString() }

    companion object {
        fun forPage(plan: JobSpecification, requestedPage: Int): PreviewSheet {
            val groups = plan.sheetGroups
            val index = groups.indexOfFirst { requestedPage in it }.coerceAtLeast(0)
            return PreviewSheet(groups[index], index, groups.size,
                groups.getOrNull(index - 1)?.first(), groups.getOrNull(index + 1)?.first())
        }
    }
}
