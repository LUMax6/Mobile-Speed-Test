package net.nhiroki.bluesquarespeedometer

data class CscMeasurement(val flags: Int, val revolutions: Long?, val ticks: Int?,
    val crankRevolutions: Int?, val crankTicks: Int?) {
    companion object {
        fun parse(bytes: ByteArray): CscMeasurement {
            require(bytes.isNotEmpty()) { "empty" }
            val flags=bytes[0].toInt() and 255
            require(flags and 252==0) { "reserved_flags" }
            val expected=1+(if(flags and 1!=0) 6 else 0)+(if(flags and 2!=0) 4 else 0)
            require(bytes.size==expected) { "invalid_length" }
            fun u16(i: Int)=(bytes[i].toInt() and 255) or ((bytes[i+1].toInt() and 255) shl 8)
            val wheel=if(flags and 1!=0) (0..3).sumOf { (bytes[1+it].toLong() and 255) shl (8*it) } else null
            val offset=if(wheel!=null) 7 else 1
            return CscMeasurement(flags,wheel,if(wheel!=null) u16(5) else null,
                if(flags and 2!=0) u16(offset) else null,if(flags and 2!=0) u16(offset+2) else null)
        }
    }
}
data class WheelResult(val status: String, val segment: Int, val startTicks: Long?=null,
    val endTicks: Long?=null,val speed: Double?=null,val counterWrap: Boolean=false)

/** Relative sensor time only. No alignment to phone receive time. */
class WheelCalculator(private val circumferenceMm: Int) {
    private var previous: CscMeasurement?=null
    private var lastEventReceive=0L
    private var lastReceive=0L
    private var relativeTicks=0L
    private var segment=0
    private var awaitingFreshChange=true
    fun reset() { awaitingFreshChange=true; previous=null; relativeTicks=0; segment++; lastReceive=0; lastEventReceive=0 }
    fun receive(m: CscMeasurement,receivedNs: Long): WheelResult {
        if(m.revolutions==null || m.ticks==null) return WheelResult("no_wheel",segment)
        fun baseline(reason: String, fresh: Boolean=false): WheelResult {
            awaitingFreshChange=!fresh
            previous=m; relativeTicks=0; segment++; lastEventReceive=receivedNs
            lastReceive=receivedNs
            return WheelResult(reason,segment)
        }
        val old=previous ?: return baseline("baseline")
        if(receivedNs<=lastReceive) return baseline("nonmonotonic_receive")
        lastReceive=receivedNs
        // Conservative gap limit below 64s, also checks age of last *event*, not last duplicate.
        if(receivedNs-lastEventReceive>20_000_000_000L) return baseline("ambiguous_gap_rebaseline")
        if(m.revolutions==old.revolutions && m.ticks==old.ticks) return WheelResult("duplicate",segment)
        if(awaitingFreshChange) return baseline("fresh_event_baseline",true)
        val dr=(m.revolutions-old.revolutions!!) and 0xffffffffL
        val dt=(m.ticks-old.ticks!!) and 65535
        val wrap=m.revolutions<old.revolutions
        if(wrap && !(old.revolutions>0xfffffff0L && m.revolutions<16))
            return baseline("counter_reset_or_reverse")
        if(dr==0L || dt==0 || dr>1000) return baseline("inconsistent_or_jump")
        val seconds=dt/1024.0
        val speed=circumferenceMm/1000.0*dr/seconds
        if(speed>50.0 || seconds>25 || seconds>(receivedNs-lastEventReceive)*1e-9+3)
            return baseline("implausible_or_reset")
        val start=relativeTicks
        relativeTicks+=dt
        previous=m; lastEventReceive=receivedNs
        return WheelResult(if(wrap) "valid_counter_wrap_assumed" else "valid",segment,start,relativeTicks,speed,wrap)
    }
}
object GpsSampleValidity {
    fun valid(hasSpeed: Boolean,speed: Float)=hasSpeed && speed.isFinite() && speed>=0
}
