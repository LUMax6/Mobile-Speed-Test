package net.nhiroki.bluesquarespeedometer

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.*
import android.view.View
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

/** Persistent bottom navigation; collection services own experiment state. */
class HomeActivity: AppCompatActivity() {
    private val main=Handler(Looper.getMainLooper())
    private lateinit var content: LinearLayout
    private lateinit var actions: LinearLayout
    private lateinit var title: TextView
    private val tabs=mutableListOf<Button>()
    private var selected=0
    private var generation=0
    private var page=0
    private var imuPanel: ImuPanel?=null
    private var imuState: Bundle?=null
    private var pending: ((ComparisonService)->Unit)?=null
    private var gps: ComparisonUi.SpeedViews?=null
    private var wheel: ComparisonUi.SpeedViews?=null
    private var status: TextView?=null
    private var metrics: TextView?=null
    private var configStatus: TextView?=null
    private var chart: ComparisonChart?=null
    private var record: Button?=null
    private var lastButton: Button?=null
    private var busy=false
    private var connecting=false
    private var seenRecording=false
    private val preferences by lazy {
        getSharedPreferences("comparison",0).also { prefs->
            if(!prefs.contains("circumference")) {
                val previous=getSharedPreferences("WheelExperimentActivity",0).getInt("circumference",2100)
                prefs.edit().putInt("circumference",previous).apply()
            }
        }
    }
    private val permissions=registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val action=pending; pending=null
        if(hasPermissions()) { if(action!=null) ensure(action) }
        else toast("需要精确定位与附近设备权限；可在系统设置中授权")
    }
    private fun required(): List<String> {
        val result=mutableListOf(Manifest.permission.ACCESS_FINE_LOCATION,Manifest.permission.ACCESS_COARSE_LOCATION)
        if(Build.VERSION.SDK_INT>=31) result.addAll(listOf(Manifest.permission.BLUETOOTH_SCAN,Manifest.permission.BLUETOOTH_CONNECT))
        return result
    }
    private fun hasPermissions()=required().all { ContextCompat.checkSelfPermission(this,it)==PackageManager.PERMISSION_GRANTED }
    private fun ensure(action: (ComparisonService)->Unit) {
        if(!hasPermissions()) { pending=action; permissions.launch(required().toTypedArray()); return }
        ComparisonService.instance?.let { action(it); return }
        if(connecting) { toast("正在启用采集，请稍候"); return }
        connecting=true
        try {
            ContextCompat.startForegroundService(this,Intent(this,ComparisonService::class.java))
            val started=SystemClock.elapsedRealtime()
            fun awaitService() {
                val service=ComparisonService.instance
                if(service!=null) { connecting=false; action(service) }
                else if(SystemClock.elapsedRealtime()-started<6000) main.postDelayed({ awaitService() },100)
                else { connecting=false; toast(ComparisonService.problem.ifBlank { "前台采集未启动，请检查系统权限" }) }
            }
            awaitService()
        } catch(e: Exception) { connecting=false; toast("启动失败：${e.message}") }
    }
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        preferences.getInt("circumference",2100)
        selected=state?.getInt("tab") ?: intent.getIntExtra("tab",0)
        page=state?.getInt("page") ?: 0
        imuState=state?.getBundle("imu")
        val root=ComparisonUi.column(this).apply { setBackgroundColor(ComparisonUi.color(this@HomeActivity,R.color.app_background)) }
        val header=ComparisonUi.column(this).apply { val p=ComparisonUi.dp(this@HomeActivity,20); setPadding(p,p,p,ComparisonUi.dp(this@HomeActivity,6)) }
        title=ComparisonUi.text(this,"速度对比",27f,true)
        header.addView(title); root.addView(header)
        content=ComparisonUi.column(this).apply { val p=ComparisonUi.dp(this@HomeActivity,16); setPadding(p,p,p,p) }
        root.addView(ScrollView(this).apply { addView(content) },LinearLayout.LayoutParams(-1,0,1f))
        actions=ComparisonUi.column(this).apply {
            val p=ComparisonUi.dp(this@HomeActivity,12); setPadding(p,0,p,p)
            setBackgroundColor(ComparisonUi.color(this@HomeActivity,R.color.app_surface))
        }
        root.addView(actions)
        val nav=LinearLayout(this).apply { setBackgroundColor(ComparisonUi.color(this@HomeActivity,R.color.app_surface)) }
        listOf("实时对比","实验记录","IMU 实验","设置").forEachIndexed { index,label ->
            val button=Button(this).apply {
                text=label; textSize=14f; isAllCaps=false
                minHeight=ComparisonUi.dp(this@HomeActivity,56)
                elevation=0f; stateListAnimator=null; backgroundTintList=null
                setBackgroundColor(ComparisonUi.color(this@HomeActivity,R.color.app_surface))
                setOnClickListener { show(index) }
            }
            tabs.add(button); nav.addView(button,LinearLayout.LayoutParams(0,-2,1f))
        }
        root.addView(nav); setContentView(root)
        val dark=(resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK)==android.content.res.Configuration.UI_MODE_NIGHT_YES
        androidx.core.view.WindowInsetsControllerCompat(window,root).apply {
            isAppearanceLightStatusBars=!dark; isAppearanceLightNavigationBars=!dark
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { v,insets ->
            val bars=insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left,bars.top,bars.right,bars.bottom); insets
        }
    }
    override fun onResume() {
        super.onResume(); show(selected); main.post(refresh)
        if(hasPermissions() && ComparisonService.instance==null) ensure {}
    }
    override fun onPause() { imuPanel?.pause(); main.removeCallbacks(refresh); super.onPause() }
    override fun onDestroy() { imuPanel?.dispose(); super.onDestroy() }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        show(intent.getIntExtra("tab",selected))
    }
    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBundle("imu",imuPanel?.saveState() ?: imuState)
        outState.putInt("tab",selected); outState.putInt("page",page); super.onSaveInstanceState(outState)
    }
    private fun show(index: Int) {
        imuPanel?.pause()
        selected=index.coerceIn(0,3); generation++
        content.removeAllViews(); actions.removeAllViews()
        gps=null; wheel=null; status=null; metrics=null; chart=null; record=null; lastButton=null; configStatus=null
        title.text=listOf("速度对比","实验记录","IMU 实验","设置")[selected]
        val selectedEntry=selected
        tabs.forEachIndexed { i,b->
            b.setTextColor(ComparisonUi.color(this,if(i==selectedEntry) R.color.comparison_primary else R.color.comparison_muted))
            b.setTypeface(null,if(i==selectedEntry) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
            b.isSelected=i==selectedEntry
        }
        when(selected) {
            0->live()
            1->records()
            2->{
                val panel=imuPanel ?: ImuPanel(this,imuState).also { imuPanel=it }
                content.addView(panel.content)
                actions.addView(panel.actions)
                panel.resume()
            }
            else->settings()
        }
    }
    private fun live() {
        val top=ComparisonUi.card(content)
        status=ComparisonUi.text(this,"GPS：等待定位\nGarmin：未连接\n未记录",14f).also { top.addView(it) }
        ComparisonUi.button(top,"设备连接与设置") { show(3) }
        val speeds=ComparisonUi.speedPair(ComparisonUi.card(content)); gps=speeds.first; wheel=speeds.second
        val plot=ComparisonUi.card(content)
        plot.addView(ComparisonUi.text(this,"最近 60 秒 · 按接收时间展示",16f,true))
        ComparisonUi.legend(plot)
        chart=ComparisonChart(this).also { plot.addView(it,LinearLayout.LayoutParams(-1,ComparisonUi.dp(this,240))) }
        val inspection=ComparisonUi.text(this,"点击曲线查看附近真实样本",12f,false,R.color.comparison_muted)
        plot.addView(inspection); chart?.onInspect={ inspection.text=it }
        metrics=ComparisonUi.text(this,"时长 00:00:00\nGPS 有效 0 · BLE 通知 0\nGPS 交付延迟 — ms",14f).also { content.addView(it) }
        lastButton=ComparisonUi.button(content,"查看本次实验") {
            ComparisonService.snapshot.lastDirectory?.let { openDetail(it) }
        }.apply { visibility=View.GONE }
        record=ComparisonUi.button(actions,"开始记录",true) {
            if(busy) return@button
            val state=ComparisonService.snapshot
            if(state.recording) { busy=true; ComparisonService.instance?.stopRecord() }
            else recordDialog()
        }
    }
    private fun recordDialog() {
        val form=ComparisonUi.column(this).apply { val p=ComparisonUi.dp(this@HomeActivity,20); setPadding(p,p,p,p) }
        val name=ComparisonUi.field(form,"实验名称（留空：开始日期时间_speed）")
        val scene=Spinner(this).apply {
            adapter=ArrayAdapter(this@HomeActivity,android.R.layout.simple_spinner_dropdown_item,listOf("加速","减速","匀速","混合"))
            setSelection(3); form.addView(this)
        }
        val notes=ComparisonUi.field(form,"备注")
        form.addView(ComparisonUi.text(this,"轮周长 ${preferences.getInt("circumference",2100)} mm · 场景标签见上方",13f))
        android.app.AlertDialog.Builder(this).setTitle("新建实验")
            .setView(ScrollView(this).apply { addView(form) })
            .setNegativeButton("取消",null).setPositiveButton("开始记录") { _,_->
                busy=true
                ensure { service->
                    service.startRecord(preferences.getInt("circumference",2100),name.text.toString(),scene.selectedItem.toString(),notes.text.toString())
                    main.postDelayed({ busy=false },1000)
                }
                main.postDelayed({ busy=false },6500)
            }.show()
    }
    private val refresh=object: Runnable {
        override fun run() {
            val s=ComparisonService.snapshot
            val now=SystemClock.elapsedRealtimeNanos()
            if(seenRecording && !s.recording) busy=false
            seenRecording=s.recording
            val freshGps=s.gps?.let { it.valid && ComparisonData.fresh(now,it.receivedNs) && ComparisonData.fresh(now,it.fixNs ?: it.receivedNs) }==true
            val freshWheel=s.wheel?.let { it.valid && ComparisonData.fresh(now,it.receivedNs) }==true
            fun age(point: ComparisonPoint?,valid: Boolean)=if(point==null) "等待数据" else
                "%.1f 秒前更新%s".format((now-point.receivedNs).coerceAtLeast(0)*1e-9,if(valid) "" else " · 已过期或无效")
            gps?.number?.text=if(freshGps) "%.2f".format(s.gps!!.kmh) else "—"
            wheel?.number?.text=if(freshWheel) "%.2f".format(s.wheel!!.kmh) else "—"
            gps?.age?.text=age(s.gps,freshGps); wheel?.age?.text=age(s.wheel,freshWheel)
            val gpsState=if(!hasPermissions()) "未授权" else if(!s.gpsEnabled) "等待定位（请检查定位开关）"
                else if(s.gps==null) "等待定位" else if(freshGps) "已定位" else "数据过期或速度无效"
            val garmin=when(s.connection) {
                "已订阅 CSC"->"已连接"
                "连接中","发现服务中","connecting"->"连接中"
                "未连接"->"未连接"
                else->"已断开 · ${s.connection}"
            }
            val error=ComparisonService.problem.ifBlank { s.error }
            status?.text="GPS：$gpsState\nGarmin：$garmin\n${if(s.recording) "● 正在记录 · "+ComparisonUi.duration(s.elapsedNs) else "未记录"}"+if(error.isBlank()) "" else "\n$error"
            metrics?.text="时长 ${ComparisonUi.duration(s.elapsedNs)}\nGPS 有效 ${s.gpsCount} · BLE 通知 ${s.bleCount}\nGPS 交付延迟 ${s.gps?.deliveryNs?.takeIf { it>=0 }?.let { "%.1f".format(it*1e-6) } ?: "—"} ms"
            record?.text=if(busy || s.saving) "正在处理…" else if(s.recording) "停止并保存记录" else "开始记录"
            record?.isEnabled=!busy && !s.saving
            lastButton?.visibility=if(!s.recording && s.lastDirectory!=null) View.VISIBLE else View.GONE
            configStatus?.text="Garmin：$garmin\n${if(ComparisonService.scanning) "扫描中，请转动车轮唤醒设备" else "扫描已停止"}"+if(error.isBlank()) "" else "\n$error"
            val origin=s.originNs.takeIf { it>0 } ?: now
            val end=maxOf(60.0,(now-origin)*1e-9)
            chart?.data(s.gpsPlot,s.wheelPlot,origin,maxOf(0.0,end-60),end,true)
            main.postDelayed(this,500)
        }
    }
    private fun settings() {
        val device=ComparisonUi.card(content)
        device.addView(ComparisonUi.text(this,"Garmin Speed Sensor 2",18f,true))
        configStatus=ComparisonUi.text(this,"未连接").also { device.addView(it) }
        ComparisonUi.button(device,"扫描并选择设备") { ensure { service-> service.scanDevices(); showDevices() } }
        ComparisonUi.button(device,"重连所选设备") { ensure { it.reconnectSelected() } }
        ComparisonUi.button(device,"断开设备") { ComparisonService.instance?.disconnectSelected() }
        val configuration=ComparisonUi.card(content)
        val mm=ComparisonUi.field(configuration,"有效滚动轮周长 · mm",preferences.getInt("circumference",2100).toString(),true)
        ComparisonUi.button(configuration,"保存轮周长") {
            if(ComparisonService.snapshot.recording) toast("记录期间不可修改轮周长，请先停止")
            else {
                val value=mm.text.toString().toIntOrNull()
                if(value==null || value !in 500..4000) toast("请输入 500–4000 mm")
                else { preferences.edit().putInt("circumference",value).apply(); ComparisonService.instance?.configureWheel(value); toast("已保存，仅用于新实验") }
            }
        }
        val info=ComparisonUi.card(content)
        info.addView(ComparisonUi.text(this,"定位与时间口径",18f,true))
        info.addView(ComparisonUi.text(this,"LocationManager · GPS_PROVIDER\n请求最小间隔 0 ms / 距离 0 m，实测频率由系统决定。速度来自 Location.getSpeed()。\n\n实时图与采样配对采用手机单调接收时间。GPS 蓝色，Garmin 橙色。\n\nGPS 交付延迟 = 接收时间 − 定位测量时间。响应延迟需加减速曲线分析，正数表示 GPS 滞后。\n\n传感器时钟尚未映射，测量时间对比暂不可用。",14f))
        ComparisonUi.button(info,"启用实时采集 / 检查权限") { ensure {} }
        if(Build.VERSION.SDK_INT>=33) ComparisonUi.button(info,"允许采集通知") {
            permissions.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
        }
        ComparisonUi.button(info,"结束后台采集") {
            stopService(Intent(this,ComparisonService::class.java))
        }
        val tools=ComparisonUi.card(content)
        tools.addView(ComparisonUi.text(this,"其他采集工具",18f,true))
        ComparisonUi.button(tools,"车辆姿态 IMU 实验") { show(2) }
        ComparisonUi.button(tools,"独立 GNSS 测速与旧 CSV") { startActivity(Intent(this,MainActivity::class.java)) }
    }
    private fun showDevices() {
        val names=ArrayAdapter<String>(this,android.R.layout.simple_list_item_1)
        var listed=emptyList<Pair<String,String>>()
        val dialog=android.app.AlertDialog.Builder(this).setTitle("选择设备 · 请转动车轮")
            .setAdapter(names) { _,index->listed.getOrNull(index)?.let { ComparisonService.instance?.select(it.first) } }
            .setNegativeButton("关闭",null).create()
        val update=object: Runnable {
            override fun run() {
                if(!dialog.isShowing || isDestroyed) return
                listed=ComparisonService.devices
                names.clear(); names.addAll(listed.map { "${it.second}\n${it.first}" })
                dialog.setTitle(if(ComparisonService.scanning) "扫描中 · ${listed.size} 个设备" else "选择设备 · ${listed.size} 个设备")
                main.postDelayed(this,800)
            }
        }
        dialog.show(); main.post(update)
    }
    private fun records() {
        val loading=ComparisonUi.text(this,"正在读取实验记录…").also { content.addView(it) }
        val token=generation
        ComparisonRepository.io.execute {
            val entries=ComparisonRepository.list(this)
            runOnUiThread {
                if(isDestroyed || token!=generation) return@runOnUiThread
                content.removeView(loading)
                if(entries.isEmpty()) {
                    val empty=ComparisonUi.card(content)
                    empty.addView(ComparisonUi.text(this,"还没有对比实验",20f,true))
                    empty.addView(ComparisonUi.text(this,"连接 Garmin 并开始一次记录，数据会保存在此设备。"))
                    ComparisonUi.button(empty,"开始第一次实验",true) { show(0); recordDialog() }
                } else {
                    page=page.coerceIn(0,(entries.size-1)/20)
                    entries.drop(page*20).take(20).forEach { experiment->
                        val card=ComparisonUi.card(content)
                        card.addView(ComparisonUi.text(this,experiment.name,18f,true))
                        card.addView(ComparisonUi.text(this,"编号 ${experiment.id.takeLast(8)} · ${experiment.date}",12f))
                        card.addView(ComparisonUi.text(this,"${ComparisonUi.duration(experiment.durationNs)} · ${experiment.metadata.optString("scene","未标注")}\n${experiment.integrity}",14f))
                        card.addView(ComparisonUi.text(this,"相对响应延迟：待分析",14f))
                        ComparisonUi.button(card,"查看实验详情") { openDetail(experiment.directory.name) }
                    }
                    ComparisonUi.button(content,"上一页") { if(page>0) { page--; show(1) } }
                    content.addView(ComparisonUi.text(this,"第 ${page+1} / ${(entries.size+19)/20} 页",13f))
                    ComparisonUi.button(content,"下一页") { if((page+1)*20<entries.size) { page++; show(1) } }
                }
            }
        }
    }
    private fun openDetail(directory: String) {
        startActivity(Intent(this,ComparisonDetailActivity::class.java).putExtra("directory",directory))
    }
    private fun toast(message: String)=Toast.makeText(this,message,Toast.LENGTH_LONG).show()
}
