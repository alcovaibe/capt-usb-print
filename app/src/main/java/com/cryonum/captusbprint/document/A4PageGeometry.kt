package com.cryonum.captusbprint.document

import com.cryonum.captusbprint.core.CaptTestPage
import com.cryonum.captusbprint.core.Orientation
import com.cryonum.captusbprint.core.PrintMargins
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.sqrt

/** Automatic selection is based on the first inspected page, not on phone rotation. */
enum class PageOrientationChoice { AUTO, PORTRAIT, LANDSCAPE;
    fun resolve(firstWidth: Int, firstHeight: Int): Orientation {
        require(firstWidth > 0 && firstHeight > 0)
        return when (this) {
            AUTO -> if (firstWidth > firstHeight) Orientation.LANDSCAPE else Orientation.PORTRAIT
            PORTRAIT -> Orientation.PORTRAIT
            LANDSCAPE -> Orientation.LANDSCAPE
        }
    }
}

/** Coordinates are in the owner-tested A4/600-dpi grid; landscape-to-CAPT wire
 * rotation is a separate, still-unverified print-adapter task. */
data class PageBox(val left: Double, val top: Double, val width: Double, val height: Double) {
    val right: Double get() = left + width
    val bottom: Double get() = top + height
}

data class PreviewSheet(val width: Int, val height: Int, val content: PageBox)

data class SheetPlacement(
    val paperWidth: Int,
    val paperHeight: Int,
    val content: PageBox,
    val orientation: Orientation,
    val contentRotationDegrees: Int = 0
) {
    /** Scale the SAME physical placement to display resolution, not a separate fit. */
    fun preview(maxWidth: Int, maxHeight: Int): PreviewSheet {
        require(maxWidth in 1..PreviewSizing.MAX_EDGE && maxHeight in 1..2200)
        val factor = minOf(
            maxWidth.toDouble() / paperWidth,
            maxHeight.toDouble() / paperHeight,
            sqrt(PreviewSizing.MAX_PIXELS.toDouble() /
                (paperWidth.toDouble() * paperHeight))
        )
        val width = floor(paperWidth * factor).toInt().coerceAtLeast(1)
        val height = floor(paperHeight * factor).toInt().coerceAtLeast(1)
        // Match the integer-sized display sheet on each axis. Error is < 1 px.
        val sx = width.toDouble() / paperWidth
        val sy = height.toDouble() / paperHeight
        return PreviewSheet(width, height, PageBox(
            content.left * sx, content.top * sy, content.width * sx, content.height * sy
        ))
    }
}

/** First, deliberately conservative FIT layout. No 100%-scale claim.
 * Inset 260 px (~11 mm at 600 dpi) is a PROVISIONAL software margin chosen
 * from the successful registration test's first marks, not a measured printer
 * hardware margin or a claim of guaranteed printable area.
 */
object A4PageGeometry {
    const val PORTRAIT_WIDTH = CaptTestPage.WIDTH
    const val PORTRAIT_HEIGHT = CaptTestPage.HEIGHT
    const val PROVISIONAL_INSET_PX = 260

    /** Logical paper bounds; retain the exact previous 260 px default. */
    fun printableBox(orientation: Orientation, margins: PrintMargins?): PageBox {
        val width = if (orientation == Orientation.PORTRAIT) PORTRAIT_WIDTH else PORTRAIT_HEIGHT
        val height = if (orientation == Orientation.PORTRAIT) PORTRAIT_HEIGHT else PORTRAIT_WIDTH
        val inset = margins?.millimeters()?.map { kotlin.math.ceil(it * 600.0 / 25.4) }
            ?: List(4) { PROVISIONAL_INSET_PX.toDouble() }
        return PageBox(inset[0], inset[1], width-inset[0]-inset[2], height-inset[1]-inset[3])
    }

    /** Logical landscape rotates clockwise onto the physical portrait wire grid. */
    fun physicalPrintableBox(orientation: Orientation, margins: PrintMargins?): PageBox {
        val p = printableBox(orientation, margins)
        return if (orientation == Orientation.PORTRAIT) p
            else PageBox(PORTRAIT_WIDTH-p.bottom, p.left, p.height, p.width)
    }

    /** PDF sizes are in PostScript points. Actual physical accuracy is provisional:
     * use nominal 600 dpi and clip to the conservative software inset. */
    fun scaledPdf(sourceWidth: Int, sourceHeight: Int, orientation: Orientation,
                  contentRotationDegrees: Int, scalePercent: Int, margins: PrintMargins? = null): SheetPlacement {
        require(scalePercent in 25..200)
        val fitted = fit(sourceWidth, sourceHeight, orientation, contentRotationDegrees, margins)
        val box = printableBox(orientation, margins)
        val factor = 600.0 / 72.0 * scalePercent / 100.0
        val w = (if (contentRotationDegrees == 90) sourceHeight else sourceWidth) * factor
        val h = (if (contentRotationDegrees == 90) sourceWidth else sourceHeight) * factor
        return fitted.copy(content = PageBox(box.left+(box.width-w)/2, box.top+(box.height-h)/2, w, h))
    }

    fun fit(
        sourceWidth: Int,
        sourceHeight: Int,
        orientation: Orientation,
        contentRotationDegrees: Int = 0,
        margins: PrintMargins? = null
    ): SheetPlacement {
        require(sourceWidth in 1..50_000 && sourceHeight in 1..50_000) {
            "Invalid source dimensions"
        }
        require(contentRotationDegrees == 0 || contentRotationDegrees == 90) {
            "Only no-rotation or clockwise 90-degree content rotation is supported"
        }
        val rotatedWidth = if (contentRotationDegrees == 90) sourceHeight else sourceWidth
        val rotatedHeight = if (contentRotationDegrees == 90) sourceWidth else sourceHeight
        val width = if (orientation == Orientation.PORTRAIT) PORTRAIT_WIDTH else PORTRAIT_HEIGHT
        val height = if (orientation == Orientation.PORTRAIT) PORTRAIT_HEIGHT else PORTRAIT_WIDTH
        val printable = printableBox(orientation, margins)
        val availableWidth = printable.width
        val availableHeight = printable.height
        val factor = min(availableWidth.toDouble() / rotatedWidth,
            availableHeight.toDouble() / rotatedHeight)
        val placedWidth = rotatedWidth * factor
        val placedHeight = rotatedHeight * factor
        return SheetPlacement(width, height, PageBox(
            printable.left + (availableWidth - placedWidth) / 2.0, printable.top + (availableHeight - placedHeight) / 2.0,
            placedWidth, placedHeight
        ), orientation, contentRotationDegrees)
    }
}
