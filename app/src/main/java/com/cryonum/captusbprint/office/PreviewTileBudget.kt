package com.cryonum.captusbprint.office

/** Only a private preview may be restarted. Cancellation, low RAM and renderer failures propagate. */
internal object PreviewTileBudget {
    private class Reduce : RuntimeException()

    fun <T> render(forceSmall: Boolean, pressure: () -> Boolean,
                   draw: (small: Boolean, checkpoint: () -> Unit) -> T): T {
        if (forceSmall || pressure()) return draw(true) {}
        return try {
            draw(false) { if (pressure()) throw Reduce() }
        } catch (_: Reduce) {
            // The old worker, mappings, bitmap and unpublished partial image have been dropped.
            draw(true) {}
        }
    }
}
