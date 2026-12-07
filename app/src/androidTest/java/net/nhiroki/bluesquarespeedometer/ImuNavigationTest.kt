package net.nhiroki.bluesquarespeedometer

import android.content.Intent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ImuNavigationTest {
    @Test fun imuStaysInsideHomeAndKeepsDraftAcrossTabs() {
        assumeTrue(ImuService.instance==null && !ComparisonService.snapshot.recording)
        val instrumentation=InstrumentationRegistry.getInstrumentation()
        val context=instrumentation.targetContext
        val existing=ComparisonService.instance
        val activity=instrumentation.startActivitySync(
            Intent(context,HomeActivity::class.java).putExtra("tab",2).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        try {
            instrumentation.runOnMainSync {
                fun views(view: View): List<View> =
                    listOf(view)+(if(view is ViewGroup) (0 until view.childCount).flatMap { views(view.getChildAt(it)) } else emptyList())
                fun all()=views(activity.window.decorView)
                fun tab(text: String)=all().filterIsInstance<Button>().single { it.text.toString()==text }
                assertTrue(tab("IMU 实验").isSelected)
                assertNotNull(tab("实时对比"))
                assertNotNull(tab("实验记录"))
                assertNotNull(tab("设置"))
                assertEquals(View.GONE,all().filterIsInstance<LeanView>().single().visibility)
                assertTrue(all().filterIsInstance<TextView>().any { it.text.toString()=="车辆三轴线性加速度 · m/s²" })
                val name=all().filterIsInstance<EditText>().single { it.hint.toString().startsWith("实验名称") }
                name.setText("保留草稿")
                tab("实时对比").performClick()
                tab("IMU 实验").performClick()
                assertTrue(tab("IMU 实验").isSelected)
                assertEquals("保留草稿",all().filterIsInstance<EditText>().single { it.hint.toString().startsWith("实验名称") }.text.toString())
                assertEquals(View.GONE,all().filterIsInstance<LeanView>().single().visibility)
                tab("设置").performClick()
                assertTrue(tab("设置").isSelected)
                activity.finish()
            }
        } finally {
            instrumentation.runOnMainSync { if(!activity.isFinishing) activity.finish() }
            if(existing==null) context.stopService(Intent(context,ComparisonService::class.java))
        }
    }
}
