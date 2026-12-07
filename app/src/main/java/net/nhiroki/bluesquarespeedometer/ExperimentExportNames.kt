package net.nhiroki.bluesquarespeedometer

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** Human-readable ZIP names; internal experiment IDs never become the display filename. */
object ExperimentExportNames {
    fun fileName(kind: String, metadataStartMs: Long, directoryName: String, fallbackMs: Long): String {
        require(kind=="imu" || kind=="speed")
        val legacyStart=Regex("^experiment_([0-9]+)(?:_|$)").find(directoryName)
            ?.groupValues?.get(1)?.toLongOrNull()
        val start=metadataStartMs.takeIf { it>0 } ?: legacyStart?.takeIf { it>0 } ?: fallbackMs
        val date=SimpleDateFormat("yyyy-MM-dd_HH-mm-ss-SSS",Locale.ROOT).apply {
            timeZone=TimeZone.getTimeZone("Asia/Shanghai")
        }.format(Date(start))
        return "${date}_$kind.zip"
    }
}
