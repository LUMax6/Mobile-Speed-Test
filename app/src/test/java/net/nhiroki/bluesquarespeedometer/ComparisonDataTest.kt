package net.nhiroki.bluesquarespeedometer

import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class ComparisonDataTest {
    private fun point(t: Long,v: Double?=10.0)=ComparisonPoint(t,v,v!=null)
    @Test fun receivePairingUsesBoundAndPreservesGpsRows() {
        val wheel=listOf(point(1_000_000_000),point(4_000_000_000))
        val gps=listOf(point(1_300_000_000,12.0),point(1_500_000_000,13.0),point(2_500_000_000),point(4_000_000_000,null))
        val pairs=ComparisonData.pair(gps,wheel)
        assertEquals(4,pairs.size)
        assertEquals(2.0,pairs[0].difference!!,0.0)
        assertEquals(pairs[0].wheel,pairs[1].wheel)
        assertNull(pairs[2].wheel)
        assertNull(pairs[3].difference)
    }
    @Test fun invalidNearestPointBlocksPairing() {
        val points=listOf(point(1_000_000_000),point(1_500_000_000,null))
        assertNull(ComparisonData.nearest(points,1_600_000_000))
    }
    @Test fun freshnessRejectsFutureAndExpiredTimestamps() {
        assertTrue(ComparisonData.fresh(4_000_000_000,1_000_000_000))
        assertFalse(ComparisonData.fresh(4_000_000_001,1_000_000_000))
        assertFalse(ComparisonData.fresh(4_000_000_000,5_000_000_000))
        assertFalse(ComparisonData.fresh(4_000_000_000,0))
    }
    @Test fun rawCsvPreservesIntegerNanosecondsAndMissingValues() {
        val root=Files.createTempDirectory("comparison-csv").toFile()
        try {
            val file=java.io.File(root,"gps.csv")
            file.writeText("received_ns,fix_ns,delivery_ns,speed_m_s,valid\n"+
                "9007199254740993,9007199254740991,2,5.5,true\n"+
                "9007199254740994,9007199254740992,2,,false\n"+
                "truncated,row\n")
            val data=ComparisonData.readGps(file)
            assertEquals(2,data.size)
            assertEquals(9007199254740993L,data[0].receivedNs)
            assertEquals(9007199254740991L,data[0].fixNs)
            assertEquals(19.8,data[0].kmh!!,1e-12)
            assertNull(data[1].kmh)
        } finally { root.deleteRecursively() }
    }
    @Test fun wheelReaderKeepsGapsButSkipsDuplicateSpeedSamples() {
        val root=Files.createTempDirectory("wheel-csv").toFile()
        try {
            val file=java.io.File(root,"wheel.csv")
            file.writeText("received_ns,segment,status,start_relative_ticks,end_relative_ticks,speed_km_h\n"+
                "100,1,valid,0,1024,12\n"+
                "101,1,duplicate,,,\n"+
                "102,2,baseline,,,\n"+
                "103,3,valid_counter_wrap_assumed,0,1024,12\n")
            val data=ComparisonData.readWheel(file)
            assertEquals(3,data.size)
            assertTrue(data[0].valid)
            assertFalse(data[1].valid)
            assertFalse(data[2].valid)
            assertEquals(1024L,data[0].endTicks)
        } finally { root.deleteRecursively() }
    }
    @Test fun rangeIndexIsInclusiveAndCountsDeliverySeparately() {
        val pairs=listOf(
            PairedSpeed(point(10).copy(deliveryNs=1_000_000),point(10)),
            PairedSpeed(point(20,null).copy(deliveryNs=3_000_000),null),
            PairedSpeed(point(30).copy(deliveryNs=-1),point(30)))
        val index=ComparisonRangeIndex(pairs)
        val summary=index.summary(10,20)
        assertEquals(2,summary.count)
        assertEquals(1,summary.validPairs)
        assertEquals(2,summary.deliveryCount)
        assertEquals(2.0,summary.deliveryMeanMs!!,0.0)
        assertEquals(2,index.slice(20,30).size)
        assertEquals(0,index.summary(40,50).count)
    }
    @Test fun crossingRangeHandlesCannotCreateEmptyOrReversedSelection() {
        for(start in listOf(0.0,5.0,10.0)) for(end in listOf(0.0,4.0,10.0)) for(movingStart in listOf(true,false)) {
            val range=ComparisonData.selectionRange(start,end,10.0,movingStart)
            assertTrue(range.first>=0.0 && range.second<=10.0)
            assertTrue(range.second-range.first>=0.1-1e-9)
        }
    }
    @Test fun cachedGpsMeasurementsDoNotBecomeFreshCurvePoints() {
        val root=Files.createTempDirectory("stale-gps").toFile()
        try {
            val file=java.io.File(root,"gps.csv")
            file.writeText("received_ns,fix_ns,delivery_ns,speed_m_s,valid\n"+
                "5000000000,1000000000,4000000000,5,true\n"+
                "6000000000,7000000000,-1000000000,5,true\n")
            val points=ComparisonData.readGps(file)
            assertEquals(2,points.size)
            assertTrue(points.all { !it.valid && it.kmh==null })
            assertTrue(file.readText().contains(",5,true"))
        } finally { root.deleteRecursively() }
    }
    @Test fun plotReductionPreservesPeakAndBreaksAcrossGaps() {
        val original=(0 until 1000).map { point(it*1_000_000_000L,if(it==501) 80.0 else 10.0) }
        val reduced=ComparisonData.plot(original,100)
        assertTrue(reduced.size<=100)
        assertEquals(80.0,reduced.maxOf { it.kmh ?: 0.0 },0.0)
        val gaps=original.toMutableList()
        gaps[500]=gaps[500].copy(kmh=null,valid=false)
        assertTrue(ComparisonData.plot(gaps,100).any { !it.valid })
        assertEquals(1000,original.size)
    }
}
