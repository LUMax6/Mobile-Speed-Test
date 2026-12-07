package net.nhiroki.bluesquarespeedometer

import android.Manifest
import android.annotation.SuppressLint
import android.app.*
import android.bluetooth.*
import android.bluetooth.le.*
import android.content.*
import android.content.pm.ServiceInfo
import android.location.*
import android.os.*
import org.json.JSONObject
import java.io.File
import java.util.UUID

data class ComparisonSnapshot(
    val recording: Boolean=false, val saving: Boolean=false, val originNs: Long=0,
    val elapsedNs: Long=0, val gpsCount: Long=0, val bleCount: Long=0, val wheelCount: Long=0,
    val connection: String="未连接", val gpsEnabled: Boolean=false,
    val gps: ComparisonPoint?=null, val wheel: ComparisonPoint?=null,
    val gpsPlot: List<ComparisonPoint> = emptyList(), val wheelPlot: List<ComparisonPoint> = emptyList(),
    val directory: String?=null, val lastDirectory: String?=null, val error: String=""
)

/** Owns acquisition across page switches and configuration changes. Raw writer is reused. */
@SuppressLint("MissingPermission")
class ComparisonService: Service() {
    companion object {
        @Volatile var instance: ComparisonService?=null
        @Volatile var snapshot=ComparisonSnapshot()
        @Volatile var devices: List<Pair<String,String>> = emptyList()
        @Volatile var scanning=false
        @Volatile var problem=""
    }
    private val csc=UUID.fromString("00001816-0000-1000-8000-00805f9b34fb")
    private val measurement=UUID.fromString("00002a5b-0000-1000-8000-00805f9b34fb")
    private val cccd=UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    private lateinit var thread: HandlerThread
    private lateinit var worker: Handler
    private lateinit var locations: LocationManager
    private var adapter: BluetoothAdapter?=null
    private var gatt: BluetoothGatt?=null
    private var selected: BluetoothDevice?=null
    private var reconnect=false
    private var alive=true
    private var connection="未连接"
    private var files: ExperimentFiles?=null
    @Volatile var currentDirectory: String?=null
        private set
    private var calculator=WheelCalculator(2100)
    private var latestGps: ComparisonPoint?=null
    private var latestWheel: ComparisonPoint?=null
    private val gpsPlot=java.util.ArrayDeque<ComparisonPoint>()
    private val wheelPlot=java.util.ArrayDeque<ComparisonPoint>()
    private var originNs=0L
    private var elapsedNs=0L
    private var gpsCount=0L
    private var bleCount=0L
    private var wheelCount=0L
    private var saving=false
    private var lastDirectory: String?=null
    private var scan: ScanCallback?=null
    private var wake: PowerManager.WakeLock?=null

