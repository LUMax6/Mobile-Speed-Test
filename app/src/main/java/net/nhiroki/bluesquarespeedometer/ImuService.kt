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
    private lateinit var wallClock: ImuWallClock
    private var hz = 100
    private var total = 0L
    private var lastUi = 0L
    private var calibration: JSONObject? = null
    private var mount: DoubleArray? = null
    private var bias = DoubleArray(3)
    private val rotations = ImuHistory()
    private var rotationSource = Sensor.TYPE_GAME_ROTATION_VECTOR
    private val rotationLabel: String
        get() = if(rotationSource==Sensor.TYPE_GAME_ROTATION_VECTOR) "类型 15 游戏姿态（航向可能漂移）" else "类型 11 系统姿态（设备缺少类型 15）"
    private val derivedSource: String
        get() = if(rotationSource==Sensor.TYPE_GAME_ROTATION_VECTOR) "game_rotation_vector_accel_gyro" else "rotation_vector_accel_gyro"
    private val accelerations = ImuHistory()
    private var rotationNs = 0L
    private var gyroNs = 0L
    private var lastDerivedFlags = "uncalibrated"
    private var lastRoll = Double.NaN
    private var headingZero = Double.NaN
    private var headingZeroNs = 0L
    private var lastHeading = Double.NaN
    private val headingReference: String
        get() = if(rotationSource==Sensor.TYPE_GAME_ROTATION_VECTOR) "relative_initial" else "magnetic_north"
    private val derivative = ImuDerivative()
    private val stats = mutableMapOf<Int, Timing>()
    private val samples = java.util.ArrayDeque<Triple<Long, DoubleArray, DoubleArray>>()
    private var gyro: DoubleArray? = null
    private var forward = doubleArrayOf(0.0,1.0,0.0)
    private var stopping = false
    private var starting = false
    private var lastDerivedNs = 0L
    private val quaternionPrevious = mutableMapOf<Int, FloatArray>()
    @Volatile var imuDisplay: ImuDisplay? = null
        private set
    private val plot = java.util.ArrayDeque<ImuPlotPoint>()
    private var lastPlotNs = 0L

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
                wallClock=ImuWallClock(before+(after-before)/2,wall)
                val directory=File(filesDir,"imu/experiment_${wall}_${java.util.UUID.randomUUID()}")
                check(directory.mkdirs()) { "无法创建实验目录" }
                latestDirectory=directory
                // Select once per experiment; never mix two fusion frames mid-stream.
                rotationSource=if(manager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)!=null)
                    Sensor.TYPE_GAME_ROTATION_VECTOR else Sensor.TYPE_ROTATION_VECTOR
                val sensors=JSONArray()
                for(type in types) {
                    val sensor=manager.getDefaultSensor(type)
                    sensors.put(JSONObject().put("type",type).put("available",sensor!=null)
                        .put("name",sensor?.name).put("vendor",sensor?.vendor).put("version",sensor?.version)
                        .put("resolution",sensor?.resolution).put("maximum_range",sensor?.maximumRange)
                        .put("min_delay_us",sensor?.minDelay).put("power_mA",sensor?.power)
                        .put("is_wake_up",sensor?.isWakeUpSensor))
                }
                val metadata=JSONObject().put("schema_version",3).put("experiment_name",name.ifBlank { java.text.SimpleDateFormat("yyyy-MM-dd_HH-mm-ss",java.util.Locale.ROOT).format(java.util.Date(wall))+"_imu" }).put("notes",note)
                    .put("device",Build.MANUFACTURER+" "+Build.MODEL).put("android",Build.VERSION.RELEASE)
                    .put("sdk",Build.VERSION.SDK_INT).put("app_version",BuildConfig.VERSION_NAME)
                    .put("requested_hz",hz).put("sensors",sensors).put("state","recording")
                    .put("wall_unix_ms",wall).put("monotonic_mid_ns",before+(after-before)/2)
                    .put("mapping_uncertainty_ns",(after-before)/2).put("start_ns",startNs)
                    .put("event_wall_timezone","Asia/Shanghai")
                    .put("event_wall_format","yyyy-MM-dd HH:mm:ss.SSS")
                    .put("event_wall_mapping","event_unix_ms = wall_unix_ms + floor((timestamp_ns - monotonic_mid_ns)/1000000); fixed start anchor; event time, not callback arrival time")
                    .put("wall_clock_resolution_ms",1)
                    .put("wall_clock_limitations","phone wall clock accuracy and drift unknown; start anchor held fixed despite later wall clock corrections; mapping sampling uncertainty excludes clock error and millisecond quantization; not independent-device synchronization")
                    .put("forward_device_axis",JSONArray(forward.toList()))
                    .put("coordinates","right handed vehicle x forward y left z up; positive roll left side up, right lean")
                    .put("phone_axes","Android natural device axes; display rotation ignored")
                    .put("rotation_convention","Hamilton xyzw active device to world; type 11 ENU, type 15 arbitrary drifting yaw; R_WV=R_WD*R_DV; ZYX Euler")
                    .put("derived_rotation_type",rotationSource)
                    .put("attitude_selection","prefer type 15; fallback to type 11 only if type 15 absent; fixed for entire experiment; stale selected source remains invalid")
                    .put("units","roll deg; roll_rate deg/s; roll_accel deg/s^2; acceleration m/s^2; raw gyro rad/s; heading deg; heading_rate deg/s")
                    .put("heading_reference",headingReference)
                    .put("heading_convention","vehicle forward projected onto world horizontal plane; clockwise/right turn positive; heading in [0,360); type15 zero at first valid attitude after each calibration, can drift; type11 magnetic north=0 east=90, not true north; near-vertical forward invalid")
                    .put("heading_rate_method","bias corrected vehicle gyro via ZYX kinematics: -(sin(roll)*q + cos(roll)*r)/cos(pitch); not body z gyro; no finite difference")
                    .put("heading_continuity","continuous heading resets after missing attitude, abnormal gyro interval or calibration; reference stays fixed until next successful calibration")
                    .put("alignment","gyro driven derived; bounded event-time histories; latest past rotation and accelerometer <=50ms; zero-order hold; no interpolation or timestamp shifts")
                    .put("calibration_method","stationary accelerometer and gyro only; system attitude freshness checked separately for derived values")
                    .put("derivative_filter","causal trailing linear least squares 200ms; minimum 100ms; effective delay approximately half populated window, frequency dependent")
                    .put("custom_attitude","not enabled; Android estimated attitude from selected derived_rotation_type")
                    .put("limitations","system attitude is an estimate; game rotation vector yaw can drift; acceleration magnitude near g does not prove reliability; sustained turn error unresolved")
                files=ExperimentFiles(directory,metadata) { error ->
                    handler.post { statusText="记录失败，已保留写入数据：$error"; finish("write_error") }
                }
                for(type in types) {
                    files!!.row("raw_$type","timestamp_ns,received_ns,accuracy,v0,v1,v2,v3,v4,${ImuWallClock.HEADER}\n")
                    manager.getDefaultSensor(type)?.let {
                        check(manager.registerListener(this,it,1_000_000/hz,0,handler)) { "传感器注册失败：$type" }
                    }
                }
                for(type in listOf(Sensor.TYPE_ROTATION_VECTOR,Sensor.TYPE_GAME_ROTATION_VECTOR)) {
                    files!!.row("quaternion_$type","timestamp_ns,qx,qy,qz,qw,source,${ImuWallClock.HEADER}\n")
                }
                files!!.row("derived","timestamp_ns,rotation_timestamp_ns,accel_timestamp_ns,roll_deg,roll_rate_deg_s,roll_accel_deg_s2,linear_x_m_s2,linear_y_m_s2,linear_z_m_s2,gyro_x_deg_s,calibration_ns,source,valid,flags,${ImuWallClock.HEADER},heading_deg,heading_continuous_deg,heading_rate_deg_s,heading_reference,heading_reference_ns,heading_valid\n")
                files!!.row("events","timestamp_ns,wall_unix_ms,label,${ImuWallClock.HEADER}\n")
                wake=(getSystemService(POWER_SERVICE) as PowerManager).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"Speed:IMU")
                wake!!.acquire()
                statusText="采集中，请竖直静止校零"
            } catch(e: Exception) { statusText="启动失败：${e.message}"; finish("start_error") }
        }
        return START_NOT_STICKY
    }
    fun mark(label: String) { handler.post {
        val escaped=label.replace("\"","\"\"").replace("\n"," ")
        val t=SystemClock.elapsedRealtimeNanos()
        if(files!=null) files?.row("events","$t,${System.currentTimeMillis()},\"$escaped\",${wallClock.columns(t)}\n")
    } }
    private var zeroPending = false
    fun zero() { handler.post {
        if(stopping || files==null || zeroPending) return@post
        zeroPending=true
        statusText="校零准备：请松开手机，保持车辆竖直静止（1.5 秒后开始采样）"
        lastUi=SystemClock.elapsedRealtimeNanos()+1_500_000_000L
        handler.postDelayed({
            if(stopping || files==null) { zeroPending=false; return@postDelayed }
            val windowStart=SystemClock.elapsedRealtimeNanos()
            samples.clear()
            statusText="正在校零：请保持竖直静止，采集约 2 秒"
            lastUi=windowStart+2_200_000_000L
            handler.postDelayed({
                zeroPending=false
                if(!stopping && files!=null) {
                    // Exclude late-delivered events measured before the settling period ended.
                    while(samples.isNotEmpty() && samples.first.first<windowStart) samples.removeFirst()
                    calibrateNow()
                }
            },2_200)
        },1_500)
    } }
    private fun calibrateNow() {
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
            // Installation and bias calibration do not use system attitude.
            // Freshness remains mandatory when deriving orientation-dependent values.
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
            headingZero=Double.NaN; headingZeroNs=0L; lastHeading=Double.NaN
            mark("zero_calibration")
            statusText="校零成功，安装方向与陀螺仪零偏已保存"
            lastUi=SystemClock.elapsedRealtimeNanos()+2_000_000_000L
        } catch(e: Exception) { statusText="校零失败：${e.message}；请松手并保持竖直静止后重试"; lastUi=SystemClock.elapsedRealtimeNanos()+3_000_000_000 }
    }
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
            files?.row("quaternion_$type","${event.timestamp},${q[1]},${q[2]},${q[3]},${q[0]},$type,${wallClock.columns(event.timestamp)}\n")
        }
        val timing=stats.getOrPut(type) { Timing() }
        timing.add(event.timestamp,1e9/hz,now)
        total++
        val values=(0..4).joinToString(",") { event.values.getOrNull(it)?.toString().orEmpty() }
        files?.row("raw_$type","${event.timestamp},$now,${event.accuracy},$values,${wallClock.columns(event.timestamp)}\n")
        val v=DoubleArray(3) { event.values.getOrElse(it) { 0f }.toDouble() }
        when(type) {
            Sensor.TYPE_ACCELEROMETER -> accelerations.add(event.timestamp,v,event.accuracy)
            Sensor.TYPE_ROTATION_VECTOR, Sensor.TYPE_GAME_ROTATION_VECTOR -> if(type==rotationSource) {
                val matrix=FloatArray(9)
                SensorManager.getRotationMatrixFromVector(matrix,event.values)
                rotations.add(event.timestamp,DoubleArray(9) { matrix[it].toDouble() },event.accuracy)
                rotationNs=event.timestamp
            }
            Sensor.TYPE_GYROSCOPE -> {
                gyro=v
                gyroNs=event.timestamp
                val a=accelerations.past(event.timestamp)
                if(a!=null) {
                    samples.add(Triple(event.timestamp,a.values.copyOf(),v.copyOf()))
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
            val state=if(mount==null) "未标定：车辆竖直静止至少 2 秒后点击校零"
                else if(lastDerivedFlags.isEmpty()) "已标定 · 派生检查通过（系统姿态估计）"
                else "已标定 · "+describeFlags(lastDerivedFlags)
            val difference=if(gyroNs!=0L && rotationNs!=0L)
                "%.1f ms".format((gyroNs-rotationNs)*1e-6) else "—"
            statusText="时长 %.1f s · 原始样本 %d\n%s\n%s\n最新陀螺仪时间 − 姿态时间：%s（正数表示姿态较旧）".format(
                (now-startNs)*1e-9,total,state+" · "+rotationLabel,summary,difference)
        }
    }
    @Volatile var derivedText="倾角 — °\n倾角速度 — °/s\n倾角加速度 — °/s²\n线性加速度 — m/s²"
    private fun derive(t: Long,w: DoubleArray) {
        val m=mount
        val attitude=rotations.past(t)
        val acceleration=accelerations.past(t)
        val r=attitude?.values
        val fresh=r!=null
        var heading=Double.NaN
        var headingRate=Double.NaN
        var continuousHeading=Double.NaN
        var phi=Double.NaN
        var rate=Double.NaN
        var alpha=Double.NaN
        var longitudinal=Double.NaN
        var linear=DoubleArray(3) { Double.NaN }
        val gap=lastDerivedNs!=0L && (t<=lastDerivedNs || t-lastDerivedNs>2.5e9/hz)
        lastDerivedNs=t
        if(gap) { derivative.clear(); lastHeading=Double.NaN }
        var flags=if(m==null) "uncalibrated" else if(!fresh) "stale_attitude" else ""
        if(m!=null && r!=null) {
            val worldVehicle=ImuMath.multiply(r,m)
            phi=ImuMath.unwrap(lastRoll,ImuMath.roll(worldVehicle))
            lastRoll=phi
            val bodyW=ImuMath.apply(ImuMath.transpose(m),DoubleArray(3) { w[it]-bias[it] })
            longitudinal=bodyW[0]
            val worldHeading=ImuMath.heading(worldVehicle)
            if(worldHeading.isFinite()) {
                if(!headingZero.isFinite()) {
                    headingZero=if(headingReference=="relative_initial") worldHeading else 0.0
                    headingZeroNs=if(headingReference=="relative_initial") attitude.timestampNs else 0L
                    val reference=JSONObject().put("calibration_ns",calibration?.optLong("timestamp_ns") ?: 0)
                        .put("reference",headingReference).put("reference_event_ns",headingZeroNs)
                        .put("zero_world_heading_rad",headingZero).put("first_derived_ns",t)
                    val history=files?.metadata?.optJSONArray("heading_reference_history") ?: JSONArray()
                    history.put(reference); files?.metadata?.put("heading_reference_history",history)
                    files?.saveMetadata()
                }
                heading=ImuMath.wrapHeading(worldHeading-headingZero)
                continuousHeading=ImuMath.unwrap(lastHeading,heading)
                lastHeading=continuousHeading
                headingRate=ImuMath.headingRate(worldVehicle,bodyW)
            } else { lastHeading=Double.NaN; flags+="|heading_singularity" }
            rate=ImuMath.rollRate(worldVehicle,bodyW)
            alpha=derivative.add(t,rate)
            if(gap) flags+="|abnormal_gyro_interval"
            if(!rate.isFinite()) flags+="|euler_singularity"
            if(!alpha.isFinite()) flags+="|derivative_warmup_or_gap"
            if(acceleration!=null) {
                val gravityDevice=ImuMath.apply(ImuMath.transpose(r),doubleArrayOf(0.0,0.0,9.80665))
                linear=ImuMath.apply(ImuMath.transpose(m),DoubleArray(3) { acceleration.values[it]-gravityDevice[it] })
                if(sqrt(ImuMath.dot(linear,linear))>2) flags+="|dynamic_interference"
            } else flags+="|stale_accel"
            if(attitude.accuracy==SensorManager.SENSOR_STATUS_UNRELIABLE) flags+="|system_unreliable"
        } else { derivative.clear(); lastRoll=Double.NaN; lastHeading=Double.NaN }
        val degrees=180/PI
        angle=phi*degrees
        fun number(v: Double)=if(v.isFinite()) v.toString() else ""
        val nums=listOf(phi*degrees,rate*degrees,alpha*degrees,*linear.toTypedArray(),longitudinal*degrees).joinToString(",") { number(it) }
        lastDerivedFlags=flags
        // Bounded UI snapshot at 5 Hz, independent of full-rate raw and derived logging.
        if(t-lastPlotNs>=200_000_000L) {
            lastPlotNs=t
            plot.add(ImuPlotPoint((t-startNs)*1e-9,angle))
            while(plot.isNotEmpty() && (t-startNs)*1e-9-plot.first.seconds>60) plot.removeFirst()
            imuDisplay=ImuDisplay(angle,rate*degrees,alpha*degrees,linear[0],linear[1],linear[2],
                rotationLabel+"\n"+describeFlags(flags),plot.toList(),heading*degrees,headingRate*degrees,headingReference)
        }
        files?.row("derived","$t,${attitude?.timestampNs ?: ""},${acceleration?.timestampNs ?: ""},$nums,${calibration?.optLong("timestamp_ns") ?: 0},$derivedSource,${flags.isEmpty()},$flags,${wallClock.columns(t)},${number(heading*degrees)},${number(continuousHeading*degrees)},${number(headingRate*degrees)},$headingReference,$headingZeroNs,${heading.isFinite() && headingRate.isFinite() && attitude?.accuracy!=SensorManager.SENSOR_STATUS_UNRELIABLE && !gap}\n")
        fun display(v: Double)=if(v.isFinite()) "%.2f".format(v) else "—"
        derivedText="倾角 ${display(angle)} °\n倾角速度 ${display(rate*degrees)} °/s\n倾角加速度 ${display(alpha*degrees)} °/s²\n线性加速度 x ${display(linear[0])} · y ${display(linear[1])} · z ${display(linear[2])} m/s²\n$rotationLabel\n${describeFlags(flags)}"
    }
    private fun describeFlags(flags: String): String = flags.split('|').filter { it.isNotEmpty() }.joinToString("；") {
        when(it) {
            "uncalibrated" -> "未标定，派生值无效"
            "stale_attitude" -> "无可配对的姿态（需陀螺仪时刻之前 50 ms 内的类型 $rotationSource 数据），原始数据仍在记录"
            "stale_accel" -> "无可配对的加速度（50 ms 内）"
            "derivative_warmup_or_gap" -> "角加速度窗口预热或缺样"
            "abnormal_gyro_interval" -> "陀螺仪间隔异常"
            "heading_singularity" -> "车头近竖直，水平航向无效"
            "euler_singularity" -> "姿态接近欧拉奇异区"
            "dynamic_interference" -> "动态干扰提示"
            "system_unreliable" -> "系统报告姿态不可靠"
            else -> it
        }
    }.ifEmpty { "系统姿态估计，检查通过不代表测量真值" }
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
    private var received=0L
    fun add(t: Long,period: Double,receivedNs: Long=t) {
        received=receivedNs
        if(count==0L) first=t
        if(count>0) {
            val dt=(t-previous).toDouble()
            if(dt<=0 || dt>period*2.5) abnormal++
            if(dt>0) { sum+=dt; squares+=dt*dt; intervals++ }
        }
        previous=t; count++
    }
    fun json()=JSONObject().put("samples",count).put("summary",summary())
        .put("latest_event_ns",previous).put("latest_received_ns",received)
        .put("latest_delivery_age_ns",received-previous)
    fun summary(): String {
        val rate=if(previous>first) (count-1)*1e9/(previous-first) else 0.0
        val jitter=if(intervals>0) sqrt(max(0.0,squares/intervals-(sum/intervals).pow(2)))*1e-6 else 0.0
        return "%.1f Hz · σ间隔 %.2f ms · 异常 %d · 交付年龄 %.1f ms".format(rate,jitter,abnormal,(received-previous)*1e-6)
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
