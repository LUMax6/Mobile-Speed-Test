package net.nhiroki.bluesquarespeedometer

import android.Manifest
import android.content.*
import android.content.pm.PackageManager
import android.graphics.*
import android.location.*
import android.os.*
import android.view.*
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import java.io.File
import kotlin.math.*

/** Compatibility entry for notifications and old shortcuts. */
class ImuActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        startActivity(Intent(this,HomeActivity::class.java).putExtra("tab",2)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        finish()
    }
}

/** Native View panel owned by HomeActivity; acquisition stays in ImuService. */
class ImuPanel(private val host: HomeActivity, savedInstanceState: Bundle?) {
    val content=ExperimentUi.column(host)
    val actions=ExperimentUi.column(host)
    private val filesDir get()=host.filesDir
    private val cacheDir get()=host.cacheDir
    private val packageName get()=host.packageName
    private val contentResolver get()=host.contentResolver
    private fun runOnUiThread(action: ()->Unit) { host.runOnUiThread { if(!host.isDestroyed) action() } }
    private fun startActivity(intent: Intent)=host.startActivity(intent)
    private lateinit var status: TextView
    private lateinit var rollValue: TextView
    private lateinit var rateValue: TextView
    private lateinit var alphaValue: TextView
    private lateinit var headingValue: TextView
    private lateinit var headingRateValue: TextView
    private lateinit var headingNote: TextView
    private lateinit var accelerationValue: TextView
    private lateinit var quality: TextView
    private lateinit var sessionState: TextView
    private lateinit var speed: TextView
    private lateinit var chart: LeanView
    private lateinit var name: EditText
    private lateinit var note: EditText
    private lateinit var rate: EditText
    private lateinit var direction: Spinner
    private lateinit var start: Button
    private lateinit var export: Button
    private lateinit var share: Button
    private val main=Handler(Looper.getMainLooper())
    private var zip: File?=null
    private var busy=false
    private var speedNs=0L
    private var observedService: ImuService?=null
    private var locationManager: LocationManager?=null
    private val permissions=host.activityResultRegistry.register("imu.permissions",ActivityResultContracts.RequestMultiplePermissions()) { requestSpeed() }
    private val save=host.activityResultRegistry.register("imu.export",ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        val source=zip
        if(uri!=null && source!=null) Thread {
            try {
                contentResolver.openOutputStream(uri)?.use { out -> source.inputStream().use { it.copyTo(out) } }
                    ?: error("无法打开目标文件")
                runOnUiThread { toast("已导出") }
            } catch(e: Exception) { runOnUiThread { toast("导出失败：${e.message}") } }
        }.start()
    }
    private val listener=object: LocationListener {
        override fun onLocationChanged(location: Location) {
            speedNs=location.elapsedRealtimeNanos
            speed.text=if(location.hasSpeed()) "速度 %.2f km/h".format(location.speed*3.6) else "速度未提供"
        }
        override fun onStatusChanged(provider: String?,status: Int,extras: Bundle?) {}
    }
    private val refresh=object: Runnable {
        override fun run() {
            val service=ImuService.instance
            status.text=ImuService.statusText
            sessionState.text=ImuService.statusText.lineSequence().take(2).joinToString("\n")
            if(service!=null && service!==observedService) chart.clear()
            observedService=service
            val data=service?.imuDisplay
            fun number(value: Double?)=if(value!=null && value.isFinite()) "%.2f".format(value) else "—"
            rollValue.text=number(data?.rollDeg)+" °"
            rateValue.text=number(data?.rateDegS)+" °/s"
            alphaValue.text=number(data?.alphaDegS2)+" °/s²"
            headingValue.text=number(data?.headingDeg)+" °"
            headingRateValue.text=number(data?.headingRateDegS)+" °/s"
            headingNote.text=if(data?.headingReference=="magnetic_north")
                "类型 11 · 磁北 0°，东 90°；右转为正，受磁场干扰"
                else "类型 15 · 校零后首个有效姿态为 0°；右转为正，航向可能漂移"
            accelerationValue.text="X  ${number(data?.x)}\nY  ${number(data?.y)}\nZ  ${number(data?.z)}"
            quality.text=data?.description ?: "开始实验并校零后显示有效派生值"
            if(data!=null) chart.data(data.plot)
            chart.visibility=if(service!=null || chart.hasData()) View.VISIBLE else View.GONE
            if(SystemClock.elapsedRealtimeNanos()-speedNs>3_000_000_000) speed.text="速度 —（无新鲜 GNSS 数据）"
            val active=service!=null
            start.isEnabled=!busy
            start.text=if(active) "停止并保存实验" else "开始实验"
            export.isEnabled=!active && !busy
            share.isEnabled=!active && !busy
            listOf(name,note,rate,direction).forEach { it.isEnabled=!active && !busy }
            main.postDelayed(this,200)
        }
    }
    init {
        val screen=ExperimentUi.Screen(content,content,actions)
        var destination=ExperimentUi.card(content)
        fun label(text: String,size: Float=16f)=TextView(host).also {
            it.text=text; it.textSize=size; it.setTextColor(ComparisonUi.color(host,R.color.app_text)); destination.addView(it)
        }
        fun field(hint: String)=EditText(host).also { it.hint=hint; destination.addView(it) }
        fun button(text: String,action: ()->Unit)=ExperimentUi.button(destination,text,destination===screen.actions,action)
        sessionState=label("尚未开始采集",14f)
        button("静止校零") { ImuService.instance?.zero() ?: toast("请先开始实验") }
        label("松手等待 1.5 秒，再保持车辆竖直静止约 2 秒。",12f)
        destination=ExperimentUi.card(content)
        label("车身侧倾角",14f)
        rollValue=label("— °",40f)
        label("正值：车身右倾 · 负值：车身左倾",12f)
        destination=ExperimentUi.card(content)
        label("侧倾运动",16f)
        label("倾角速度",13f)
        rateValue=label("— °/s",24f)
        label("倾角加速度",13f)
        alphaValue=label("— °/s²",24f)
        destination=ExperimentUi.card(content)
        label("车辆航向",16f)
        label("航向角 · 0–360°",13f)
        headingValue=label("— °",30f)
        label("航向角速度 · 右转为正",13f)
        headingRateValue=label("— °/s",24f)
        headingNote=label("类型 15 · 校零后首个有效姿态为 0°；航向可能漂移",12f)
        destination=ExperimentUi.card(content)
        label("车辆三轴线性加速度 · m/s²",16f)
        accelerationValue=label("X  —\nY  —\nZ  —",22f)
        label("X 向前 · Y 向左 · Z 向上",12f)
        destination=ExperimentUi.card(content)
        label("GNSS 速度",14f)
        speed=label("速度 —",24f).apply { setTextColor(ComparisonUi.color(host,R.color.gps_blue)) }
        destination=ExperimentUi.card(content)
        label("侧倾曲线 · 最近 60 秒",16f)
        label("开始实验后记录；未校零或数据无效时不连线。",12f)
        chart=LeanView(host).apply { visibility=View.GONE }
        destination.addView(chart,LinearLayout.LayoutParams(-1,ExperimentUi.dp(host,180)))
        destination=ExperimentUi.expandable(content,"数据质量与来源")
        quality=label("开始实验并校零后显示有效派生值",13f)
        destination=ExperimentUi.expandable(content,"实验设置")
        label("请在平地将车辆竖直静止，再校零。",14f)
        label("车辆右手系 x 向前 · y 向左 · z 向上\n侧倾正值为左侧抬高（车身右倾）。屏幕旋转不改变车辆坐标。")
        name=field("实验名称（留空：开始日期时间_imu）")
        note=field("实验备注")
        label("请求采样率 Hz",14f)
        rate=field("请求采样率 10–200 Hz").apply { inputType=2; setText("100") }
        label("选择指向车头的手机物理轴（Android 自然坐标）\n+X 屏幕右侧，+Y 屏幕顶部，+Z 屏幕朝外。选择方向须与车头尽量对齐。")
        direction=Spinner(host).apply {
            adapter=ArrayAdapter(host,android.R.layout.simple_spinner_dropdown_item,
                arrayOf("+X","−X","+Y","−Y","+Z","−Z"))
            setSelection(2)
            destination.addView(this)
        }
        if(savedInstanceState!=null) {
            name.setText(savedInstanceState.getString("name"))
            note.setText(savedInstanceState.getString("note"))
            rate.setText(savedInstanceState.getString("hz","100"))
            direction.setSelection(savedInstanceState.getInt("axis",2))
            zip=savedInstanceState.getString("zip")?.let { File(it) }
        }
        destination=screen.actions
        start=button("开始实验") {
            if(ImuService.instance!=null) {
                ImuService.instance?.stopRecording()
                return@button
            }
            val hz=rate.text.toString().toIntOrNull()
            if(hz==null || hz !in 10..200) toast("采样率请输入 10–200 Hz") else {
                if(Build.VERSION.SDK_INT>=33 && ContextCompat.checkSelfPermission(host,Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED)
                    permissions.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
                val intent=Intent(host,ImuService::class.java).putExtra("name",name.text.toString())
                    .putExtra("note",note.text.toString()).putExtra("hz",hz).putExtra("axis",direction.selectedItemPosition)
                try { ContextCompat.startForegroundService(host,intent) }
                catch(e: Exception) { toast("无法启动采集：${e.message}") }
            }
        }
        destination=ExperimentUi.card(content)
        button("事件标记") {
            val input=EditText(host)
            android.app.AlertDialog.Builder(host).setTitle("事件标签").setView(input)
                .setPositiveButton("记录") { _,_->ImuService.instance?.mark(input.text.toString()) }
                .setNegativeButton("取消",null).show()
        }
        destination=ExperimentUi.expandable(content,"导出与分享")
        export=button("选择实验并导出 ZIP") { chooseExperiment(false) }
        share=button("选择实验并分享 ZIP") { chooseExperiment(true) }
        destination=ExperimentUi.expandable(content,"传感器状态与说明")
        button("允许 GNSS 定位") { permissions.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION,Manifest.permission.ACCESS_COARSE_LOCATION)) }
        status=label("尚未开始采集")
        label("原始类型 1 加速度计 · 4 陀螺仪 · 11 系统姿态 · 15 游戏姿态 · 9 系统重力 · 10 系统线性加速度\n姿态均为估计。加减速、转弯、振动可产生干扰；持续转弯误差尚未解决。角加速度采用 200 ms 末端线性拟合，存在平滑延迟。")
    }
    fun saveState(): Bundle = Bundle().also { outState ->
        outState.putString("name",name.text.toString())
        outState.putString("note",note.text.toString())
        outState.putString("hz",rate.text.toString())
        outState.putInt("axis",direction.selectedItemPosition)
        outState.putString("zip",zip?.absolutePath)
    }
    private fun requestSpeed() {
        locationManager=host.getSystemService(android.content.Context.LOCATION_SERVICE) as LocationManager
        if(ContextCompat.checkSelfPermission(host,Manifest.permission.ACCESS_FINE_LOCATION)==PackageManager.PERMISSION_GRANTED) {
            try { locationManager?.requestLocationUpdates(LocationManager.GPS_PROVIDER,0,0f,listener) }
            catch(e: Exception) { toast("GNSS：${e.message}") }
        }
    }
    fun resume() { main.removeCallbacks(refresh); requestSpeed(); main.post(refresh) }
    fun pause() { main.removeCallbacks(refresh); locationManager?.removeUpdates(listener) }
    fun dispose() { pause(); permissions.unregister(); save.unregister() }
    private fun chooseExperiment(sharing: Boolean) {
        val dirs=File(filesDir,"imu").listFiles()?.filter { it.isDirectory }?.sortedByDescending { it.name }.orEmpty()
        if(dirs.isEmpty()) { toast("没有实验"); return }
        android.app.AlertDialog.Builder(host).setTitle("选择实验（异常中断的数据也可导出）")
            .setItems(dirs.map { directory ->
                try {
                    org.json.JSONObject(File(directory,"metadata.json").readText())
                        .optString("experiment_name").ifBlank { directory.name }
                } catch(_:Exception) { directory.name }
            }.toTypedArray()) { _,index -> pack(dirs[index],sharing) }.show()
    }
    private fun pack(directory: File,sharing: Boolean) {
        if(ImuService.instance!=null) { toast("请先停止实验"); return }
        busy=true
        Thread {
            try {
                val metadata=try { org.json.JSONObject(File(directory,"metadata.json").readText()) }
                    catch(_:Exception) { null }
                // Separate cache folders prevent different experiments with the same date from overwriting each other.
                val folder=File(File(cacheDir,"exports"),directory.name).apply { mkdirs() }
                val target=File(folder,ExperimentExportNames.fileName("imu",
                    metadata?.optLong("wall_unix_ms") ?: 0L,directory.name,directory.lastModified()))
                ImuArchive.pack(directory,target)
                runOnUiThread {
                    zip=target; busy=false
                    if(sharing) {
                        val uri=FileProvider.getUriForFile(host,packageName+".records",target)
                        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("application/zip")
                            .putExtra(Intent.EXTRA_STREAM,uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),"分享实验"))
                    } else save.launch(target.name)
                }
            } catch(e: Exception) { runOnUiThread { busy=false; toast("打包失败：${e.message}") } }
        }.start()
    }
    private fun toast(text: String)=Toast.makeText(host,text,Toast.LENGTH_LONG).show()
}

