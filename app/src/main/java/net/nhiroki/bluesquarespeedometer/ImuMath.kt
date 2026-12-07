package net.nhiroki.bluesquarespeedometer

import kotlin.math.*

/** Row-major active rotations. R_WV = R_WD * R_DV. ZYX Euler convention. */
object ImuMath {
    fun dot(a: DoubleArray, b: DoubleArray) = a.indices.sumOf { a[it] * b[it] }
    fun cross(a: DoubleArray, b: DoubleArray) = doubleArrayOf(
        a[1]*b[2]-a[2]*b[1], a[2]*b[0]-a[0]*b[2], a[0]*b[1]-a[1]*b[0])
    fun unit(a: DoubleArray): DoubleArray {
        val norm = sqrt(dot(a,a))
        require(norm > 1e-6) { "车头方向与重力平行，请重新选择安装方向" }
        return DoubleArray(3) { a[it]/norm }
    }
    fun transpose(a: DoubleArray) = DoubleArray(9) { a[(it%3)*3+it/3] }
    fun multiply(a: DoubleArray,b: DoubleArray) = DoubleArray(9) { i ->
        (0..2).sumOf { k -> a[i/3*3+k]*b[k*3+i%3] }
    }
    fun apply(a: DoubleArray,v: DoubleArray) = DoubleArray(3) { r ->
        (0..2).sumOf { c -> a[r*3+c]*v[c] }
    }
    /** Upright gravity determines up; user supplied device-axis forward fixes remaining yaw. */
    fun mount(gravity: DoubleArray,forward: DoubleArray): DoubleArray {
        val z=unit(gravity)
        val x=unit(DoubleArray(3) { forward[it]-dot(forward,z)*z[it] })
        val y=cross(z,x)
        return doubleArrayOf(x[0],y[0],z[0],x[1],y[1],z[1],x[2],y[2],z[2])
    }
    fun roll(r: DoubleArray)=atan2(r[7],r[8])
    fun pitch(r: DoubleArray)=asin((-r[6]).coerceIn(-1.0,1.0))
    /** Vehicle forward (first column) projected into world XY; clockwise from world +Y. */
    fun heading(r: DoubleArray): Double {
        if(hypot(r[0],r[3])<0.1) return Double.NaN
        return atan2(r[0],r[3])
    }
    fun wrapHeading(radians: Double)=((radians % (2*PI))+2*PI) % (2*PI)
    /** Clockwise compass derivative, not vehicle body-z angular velocity. */
    fun headingRate(r: DoubleArray,w: DoubleArray): Double {
        val theta=pitch(r)
        if(abs(cos(theta))<0.1) return Double.NaN
        val phi=roll(r)
        return -(sin(phi)*w[1]+cos(phi)*w[2])/cos(theta)
    }
    fun unwrap(previous: Double,angle: Double): Double {
        if (!previous.isFinite()) return angle
        return previous+atan2(sin(angle-previous),cos(angle-previous))
    }
    fun rollRate(r: DoubleArray,w: DoubleArray): Double {
        val theta=pitch(r)
        if (abs(cos(theta))<0.1) return Double.NaN
        val phi=roll(r)
        return w[0]+sin(phi)*tan(theta)*w[1]+cos(phi)*tan(theta)*w[2]
    }
}

/**
 * Short event-time history. Callbacks from different sensors may interleave.
 * Never substitute reception time or use a future observation at the target time.
 */
class ImuHistory(private val capacity: Int = 512) {
    class Sample(val timestampNs: Long, val values: DoubleArray, val accuracy: Int)
    private val entries = java.util.ArrayDeque<Sample>()
    fun add(timestampNs: Long, values: DoubleArray, accuracy: Int = 0) {
        // Raw logging happens separately, including rejected duplicate/out-of-order events.
        if (entries.isNotEmpty() && timestampNs <= entries.last.timestampNs) return
        entries.add(Sample(timestampNs, values.copyOf(), accuracy))
        while (entries.size > capacity) entries.removeFirst()
    }
    fun past(targetNs: Long, maxAgeNs: Long = 50_000_000): Sample? {
        val iterator = entries.descendingIterator()
        while (iterator.hasNext()) {
            val sample = iterator.next()
            if (sample.timestampNs <= targetNs) {
                return sample.takeIf { targetNs - it.timestampNs <= maxAgeNs }
            }
        }
        return null
    }
}

/** Trailing least-squares slope, timestamped at the window end. No future samples. */
class ImuDerivative(private val windowNs: Long=200_000_000) {
    private val points=java.util.ArrayDeque<Pair<Long,Double>>()
    fun clear()=points.clear()
    fun add(t: Long,v: Double): Double {
        if (!v.isFinite() || (points.isNotEmpty() && (t<=points.last.first || t-points.last.first>100_000_000))) clear()
        if (!v.isFinite()) return Double.NaN
        points.add(t to v)
        while(points.isNotEmpty() && t-points.first.first>windowNs) points.removeFirst()
        if(points.size<3 || t-points.first.first<windowNs/2) return Double.NaN
        val xs=points.map { (it.first-t)*1e-9 }
        val mx=xs.average()
        val my=points.map { it.second }.average()
        val denominator=xs.sumOf { (it-mx).pow(2) }
        return points.zip(xs).sumOf { (p,x)->(x-mx)*(p.second-my) }/denominator
    }
}
