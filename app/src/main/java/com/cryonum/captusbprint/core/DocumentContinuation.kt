package com.cryonum.captusbprint.core

/** Physical output position, including collated copies; independent of source page numbers. */
internal object DocumentContinuation {
    const val PDF_BATCH_SHEETS = 8
    val batchChoices = setOf(1, 4, 8, 16)

    /** Snapshot the resource-based limit when accepting a new job. It must not
     * change after the job starts, otherwise recovery boundaries change. */
    fun chooseBatchLimit(requested: Int, maxHeapBytes: Long, availableSpoolBytes: Long): Int {
        require(requested == 0 || requested in batchChoices)
        val mib = 1024L * 1024
        val memoryLimit = when {
            maxHeapBytes < 64 * mib -> 1
            maxHeapBytes < 128 * mib -> 4
            maxHeapBytes < 256 * mib -> 8
            else -> 16
        }
        val diskLimit = batchChoices.filter { it * (12 * mib + 452) <= availableSpoolBytes }.maxOrNull() ?: 1
        return minOf(if (requested == 0) 16 else requested, memoryLimit, diskLimit)
    }

    /** Conservative upper bound: two live batches, one speculative producer.
     * With low memory or insufficient quota use the sequential path. */
    fun canPrefetch(pages: Int, maxHeapBytes: Long, availableSpoolBytes: Long): Boolean =
        pages in 1..16 && maxHeapBytes >= 128L * 1024 * 1024 &&
            availableSpoolBytes >= pages * (12L * 1024 * 1024 + 452)

    /** Fixed output boundaries, including collated copies. After a manual
     * continuation finish the interrupted batch, not a new overlapping batch. */
    fun segment(plan: JobSpecification, confirmed: Int, staged: Boolean,
                batchLimit: Int = PDF_BATCH_SHEETS): List<Int> {
        require(batchLimit in batchChoices)
        val order = plan.outputPageOrder
        require(confirmed in order.indices)
        val limit = if (staged) confirmed + batchLimit - confirmed % batchLimit else order.size
        val turn = plan.paperTurnAt?.takeIf { confirmed < it } ?: order.size
        // The parent is immutable. Do not copy the full unprinted suffix for each estimate.
        return order.subList(confirmed, minOf(limit, turn, order.size))
    }

    /** Fixed global boundaries plus a possible manual turn inside one batch. */
    fun batchesRemaining(plan: JobSpecification, confirmed: Int, staged: Boolean, limit: Int): Int {
        val total = plan.outputPageOrder.size
        require(confirmed in 0..total && limit in batchChoices)
        if (confirmed == total) return 0
        val batches = if (staged) (total + limit - 1) / limit - confirmed / limit else 1
        val turn = plan.paperTurnAt
        return batches + if (turn != null && turn > confirmed && (!staged || turn % limit != 0)) 1 else 0
    }

    /** Calculate future distinct-page work once per attempt, including repeated copies.
     * The current batch alone can have cached rasters (lookahead or a paper pause). */
    class RasterBudget(private val plan: JobSpecification, private val staged: Boolean,
                       private val limit: Int, first: Int) {
        private val remaining = HashMap<Int, Int>()
        private val firstAt = HashMap<Int, Int>()
        private val prefix = IntArray(plan.outputPageOrder.size + 1)
        init {
            require(first in 0..plan.outputPageOrder.size && limit in batchChoices)
            plan.outputPageOrder.forEachIndexed { index, page ->
                firstAt.putIfAbsent(page, index)
                prefix[index + 1] = firstAt.size
            }
            var offset = first
            var count = 0
            while (offset < plan.outputPageOrder.size) {
                val pages = segment(plan, offset, staged, limit)
                remaining[offset] = count
                count += pages.distinct().size
                offset += pages.size
            }
            remaining.keys.toList().forEach { remaining[it] = count - remaining.getValue(it) }
        }
        fun prepared(base: Int, cached: Set<Int>): Int =
            prefix[base] + cached.count { firstAt.getValue(it) >= base }

        fun tasks(base: Int, cached: Set<Int>): Int = remaining.getValue(base) -
            segment(plan, base, staged, limit).distinct().count { it in cached }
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
