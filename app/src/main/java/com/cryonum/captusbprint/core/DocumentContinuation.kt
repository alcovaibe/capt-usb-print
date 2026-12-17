package com.cryonum.captusbprint.core

/** Physical output position, including collated copies; independent of source page numbers. */
internal object DocumentContinuation {
    const val PDF_BATCH_SHEETS = 8

    /** Fixed output boundaries, including collated copies. After a manual
     * continuation finish the interrupted batch, not a new overlapping batch. */
    fun segment(plan: JobSpecification, confirmed: Int, staged: Boolean): List<Int> {
        val remaining = remaining(plan, confirmed)
        val limit = if (staged) PDF_BATCH_SHEETS - confirmed % PDF_BATCH_SHEETS else remaining.size
        val beforeTurn = plan.paperTurnAt?.takeIf { confirmed < it }?.minus(confirmed) ?: remaining.size
        return remaining.take(minOf(limit, beforeTurn))
    }

    /** Source pages prepared at least once, not necessarily still on disk. */
    fun preparedCount(plan: JobSpecification, confirmed: Int, cached: Set<Int>): Int {
        require(confirmed in 0..plan.outputPageOrder.size)
        require(cached.all { it in plan.pageIndices })
        return (plan.outputPageOrder.take(confirmed).toSet() + cached).size
    }

    fun remaining(plan: JobSpecification, confirmed: Int): List<Int> {
        val order = plan.outputPageOrder
        require(confirmed in 0 until order.size)
        return order.drop(confirmed)
    }
    fun totalConfirmed(base: Int, segment: Int?, sheets: Int): Int {
        require(base in 0..sheets && (segment ?: 0) in 0..sheets - base)
        return base + (segment ?: 0)
    }
}
