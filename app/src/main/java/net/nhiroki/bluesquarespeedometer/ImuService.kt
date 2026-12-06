package net.nhiroki.bluesquarespeedometer

import android.app.*
import android.content.Intent
import android.hardware.*
import android.os.*
import org.json.*
import java.io.*
import java.util.concurrent.ArrayBlockingQueue
import kotlin.math.*

/** Sensor callbacks and derived state belong exclusively to the sensor HandlerThread. */
class ImuService : Service(), SensorEventListener {
    companion object {
        @Volatile var instance: ImuService? = null
        @Volatile var statusText = "尚未开始采集"
        @Volatile var angle = Double.NaN
        @Volatile var latestDirectory: File? = null
        val types = listOf(Sensor.TYPE_ACCELEROMETER, Sensor.TYPE_GYROSCOPE,
            Sensor.TYPE_ROTATION_VECTOR, Sensor.TYPE_GAME_ROTATION_VECTOR,
            Sensor.TYPE_GRAVITY, Sensor.TYPE_LINEAR_ACCELERATION)
    }
    private lateinit var manager: SensorManager
    private lateinit var worker: HandlerThread
    private lateinit var handler: Handler
    private var wake: PowerManager.WakeLock? = null
    private var files: ExperimentFiles? = null
    private var startNs = 0L
    private var hz = 100
    private var total = 0L
    private var lastUi = 0L
    private var calibration: JSONObject? = null
    private var mount: DoubleArray? = null
    private var bias = DoubleArray(3)
    private var rotation: DoubleArray? = null
    private var rotationNs = 0L
    private var rotationAccuracy = 0
    private var accel: DoubleArray? = null
    private var accelNs = 0L
    private var lastRoll = Double.NaN
    private val derivative = ImuDerivative()
    private val stats = mutableMapOf<Int, Timing>()
    private val samples = java.util.ArrayDeque<Triple<Long, DoubleArray, DoubleArray>>()
    private var gyro: DoubleArray? = null
    private var forward = doubleArrayOf(0.0,1.0,0.0)
    private var stopping = false
    private var starting = false
    private var lastDerivedNs = 0L
    private val quaternionPrevious = mutableMapOf<Int, FloatArray>()

