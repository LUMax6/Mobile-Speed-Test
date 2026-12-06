package net.nhiroki.bluesquarespeedometer

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.*
import android.content.*
import android.content.pm.PackageManager
import android.location.*
import android.os.*
import android.view.WindowManager
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** Foreground-only experiments. All session/GATT state is serialized on worker. */
@SuppressLint("MissingPermission")
class WheelExperimentActivity: AppCompatActivity() {
    private val csc=UUID.fromString("00001816-0000-1000-8000-00805f9b34fb")
    private val measurement=UUID.fromString("00002a5b-0000-1000-8000-00805f9b34fb")
    private val cccd=UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    private val thread=HandlerThread("gps-wheel").apply { start() }
    private val worker=Handler(thread.looper)
    private val main=Handler(Looper.getMainLooper())
    private lateinit var text: TextView
    private lateinit var circumference: EditText
    private lateinit var adapter: BluetoothAdapter
    private lateinit var locations: LocationManager
    private var gatt: BluetoothGatt?=null
    private var selected: BluetoothDevice?=null
    private var reconnect=true
    private var files: ExperimentFiles?=null
    private var calculator=WheelCalculator(2100)
    @Volatile private var recording=false
    @Volatile private var visible=false
    @Volatile private var connection="未连接"
    @Volatile private var gpsText="—"
    @Volatile private var wheelText="—"
    @Volatile private var gpsCount=0L
    @Volatile private var wheelCount=0L
    @Volatile private var lastWheelReceive=0L
    @Volatile private var lastGpsReceive=0L
    private var scan: ScanCallback?=null
    private var pendingZip: File?=null
    private val permissions=registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        toast("权限已更新，请再次扫描或开始")
    }
    private val save=registerForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        val zip=pendingZip
        if(uri!=null && zip!=null) Thread {
            try {
                contentResolver.openOutputStream(uri)?.use { out->zip.inputStream().use { it.copyTo(out) } }
                    ?: error("无法打开文件")
                toast("导出完成")
            } catch(e: Exception) { toast("导出失败：${e.message}") }
        }.start()
    }
    private fun ready(): Boolean {
        val required=mutableListOf(Manifest.permission.ACCESS_FINE_LOCATION,Manifest.permission.ACCESS_COARSE_LOCATION)
        if(Build.VERSION.SDK_INT>=31) required.addAll(listOf(Manifest.permission.BLUETOOTH_SCAN,Manifest.permission.BLUETOOTH_CONNECT))
        val missing=required.filter { ContextCompat.checkSelfPermission(this,it)!=PackageManager.PERMISSION_GRANTED }
        if(missing.isNotEmpty()) { permissions.launch(missing.toTypedArray()); return false }
        return true
    }
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        pendingZip=state?.getString("pending_zip")?.let { File(it) }
        val bluetooth=getSystemService(BLUETOOTH_SERVICE) as BluetoothManager
        val available=bluetooth.adapter
        locations=getSystemService(LOCATION_SERVICE) as LocationManager
        val layout=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; setPadding(24,24,24,24) }
        val scroll=ScrollView(this).apply { addView(layout) }
        setContentView(scroll)
        scroll.setOnApplyWindowInsetsListener { v,i->
            v.setPadding(i.systemWindowInsetLeft,i.systemWindowInsetTop,i.systemWindowInsetRight,i.systemWindowInsetBottom); i
        }
        fun button(label: String,action: ()->Unit) { layout.addView(Button(this).apply { this.text=label; setOnClickListener { action() } }) }
        text=TextView(this).apply { textSize=20f; layout.addView(this) }
        circumference=EditText(this).apply {
            hint="有效滚动轮周长 mm"; inputType=2
            setText(getPreferences(0).getInt("circumference",2100).toString()); layout.addView(this)
        }
        button("扫描并选择 CSC 设备") { if(available!=null && ready()) scanDevices() }
        button("重连所选设备") { if(available!=null && ready()) worker.post { reconnect=true; selected?.let { connect(it) } } }
        button("断开") { worker.post { reconnect=false; disconnect("manual_disconnect") } }
        button("开始记录") {
            if(ready()) {
                val mm=circumference.text.toString().toIntOrNull()
                if(mm==null || mm !in 500..4000) toast("轮周长请输入 500–4000 mm")
                else {
                    getPreferences(0).edit().putInt("circumference",mm).apply()
                    worker.post { startRecording(mm) }
                }
            }
        }
        button("停止记录") { worker.post { stopRecording("user_stop") } }
        button("选择实验导出 ZIP") { export() }
        layout.addView(TextView(this).apply {
            text="GPS 与轮速均显示 km/h。轮速为事件区间平均值。\n本页实验保持屏幕常亮；离开本页自动结束记录并断开，避免静默缺采。\n轮速事件相对时间与手机时间尚未同步。此页不提供 GPS 绝对延迟。"
        })
        if(available==null) { connection="手机不支持蓝牙"; return }
        adapter=available
    }
    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("pending_zip",pendingZip?.absolutePath)
        super.onSaveInstanceState(outState)
    }
    private val refresh=object: Runnable {
        override fun run() {
            val now=SystemClock.elapsedRealtimeNanos()
            val gpsAge=if(now-lastGpsReceive>3_000_000_000) "（无新鲜数据）" else ""
            val wheelAge=if(now-lastWheelReceive>3_000_000_000) "（无新事件，旧值仅供参考）" else ""
            text.text="GPS $gpsText $gpsAge km/h\n轮速 $wheelText $wheelAge km/h\nBLE $connection\n记录 ${if(recording) "进行中" else "已停止"}\n有效 GPS $gpsCount · 有效轮速 $wheelCount"
            circumference.isEnabled=!recording
            main.postDelayed(this,300)
        }
    }
    override fun onResume() { super.onResume(); visible=true; main.post(refresh) }
    override fun onStop() {
        visible=false; main.removeCallbacks(refresh); stopScan()
        worker.post { stopRecording("activity_background"); reconnect=false; disconnect("activity_background") }
        super.onStop()
    }
    override fun onDestroy() {
        worker.post { stopRecording("destroyed"); disconnect("destroyed"); thread.quitSafely() }
        super.onDestroy()
    }
    private fun scanDevices() {
        if(recording) { toast("更换设备请先停止实验"); return }
        if(!adapter.isEnabled) { toast("请先打开手机蓝牙"); return }
        stopScan()
        val devices=linkedMapOf<String,BluetoothDevice>()
        val names=ArrayAdapter<String>(this,android.R.layout.simple_list_item_1)
        val dialog=android.app.AlertDialog.Builder(this).setTitle("转动车轮唤醒 Garmin，选择设备")
            .setAdapter(names) { _,index->
                val device=devices.values.elementAtOrNull(index)
                stopScan()
                if(device!=null) worker.post { selected=device; reconnect=true; connect(device) }
            }.setNegativeButton("取消",null).create()
        dialog.setOnDismissListener { stopScan() }
        scan=object: ScanCallback() {
            override fun onScanResult(type: Int,result: ScanResult) {
                main.post {
                    if(!devices.containsKey(result.device.address)) {
                        devices[result.device.address]=result.device
                        names.add("${result.device.name ?: result.scanRecord?.deviceName ?: "未命名"} · ${result.device.address}")
                    }
                }
            }
            override fun onScanFailed(errorCode: Int) { toast("扫描失败 $errorCode") }
        }
        // No service filter: some devices omit CSC UUID from advertising; validate at discovery.
        try { adapter.bluetoothLeScanner?.startScan(scan) }
        catch(e: Exception) { toast("无法扫描：${e.message}"); stopScan(); return }
        dialog.show()
        main.postDelayed({ stopScan() },15_000)
    }
    private fun stopScan() {
        val callback=scan ?: return
        scan=null
        try { if(::adapter.isInitialized) adapter.bluetoothLeScanner?.stopScan(callback) } catch(_:SecurityException) {}
    }
    private fun event(reason: String) {
        files?.row("events","${SystemClock.elapsedRealtimeNanos()},$reason\n")
    }
    private fun disconnect(reason: String) {
        val old=gatt; gatt=null
        try { old?.disconnect(); old?.close() } catch(_:SecurityException) {}
        calculator.reset(); wheelText="—"; connection=reason; event(reason)
    }
    private fun connect(device: BluetoothDevice) {
        disconnect("connecting")
        event("device_${device.address}")
        if(!visible) return
        try {
            connection="连接中"
            gatt=device.connectGatt(this,false,callback,BluetoothDevice.TRANSPORT_LE)
            val current=gatt
            worker.postDelayed({
                if(gatt===current && connection!="已订阅 CSC") {
                    disconnect("connection_timeout")
                }
            },15_000)
        } catch(e: Exception) { connection="连接失败 ${e.message}" }
    }
    private val callback=object: BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt,status: Int,newState: Int) {
            val received=SystemClock.elapsedRealtimeNanos()
            worker.post {
                if(g!==gatt) return@post
                event("connection_${status}_${newState}_received_$received")
                if(status==BluetoothGatt.GATT_SUCCESS && newState==BluetoothProfile.STATE_CONNECTED) {
                    connection="发现服务中"
                    if(!g.discoverServices()) disconnect("discovery_start_failed")
                } else {
                    disconnect("disconnected_status_$status")
                    if(reconnect && visible) worker.postDelayed({ if(gatt==null && reconnect) selected?.let { connect(it) } },3000)
                }
            }
        }
        override fun onServicesDiscovered(g: BluetoothGatt,status: Int) { worker.post {
            if(g!==gatt) return@post
            val characteristic=g.getService(csc)?.getCharacteristic(measurement)
            val descriptor=characteristic?.getDescriptor(cccd)
            if(status!=0 || characteristic==null || descriptor==null) { disconnect("CSC_service_missing"); return@post }
            if(!g.setCharacteristicNotification(characteristic,true)) { disconnect("notify_failed"); return@post }
            val result=if(Build.VERSION.SDK_INT>=33)
                g.writeDescriptor(descriptor,BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)==BluetoothStatusCodes.SUCCESS
            else {
                descriptor.value=BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                g.writeDescriptor(descriptor)
            }
            if(!result) disconnect("CCCD_write_start_failed")
        } }
        override fun onDescriptorWrite(g: BluetoothGatt,d: BluetoothGattDescriptor,status: Int) { worker.post {
            if(g!==gatt) return@post
            if(status==0 && d.uuid==cccd) { connection="已订阅 CSC"; calculator.reset(); event("subscribed") }
            else disconnect("CCCD_write_failed_$status")
        } }
        override fun onCharacteristicChanged(g: BluetoothGatt,c: BluetoothGattCharacteristic,value: ByteArray) {
            val received=SystemClock.elapsedRealtimeNanos()
            val bytes=value.copyOf()
            worker.post { if(g===gatt && c.uuid==measurement) notification(bytes,received) }
        }
        @Deprecated("legacy callback")
        override fun onCharacteristicChanged(g: BluetoothGatt,c: BluetoothGattCharacteristic) {
            val received=SystemClock.elapsedRealtimeNanos()
            if(Build.VERSION.SDK_INT>=33) return
            val bytes=c.value?.copyOf() ?: byteArrayOf()
            worker.post { if(g===gatt && c.uuid==measurement) notification(bytes,received) }
        }
    }
    private fun notification(bytes: ByteArray,received: Long) {
        val hex=bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
        var measurement: CscMeasurement?=null
        var parseStatus="ok"
        try { measurement=CscMeasurement.parse(bytes) } catch(e: IllegalArgumentException) { parseStatus=e.message.orEmpty() }
        val m=measurement
        files?.row("ble_raw","$received,$hex,$parseStatus,${m?.flags ?: ""},${m?.revolutions ?: ""},${m?.ticks ?: ""},${m?.crankRevolutions ?: ""},${m?.crankTicks ?: ""}\n")
        if(m==null) { calculator.reset(); event("malformed_rebaseline"); wheelText="—"; return }
        val result=calculator.receive(m,received)
        files?.row("wheel","$received,${result.segment},${result.status},${result.startTicks ?: ""},${result.endTicks ?: ""},${if(result.startTicks!=null) (result.startTicks+result.endTicks!!)/2048.0 else ""},${result.speed ?: ""},${result.speed?.times(3.6) ?: ""}\n")
        if(result.speed!=null) {
            wheelText="%.2f".format(result.speed*3.6); lastWheelReceive=received
            if(recording) wheelCount++
        } else if(result.status=="duplicate") {
            if(received-lastWheelReceive>3_000_000_000) wheelText="—（疑似停车，无新事件；非实测零）"
        } else wheelText="—（${result.status}）"
        // Silence does not produce speed or inferred stop samples.
    }
    private val locationListener=object: LocationListener {
        override fun onLocationChanged(location: Location) {
            val received=SystemClock.elapsedRealtimeNanos()
            val sample=Location(location)
            worker.post {
                if(files==null) return@post
                lastGpsReceive=received
                val valid=GpsSampleValidity.valid(sample.hasSpeed(),sample.speed)
                val delivery=received-sample.elapsedRealtimeNanos
                gpsText=if(valid) "%.2f".format(sample.speed*3.6) else "—"
                if(valid) gpsCount++
                files?.row("gps_raw","$received,${sample.elapsedRealtimeNanos},${sample.time},$delivery,${sample.latitude},${sample.longitude},${sample.hasSpeed()},${if(sample.hasSpeed()) sample.speed else ""},$valid,${if(Build.VERSION.SDK_INT>=26 && sample.hasSpeedAccuracy()) sample.speedAccuracyMetersPerSecond else ""},${sample.provider},${if(sample.hasAccuracy()) sample.accuracy else ""},${if(sample.hasAltitude()) sample.altitude else ""},${if(sample.hasBearing()) sample.bearing else ""},${sample.isFromMockProvider}\n")
            }
        }
        override fun onStatusChanged(provider: String?,status: Int,extras: Bundle?) {}
    }
    private fun startRecording(mm: Int) {
        if(files!=null || !visible) return
        try {
            check(locations.isProviderEnabled(LocationManager.GPS_PROVIDER)) { "请打开系统定位" }
            val before=SystemClock.elapsedRealtimeNanos()
            val wall=System.currentTimeMillis()
            val after=SystemClock.elapsedRealtimeNanos()
            val directory=File(filesDir,"wheel/experiment_${wall}_${UUID.randomUUID()}")
            check(directory.mkdirs())
            val metadata=JSONObject().put("schema_version",1).put("state","recording")
                .put("phone",Build.MANUFACTURER+" "+Build.MODEL).put("android",Build.VERSION.RELEASE)
                .put("app",BuildConfig.VERSION_NAME).put("circumference_mm",mm)
                .put("start_unix_ms",wall).put("start_monotonic_ns",before+(after-before)/2)
                .put("mapping_sampling_uncertainty_ns",(after-before)/2)
                .put("gps_request","GPS_PROVIDER minTime=0ms minDistance=0m; actual rate device dependent")
                .put("device_address",selected?.address).put("device_name",selected?.name)
                .put("csc_service",csc).put("csc_measurement",measurement)
                .put("clock_mapping","NONE. Wheel ticks relative to first event in each segment. BLE receive is NOT event time.")
                .put("wheel_policy","gap since last event >20s rebaseline; dt modulo65536; counter near-boundary wrap assumed and flagged; speed cap50m/s; suspected stop after3s duplicates, never zero")
                .put("timing_units","phone timestamps integer ns since boot; wheel interval ticks 1/1024s; midpoint relative seconds")
                .put("latency","GPS delivery_ns is receive minus fix; relative response delay requires separate offline evaluation including clock uncertainty")
            files=ExperimentFiles(directory,metadata) { error->worker.post { stopRecording("write_error"); toast(error) } }
            files!!.row("gps_raw","received_ns,fix_ns,fix_unix_ms,delivery_ns,latitude_deg,longitude_deg,has_speed,speed_m_s,valid,speed_accuracy_m_s,provider,horizontal_accuracy_m,altitude_m,bearing_deg,is_mock\n")
            files!!.row("ble_raw","received_ns,hex,parse_status,flags,wheel_revolutions_u32,wheel_ticks_u16,crank_revolutions_u16,crank_ticks_u16\n")
            files!!.row("wheel","received_ns,segment,status,start_relative_ticks,end_relative_ticks,midpoint_relative_s,speed_m_s,speed_km_h\n")
            files!!.row("events","phone_ns,event\n")
            calculator=WheelCalculator(mm); gpsCount=0; wheelCount=0; gpsText="—"; wheelText="—"
            recording=true
            locations.requestLocationUpdates(LocationManager.GPS_PROVIDER,0,0f,locationListener,thread.looper)
            main.post { window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
            event("start")
        } catch(e: Exception) { stopRecording("start_error"); toast("开始失败：${e.message}") }
    }
    private fun stopRecording(reason: String) {
        try { locations.removeUpdates(locationListener) } catch(_: SecurityException) {}
        val session=files ?: return
        event(reason)
        session.metadata.put("state",reason).put("end_monotonic_ns",SystemClock.elapsedRealtimeNanos())
            .put("gps_valid_samples",gpsCount).put("wheel_valid_samples",wheelCount)
        session.close(); files=null; recording=false
        main.post { window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }
    private fun export() {
        if(recording) { toast("请先停止记录"); return }
        val experiments=File(filesDir,"wheel").listFiles()?.filter { it.isDirectory }?.sortedByDescending { it.name }.orEmpty()
        android.app.AlertDialog.Builder(this).setTitle("选择双路实验")
            .setItems(experiments.map { it.name }.toTypedArray()) { _,i->
                worker.post {
                    try {
                        check(!recording) { "请先停止记录" }
                        val target=File(File(cacheDir,"exports").apply { mkdirs() },experiments[i].name+".zip")
                        ImuArchive.pack(experiments[i],target); pendingZip=target
                        main.post { save.launch(target.name) }
                    } catch(e: Exception) { toast("导出失败：${e.message}") }
                }
            }.show()
    }
    private fun toast(message: String) { main.post { Toast.makeText(this,message,Toast.LENGTH_LONG).show() } }
}