/** Snapshot uses experiment event time, never page refresh count. */
class LeanView(context: android.content.Context): View(context) {
    private var history: List<ImuPlotPoint> = emptyList()
    private val paint=Paint(Paint.ANTI_ALIAS_FLAG)
    fun hasData()=history.isNotEmpty()
    fun clear() { history=emptyList(); invalidate() }
    fun data(points: List<ImuPlotPoint>) { history=points; invalidate() }
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if(history.isEmpty()) return
        val pad=ExperimentUi.dp(context,12).toFloat()
        val bottom=height-ExperimentUi.dp(context,28).toFloat()
        val top=ExperimentUi.dp(context,12).toFloat()
        val center=(top+bottom)/2
        paint.color=ComparisonUi.color(context,R.color.chart_grid); paint.strokeWidth=1f
        canvas.drawLine(pad,center,width-pad,center,paint)
        val end=maxOf(60.0,history.last().seconds)
        val begin=maxOf(0.0,end-60)
        var previous: Pair<ImuPlotPoint,Pair<Float,Float>>?=null
        paint.color=ComparisonUi.color(context,R.color.gps_blue); paint.strokeWidth=ExperimentUi.dp(context,2).toFloat()
        history.forEach { point ->
            if(point.degrees.isFinite()) {
                val xy=(pad+((point.seconds-begin)/60*(width-2*pad)).toFloat()) to
                    (center-point.degrees.coerceIn(-90.0,90.0)*(bottom-top)/180).toFloat()
                previous?.takeIf { point.seconds-it.first.seconds in 0.0..0.6 }?.let {
                    canvas.drawLine(it.second.first,it.second.second,xy.first,xy.second,paint)
                }
                previous=point to xy
            } else previous=null
        }
        paint.color=ComparisonUi.color(context,R.color.comparison_muted)
        paint.textSize=12*resources.displayMetrics.scaledDensity
        canvas.drawText("%.0f s".format(begin),pad,height-pad,paint)
        val label="%.0f s · ±90°".format(end)
        canvas.drawText(label,width-pad-paint.measureText(label),height-pad,paint)
    }
}
