package net.nhiroki.bluesquarespeedometer

import android.location.Location

/** Age at callback receipt, using the same monotonic clock as the location fix. */
internal fun Location.ageAtReceiptMs(receivedElapsedNanos: Long): Double? {
    val fixTime = elapsedRealtimeNanos
    if (fixTime <= 0L || receivedElapsedNanos < fixTime) return null
    return (receivedElapsedNanos - fixTime) / 1_000_000.0
}
