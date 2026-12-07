package net.nhiroki.bluesquarespeedometer

import org.junit.Assert.*
import org.junit.Test
import java.util.TimeZone

class ImuWallClockTest {
    @Test fun beijingMillisecondsIgnorePhoneDefaultTimezone() {
        val previous=TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"))
            val clock=ImuWallClock(5_000_000_000L,0)
            assertEquals("12860256,1970-01-01,11:34:20.256",clock.columns(5_000_000_000L+12_860_256_000_000L))
        } finally { TimeZone.setDefault(previous) }
    }
    @Test fun dateChangesAtBeijingMidnight() {
        val clock=ImuWallClock(1_000_000_000L,57_599_999)
        assertEquals("57599999,1970-01-01,23:59:59.999",clock.columns(1_000_000_000L))
        assertEquals("57600000,1970-01-02,00:00:00.000",clock.columns(1_001_000_000L))
    }
    @Test fun delayedArrivalDoesNotShiftEventTimeAndNanosecondsStayInteger() {
        val anchor=382230021322706L
        val clock=ImuWallClock(anchor,1796610282717L)
        assertEquals(1796610282718L,clock.unixMs(anchor+1_999_999))
        assertEquals(1796610282716L,clock.unixMs(anchor-1))
        val event=anchor+100_000_000
        val reception=event+500_000_000
        assertEquals(500,clock.unixMs(reception)-clock.unixMs(event))
        assertEquals("event_unix_ms,beijing_date,beijing_time",ImuWallClock.HEADER)
    }
}