    override fun onBind(intent: Intent?) = null
    override fun onCreate() {
        super.onCreate()
        instance=this
        angle=Double.NaN
        manager=getSystemService(SENSOR_SERVICE) as SensorManager
        worker=HandlerThread("imu-acquisition").also { it.start() }
        handler=Handler(worker.looper)
        val notifications=getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if(Build.VERSION.SDK_INT>=26) notifications.createNotificationChannel(
            NotificationChannel("imu","车辆 IMU 实验",NotificationManager.IMPORTANCE_LOW))
        val open=PendingIntent.getActivity(this,0,Intent(this,ImuActivity::class.java),PendingIntent.FLAG_IMMUTABLE)
        val stop=PendingIntent.getService(this,1,Intent(this,ImuService::class.java).setAction("stop"),PendingIntent.FLAG_IMMUTABLE)
        val builder=if(Build.VERSION.SDK_INT>=26) Notification.Builder(this,"imu") else Notification.Builder(this)
        startForeground(42,builder.setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentTitle("Speed IMU 正在记录").setContentText("点击返回实验，停止请使用按钮")
            .setContentIntent(open).setOngoing(true).addAction(android.R.drawable.ic_media_pause,"停止",stop).build())
    }
    override fun onStartCommand(intent: Intent?,flags: Int,startId: Int): Int {
        if(intent?.action=="stop") { handler.post { finish("stopped") }; return START_NOT_STICKY }
        if(starting) return START_NOT_STICKY
        starting=true
        hz=(intent?.getIntExtra("hz",100)?:100).coerceIn(10,200)
        val axis=(intent?.getIntExtra("axis",2)?:2).coerceIn(0,5)
        forward=DoubleArray(3).also { it[axis/2]=if(axis%2==0) 1.0 else -1.0 }
        val name=intent?.getStringExtra("name").orEmpty()
        val note=intent?.getStringExtra("note").orEmpty()
        handler.post {
            try {
                startNs=SystemClock.elapsedRealtimeNanos()
                val before=SystemClock.elapsedRealtimeNanos()
                val wall=System.currentTimeMillis()
                val after=SystemClock.elapsedRealtimeNanos()
                val directory=File(filesDir,"imu/experiment_${wall}_${java.util.UUID.randomUUID()}")
                check(directory.mkdirs()) { "无法创建实验目录" }
                latestDirectory=directory
                val sensors=JSONArray()
                for(type in types) {
                    val sensor=manager.getDefaultSensor(type)
                    sensors.put(JSONObject().put("type",type).put("available",sensor!=null)
                        .put("name",sensor?.name).put("vendor",sensor?.vendor).put("version",sensor?.version)
                        .put("resolution",sensor?.resolution).put("maximum_range",sensor?.maximumRange)
                        .put("min_delay_us",sensor?.minDelay).put("power_mA",sensor?.power)
                        .put("is_wake_up",sensor?.isWakeUpSensor))
                }
                val metadata=JSONObject().put("schema_version",1).put("experiment_name",name).put("notes",note)
                    .put("device",Build.MANUFACTURER+" "+Build.MODEL).put("android",Build.VERSION.RELEASE)
                    .put("sdk",Build.VERSION.SDK_INT).put("app_version",BuildConfig.VERSION_NAME)
                    .put("requested_hz",hz).put("sensors",sensors).put("state","recording")
                    .put("wall_unix_ms",wall).put("monotonic_mid_ns",before+(after-before)/2)
                    .put("mapping_uncertainty_ns",(after-before)/2).put("start_ns",startNs)
                    .put("forward_device_axis",JSONArray(forward.toList()))
                    .put("coordinates","right handed vehicle x forward y left z up; positive roll left side up, right lean")
                    .put("phone_axes","Android natural device axes; display rotation ignored")
                    .put("rotation_convention","Hamilton xyzw active device to ENU world; R_WV=R_WD*R_DV; ZYX Euler")
                    .put("units","roll deg; roll_rate deg/s; roll_accel deg/s^2; acceleration m/s^2; raw gyro rad/s")
                    .put("alignment","gyro driven derived; latest past rotation and accelerometer <=50ms; no interpolation")
                    .put("derivative_filter","causal trailing linear least squares 200ms; minimum 100ms; effective delay approximately half populated window, frequency dependent")
                    .put("custom_attitude","not enabled; system rotation vector only")
                    .put("limitations","system attitude is an estimate; acceleration magnitude near g does not prove reliability; sustained turn error unresolved")
                files=ExperimentFiles(directory,metadata) { error ->
                    handler.post { statusText="记录失败，已保留写入数据：$error"; finish("write_error") }
                }
                for(type in types) {
                    files!!.row("raw_$type","timestamp_ns,received_ns,accuracy,v0,v1,v2,v3,v4\n")
                    manager.getDefaultSensor(type)?.let {
                        check(manager.registerListener(this,it,1_000_000/hz,0,handler)) { "传感器注册失败：$type" }
                    }
                }
                for(type in listOf(Sensor.TYPE_ROTATION_VECTOR,Sensor.TYPE_GAME_ROTATION_VECTOR)) {
                    files!!.row("quaternion_$type","timestamp_ns,qx,qy,qz,qw,source\n")
                }
                files!!.row("derived","timestamp_ns,rotation_timestamp_ns,accel_timestamp_ns,roll_deg,roll_rate_deg_s,roll_accel_deg_s2,linear_x_m_s2,linear_y_m_s2,linear_z_m_s2,gyro_x_deg_s,calibration_ns,source,valid,flags\n")
                files!!.row("events","timestamp_ns,wall_unix_ms,label\n")
                wake=(getSystemService(POWER_SERVICE) as PowerManager).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"Speed:IMU")
                wake!!.acquire()
                statusText="采集中，请竖直静止校零"
            } catch(e: Exception) { statusText="启动失败：${e.message}"; finish("start_error") }
        }
        return START_NOT_STICKY
    }
    fun mark(label: String) { handler.post {
        val escaped=label.replace("\"","\"\"").replace("\n"," ")
        files?.row("events","${SystemClock.elapsedRealtimeNanos()},${System.currentTimeMillis()},\"$escaped\"\n")
    } }
    fun zero() { handler.post {
        try {
            check(samples.size>=30 && samples.last.first-samples.first.first>=1_500_000_000L) { "请保持竖直静止至少 2 秒" }
            check(SystemClock.elapsedRealtimeNanos()-samples.last.first<100_000_000) { "IMU 数据已过期" }
            val accMean=DoubleArray(3) { i->samples.map { it.second[i] }.average() }
            val gyroMean=DoubleArray(3) { i->samples.map { it.third[i] }.average() }
            val accRms=sqrt(samples.map { s->(0..2).sumOf { (s.second[it]-accMean[it]).pow(2) } }.average())
            val gyroMax=samples.maxOf { sqrt(ImuMath.dot(it.third,it.third)) }
            check(abs(sqrt(ImuMath.dot(accMean,accMean))-9.80665)<0.4 && accRms<0.15 && gyroMax<0.04) {
                "静止检查失败，减小振动并保持车辆竖直；加速度波动 $accRms，角速度峰值 $gyroMax"
            }
            check(rotation!=null && abs(samples.last.first-rotationNs)<100_000_000) { "缺少新鲜 TYPE_ROTATION_VECTOR 姿态" }
            mount=ImuMath.mount(accMean,forward)
            bias=gyroMean
            calibration=JSONObject().put("time_unix_ms",System.currentTimeMillis())
                .put("timestamp_ns",samples.last.first).put("R_DV",JSONArray(mount!!.toList()))
                .put("gyro_bias_rad_s",JSONArray(bias.toList())).put("accel_rms",accRms).put("gyro_peak_rad_s",gyroMax)
                .put("constraint","user asserts vehicle upright and selected forward device axis points forward; gravity fixes up only")
            files?.metadata?.put("calibration",calibration)
            val history=files?.metadata?.optJSONArray("calibration_history") ?: JSONArray()
            history.put(calibration)
            files?.metadata?.put("calibration_history",history)
            files?.saveMetadata()
            derivative.clear(); lastRoll=Double.NaN
            mark("zero_calibration")
        } catch(e: Exception) { statusText="校零失败：${e.message}"; lastUi=SystemClock.elapsedRealtimeNanos()+3_000_000_000 }
    } }
    override fun onAccuracyChanged(sensor: Sensor?,accuracy: Int) {}
    override fun onSensorChanged(event: SensorEvent) {
        if(stopping || files==null) return
        val now=SystemClock.elapsedRealtimeNanos()
        val type=event.sensor.type
        if(type==Sensor.TYPE_ROTATION_VECTOR || type==Sensor.TYPE_GAME_ROTATION_VECTOR) {
            val q=FloatArray(4)
            SensorManager.getQuaternionFromVector(q,event.values)
            val previous=quaternionPrevious[type]
            if(previous!=null && (0..3).sumOf { (q[it]*previous[it]).toDouble() }<0) {
                for(i in 0..3) q[i] = -q[i]
            }
            quaternionPrevious[type]=q
            files?.row("quaternion_$type","${event.timestamp},${q[1]},${q[2]},${q[3]},${q[0]},$type\n")
        }
        val timing=stats.getOrPut(type) { Timing() }
        timing.add(event.timestamp,1e9/hz)
        total++
        val values=(0..4).joinToString(",") { event.values.getOrNull(it)?.toString().orEmpty() }
        files?.row("raw_$type","${event.timestamp},$now,${event.accuracy},$values\n")
        val v=DoubleArray(3) { event.values.getOrElse(it) { 0f }.toDouble() }
        when(type) {
            Sensor.TYPE_ACCELEROMETER -> { accel=v; accelNs=event.timestamp }
            Sensor.TYPE_ROTATION_VECTOR -> {
                val matrix=FloatArray(9)
                SensorManager.getRotationMatrixFromVector(matrix,event.values)
                rotation=DoubleArray(9) { matrix[it].toDouble() }
                rotationNs=event.timestamp; rotationAccuracy=event.accuracy
            }
            Sensor.TYPE_GYROSCOPE -> {
                gyro=v
                val a=accel
                if(a!=null && event.timestamp-accelNs in 0..50_000_000L) {
                    samples.add(Triple(event.timestamp,a.copyOf(),v.copyOf()))
                    while(samples.isNotEmpty() && event.timestamp-samples.first.first>2_000_000_000) samples.removeFirst()
                }
                derive(event.timestamp,v)
            }
        }
        if(now-lastUi>200_000_000) {
            lastUi=now
            val summary=types.joinToString("\n") { id ->
                val detail=stats[id]?.summary() ?: if(manager.getDefaultSensor(id)==null) "设备缺少传感器" else "等待事件"
                "$id：$detail"
            }
            statusText="时长 %.1f s · 原始样本 %d\n%s\n%s".format((now-startNs)*1e-9,total,
                if(mount==null) "未标定，派生值无效" else "已标定 · 系统姿态估计",summary)
        }
    }
    @Volatile var derivedText="倾角 — °\n倾角速度 — °/s\n倾角加速度 — °/s²\n线性加速度 — m/s²"
    private fun derive(t: Long,w: DoubleArray) {
        val m=mount
        val r=rotation
        val fresh=r!=null && t-rotationNs in 0..50_000_000L
        var phi=Double.NaN
        var rate=Double.NaN
        var alpha=Double.NaN
        var longitudinal=Double.NaN
        var linear=DoubleArray(3) { Double.NaN }
        val gap=lastDerivedNs!=0L && (t<=lastDerivedNs || t-lastDerivedNs>2.5e9/hz)
        lastDerivedNs=t
        if(gap) derivative.clear()
        var flags=if(m==null) "uncalibrated" else if(!fresh) "stale_attitude" else ""
        if(m!=null && r!=null && fresh) {
            val worldVehicle=ImuMath.multiply(r,m)
            phi=ImuMath.unwrap(lastRoll,ImuMath.roll(worldVehicle))
            lastRoll=phi
            val bodyW=ImuMath.apply(ImuMath.transpose(m),DoubleArray(3) { w[it]-bias[it] })
            longitudinal=bodyW[0]
            rate=ImuMath.rollRate(worldVehicle,bodyW)
            alpha=derivative.add(t,rate)
            if(gap) flags+="|abnormal_gyro_interval"
            if(!rate.isFinite()) flags+="|euler_singularity"
            if(!alpha.isFinite()) flags+="|derivative_warmup_or_gap"
            if(accel!=null && t-accelNs in 0..50_000_000L) {
                val gravityDevice=ImuMath.apply(ImuMath.transpose(r),doubleArrayOf(0.0,0.0,9.80665))
                linear=ImuMath.apply(ImuMath.transpose(m),DoubleArray(3) { accel!![it]-gravityDevice[it] })
                if(sqrt(ImuMath.dot(linear,linear))>2) flags+="|dynamic_interference"
            } else flags+="|stale_accel"
            if(rotationAccuracy==SensorManager.SENSOR_STATUS_UNRELIABLE) flags+="|system_unreliable"
        } else { derivative.clear(); lastRoll=Double.NaN }
        val degrees=180/PI
        angle=phi*degrees
        fun number(v: Double)=if(v.isFinite()) v.toString() else ""
        val nums=listOf(phi*degrees,rate*degrees,alpha*degrees,*linear.toTypedArray(),longitudinal*degrees).joinToString(",") { number(it) }
        files?.row("derived","$t,$rotationNs,$accelNs,$nums,${calibration?.optLong("timestamp_ns") ?: 0},rotation_vector_accel_gyro,${flags.isEmpty()},$flags\n")
        derivedText="倾角 %.2f °\n倾角速度 %.2f °/s\n倾角加速度 %.2f °/s²\n线性加速度 x %.3f · y %.3f · z %.3f m/s²\n%s".format(
            angle,rate*degrees,alpha*degrees,linear[0],linear[1],linear[2],flags)
    }
    fun stopRecording() { handler.post { finish("stopped") } }
    private fun finish(reason: String) {
        if(stopping) return
        stopping=true
        manager.unregisterListener(this)
        files?.metadata?.put("end_ns",SystemClock.elapsedRealtimeNanos())?.put("state",reason)
            ?.put("timing",JSONObject(stats.mapKeys { it.key.toString() }.mapValues { it.value.json() }))
        files?.close()
        files=null
        if(wake?.isHeld==true) wake?.release()
        if(reason=="stopped") statusText="记录已停止，实验目录已保存"
        angle=Double.NaN
        stopForeground(true)
        stopSelf()
    }
    override fun onDestroy() {
        handler.post { finish("service_destroyed"); worker.quitSafely() }
        instance=null
        super.onDestroy()
    }
}

