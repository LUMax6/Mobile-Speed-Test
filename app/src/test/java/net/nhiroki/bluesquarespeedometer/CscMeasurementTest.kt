package net.nhiroki.bluesquarespeedometer

import org.junit.Assert.*
import org.junit.Test

class CscMeasurementTest {
    private fun m(rev: Long,tick: Int)=CscMeasurement(1,rev,tick,null,null)
    private fun running(rev: Long=10,tick: Int=1000): WheelCalculator {
        val c=WheelCalculator(2100)
        c.receive(m(rev-1,(tick-1024) and 65535),1_000_000_000)
        c.receive(m(rev,tick),2_000_000_000)
        return c
    }
    @Test fun parsesUnsignedLittleEndianAndCrank() {
        val p=CscMeasurement.parse(byteArrayOf(3,-1,-1,-1,-1,-1,-1,0x34,0x12,0x78,0x56))
        assertEquals(4294967295L,p.revolutions)
        assertEquals(65535,p.ticks)
        assertEquals(0x1234,p.crankRevolutions)
        assertEquals(0x5678,p.crankTicks)
        assertNull(CscMeasurement.parse(byteArrayOf(2,1,0,2,0)).revolutions)
    }
    @Test(expected=IllegalArgumentException::class)
    fun rejectsTruncatedWheel() { CscMeasurement.parse(byteArrayOf(1,0)) }
    @Test(expected=IllegalArgumentException::class)
    fun rejectsReservedFlags() { CscMeasurement.parse(byteArrayOf(4)) }
    @Test fun calculatesIntervalAverageAndDuplicate() {
        val c=running()
        val result=c.receive(m(11,2024),3_000_000_000)
        assertEquals(2.1,result.speed!!,1e-10)
        assertEquals(0L,result.startTicks)
        assertEquals(1024L,result.endTicks)
        assertNull(c.receive(m(11,2024),4_000_000_000).speed)
    }
    @Test fun handlesTimerAndCounterBoundary() {
        val timer=running(10,65000).receive(m(11,(65000+1024) and 65535),3_000_000_000)
        assertEquals(2.1,timer.speed!!,1e-10)
        val counter=running(0xffffffffL,1000).receive(m(0,2024),3_000_000_000)
        assertTrue(counter.counterWrap)
        assertEquals("valid_counter_wrap_assumed",counter.status)
    }
    @Test fun resetsAfterDisconnectRestartAndLongGap() {
        val c=running()
        c.reset()
        assertNull(c.receive(m(30,4000),3_000_000_000).speed)
        assertNull(c.receive(m(31,5024),4_000_000_000).speed)
        assertNotNull(c.receive(m(32,6048),5_000_000_000).speed)
        assertNull(c.receive(m(33,7072),70_000_000_000).speed)
        assertNull(c.receive(m(34,8096),71_000_000_000).speed)
        assertNotNull(c.receive(m(35,9120),72_000_000_000).speed)
        assertEquals("counter_reset_or_reverse",c.receive(m(0,10000),73_000_000_000).status)
    }
    @Test fun repeatedIdleNotificationsCannotHideMultipleWraps() {
        val c=running()
        for(i in 3..80) assertNull(c.receive(m(10,1000),i*1_000_000_000L).speed)
        assertNull(c.receive(m(11,2024),81_000_000_000).speed)
        assertNotNull(c.receive(m(12,3048),82_000_000_000).speed)
    }
    @Test fun rejectsImpossibleJumpsAndInvalidGpsSpeed() {
        assertNull(running().receive(m(100,1001),3_000_000_000).speed)
        assertFalse(GpsSampleValidity.valid(false,0f))
        assertFalse(GpsSampleValidity.valid(true,Float.NaN))
        assertFalse(GpsSampleValidity.valid(true,-1f))
        assertTrue(GpsSampleValidity.valid(true,0f))
    }
}
