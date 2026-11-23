package net.nhiroki.bluesquarespeedometer

import android.content.ClipData
import android.content.Intent
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import java.util.concurrent.Executors

class SpeedRecordsActivity : AppCompatActivity() {
    private var selectedName: String? = null
    private val importCsv = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val worker = Executors.newSingleThreadExecutor()
            worker.execute {
                try {
                    val points = contentResolver.openInputStream(uri)?.bufferedReader()?.use { SpeedCsv.parse(it) }
                        ?: error("无法读取文件")
                    runOnUiThread { chart.points = points }
                } catch (e: Exception) { message("分析失败：${e.localizedMessage}") }
            }
            worker.shutdown()
        }
    }
    private lateinit var chart: SpeedChartView
    private val export = registerForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri ->
        if (uri != null) SpeedLog.snapshot(this, selectedName) { file, error ->
            if (file == null) message(error ?: "无记录") else {
                Executors.newSingleThreadExecutor().apply {
                    execute {
                        try {
                            val output = contentResolver.openOutputStream(uri, "wt")
                                ?: throw java.io.IOException("无法打开导出文件")
                            output.use { out -> file.inputStream().use { it.copyTo(out) } }
                            message("导出成功")
                        } catch (e: Exception) { message("导出失败：${e.localizedMessage}") }
                        finally { file.delete() }
                    }
                    shutdown()
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        selectedName = savedInstanceState?.getString("selectedRecord")
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 24, 24, 24)
        }
        setContentView(layout)
        ViewCompat.setOnApplyWindowInsetsListener(layout) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left + 24, bars.top + 24, bars.right + 24, bars.bottom + 24)
            insets
        }
        layout.addView(TextView(this).apply {
            text = "速度记录\n每次点击开始记录都会创建独立的 CSV 文件。测速页面收到定位后写入数据，切换到后台后不采集。\n字段：Unix 毫秒时间、本地时分秒、纬度、经度、速度、速度精度估计（均为 m/s）。另含样本接收年龄（data_age_ms，毫秒）、测量与接收的单调时间戳（纳秒）。年龄为测量到回调接收的时间差，不等于全部动态滞后。缺失值留空，记录保留原始小数。\n导出可保存到本机或系统文件选择器中的云盘；分享可选择支持文件的上传应用。"
        })
        layout.addView(Button(this).apply {
            text = "导出 CSV"
            setOnClickListener {
                val name = selectedName
                if (name == null) message("暂无本地记录") else export.launch(name)
            }
        })
        layout.addView(Button(this).apply {
            text = "分享 / 上传 CSV"
            setOnClickListener {
                SpeedLog.snapshot(this@SpeedRecordsActivity, selectedName) { file, error ->
                    runOnUiThread {
                        if (file == null) message(error ?: "无记录")
                        else try {
                            val uri = FileProvider.getUriForFile(this@SpeedRecordsActivity, "${packageName}.records", file)
                            val intent = Intent(Intent.ACTION_SEND).apply {
                                type = "text/csv"
                                putExtra(Intent.EXTRA_STREAM, uri)
                                clipData = ClipData.newRawUri("速度记录", uri)
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                            startActivity(Intent.createChooser(intent, "分享 / 上传速度记录"))
                        } catch (e: Exception) { message("分享失败：${e.localizedMessage}") }
                    }
                }
            }
        })
        val recordPicker = Button(this)
        recordPicker.text = selectedName ?: "正在读取本地记录…"
        recordPicker.isEnabled = false
        layout.addView(recordPicker)
        SpeedLog.listRecords(this) { names ->
            if (isDestroyed) return@listRecords
            selectedName = selectedName?.takeIf { it in names } ?: names.firstOrNull()
            recordPicker.text = selectedName ?: "暂无本地记录"
            recordPicker.isEnabled = names.isNotEmpty()
            recordPicker.setOnClickListener {
                android.app.AlertDialog.Builder(this)
                    .setItems(names.toTypedArray()) { _, index ->
                        selectedName = names[index]
                        recordPicker.text = selectedName
                    }.show()
            }
        }
        chart = SpeedChartView(this)
        layout.addView(Button(this).apply {
            text = "分析所选本地 CSV"
            setOnClickListener {
                SpeedLog.snapshot(this@SpeedRecordsActivity, selectedName) { file, error ->
                    try {
                        if (file == null) message(error ?: "无记录") else {
                            val points = file.bufferedReader().use { SpeedCsv.parse(it) }
                            runOnUiThread { chart.points = points }
                        }
                    } catch (e: Exception) { message("分析失败：${e.localizedMessage}") }
                    finally { file?.delete() }
                }
            }
        })
        layout.addView(Button(this).apply {
            text = "导入 CSV 分析"
            setOnClickListener { importCsv.launch(arrayOf("*/*")) }
        })
        layout.addView(chart, LinearLayout.LayoutParams(-1, 0, 1f))
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("selectedRecord", selectedName)
        super.onSaveInstanceState(outState)
    }

    private fun message(text: String) {
        runOnUiThread { Toast.makeText(this, text, Toast.LENGTH_LONG).show() }
    }
}
