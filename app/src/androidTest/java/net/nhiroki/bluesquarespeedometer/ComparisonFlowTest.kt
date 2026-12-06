package net.nhiroki.bluesquarespeedometer

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.filters.SdkSuppress
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.zip.ZipFile

/** Real Android lifecycle/storage smoke test; does not inject or emulate Garmin values. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion=28)
class ComparisonFlowTest {
    private fun await(description: String,predicate: ()->Boolean) {
        val end=SystemClock.elapsedRealtime()+10_000
        while(!predicate() && SystemClock.elapsedRealtime()<end) SystemClock.sleep(50)
        assertTrue(description,predicate())
    }
    @Test fun recordingSurvivesActivityRecreationAndExportsOriginalFiles() {
        assumeTrue("Do not interrupt a user's active experiment",ComparisonService.instance?.currentDirectory==null)
        val instrumentation=InstrumentationRegistry.getInstrumentation()
        val context=instrumentation.targetContext
        val permissions=mutableListOf(Manifest.permission.ACCESS_FINE_LOCATION,Manifest.permission.ACCESS_COARSE_LOCATION)
        if(Build.VERSION.SDK_INT>=31) permissions.addAll(listOf(Manifest.permission.BLUETOOTH_SCAN,Manifest.permission.BLUETOOTH_CONNECT))
        for(permission in permissions) instrumentation.uiAutomation.grantRuntimePermission(context.packageName,permission)
        val activity=instrumentation.startActivitySync(Intent(context,HomeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        val existed=ComparisonService.instance!=null
        ContextCompat.startForegroundService(context,Intent(context,ComparisonService::class.java))
        await("Foreground service should start") { ComparisonService.instance!=null }
        val service=ComparisonService.instance!!
        var directory: File?=null
        try {
            service.startRecord(2100,"自动化采集验证","混合","只验证 Android 采集与导出，未连接 Garmin")
            await("Recording should start") { ComparisonService.snapshot.recording }
            val origin=ComparisonService.snapshot.originNs
            directory=ComparisonRepository.find(context,service.currentDirectory!!)
            instrumentation.runOnMainSync { activity.recreate() }
            SystemClock.sleep(1200)
            assertSame(service,ComparisonService.instance)
            assertTrue(ComparisonService.snapshot.recording)
            assertEquals(origin,ComparisonService.snapshot.originNs)
            service.stopRecord()
            await("Recording should stop and drain its writer") { !ComparisonService.snapshot.recording && service.currentDirectory==null }
            val experiment=ComparisonRepository.read(directory)
            assertEquals("自动化采集验证",experiment.name)
            assertTrue(experiment.id.isNotBlank())
            assertTrue(experiment.durationNs>0)
            assertEquals("user_stop",experiment.metadata.getString("state"))
            val original=File(directory,"gps_raw.csv").readBytes()
            assertTrue(String(original).startsWith("received_ns,fix_ns"))
            assertTrue(File(directory,"ble_raw.csv").isFile)
            assertTrue(File(directory,"wheel.csv").isFile)
            val zip=ComparisonRepository.prepareExport(context,experiment)
            assertArrayEquals(original,File(directory,"gps_raw.csv").readBytes())
            ZipFile(zip).use { archive ->
                for(name in listOf("metadata.json","gps_raw.csv","ble_raw.csv","wheel.csv","events.csv","aligned.csv","analysis.json"))
                    assertNotNull(name,archive.getEntry(name))
                val analysis=JSONObject(archive.getInputStream(archive.getEntry("analysis.json")).bufferedReader().use { it.readText() })
                assertEquals("pending",analysis.getString("status"))
                assertTrue(analysis.isNull("response_delay_ms"))
            }
            val detail=instrumentation.startActivitySync(Intent(context,ComparisonDetailActivity::class.java)
                .putExtra("directory",directory.name).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            await("Experiment detail should render the pending analysis result") {
                var ready=false
                instrumentation.runOnMainSync {
                    fun contains(view: android.view.View): Boolean {
                        if(view is android.widget.TextView && view.text.toString().contains("GPS 相对轮速响应延迟：待分析")) return true
                        if(view is android.view.ViewGroup) return (0 until view.childCount).any { contains(view.getChildAt(it)) }
                        return false
                    }
                    ready=contains(detail.window.decorView)
                }
                ready
            }
            instrumentation.uiAutomation.takeScreenshot()?.let { bitmap ->
                java.io.File(context.externalCacheDir,"comparison-detail-qa.png").outputStream().use {
                    bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it)
                }
                bitmap.recycle()
            }
            instrumentation.runOnMainSync { detail.finish() }
            ComparisonRepository.edit(experiment,"自动化验证已编辑","备注已保存","匀速")
            val edited=ComparisonRepository.read(directory)
            assertEquals("自动化验证已编辑",edited.name)
            assertEquals(2100,edited.metadata.getInt("circumference_mm"))
            ComparisonRepository.delete(edited)
            assertFalse(directory.exists())
            zip.delete()
        } finally {
            if(service.currentDirectory==directory?.name) {
                service.stopRecord()
                await("Clean up test recording") { service.currentDirectory==null }
            }
            directory?.takeIf { it.isDirectory }?.let {
                // Only this test's uniquely generated experiment is eligible for cleanup.
                val metadata=ComparisonRepository.read(it).metadata
                if(metadata.optString("experiment_name").startsWith("自动化"))
                    ComparisonRepository.delete(ComparisonRepository.read(it))
            }
            if(!existed) context.stopService(Intent(context,ComparisonService::class.java))
        }
    }
}
