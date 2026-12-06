package net.nhiroki.bluesquarespeedometer

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.*

class ImuMathTest {
    private val identity=doubleArrayOf(1.0,0.0,0.0,0.0,1.0,0.0,0.0,0.0,1.0)
    private fun roll(a: Double)=doubleArrayOf(1.0,0.0,0.0,0.0,cos(a),-sin(a),0.0,sin(a),cos(a))
    @Test fun mountingDirectionsAndUprightZero() {
        val axes=listOf(doubleArrayOf(1.0,0.0,0.0),doubleArrayOf(-1.0,0.0,0.0),
            doubleArrayOf(0.0,1.0,0.0),doubleArrayOf(0.0,-1.0,0.0),doubleArrayOf(0.0,0.0,1.0),doubleArrayOf(0.0,0.0,-1.0))
        for(forward in axes) {
            val up=if(abs(forward[2])<0.5) doubleArrayOf(0.0,0.0,1.0) else doubleArrayOf(0.0,1.0,0.0)
            val mount=ImuMath.mount(up,forward)
            assertArrayEquals(identity,ImuMath.multiply(ImuMath.transpose(mount),mount),1e-10)
            assertArrayEquals(doubleArrayOf(1.0,0.0,0.0),ImuMath.apply(ImuMath.transpose(mount),forward),1e-10)
            for(deg in listOf(-45.0,0.0,30.0,90.0)) {
                val worldDevice=ImuMath.multiply(roll(deg*PI/180),ImuMath.transpose(mount))
                assertEquals(deg,ImuMath.roll(ImuMath.multiply(worldDevice,mount))*180/PI,1e-9)
            }
        }
    }
    @Test fun continuousAngleAcrossPiAndQuaternionSignEquivalentMatrix() {
        val previous=179.0*PI/180
        assertEquals(181.0,ImuMath.unwrap(previous,-179*PI/180)*180/PI,1e-9)
    }
    @Test fun eulerKinematicsAndSingularity() {
        val phi=0.4
        val theta=0.3
        val ry=doubleArrayOf(cos(theta),0.0,sin(theta),0.0,1.0,0.0,-sin(theta),0.0,cos(theta))
        val attitude=ImuMath.multiply(ry,roll(phi))
        val w=doubleArrayOf(0.2,0.3,0.4)
        assertEquals(w[0]+sin(phi)*tan(theta)*w[1]+cos(phi)*tan(theta)*w[2],
            ImuMath.rollRate(attitude,w),1e-10)
        assertTrue(ImuMath.rollRate(doubleArrayOf(0.0,0.0,1.0,0.0,1.0,0.0,-1.0,0.0,0.0),w).isNaN())
    }
    @Test fun irregularTimeDerivativeAndGapReset() {
        val filter=ImuDerivative()
        var t=0L
        var result=Double.NaN
        repeat(80) {
            t+=if(it%2==0) 9_000_000 else 11_000_000
            result=filter.add(t,2.0+3.0*t*1e-9)
        }
        assertEquals(3.0,result,1e-9)
        assertTrue(filter.add(t+500_000_000,4.0).isNaN())
        assertTrue(filter.add(t+500_000_000,4.0).isNaN())
    }
    @Test(expected=IllegalArgumentException::class)
    fun forwardCannotBeParallelToUp() {
        ImuMath.mount(doubleArrayOf(0.0,0.0,9.8),doubleArrayOf(0.0,0.0,1.0))
    }
}
