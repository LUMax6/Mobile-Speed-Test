package net.nhiroki.bluesquarespeedometer

import android.content.Context
import android.util.AtomicFile
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

data class ComparisonExperiment(val directory: File,val metadata: JSONObject) {
    val id: String get()=metadata.optString("experiment_id",directory.name)
    val name: String get()=metadata.optString("experiment_name").ifBlank { "GPS 与 Garmin 实验" }
    val startNs: Long get()=metadata.optLong("start_monotonic_ns")
    val durationNs: Long get()=metadata.optLong("duration_ns",
        (metadata.optLong("end_monotonic_ns",startNs)-startNs).coerceAtLeast(0))
    val date: String get()=SimpleDateFormat("yyyy-MM-dd HH:mm:ss",Locale.getDefault())
        .format(Date(metadata.optLong("start_unix_ms",directory.lastModified())))
    val active: Boolean get()=ComparisonService.instance?.currentDirectory==directory.name
    val integrity: String get() {
        if(active) return "记录中，停止后检查完整性"
        if(metadata.optString("state")=="recording") return "异常中断，尾部数据可能缺失"
        if(!File(directory,"gps_raw.csv").isFile || !File(directory,"ble_raw.csv").isFile ||
            !File(directory,"wheel.csv").isFile) return "原始文件不完整"
        val gps=metadata.optLong("gps_valid_samples")
        val wheel=metadata.optLong("wheel_valid_samples")
        if(gps==0L || wheel==0L) return "有效 GPS $gps / 轮速 $wheel，数据不足"
        return "原始文件齐全 · GPS $gps / 轮速 $wheel；仍需检查间隔"
    }
}
data class ComparisonExperimentData(
    val experiment: ComparisonExperiment,val gps: List<ComparisonPoint>,val wheel: List<ComparisonPoint>
) {
    val pairs by lazy { ComparisonData.pair(gps,wheel) }
    val index by lazy { ComparisonRangeIndex(pairs) }
    val gpsChart by lazy { ComparisonData.plot(gps) }
    val wheelChart by lazy { ComparisonData.plot(wheel) }
    val duration: Double get()=maxOf(1.0,experiment.durationNs*1e-9,
        ((gps.lastOrNull()?.receivedNs ?: experiment.startNs)-experiment.startNs)*1e-9,
        ((wheel.lastOrNull()?.receivedNs ?: experiment.startNs)-experiment.startNs)*1e-9)
}
object ComparisonRepository {
    val io=Executors.newSingleThreadExecutor()
    fun find(context: Context,name: String): File {
        require(name==File(name).name && name.startsWith("experiment_")) { "无效实验编号" }
        return File(File(context.filesDir,"wheel"),name)
    }
    fun list(context: Context): List<ComparisonExperiment> =
        File(context.filesDir,"wheel").listFiles().orEmpty().filter { it.isDirectory }
            .sortedByDescending { it.name }.map { read(it) }
    fun read(directory: File): ComparisonExperiment {
        val metadata=try { JSONObject(File(directory,"metadata.json").readText()) }
            catch(_:Exception) { JSONObject().put("state","metadata_error") }
        return ComparisonExperiment(directory,metadata)
    }
    fun load(directory: File): ComparisonExperimentData = ComparisonExperimentData(
        read(directory),ComparisonData.readGps(File(directory,"gps_raw.csv")),
        ComparisonData.readWheel(File(directory,"wheel.csv"))).also {
            it.index; it.gpsChart; it.wheelChart
        }
    fun edit(experiment: ComparisonExperiment,name: String,notes: String,scene: String) {
        check(!experiment.active) { "请先停止实验" }
        val metadata=read(experiment.directory).metadata
        metadata.put("experiment_name",name.ifBlank { "GPS 与 Garmin 实验" }).put("notes",notes).put("scene",scene)
        writeJson(File(experiment.directory,"metadata.json"),metadata)
    }
    fun delete(experiment: ComparisonExperiment) {
        check(!experiment.active) { "请先停止实验" }
        check(experiment.directory.deleteRecursively()) { "删除失败" }
        ComparisonService.instance?.forgetExperiment(experiment.directory.name)
    }
    private fun writeJson(file: File,json: JSONObject) {
        val atomic=AtomicFile(file)
        val stream=atomic.startWrite()
        try { stream.write(json.toString(2).toByteArray(Charsets.UTF_8)); atomic.finishWrite(stream) }
        catch(e: Exception) { atomic.failWrite(stream); throw e }
    }
    /** Derived artifacts can always be reconstructed. Raw CSVs are never rewritten. */
    fun prepareExport(context: Context,experiment: ComparisonExperiment,start: Double=0.0,end: Double=Double.MAX_VALUE): File {
        check(!experiment.active) { "请先停止实验" }
        val data=load(experiment.directory)
        val pairs=data.pairs.filter { (it.gps.receivedNs-experiment.startNs)*1e-9 in start..end }
        val aligned=File(experiment.directory,"aligned.csv")
        aligned.bufferedWriter().use { out ->
            out.write("elapsed_s,gps_received_ns,gps_fix_ns,gps_delivery_ns,gps_km_h,wheel_received_ns,wheel_km_h,difference_km_h,wheel_segment,wheel_start_ticks,wheel_end_ticks,pair_method,interpolated,valid\n")
            for(pair in pairs) {
                val g=pair.gps; val w=pair.wheel
                out.write(listOf((g.receivedNs-experiment.startNs)*1e-9,g.receivedNs,g.fixNs,g.deliveryNs,g.kmh,
                    w?.receivedNs,w?.kmh,pair.difference,w?.segment,w?.startTicks,w?.endTicks,
                    "nearest_receive_plus_minus_1s",false,pair.difference!=null).joinToString(",") { it?.toString().orEmpty() }+"\n")
            }
        }
        val delays=pairs.mapNotNull { it.gps.deliveryNs?.takeIf { ns->ns>=0 } }
        val analysis=JSONObject().put("status","pending").put("response_delay_ms",JSONObject.NULL)
            .put("reason",if(pairs.count { it.difference!=null }<10) "配对数据不足，且缺少独立时钟映射" else "未实现经验证的响应时延算法；缺少独立传感器时钟映射")
            .put("sign","positive means GPS lags wheel")
            .put("alignment","nearest phone receive timestamp +/-1s, one-to-many, no interpolation")
            .put("range_start_s",start).put("range_end_s",minOf(end,data.duration))
            .put("valid_pairs",pairs.count { it.difference!=null })
            .put("gps_delivery_mean_ms",if(delays.isEmpty()) JSONObject.NULL else delays.map { it*1e-6 }.average())
            .put("uncertainty","response delay not estimated")
        writeJson(File(experiment.directory,"analysis.json"),analysis)
        val folder=File(File(context.cacheDir,"exports"),experiment.directory.name).apply { mkdirs() }
        val target=File(folder,ExperimentExportNames.fileName("speed",
            experiment.metadata.optLong("start_unix_ms"),experiment.directory.name,experiment.directory.lastModified()))
        ImuArchive.pack(experiment.directory,target)
        return target
    }
}
