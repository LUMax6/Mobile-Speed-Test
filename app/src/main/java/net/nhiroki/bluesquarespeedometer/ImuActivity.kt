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

class ImuActivity : AppCompatActivity() {
    private lateinit var status: TextView
    private lateinit var values: TextView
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
    private var locationManager: LocationManager?=null
    private val permissions=registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { requestSpeed() }
    private val save=registerForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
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
            values.text=service?.derivedText ?: "派生数据需开始采集并校零"
            chart.add(ImuService.angle)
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
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val screen=ExperimentUi.screen(this,"车辆姿态","IMU 实验 · 可后台记录")
        val content=screen.content
        var destination=ExperimentUi.card(content)
        fun label(text: String,size: Float=16f)=TextView(this).also {
            it.text=text; it.textSize=size; it.setTextColor(ComparisonUi.color(this,R.color.app_text)); destination.addView(it)
        }
        fun field(hint: String)=EditText(this).also { it.hint=hint; destination.addView(it) }
        fun button(text: String,action: ()->Unit)=ExperimentUi.button(destination,text,destination===screen.actions,action)
        label("实时运动数据",16f)
        sessionState=label("尚未开始采集",13f)
        speed=label("速度 —",20f).apply { setTextColor(ComparisonUi.color(this@ImuActivity,R.color.gps_blue)) }
        values=label("倾角 —",24f)
        chart=LeanView(this); destination.addView(chart,LinearLayout.LayoutParams(-1,ExperimentUi.dp(this,160)))
        destination=ExperimentUi.expandable(content,"实验设置")
        label("请在平地将车辆竖直静止，再校零。",14f)
        label("车辆右手系 x 向前 · y 向左 · z 向上\n侧倾正值为左侧抬高（车身右倾）。屏幕旋转不改变车辆坐标。")
        name=field("实验名称")
        note=field("实验备注")
        label("请求采样率 Hz",14f)
        rate=field("请求采样率 10–200 Hz").apply { inputType=2; setText("100") }
        label("选择指向车头的手机物理轴（Android 自然坐标）\n+X 屏幕右侧，+Y 屏幕顶部，+Z 屏幕朝外。选择方向须与车头尽量对齐。")
        direction=Spinner(this).apply {
            adapter=ArrayAdapter(this@ImuActivity,android.R.layout.simple_spinner_dropdown_item,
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
                if(Build.VERSION.SDK_INT>=33 && ContextCompat.checkSelfPermission(this,Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED)
                    permissions.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
                val intent=Intent(this,ImuService::class.java).putExtra("name",name.text.toString())
                    .putExtra("note",note.text.toString()).putExtra("hz",hz).putExtra("axis",direction.selectedItemPosition)
                try { ContextCompat.startForegroundService(this,intent) }
                catch(e: Exception) { toast("无法启动采集：${e.message}") }
            }
        }
        destination=ExperimentUi.card(content)
        button("静止校零") { ImuService.instance?.zero() ?: toast("请先开始实验") }
        button("事件标记") {
            val input=EditText(this)
            android.app.AlertDialog.Builder(this).setTitle("事件标签").setView(input)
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
    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("name",name.text.toString())
        outState.putString("note",note.text.toString())
        outState.putString("hz",rate.text.toString())
        outState.putInt("axis",direction.selectedItemPosition)
        outState.putString("zip",zip?.absolutePath)
        super.onSaveInstanceState(outState)
    }
    private fun requestSpeed() {
        locationManager=getSystemService(LOCATION_SERVICE) as LocationManager
        if(ContextCompat.checkSelfPermission(this,Manifest.permission.ACCESS_FINE_LOCATION)==PackageManager.PERMISSION_GRANTED) {
            try { locationManager?.requestLocationUpdates(LocationManager.GPS_PROVIDER,0,0f,listener) }
            catch(e: Exception) { toast("GNSS：${e.message}") }
        }
    }
    override fun onResume() { super.onResume(); requestSpeed(); main.post(refresh) }
    override fun onPause() { main.removeCallbacks(refresh); locationManager?.removeUpdates(listener); super.onPause() }
    private fun chooseExperiment(sharing: Boolean) {
        val dirs=File(filesDir,"imu").listFiles()?.filter { it.isDirectory }?.sortedByDescending { it.name }.orEmpty()
        if(dirs.isEmpty()) { toast("没有实验"); return }
        android.app.AlertDialog.Builder(this).setTitle("选择实验（异常中断的数据也可导出）")
            .setItems(dirs.map { it.name }.toTypedArray()) { _,index -> pack(dirs[index],sharing) }.show()
    }
    private fun pack(directory: File,sharing: Boolean) {
        if(ImuService.instance!=null) { toast("请先停止实验"); return }
        busy=true
        Thread {
            try {
                val folder=File(cacheDir,"exports").apply { mkdirs() }
                val target=File(folder,directory.name+".zip")
                ImuArchive.pack(directory,target)
                runOnUiThread {
                    zip=target; busy=false
                    if(sharing) {
                        val uri=FileProvider.getUriForFile(this,packageName+".records",target)
                        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("application/zip")
                            .putExtra(Intent.EXTRA_STREAM,uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),"分享实验"))
                    } else save.launch(target.name)
                }
            } catch(e: Exception) { runOnUiThread { busy=false; toast("打包失败：${e.message}") } }
        }.start()
    }
    private fun toast(text: String)=Toast.makeText(this,text,Toast.LENGTH_LONG).show()
}

/** Bounded 60-second UI history sampled at 5Hz, independent of sensor collection. */
class LeanView(context: android.content.Context): View(context) {
    private val history=java.util.ArrayDeque<Double>()
    private val paint=Paint(Paint.ANTI_ALIAS_FLAG)
    fun add(angle: Double) {
        history.add(angle)
        while(history.size>300) history.removeFirst()
        invalidate()
    }
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        paint.color=ComparisonUi.color(context,R.color.chart_grid); paint.strokeWidth=2f
        canvas.drawLine(0f,height/2f,width.toFloat(),height/2f,paint)
        paint.color=ComparisonUi.color(context,R.color.app_text); paint.strokeWidth=3f
        var previous: Pair<Float,Float>?=null
        history.forEachIndexed { i,value ->
            if(value.isFinite()) {
                val point=i*width/300f to (height/2-value.coerceIn(-90.0,90.0)*height/180).toFloat()
                previous?.let { canvas.drawLine(it.first,it.second,point.first,point.second,paint) }
                previous=point
            } else previous=null
        }
        paint.textSize=24f
        canvas.drawText("侧倾角 ° · ±90° · 最近 60 秒",8f,26f,paint)
        val angle=history.lastOrNull()?.takeIf { it.isFinite() } ?: return
        canvas.save()
        canvas.translate(width-50f,height/2f)
        canvas.rotate(angle.toFloat())
        paint.strokeWidth=8f
        canvas.drawLine(0f,40f,0f,-40f,paint)
        canvas.restore()
    }
}
