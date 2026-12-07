package net.nhiroki.bluesquarespeedometer

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** Single acquisition-thread use. Fixed start anchor, not callback reception wall time. */
class ImuWallClock(private val anchorNs: Long, private val anchorUnixMs: Long) {
    private val formatter=SimpleDateFormat("yyyy-MM-dd,HH:mm:ss.SSS",Locale.ROOT).apply {
        timeZone=TimeZone.getTimeZone("Asia/Shanghai")
    }
    fun unixMs(eventNs: Long): Long =
        anchorUnixMs+Math.floorDiv(eventNs-anchorNs,1_000_000L)
    fun columns(eventNs: Long): String {
        val ms=unixMs(eventNs)
        return "$ms,${formatter.format(Date(ms))}"
    }
    companion object {
        const val HEADER="event_unix_ms,beijing_date,beijing_time"
    }
}
