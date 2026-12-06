package net.nhiroki.bluesquarespeedometer

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import org.json.JSONObject
import java.io.File
import kotlin.math.*

class ComparisonDetailActivity: AppCompatActivity() {
    private lateinit var content: LinearLayout
    private var data: ComparisonExperimentData?=null
    private var chart: ComparisonChart?=null
    private var samples: LinearLayout?=null
    private var analysisText: TextView?=null
    private var rangeText: TextView?=null
    private var page=0
    private var rangeStart=0.0
    private var rangeEnd=Double.MAX_VALUE
    private var restoredRange=false
    private var table=false
    private var busy=false
    private var token=0
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        page=state?.getInt("page") ?: 0
        table=state?.getBoolean("table") ?: false
        rangeStart=state?.getDouble("start") ?: 0.0
        rangeEnd=state?.getDouble("end") ?: Double.MAX_VALUE
        restoredRange=state!=null
        val root=ComparisonUi.column(this).apply { setBackgroundColor(ComparisonUi.color(this@ComparisonDetailActivity,R.color.app_background)) }
        val header=ComparisonUi.column(this).apply { val p=ComparisonUi.dp(this@ComparisonDetailActivity,16); setPadding(p,p,p,0) }
        ComparisonUi.button(header,"‹ 返回实验记录") { finish() }
        header.addView(ComparisonUi.text(this,"实验详情",26f,true)); root.addView(header)
        content=ComparisonUi.column(this).apply { val p=ComparisonUi.dp(this@ComparisonDetailActivity,16); setPadding(p,p,p,p) }
        root.addView(ScrollView(this).apply { addView(content) },LinearLayout.LayoutParams(-1,0,1f))
        setContentView(root)
        val dark=(resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK)==android.content.res.Configuration.UI_MODE_NIGHT_YES
        androidx.core.view.WindowInsetsControllerCompat(window,root).apply { isAppearanceLightStatusBars=!dark; isAppearanceLightNavigationBars=!dark }
        ViewCompat.setOnApplyWindowInsetsListener(root) { view,insets->
            val bars=insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            view.setPadding(bars.left,bars.top,bars.right,bars.bottom); insets
        }
        reload()
    }
    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt("page",page); outState.putBoolean("table",table)
        outState.putDouble("start",rangeStart); outState.putDouble("end",rangeEnd)
        super.onSaveInstanceState(outState)
    }
    private fun reload() {
        content.removeAllViews(); content.addView(ComparisonUi.text(this,"正在读取原始数据…"))
        val generation=++token
        ComparisonRepository.io.execute {
            try {
                val directory=ComparisonRepository.find(this,intent.getStringExtra("directory") ?: error("缺少实验编号"))
                val experiment=ComparisonRepository.read(directory)
                check(directory.isDirectory) { "实验已被删除" }
                check(!experiment.active) { "该实验仍在记录，请先停止后查看详情" }
                val loaded=ComparisonRepository.load(directory)
                // Materialize pairing off the UI thread.
                loaded.pairs.size
                runOnUiThread {
                    if(isDestroyed || generation!=token) return@runOnUiThread
                    data=loaded
                    if(!restoredRange) rangeEnd=loaded.duration
                    rangeStart=rangeStart.coerceIn(0.0,max(0.0,loaded.duration-0.1))
                    rangeEnd=rangeEnd.coerceIn(rangeStart+0.1,loaded.duration)
                    render()
                }
            } catch(e: Exception) { runOnUiThread {
                if(!isDestroyed) { content.removeAllViews(); content.addView(ComparisonUi.text(this,e.message ?: "读取失败")) }
            } }
        }
    }
    private fun render() {
        val loaded=data ?: return
        val experiment=loaded.experiment
        val m=experiment.metadata
        content.removeAllViews()
        val overview=ComparisonUi.card(content)
        overview.addView(ComparisonUi.text(this,experiment.name,22f,true))
        overview.addView(ComparisonUi.text(this,"编号 ${experiment.id}\n${experiment.date}\n时长 ${ComparisonUi.duration(experiment.durationNs)} · 场景 ${m.optString("scene","未标注")}",14f))
        overview.addView(ComparisonUi.text(this,"${experiment.integrity}\n${m.optString("phone","未知手机")} · Android ${m.optString("android","—")} · App ${m.optString("app","—")}\n轮周长 ${m.optInt("circumference_mm")} mm\n定位配置 ${m.optString("gps_request","未记录")}\n备注 ${m.optString("notes").ifBlank { "—" }}",13f))
        ComparisonUi.button(overview,"编辑名称、场景与备注") { edit(experiment) }
        val plot=ComparisonUi.card(content)
        plot.addView(ComparisonUi.text(this,"接收时间对比",18f,true))
        ComparisonUi.legend(plot)
        plot.addView(ComparisonUi.text(this,"按手机收到数据的单调时间展示 · 拖动平移 / 双指缩放\n大记录仅图形按分桶极值简化，缺口保留；采样明细与原始文件完整。",12f,false,R.color.comparison_muted))
        chart=ComparisonChart(this).apply {
            interactive=true
            inspectGps=loaded.gps; inspectWheel=loaded.wheel
            data(loaded.gpsChart,loaded.wheelChart,experiment.startNs,0.0,loaded.duration,true)
            range(rangeStart,rangeEnd)
            plot.addView(this,LinearLayout.LayoutParams(-1,ComparisonUi.dp(this@ComparisonDetailActivity,260)))
        }
        val inspection=ComparisonUi.text(this,"点击查看附近真实样本",12f,false,R.color.comparison_muted)
        plot.addView(inspection); chart?.onInspect={ inspection.text=it }
        ComparisonUi.button(plot,"放大图表") { chart?.zoom(0.5) }
        ComparisonUi.button(plot,"缩小图表") { chart?.zoom(2.0) }
        ComparisonUi.button(plot,"测量时间对比（缺少可信时钟映射）") {}.isEnabled=false
        val range=ComparisonUi.card(content)
        range.addView(ComparisonUi.text(this,"选择分析与明细范围",17f,true))
        rangeText=ComparisonUi.text(this,"").also { range.addView(it) }
        val start=SeekBar(this).apply { max=1000; progress=(rangeStart/loaded.duration*1000).toInt(); range.addView(this) }
        val end=SeekBar(this).apply { max=1000; progress=(rangeEnd/loaded.duration*1000).toInt(); range.addView(this) }
        val listener=object: SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?,progress: Int,fromUser: Boolean) {
                if(!fromUser) return
                rangeStart=start.progress/1000.0*loaded.duration
                rangeEnd=end.progress/1000.0*loaded.duration
                val bounds=ComparisonData.selectionRange(rangeStart,rangeEnd,loaded.duration,seekBar===start)
                rangeStart=bounds.first; rangeEnd=bounds.second
                page=0; chart?.range(rangeStart,rangeEnd); updateRange(); renderSamples()
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        }
        start.setOnSeekBarChangeListener(listener); end.setOnSeekBarChangeListener(listener)
        ComparisonUi.button(range,"使用当前图表可见范围") {
            rangeStart=chart?.rangeStart ?: 0.0; rangeEnd=chart?.rangeEnd ?: loaded.duration
            start.progress=(rangeStart/loaded.duration*1000).toInt(); end.progress=(rangeEnd/loaded.duration*1000).toInt()
            page=0; updateRange(); renderSamples()
        }
        ComparisonUi.button(range,"恢复完整时间范围") {
            rangeStart=0.0; rangeEnd=loaded.duration; start.progress=0; end.progress=1000
            page=0; chart?.range(rangeStart,rangeEnd); updateRange(); renderSamples()
        }
        val analysis=ComparisonUi.card(content)
        analysis.addView(ComparisonUi.text(this,"延迟与分析状态",18f,true))
        analysisText=ComparisonUi.text(this,"").also { analysis.addView(it) }
        val sampleCard=ComparisonUi.card(content)
        sampleCard.addView(ComparisonUi.text(this,"采样明细 · km/h",18f,true))
        sampleCard.addView(ComparisonUi.text(this,"GPS 每个原始样本一行。轮速按接收时间 ±1s 最近值配对，可重复使用；无插值。差值 = GPS − Garmin。",12f,false,R.color.comparison_muted))
        ComparisonUi.button(sampleCard,if(table) "切换紧凑布局" else "查看完整横向表格") { table=!table; renderSamples() }
        samples=ComparisonUi.column(this).also { sampleCard.addView(it) }
        val export=ComparisonUi.card(content)
        ComparisonUi.button(export,"分享完整实验 ZIP",true) { share(experiment) }
        ComparisonUi.button(export,"删除实验") {
            android.app.AlertDialog.Builder(this).setTitle("删除这次实验？")
                .setMessage("将删除本机上的原始数据和元数据，请确认已导出需要保留的文件。")
                .setNegativeButton("取消",null).setPositiveButton("删除") { _,_->
                    ComparisonRepository.io.execute {
                        try { ComparisonRepository.delete(experiment); runOnUiThread { finish() } }
                        catch(e: Exception) { notify(e.message.orEmpty()) }
                    }
                }.show()
        }
        updateRange(); renderSamples()
    }
    private fun filtered(): List<PairedSpeed> {
        val loaded=data ?: return emptyList()
        return loaded.index.slice(loaded.experiment.startNs+(rangeStart*1e9).toLong(),loaded.experiment.startNs+(rangeEnd*1e9).toLong())
    }
    private fun updateRange() {
        val loaded=data ?: return
        rangeText?.text="起点 %.2f s — 终点 %.2f s".format(rangeStart,rangeEnd)
        val summary=loaded.index.summary(loaded.experiment.startNs+(rangeStart*1e9).toLong(),loaded.experiment.startNs+(rangeEnd*1e9).toLong())
        val mean=summary.deliveryMeanMs?.let { "%.1f".format(it) } ?: "—"
        val valid=summary.validPairs
        analysisText?.text="GPS 交付延迟均值：$mean ms\n交付延迟样本：${summary.deliveryCount}\n\nGPS 相对轮速响应延迟：待分析\n${if(valid<10) "配对数据不足（当前 $valid 对）。" else "当前 $valid 对接收时间样本。"}\n尚未实现经验证的响应时延算法，传感器时钟也未独立同步。正数约定为 GPS 滞后。\n\n范围 %.2f–%.2f s · 方法：接收时间最近值，无插值。".format(rangeStart,rangeEnd)
    }
    private fun value(v: Double?)=v?.let { "%.2f".format(it) } ?: "—"
    private fun renderSamples() {
        val parent=samples ?: return
        val loaded=data ?: return
        val all=filtered()
        parent.removeAllViews()
        if(all.isEmpty()) { parent.addView(ComparisonUi.text(this,"所选范围没有 GPS 样本")); return }
        page=page.coerceIn(0,(all.size-1)/25)
        val rows=all.drop(page*25).take(25)
        if(table) fullTable(parent,rows) else rows.forEach { pair ->
            val g=pair.gps; val w=pair.wheel
            val row=ComparisonUi.column(this)
            row.setPadding(0,ComparisonUi.dp(this,8),0,ComparisonUi.dp(this,8))
            row.addView(ComparisonUi.text(this,"%.2f s · %s".format((g.receivedNs-loaded.experiment.startNs)*1e-9,
                if(pair.difference!=null) "可比较（接收时间）" else if(!g.valid) "GPS 无效" else "轮速未配对"),13f,true))
            val values=LinearLayout(this)
            values.addView(ComparisonUi.text(this,"GPS ${value(g.kmh)}",14f,true,R.color.gps_blue),LinearLayout.LayoutParams(0,-2,1f))
            values.addView(ComparisonUi.text(this,"Garmin ${value(w?.kmh)}",14f,true,R.color.wheel_orange),LinearLayout.LayoutParams(0,-2,1f))
            row.addView(values)
            row.addView(ComparisonUi.text(this,"差值 ${value(pair.difference)} km/h · 点击展开",12f,false,R.color.comparison_muted))
            row.isClickable=true; row.setOnClickListener { inspect(pair) }
            parent.addView(row)
        }
        parent.addView(ComparisonUi.text(this,"第 ${page+1} / ${(all.size+24)/25} 页 · 所选范围 ${all.size} 个 GPS 样本",13f))
        ComparisonUi.button(parent,"上一页") { if(page>0) { page--; renderSamples() } }
        ComparisonUi.button(parent,"下一页") { if((page+1)*25<all.size) { page++; renderSamples() } }
    }
    private fun fullTable(parent: LinearLayout,rows: List<PairedSpeed>) {
        val outer=LinearLayout(this)
        val times=ComparisonUi.column(this)
        val values=ComparisonUi.column(this)
        val height=ComparisonUi.dp(this,max(64,ceil(44*resources.configuration.fontScale).toInt()))
        fun cell(parent: LinearLayout,text: String,width: Int,color: Int=R.color.app_text) {
            parent.addView(ComparisonUi.text(this,text,13f,false,color),LinearLayout.LayoutParams(ComparisonUi.dp(this,width),height))
        }
        cell(times,"时间 s",72)
        val header=LinearLayout(this)
        listOf("GPS km/h","Garmin km/h","差值 km/h","状态").forEach { cell(header,it,110) }
        values.addView(header)
        rows.forEach { pair->
            val time=ComparisonUi.text(this,"%.2f".format((pair.gps.receivedNs-data!!.experiment.startNs)*1e-9),13f)
            times.addView(time,LinearLayout.LayoutParams(ComparisonUi.dp(this,72),height))
            time.setOnClickListener { inspect(pair) }
            val row=LinearLayout(this)
            cell(row,value(pair.gps.kmh),110,R.color.gps_blue); cell(row,value(pair.wheel?.kmh),110,R.color.wheel_orange)
            cell(row,value(pair.difference),110); cell(row,if(pair.difference!=null) "接收时间配对" else "未配对 / 无效",110)
            row.setOnClickListener { inspect(pair) }; values.addView(row)
        }
        outer.addView(times)
        outer.addView(HorizontalScrollView(this).apply { addView(values) },LinearLayout.LayoutParams(0,-2,1f))
        parent.addView(outer)
    }
    private fun inspect(pair: PairedSpeed) {
        val g=pair.gps; val w=pair.wheel
        val body="GPS 测量时间：${g.fixNs ?: "—"} ns\nGPS 接收时间：${g.receivedNs} ns\n交付延迟：${g.deliveryNs?.let { "%.3f".format(it*1e-6) } ?: "—"} ms\n\n轮速接收时间：${w?.receivedNs ?: "—"} ns\n轮速段号：${w?.segment ?: "—"}\n事件区间：${w?.startTicks ?: "—"}–${w?.endTicks ?: "—"} tick（每 tick 1/1024s，段内相对时间）\n\n配对：手机接收时间 ±1s 最近值\n是否插值：否\n状态：${if(pair.difference!=null) "可作接收时间比较" else if(!g.valid) g.reason else "附近无有效轮速"}\n\n传感器事件时间没有与手机精确同步。"
        android.app.AlertDialog.Builder(this).setTitle("样本原始时间")
            .setMessage(body).setPositiveButton("关闭",null).show()
    }
    private fun edit(experiment: ComparisonExperiment) {
        val form=ComparisonUi.column(this).apply { val p=ComparisonUi.dp(this@ComparisonDetailActivity,16); setPadding(p,p,p,p) }
        val name=ComparisonUi.field(form,"实验名称",experiment.name)
        val notes=ComparisonUi.field(form,"备注",experiment.metadata.optString("notes"))
        val scene=Spinner(this).apply {
            val scenes=listOf("加速","减速","匀速","混合")
            adapter=ArrayAdapter(this@ComparisonDetailActivity,android.R.layout.simple_spinner_dropdown_item,scenes)
            setSelection(scenes.indexOf(experiment.metadata.optString("scene")).coerceAtLeast(0)); form.addView(this)
        }
        android.app.AlertDialog.Builder(this).setTitle("编辑实验").setView(ScrollView(this).apply { addView(form) })
            .setNegativeButton("取消",null).setPositiveButton("保存") { _,_->
                val nameText=name.text.toString(); val noteText=notes.text.toString(); val sceneText=scene.selectedItem.toString()
                ComparisonRepository.io.execute {
                    try {
                        ComparisonRepository.edit(experiment,nameText,noteText,sceneText)
                        runOnUiThread { restoredRange=true; reload() }
                    } catch(e: Exception) { notify("保存失败：${e.message}") }
                }
            }.show()
    }
    private fun share(experiment: ComparisonExperiment) {
        if(busy) return
        busy=true
        notify("正在后台打包完整原始数据…")
        val start=rangeStart; val end=rangeEnd
        ComparisonRepository.io.execute {
            try {
                val zip=ComparisonRepository.prepareExport(this,experiment,start,end)
                runOnUiThread {
                    busy=false
                    val uri=FileProvider.getUriForFile(this,packageName+".records",zip)
                    startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("application/zip")
                        .putExtra(Intent.EXTRA_STREAM,uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),"分享实验数据"))
                }
            } catch(e: Exception) { busy=false; notify("导出失败：${e.message}") }
        }
    }
    private fun notify(message: String) { runOnUiThread { Toast.makeText(this,message,Toast.LENGTH_LONG).show() } }
}
