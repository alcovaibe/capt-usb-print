package com.cryonum.captusbprint.document

/** Row stride and height both matter. Equal byte counts need not describe the same image. */
internal data class PdfTileShape(val width: Int, val height: Int) {
    init {
        require(width in 1..4960 && height in 1..2200)
        require(width * height <= PreviewSizing.MAX_PIXELS)
    }
    val byteCount: Int get() = width * height * 4
}

/** One in-flight Binder message per handle. A late reply for another command or
 * another tile of the same size must not authorize copying the shared buffer. */
internal class PdfRequestSequence {
    private var sequence = 0

    fun next(command: Int): Int {
        require(command in 1..15 && sequence < (Int.MAX_VALUE ushr 4))
        return (++sequence shl 4) or command
    }

    companion object {
        fun command(ticket: Int) = ticket and 15
    }
}
