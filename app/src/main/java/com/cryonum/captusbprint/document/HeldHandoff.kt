package com.cryonum.captusbprint.document

/** A held job is never activated by a later onStart. The original owner
 * alone may unlock its controls, including when stopped but still alive. */
internal enum class HeldHandoff {
    DISCARD_STALE, CANCEL_AND_UNLOCK, CONTINUE;

    companion object {
        fun decide(liveOwner: Boolean, sameRequest: Boolean, visible: Boolean, stayedForeground: Boolean) = when {
            !liveOwner || !sameRequest -> DISCARD_STALE
            !visible || !stayedForeground -> CANCEL_AND_UNLOCK
            else -> CONTINUE
        }
    }
}