    override fun onBind(intent: Intent?)=null
    override fun onCreate() {
        super.onCreate()
        thread=HandlerThread("gps-csc-acquisition").apply { start() }
        worker=Handler(thread.looper)
        locations=getSystemService(LOCATION_SERVICE) as LocationManager
        adapter=(getSystemService(BLUETOOTH_SERVICE) as BluetoothManager).adapter
        try {
            val manager=getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            if(Build.VERSION.SDK_INT>=26) manager.createNotificationChannel(
                NotificationChannel("comparison","GPS 与 Garmin 实验",NotificationManager.IMPORTANCE_LOW))
            val open=PendingIntent.getActivity(this,0,Intent(this,HomeActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val stop=PendingIntent.getService(this,2,Intent(this,ComparisonService::class.java).setAction("shutdown"),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val builder=if(Build.VERSION.SDK_INT>=26) Notification.Builder(this,"comparison") else Notification.Builder(this)
            val notification=builder.setSmallIcon(android.R.drawable.ic_menu_compass)
                .setContentTitle("Speed · 速度对比采集已启用")
                .setContentText("点击查看记录状态；可从通知结束采集")
                .setContentIntent(open).setOngoing(true)
                .addAction(android.R.drawable.ic_media_pause,"结束采集",stop).build()
            if(Build.VERSION.SDK_INT>=29) {
                val type=ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION or
                    (if(Build.VERSION.SDK_INT>=31) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0)
                startForeground(43,notification,type)
            } else startForeground(43,notification)
            calculator=WheelCalculator(getSharedPreferences("comparison",0).getInt("circumference",2100))
            originNs=SystemClock.elapsedRealtimeNanos()
            instance=this; problem=""
            worker.post {
                try { locations.requestLocationUpdates(LocationManager.GPS_PROVIDER,0,0f,locationListener,thread.looper) }
                catch(e: Exception) { problem="定位不可用：${e.message}" }
                worker.post(ticker)
            }
        } catch(e: Exception) {
            problem="无法启动前台采集：${e.message}"; stopSelf()
        }
    }
    override fun onStartCommand(intent: Intent?,flags: Int,startId: Int): Int {
        if(intent?.action=="shutdown") worker.post {
            stopRecord("notification_stop"); reconnect=false; stopSelf()
        }
        return START_NOT_STICKY
    }
    private val ticker=object: Runnable {
        override fun run() {
            if(!alive) return
            val now=SystemClock.elapsedRealtimeNanos()
            while(gpsPlot.isNotEmpty() && now-gpsPlot.first.receivedNs>60_000_000_000L) gpsPlot.removeFirst()
            while(wheelPlot.isNotEmpty() && now-wheelPlot.first.receivedNs>60_000_000_000L) wheelPlot.removeFirst()
            if(files!=null) elapsedNs=now-originNs
            val enabled=try { locations.isProviderEnabled(LocationManager.GPS_PROVIDER) } catch(_:Exception) { false }
            val bluetoothOn=try { adapter?.isEnabled==true } catch(_:SecurityException) { false }
            if(!bluetoothOn && gatt!=null) disconnect("蓝牙已关闭")
            snapshot=ComparisonSnapshot(files!=null,saving,originNs,elapsedNs,gpsCount,bleCount,wheelCount,
                connection,enabled,latestGps,latestWheel,gpsPlot.toList(),wheelPlot.toList(),
                files?.directory?.name,lastDirectory,problem)
            worker.postDelayed(this,250)
        }
    }
    fun scanDevices() { worker.post {
        if(files!=null) { problem="记录中不能更换设备，请先停止"; return@post }
        stopScan()
        try {
            check(adapter!=null) { "手机不支持蓝牙" }
            check(adapter?.isEnabled==true) { "请打开手机蓝牙" }
            devices=emptyList(); scanning=true; problem=""
            val found=linkedMapOf<String,String>()
            scan=object: ScanCallback() {
                override fun onScanResult(type: Int,result: ScanResult) {
                    worker.post {
                        try {
                            found[result.device.address]=result.device.name ?: result.scanRecord?.deviceName ?: "未命名 CSC 候选设备"
                            devices=found.map { it.key to it.value }
                        } catch(e: SecurityException) { problem="附近设备权限已撤销"; stopScan() }
                    }
                }
                override fun onScanFailed(code: Int) { worker.post { problem="扫描失败 $code"; stopScan() } }
            }
            adapter?.bluetoothLeScanner?.startScan(scan)
            worker.postDelayed({ stopScan() },15_000)
        } catch(e: Exception) { problem=e.message.orEmpty(); stopScan() }
    } }
    fun select(address: String) { worker.post {
        if(files!=null) { problem="记录中不能更换设备"; return@post }
        try {
            stopScan()
            selected=adapter?.getRemoteDevice(address)
            getSharedPreferences("comparison",0).edit().putString("address",address).apply()
            reconnect=true; selected?.let { connect(it) }
        } catch(e: Exception) { problem="连接失败：${e.message}" }
    } }
    fun reconnectSelected() { worker.post {
        try {
            val address=getSharedPreferences("comparison",0).getString("address",null)
            if(selected==null && address!=null) selected=adapter?.getRemoteDevice(address)
            reconnect=true
            selected?.let { connect(it) } ?: run { problem="请先扫描选择设备" }
        } catch(e: Exception) { problem=e.message.orEmpty() }
    } }
    fun configureWheel(mm: Int) { worker.post {
        if(files==null && mm in 500..4000) { calculator=WheelCalculator(mm); latestWheel=null }
    } }
    fun disconnectSelected() { worker.post { reconnect=false; disconnect("已断开"); event("manual_disconnect") } }
    private fun stopScan() {
        val callback=scan; scan=null; scanning=false
        try { if(callback!=null) adapter?.bluetoothLeScanner?.stopScan(callback) } catch(_:SecurityException) {}
    }
    private fun event(reason: String) {
        files?.row("events","${SystemClock.elapsedRealtimeNanos()},$reason\n")
    }
    private fun disconnect(reason: String) {
        val old=gatt; gatt=null
        try { old?.disconnect(); old?.close() } catch(_:SecurityException) {}
        calculator.reset(); latestWheel=null; connection=when(reason) {
            "connection_timeout" -> "连接超时"
            "CSC_service_missing" -> "设备不支持 CSC 服务"
            "discovery_start_failed" -> "服务发现失败"
            "notify_failed","CCCD_write_start_failed" -> "订阅通知失败"
            else -> if(reason.startsWith("disconnected_status_")) "连接断开（状态 "+reason.substringAfterLast("_")+"）"
                else if(reason.startsWith("CCCD_write_failed_")) "订阅失败（状态 "+reason.substringAfterLast("_")+"）" else reason
        }; event(reason)
    }
    private fun connect(device: BluetoothDevice) {
        disconnect("connecting")
        event("device_${device.address}")
        if(!alive) return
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
                    if(reconnect && alive) worker.postDelayed({ if(gatt==null && reconnect) selected?.let { connect(it) } },3000)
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
        if(files!=null) bleCount++
        val hex=bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
        var parsed: CscMeasurement?=null
        var parseStatus="ok"
        try { parsed=CscMeasurement.parse(bytes) } catch(e: IllegalArgumentException) { parseStatus=e.message.orEmpty() }
        val m=parsed
        files?.row("ble_raw","$received,$hex,$parseStatus,${m?.flags ?: ""},${m?.revolutions ?: ""},${m?.ticks ?: ""},${m?.crankRevolutions ?: ""},${m?.crankTicks ?: ""}\n")
        if(m==null) {
            calculator.reset(); latestWheel=null
            wheelPlot.add(ComparisonPoint(received,null,false,reason="malformed"))
            event("malformed_rebaseline"); return
        }
        val result=calculator.receive(m,received)
        files?.row("wheel","$received,${result.segment},${result.status},${result.startTicks ?: ""},${result.endTicks ?: ""},${if(result.startTicks!=null) (result.startTicks+result.endTicks!!)/2048.0 else ""},${result.speed ?: ""},${result.speed?.times(3.6) ?: ""}\n")
        if(result.status=="duplicate" || result.status=="no_wheel") return
        val valid=result.status=="valid" && result.speed!=null
        latestWheel=ComparisonPoint(received,if(valid) result.speed!!*3.6 else null,valid,
            segment=result.segment,startTicks=result.startTicks,endTicks=result.endTicks,reason=result.status)
        wheelPlot.add(latestWheel!!)
        if(valid && files!=null) wheelCount++
    }
    private val locationListener=object: LocationListener {
        override fun onLocationChanged(location: Location) {
            val received=SystemClock.elapsedRealtimeNanos()
            val sample=Location(location)
            worker.post {
                val numeric=GpsSampleValidity.valid(sample.hasSpeed(),sample.speed)
                val delivery=received-sample.elapsedRealtimeNanos
                val valid=numeric && delivery in 0..ComparisonData.STALE_NS
                latestGps=ComparisonPoint(received,if(valid) sample.speed*3.6 else null,valid,
                    sample.elapsedRealtimeNanos,delivery,reason=if(valid) "" else "GPS速度无效或定位样本已过期")
                gpsPlot.add(latestGps!!)
                if(valid && files!=null) gpsCount++
                files?.row("gps_raw","$received,${sample.elapsedRealtimeNanos},${sample.time},$delivery,${sample.latitude},${sample.longitude},${sample.hasSpeed()},${if(sample.hasSpeed()) sample.speed else ""},$valid,${if(Build.VERSION.SDK_INT>=26 && sample.hasSpeedAccuracy()) sample.speedAccuracyMetersPerSecond else ""},${sample.provider},${if(sample.hasAccuracy()) sample.accuracy else ""},${if(sample.hasAltitude()) sample.altitude else ""},${if(sample.hasBearing()) sample.bearing else ""},${sample.isFromMockProvider}\n")
            }
        }
        override fun onProviderDisabled(provider: String) { worker.post { event("gps_disabled"); latestGps=null } }
        override fun onProviderEnabled(provider: String) { worker.post { event("gps_enabled") } }
        override fun onStatusChanged(provider: String?,status: Int,extras: Bundle?) {}
    }
    fun startRecord(mm: Int,name: String,scene: String,notes: String) { worker.post {
        if(!alive || files!=null || saving) return@post
        try {
            require(mm in 500..4000) { "轮周长请输入 500–4000 mm" }
            check(locations.isProviderEnabled(LocationManager.GPS_PROVIDER)) { "请先打开系统定位" }
            val id=UUID.randomUUID().toString()
            val before=SystemClock.elapsedRealtimeNanos()
            val wall=System.currentTimeMillis()
            val after=SystemClock.elapsedRealtimeNanos()
            val directory=File(filesDir,"wheel/experiment_${wall}_$id")
            check(directory.mkdirs()) { "无法创建实验目录" }
            val metadata=JSONObject().put("schema_version",2).put("experiment_id",id)
                .put("experiment_name",name.ifBlank { java.text.SimpleDateFormat("yyyy-MM-dd_HH-mm-ss",java.util.Locale.ROOT).format(java.util.Date(wall))+"_speed" }).put("scene",scene).put("notes",notes)
                .put("state","recording").put("phone",Build.MANUFACTURER+" "+Build.MODEL)
                .put("android",Build.VERSION.RELEASE).put("app",BuildConfig.VERSION_NAME)
                .put("circumference_mm",mm).put("start_unix_ms",wall)
                .put("start_monotonic_ns",before+(after-before)/2)
                .put("mapping_sampling_uncertainty_ns",(after-before)/2)
                .put("gps_request","GPS_PROVIDER minTime=0ms minDistance=0m; actual rate device dependent")
                .put("device_address",selected?.address).put("device_name",selected?.name)
                .put("csc_service",csc).put("csc_measurement",measurement)
                .put("clock_mapping","NONE; sensor relative ticks have independent origin in each segment")
                .put("display_alignment","phone receive monotonic time")
                .put("pairing","nearest receive time +/-1s; one-to-many allowed; no interpolation; invalid samples block pairing")
                .put("analysis_status","pending").put("latency_sign","positive means GPS lags wheel")
                .put("wheel_policy","event gap>20s resets; dt modulo65536; counter wrap assumed flagged; cap50m/s")
            files=ExperimentFiles(directory,metadata) { error -> worker.post { problem="写入失败：$error"; stopRecord("write_error") } }
            files!!.row("gps_raw","received_ns,fix_ns,fix_unix_ms,delivery_ns,latitude_deg,longitude_deg,has_speed,speed_m_s,valid,speed_accuracy_m_s,provider,horizontal_accuracy_m,altitude_m,bearing_deg,is_mock\n")
            files!!.row("ble_raw","received_ns,hex,parse_status,flags,wheel_revolutions_u32,wheel_ticks_u16,crank_revolutions_u16,crank_ticks_u16\n")
            files!!.row("wheel","received_ns,segment,status,start_relative_ticks,end_relative_ticks,midpoint_relative_s,speed_m_s,speed_km_h\n")
            files!!.row("events","phone_ns,event\n")
            currentDirectory=directory.name
            originNs=metadata.getLong("start_monotonic_ns")
            elapsedNs=0; gpsCount=0; bleCount=0; wheelCount=0; problem=""
            gpsPlot.clear(); wheelPlot.clear(); latestGps=null; latestWheel=null
            calculator=WheelCalculator(mm)
            wake=(getSystemService(POWER_SERVICE) as PowerManager).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"Speed:GPSCSC")
            wake?.acquire()
            event("start")
        } catch(e: Exception) { problem="开始失败：${e.message}"; stopRecord("start_error") }
    } }
    fun forgetExperiment(name: String) { worker.post { if(lastDirectory==name) lastDirectory=null } }
    fun stopRecord() { worker.post { stopRecord("user_stop") } }
    private fun stopRecord(reason: String) {
        val session=files ?: return
        saving=true
        event(reason)
        val end=SystemClock.elapsedRealtimeNanos()
        elapsedNs=end-originNs
        session.metadata.put("state",reason).put("end_monotonic_ns",end).put("duration_ns",elapsedNs)
            .put("gps_valid_samples",gpsCount).put("ble_notifications",bleCount).put("wheel_valid_samples",wheelCount)
        session.close()
        files=null; currentDirectory=null; lastDirectory=session.directory.name
        if(wake?.isHeld==true) wake?.release()
        saving=false
    }
    override fun onDestroy() {
        alive=false
        worker.post {
            stopRecord("service_destroyed")
            alive=false; reconnect=false; stopScan(); disconnect("已断开")
            try { locations.removeUpdates(locationListener) } catch(_:SecurityException) {}
            snapshot=snapshot.copy(recording=false,saving=false,lastDirectory=lastDirectory,connection="已断开")
            if(instance===this) instance=null
            thread.quitSafely()
        }
        super.onDestroy()
    }
}