class Timing {
    var count=0L
    private var first=0L
    private var previous=0L
    private var sum=0.0
    private var squares=0.0
    private var intervals=0L
    private var abnormal=0L
    fun add(t: Long,period: Double) {
        if(count==0L) first=t
        if(count>0) {
            val dt=(t-previous).toDouble()
            if(dt<=0 || dt>period*2.5) abnormal++
            if(dt>0) { sum+=dt; squares+=dt*dt; intervals++ }
        }
        previous=t; count++
    }
    fun json()=JSONObject().put("samples",count).put("summary",summary())
    fun summary(): String {
        val rate=if(previous>first) (count-1)*1e9/(previous-first) else 0.0
        val jitter=if(intervals>0) sqrt(max(0.0,squares/intervals-(sum/intervals).pow(2)))*1e-6 else 0.0
        return "%.1f Hz · σ间隔 %.2f ms · 异常 %d".format(rate,jitter,abnormal)
    }
}

/** Bounded asynchronous writer. Queue overflow ends the experiment explicitly. */
class ExperimentFiles(val directory: File,val metadata: JSONObject,val failed: (String)->Unit) {
    private val queue=ArrayBlockingQueue<Pair<String,String>>(8192)
    private val writers=mutableMapOf<String,BufferedWriter>()
    @Volatile private var ending=false
    @Volatile private var error=false
    private val thread=Thread({
        try {
            var flushed=SystemClock.elapsedRealtime()
            while(!ending || queue.isNotEmpty()) {
                val item=queue.poll(100,java.util.concurrent.TimeUnit.MILLISECONDS)
                if(item!=null) {
                    if(item.first=="metadata") {
                        val temp=File(directory,"metadata.tmp")
                        temp.writeText(item.second)
                        check(temp.renameTo(File(directory,"metadata.json"))) { "metadata rename failed" }
                    } else writers.getOrPut(item.first) { File(directory,item.first+".csv").bufferedWriter() }.write(item.second)
                }
                if(SystemClock.elapsedRealtime()-flushed>1000) {
                    writers.values.forEach { it.flush() }
                    check(directory.usableSpace>5_000_000) { "存储空间不足" }
                    flushed=SystemClock.elapsedRealtime()
                }
            }
        } catch(e: Exception) { error=true; failed(e.message.orEmpty()) }
        finally { writers.values.forEach { try { it.close() } catch(_:Exception) {} } }
    },"imu-file-writer")
    init { thread.start(); saveMetadata() }
    fun row(name: String,line: String) {
        if(error || ending) return
        if(!queue.offer(name to line)) { error=true; failed("写入队列已满，记录停止") }
    }
    fun saveMetadata()=row("metadata",metadata.toString(2))
    fun close() {
        if(!error) saveMetadata()
        ending=true
        thread.join()
    }
}
