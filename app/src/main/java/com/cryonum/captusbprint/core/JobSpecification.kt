package com.cryonum.captusbprint.core

/**
 * Print intent only, not a claim of verified printer capabilities.
 * A4, printable margins and physical dpi must be verified before the
 * CAPT engine turns this into real device traffic.
 */
enum class Orientation { PORTRAIT, LANDSCAPE }
enum class Paper { A4 }
enum class DocumentLayout { APP_FIT, ANDROID_PDF, PREPARED_PDF }
enum class PageParity { ALL, ODD, EVEN }

/** User-requested logical paper margins, conservatively no smaller than 11 mm. */
data class PrintMargins(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    init { require(listOf(left, top, right, bottom).all { it in 11..40 }) }
    fun millimeters() = listOf(left, top, right, bottom)
    companion object {
        fun from(values: List<Int>): PrintMargins {
            require(values.size == 4)
            return PrintMargins(values[0],values[1],values[2],values[3])
        }
    }
}

@ConsistentCopyVisibility
data class JobSpecification private constructor(
    val pageIndices: List<Int>,
    val copies: Int,
    val orientation: Orientation,
    val contentRotationDegrees: Int,
    val paper: Paper,
    val layout: DocumentLayout = DocumentLayout.APP_FIT,
    val pageOrientations: Map<Int, Orientation> = emptyMap(),
    val outputOffset: Int = 0,
    val collated: Boolean = true,
    val manualDuplex: Boolean = false,
    val pagesPerSheet: Int = 1,
    /** 0 = FIT, otherwise nominal PDF points at 600 dpi scaled by this percent. */
    val scalePercent: Int = 0,
    val tonerSaver: Boolean = false,
    val contrastPercent: Int = 100,
    val margins: PrintMargins? = null
) {
    init {
        require(contrastPercent in 50..200)
        require(margins == null || layout == DocumentLayout.APP_FIT)
    }
    /** Each group has a stable key (its first source page) for the disk spool. */
    val sheetGroups: List<List<Int>> = java.util.Collections.unmodifiableList(
        pageIndices.chunked(pagesPerSheet).map { java.util.Collections.unmodifiableList(it) })
    private val groupsByKey = sheetGroups.associateBy { it.first() }
    fun sourceGroup(sheetKey: Int): List<Int> = groupsByKey.getValue(sheetKey)
    private val sheetKeys: List<Int> = sheetGroups.map { it.first() }
    // User physically arranges the stack: first pass in selected order,
    // second pass in reverse pair order. Each CAPT count is one printed SIDE.
    val paperTurnAt: Int? get() = if (manualDuplex)
        (pageIndices.size / 2 - outputOffset).takeIf { it > 0 } else null
    val outputPageOrder: List<Int> = java.util.Collections.unmodifiableList(
        (if (manualDuplex) {
            val pairs = pageIndices.chunked(2)
            pairs.map { it[0] } + pairs.asReversed().map { it[1] }
        } else if (collated) List(copies) { sheetKeys }.flatten()
            else sheetKeys.flatMap { page -> List(copies) { page } }).drop(outputOffset))

    /** Physical sheet within the original collated plan, not a CAPT local counter. */
    fun copyForSheet(sheet: Int): Int {
        require(sheet in outputPageOrder.indices)
        return if (manualDuplex) 1 else if (collated) (outputOffset + sheet) / sheetKeys.size + 1
        else (outputOffset + sheet) % copies + 1
    }

    /** Explicit operator selection; the old job's CAPT confirmations stay unchanged. */
    internal fun remainingAfterManualCheck(lastPrinted: Int): JobSpecification {
        require(lastPrinted in 0 until outputPageOrder.size)
        return copy(outputOffset = outputOffset + lastPrinted)
    }

    /** Explicit pre-confirmation filtering. Never change pairing or a resumed job. */
    internal fun withoutBlankPages(blank: Set<Int>): JobSpecification {
        require(outputOffset == 0 && !manualDuplex && pagesPerSheet == 1 && blank.all { it in pageIndices })
        val remaining = pageIndices.filterNot { it in blank }
        require(remaining.isNotEmpty()) { "ALL_PAGES_BLANK" }
        val orientations = pageOrientations.filterKeys { it in remaining }
        return copy(pageIndices = java.util.Collections.unmodifiableList(remaining),
            orientation = orientations[remaining.first()] ?: orientation,
            pageOrientations = java.util.Collections.unmodifiableMap(orientations))
    }
    /** Modify only an unstarted direct job; keep the confirmed layout and original order.
     * Blank range means keep the current page selection. */
    internal fun reviseWaiting(range: String, newCopies: Int, newCollated: Boolean): JobSpecification {
        require(outputOffset == 0 && layout == DocumentLayout.APP_FIT)
        require(newCopies in 1..MAX_COPIES)
        val selected = if (range.isBlank()) pageIndices else {
            require(!manualDuplex && pagesPerSheet == 1)
            val requested = create((pageIndices.maxOrNull() ?: error("No pages"))+1, range, 1).pageIndices.toSet()
            require(requested.all { it in pageIndices })
            pageIndices.filter { it in requested }
        }
        require(selected.isNotEmpty() && selected.size.toLong()*newCopies <= MAX_OUTPUT_PAGES)
        require(!manualDuplex || newCopies == 1)
        val mapped = pageOrientations.filterKeys { it in selected }
        return copy(pageIndices = java.util.Collections.unmodifiableList(selected), copies = newCopies,
            orientation = mapped[selected.first()] ?: orientation, pageOrientations = java.util.Collections.unmodifiableMap(mapped),
            collated = newCollated)
    }
    fun orientationForPage(index: Int): Orientation {
        require(index in pageIndices)
        return pageOrientations[index] ?: orientation
    }

    companion object {
        const val MAX_SOURCE_PAGES = 1000
        const val MAX_OUTPUT_PAGES = 2000
        const val MAX_COPIES = 20

        /** Private prepared-spool metadata only; pages are revalidated before any USB operation. */
        internal fun restorePrepared(indices: List<Int>, copies: Int, orientation: Orientation,
                                     rotation: Int, layout: DocumentLayout,
                                     pageOrientations: Map<Int, Orientation> = emptyMap(),
                                     outputOffset: Int = 0, collated: Boolean = true, manualDuplex: Boolean = false, pagesPerSheet: Int = 1, scalePercent: Int = 0,
                                     tonerSaver: Boolean = false, contrastPercent: Int = 100,
                                     margins: PrintMargins? = null): JobSpecification {
            val validated = systemPdf(MAX_SOURCE_PAGES, indices, copies, orientation)
            require(rotation == 0 || rotation == 90)
            if (layout == DocumentLayout.PREPARED_PDF) {
                require(rotation == 0 && pageOrientations.keys == indices.toSet())
                require(pageOrientations.getValue(indices.first()) == orientation)
            } else if (layout == DocumentLayout.APP_FIT && pageOrientations.isNotEmpty()) {
                require(pagesPerSheet == 1 && pageOrientations.keys == indices.toSet())
                require(pageOrientations.getValue(indices.first()) == orientation)
            } else require(pageOrientations.isEmpty())
            require(!manualDuplex || (copies == 1 && indices.size >= 2 && indices.size % 2 == 0 &&
                layout == DocumentLayout.APP_FIT))
            require(pagesPerSheet in setOf(1, 2, 4, 8))
            require(pagesPerSheet == 1 || (!manualDuplex && layout == DocumentLayout.APP_FIT &&
                orientation == Orientation.PORTRAIT && rotation == 0))
            require(scalePercent == 0 || (scalePercent in 25..200 && pagesPerSheet == 1 && layout == DocumentLayout.APP_FIT))
            require(outputOffset in 0 until ((indices.size + pagesPerSheet - 1) / pagesPerSheet) * copies)
            return JobSpecification(validated.pageIndices, copies, orientation, rotation, Paper.A4, layout,
                java.util.Collections.unmodifiableMap(pageOrientations.toMap()), outputOffset, collated, manualDuplex, pagesPerSheet, scalePercent, tonerSaver, contrastPercent, margins)
        }

        /** Page selection/copies of one final PDF. Original per-page orientations are immutable. */
        fun preparedPdf(orientations: List<Orientation>, pages: String, copies: Int,
                        parity: PageParity = PageParity.ALL, reverse: Boolean = false, collated: Boolean = true,
                        tonerSaver: Boolean = false, contrastPercent: Int = 100): JobSpecification {
            val validated = create(orientations.size, pages, copies, parity = parity, reverse = reverse, collated = collated)
            val selected = validated.pageIndices.associateWith { orientations[it] }
            return JobSpecification(validated.pageIndices, copies, selected.getValue(validated.pageIndices.first()),
                0, Paper.A4, DocumentLayout.PREPARED_PDF,
                java.util.Collections.unmodifiableMap(selected), collated = collated, tonerSaver = tonerSaver, contrastPercent = contrastPercent)
        }

        /** System PDF already includes the originating application's layout and page selection. */
        fun systemPdf(sourcePageCount: Int, indices: List<Int>, copies: Int,
                      orientation: Orientation): JobSpecification {
            require(sourcePageCount in 1..MAX_SOURCE_PAGES)
            require(copies in 1..MAX_COPIES)
            require(indices.isNotEmpty() && indices.size.toLong() * copies <= MAX_OUTPUT_PAGES)
            require(indices.all { it in 0 until sourcePageCount } && indices.distinct().size == indices.size)
            return JobSpecification(java.util.Collections.unmodifiableList(indices.toList()), copies,
                orientation, 0, Paper.A4, DocumentLayout.ANDROID_PDF)
        }

        fun create(
            sourcePageCount: Int,
            pages: String,
            copies: Int,
            orientation: Orientation = Orientation.PORTRAIT,
            paper: Paper = Paper.A4,
            contentRotationDegrees: Int = 0,
            parity: PageParity = PageParity.ALL, reverse: Boolean = false, collated: Boolean = true,
            manualDuplex: Boolean = false, pagesPerSheet: Int = 1, scalePercent: Int = 0,
            tonerSaver: Boolean = false, contrastPercent: Int = 100, margins: PrintMargins? = null,
            autoOrientations: List<Orientation>? = null
        ): JobSpecification {
            require(sourcePageCount in 1..MAX_SOURCE_PAGES) { "Invalid document page count" }
            require(copies in 1..MAX_COPIES)
            require(contentRotationDegrees == 0 || contentRotationDegrees == 90) { "Invalid number of copies" }
            require(pages.length <= 256) { "Page selection too long" }
            val requested = if (pages.isBlank()) {
                (0 until sourcePageCount).toList()
            } else {
                val seen = mutableSetOf<Int>()
                val result = ArrayList<Int>()
                pages.split(',').forEach { token ->
                    val trimmed = token.trim().replace('–', '-').replace('—', '-')
                    require(trimmed.isNotEmpty())
                    val range = Regex("([0-9]+)(?:\\s*-\\s*([0-9]+))?").matchEntire(trimmed)
                        ?: throw IllegalArgumentException("Invalid page range")
                    val first = range.groupValues[1].toIntOrNull()
                        ?: throw IllegalArgumentException("Page number overflow")
                    val last = if (range.groupValues[2].isEmpty()) first else
                        range.groupValues[2].toIntOrNull()
                            ?: throw IllegalArgumentException("Page number overflow")
                    require(first in 1..sourcePageCount && last in first..sourcePageCount) {
                        "Page range outside document"
                    }
                    for (page in first..last) {
                        require(seen.add(page)) { "Duplicate page" }
                        result.add(page - 1)
                    }
                }
                result
            }
            val filtered = requested.filter { parity == PageParity.ALL ||
                (it % 2 == 0 && parity == PageParity.ODD) || (it % 2 == 1 && parity == PageParity.EVEN) }
            val selected = if (reverse) filtered.asReversed() else filtered
            require(selected.isNotEmpty() && selected.size.toLong() * copies <= MAX_OUTPUT_PAGES) {
                "Too many output pages"
            }
            require(!manualDuplex || (copies == 1 && selected.size >= 2 && selected.size % 2 == 0 &&
                parity == PageParity.ALL && !reverse)) { "MANUAL_DUPLEX_REQUIRES_EVEN_SELECTION" }
            require(pagesPerSheet in setOf(1, 2, 4, 8))
            require(pagesPerSheet == 1 || (!manualDuplex && orientation == Orientation.PORTRAIT &&
                contentRotationDegrees == 0)) { "N_UP_REQUIRES_PORTRAIT_PDF" }
            require(scalePercent == 0 || (scalePercent in 25..200 && pagesPerSheet == 1)) { "INVALID_PDF_SCALE" }
            require(autoOrientations == null || (autoOrientations.size == sourcePageCount && pagesPerSheet == 1))
            val perPage = autoOrientations?.let { values -> selected.associateWith { values[it] } } ?: emptyMap()
            return JobSpecification(java.util.Collections.unmodifiableList(selected.toList()), copies,
                perPage[selected.first()] ?: orientation, contentRotationDegrees, paper,
                pageOrientations = java.util.Collections.unmodifiableMap(perPage),
                collated = collated, manualDuplex = manualDuplex, pagesPerSheet = pagesPerSheet, scalePercent = scalePercent,
                tonerSaver = tonerSaver, contrastPercent = contrastPercent, margins = margins)
        }
    }
}

