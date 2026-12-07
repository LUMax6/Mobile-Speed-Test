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
    @Test fun asynchronousFutureCallbackDoesNotHideValidPastAttitude() {
        val attitudes=ImuHistory()
        // Both channels run at 100 Hz; the attitude callback is 2 ms ahead.
        repeat(200) { i ->
            val gyroTime=1_000_000_000L+i*10_000_000L
            attitudes.add(gyroTime+2_000_000,roll(i*0.001),3)
            val paired=attitudes.past(gyroTime)
            if(i==0) assertNull(paired) else {
                assertNotNull(paired)
                assertEquals(gyroTime-8_000_000,paired!!.timestampNs)
                assertEquals((i-1)*0.001,ImuMath.roll(paired.values),1e-9)
                assertEquals(3,paired.accuracy)
            }
        }
    }
    @Test fun highRateDoesNotMakeDelayedAttitudeFresh() {
        val history=ImuHistory()
        repeat(200) { i ->
            val gyroTime=2_000_000_000L+i*10_000_000L
            history.add(gyroTime-200_000_000,identity)
            assertNull(history.past(gyroTime))
        }
    }
    @Test fun gapsDuplicatesAndBackwardEventsDoNotFabricateFreshSamples() {
        val history=ImuHistory(3)
        history.add(100_000_000,identity,3)
        history.add(100_000_000,roll(0.5),0)
        history.add(90_000_000,roll(1.0),0)
        assertEquals(0.0,ImuMath.roll(history.past(110_000_000)!!.values),1e-9)
        assertNull(history.past(151_000_000))
        history.add(200_000_000,identity)
        assertEquals(100_000_000L,history.past(140_000_000)!!.timestampNs)
        history.add(210_000_000,identity)
        history.add(220_000_000,identity)
        assertNull(history.past(140_000_000))
    }
    private fun yaw(a: Double)=doubleArrayOf(cos(a),-sin(a),0.0,sin(a),cos(a),0.0,0.0,0.0,1.0)
    @Test fun vehicleHeadingCardinalsAndMountingAreConsistent() {
        for((rotation,expected) in listOf(0.0 to 90.0,PI/2 to 0.0,PI to 270.0,-PI/2 to 180.0)) {
            val mount=ImuMath.mount(doubleArrayOf(0.0,0.0,9.80665),doubleArrayOf(0.0,1.0,0.0))
            val device=ImuMath.multiply(yaw(rotation),ImuMath.transpose(mount))
            val vehicle=ImuMath.multiply(device,mount)
            assertEquals(expected,ImuMath.wrapHeading(ImuMath.heading(vehicle))*180/PI,1e-8)
        }
    }
    @Test fun headingRateMatchesProjectedForwardMotionDuringTilt() {
        val theta=0.4
        val ry=doubleArrayOf(cos(theta),0.0,sin(theta),0.0,1.0,0.0,-sin(theta),0.0,cos(theta))
        val attitude=ImuMath.multiply(yaw(0.7),ImuMath.multiply(ry,roll(0.3)))
        val w=doubleArrayOf(0.2,0.3,0.4)
        val dt=1e-7
        // First-order body angular increment R(t+dt)=R(t)*(I+[omega]x*dt).
        val delta=doubleArrayOf(1.0,-w[2]*dt,w[1]*dt,w[2]*dt,1.0,-w[0]*dt,-w[1]*dt,w[0]*dt,1.0)
        val next=ImuMath.multiply(attitude,delta)
        val h=ImuMath.heading(attitude)
        val numerical=(ImuMath.unwrap(h,ImuMath.heading(next))-h)/dt
        assertEquals(numerical,ImuMath.headingRate(attitude,w),1e-6)
        assertTrue(abs(ImuMath.headingRate(attitude,w)+w[2])>0.01)
        assertEquals(0.5,ImuMath.headingRate(identity,doubleArrayOf(0.0,0.0,-0.5)),1e-10)
    }
    @Test fun headingCrossingAndVerticalForwardAreHandled() {
        val h359=359*PI/180
        assertEquals(361.0,ImuMath.unwrap(h359,1*PI/180)*180/PI,1e-8)
        assertEquals(2.0,ImuMath.wrapHeading(1*PI/180-h359)*180/PI,1e-8)
        val vertical=doubleArrayOf(0.0,0.0,1.0,0.0,1.0,0.0,-1.0,0.0,0.0)
        assertTrue(ImuMath.heading(vertical).isNaN())
        assertTrue(ImuMath.headingRate(vertical,doubleArrayOf(0.0,0.0,1.0)).isNaN())
    }
    @Test(expected=IllegalArgumentException::class)
    fun forwardCannotBeParallelToUp() {
        ImuMath.mount(doubleArrayOf(0.0,0.0,9.8),doubleArrayOf(0.0,0.0,1.0))
    }
}
