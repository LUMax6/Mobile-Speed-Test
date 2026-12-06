package net.nhiroki.bluesquarespeedometer

import java.io.File
import kotlin.math.abs

data class ComparisonPoint(
    val receivedNs: Long,
    val kmh: Double?,
    val valid: Boolean,
    val fixNs: Long? = null,
    val deliveryNs: Long? = null,
    val segment: Int? = null,
    val startTicks: Long? = null,
    val endTicks: Long? = null,
    val reason: String = ""
)
data class PairedSpeed(val gps: ComparisonPoint, val wheel: ComparisonPoint?) {
    val difference: Double? get() = if(gps.valid && wheel?.valid==true) gps.kmh!!-wheel.kmh!! else null
}
object ComparisonData {
    const val PAIR_MAX_NS = 1_000_000_000L
    const val STALE_NS = 3_000_000_000L
    fun selectionRange(start: Double,end: Double,duration: Double,movingStart: Boolean): Pair<Double,Double> {
        val total=duration.coerceAtLeast(0.1)
        var first=start.coerceIn(0.0,total-0.1)
        var last=end.coerceIn(0.1,total)
        if(last-first<0.1) {
            if(movingStart) first=(last-0.1).coerceAtLeast(0.0)
            else last=(first+0.1).coerceAtMost(total)
        }
        return first to last
    }
    fun fresh(now: Long, timestamp: Long) = timestamp>0 && now-timestamp in 0..STALE_NS
    fun nearest(points: List<ComparisonPoint>, ns: Long, maxDistance: Long=PAIR_MAX_NS): ComparisonPoint? {
        var low=0
        var high=points.size
        while(low<high) {
            val middle=(low+high)/2
            if(points[middle].receivedNs<ns) low=middle+1 else high=middle
        }
        return listOfNotNull(points.getOrNull(low-1),points.getOrNull(low))
            .minByOrNull { abs(it.receivedNs-ns) }?.takeIf {
                it.valid && abs(it.receivedNs-ns)<=maxDistance
            }
    }
    fun pair(gps: List<ComparisonPoint>, wheel: List<ComparisonPoint>) =
        gps.map { PairedSpeed(it,if(it.valid) nearest(wheel,it.receivedNs) else null) }

    /** Reads integer timestamps directly as Long, never through floating point. */
    fun readGps(file: File): List<ComparisonPoint> = read(file) { row ->
        val ns=row["received_ns"]?.toLongOrNull() ?: return@read null
        val speed=row["speed_m_s"]?.toDoubleOrNull()?.takeIf { it.isFinite() && it>=0 }
        val delivery=row["delivery_ns"]?.toLongOrNull()
        val valid=row["valid"]=="true" && speed!=null && delivery!=null && delivery in 0..STALE_NS
        ComparisonPoint(ns,if(valid) speed!!*3.6 else null,valid,
            row["fix_ns"]?.toLongOrNull(),row["delivery_ns"]?.toLongOrNull(),
            reason=if(valid) "" else "GPS速度无效、测量时间缺失或样本交付已过期")
    }.sortedBy { it.receivedNs }
    fun readWheel(file: File): List<ComparisonPoint> = read(file) { row ->
        val ns=row["received_ns"]?.toLongOrNull() ?: return@read null
        val status=row["status"].orEmpty()
        if(status=="duplicate" || status=="no_wheel") return@read null
        val speed=row["speed_km_h"]?.toDoubleOrNull()?.takeIf { it.isFinite() && it>=0 }
        // An assumed counter wrap remains in raw data, but is excluded from pairing.
        ComparisonPoint(ns,if(status=="valid") speed else null,status=="valid" && speed!=null,
            segment=row["segment"]?.toIntOrNull(),startTicks=row["start_relative_ticks"]?.toLongOrNull(),
            endTicks=row["end_relative_ticks"]?.toLongOrNull(),reason=status)
    }.sortedBy { it.receivedNs }
    /** Peak-preserving plot reduction only. Raw data and tabular pairing remain full resolution. */
    fun plot(points: List<ComparisonPoint>,limit: Int=2400): List<ComparisonPoint> {
        if(points.size<=limit) return points
        val bucketSize=kotlin.math.ceil(points.size/(limit/4.0)).toInt().coerceAtLeast(1)
        val output=ArrayList<ComparisonPoint>()
        var run=0
        var previous: ComparisonPoint?=null
        val annotated=points.map { point ->
            val old=previous
            if(!point.valid || old==null || !old.valid || point.receivedNs-old.receivedNs !in 1..STALE_NS || point.segment!=old.segment) run++
            previous=point
            point.copy(reason="plot_contiguous_$run")
        }
        for(bucket in annotated.chunked(bucketSize)) {
            if(bucket.any { !it.valid } || bucket.zipWithNext().any {
                    it.first.reason!=it.second.reason
                }) {
                // A mixed bucket is deliberately broken instead of spanning missing observations.
                output.add(bucket.first().copy(kmh=null,valid=false,reason="plot_gap_bucket"))
                output.add(bucket.last().copy(kmh=null,valid=false,reason="plot_gap_bucket"))
            } else {
                output.addAll(listOfNotNull(bucket.first(),bucket.minByOrNull { it.kmh ?: 0.0 },
                    bucket.maxByOrNull { it.kmh ?: 0.0 },bucket.last()).distinctBy { it.receivedNs }.sortedBy { it.receivedNs })
            }
        }
        return output
    }
    private fun read(file: File, convert: (Map<String,String>)->ComparisonPoint?): List<ComparisonPoint> {
        if(!file.isFile) return emptyList()
        return file.bufferedReader().use { reader ->
            val header=reader.readLine()?.split(",") ?: return@use emptyList()
            reader.lineSequence().mapNotNull { line ->
                val values=line.split(",")
                if(values.size!=header.size) null else convert(header.zip(values).toMap())
            }.toList()
        }
    }
}
