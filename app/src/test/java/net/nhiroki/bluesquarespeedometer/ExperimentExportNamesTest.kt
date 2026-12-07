package net.nhiroki.bluesquarespeedometer

import java.util.TimeZone
import org.junit.Assert.*
import org.junit.Test

class ExperimentExportNamesTest {
    @Test fun exportUsesExperimentStartInBeijingNotPhoneTimezone() {
        val previous=TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"))
            assertEquals("1970-01-01_08-00-01-256_imu.zip",
                ExperimentExportNames.fileName("imu",1256,"experiment_999999_uuid",99999999))
            assertEquals("1970-01-01_08-00-01-256_speed.zip",
                ExperimentExportNames.fileName("speed",1256,"experiment_999999_uuid",99999999))
        } finally { TimeZone.setDefault(previous) }
    }
    @Test fun oldExperimentWithoutMetadataRetainsOriginalStartDate() {
        assertEquals("1970-01-01_08-00-01-256_imu.zip",
            ExperimentExportNames.fileName("imu",0,"experiment_1256_3292f4fb-8a7d-42f9-9b8b-4ba7b0518e73",99999999))
    }
    @Test fun malformedLegacyIdFallsBackWithoutPuttingItInFileName() {
        assertEquals("1970-01-01_08-00-02-345_speed.zip",
            ExperimentExportNames.fileName("speed",0,"experiment_broken",2345))
        assertEquals("1970-01-01_08-00-02-345_speed.zip",
            ExperimentExportNames.fileName("speed",0,"experiment_999999999999999999999999999_uuid",2345))
    }
}
