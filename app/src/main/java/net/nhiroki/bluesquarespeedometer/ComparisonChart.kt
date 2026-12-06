package net.nhiroki.bluesquarespeedometer

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import androidx.core.content.ContextCompat
import kotlin.math.*

/** Receive-time plot only. Rendering is independent of acquisition frequency. */
class ComparisonChart(context: Context): View(context) {
    private val paint=Paint(Paint.ANTI_ALIAS_FLAG)
    private var gps=emptyList<ComparisonPoint>()
    private var wheel=emptyList<ComparisonPoint>()
    private var origin=0L
    private var minTime=0.0
    private var maxTime=60.0
    var rangeStart=0.0
        private set
    var rangeEnd=60.0
        private set
    var interactive=false
    var inspectGps: List<ComparisonPoint>?=null
    var inspectWheel: List<ComparisonPoint>?=null
    var onInspect: ((String)->Unit)?=null
    private var touched: Double?=null
    private var downX=0f
    private var downY=0f
    private var lastX=0f
    private var dragging=false
    private val scaler=ScaleGestureDetector(context,object: ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            if(interactive) zoom(1.0/detector.scaleFactor)
            return true
        }
    })
    init {
        minimumHeight=ExperimentUi.dp(context,240)
        isFocusable=true
        contentDescription="GPS蓝线与Garmin橙线，按手机接收时间展示；点击查看附近样本，详情中可拖动和双指缩放"
    }
    fun data(gps: List<ComparisonPoint>,wheel: List<ComparisonPoint>,originNs: Long,start: Double,end: Double,resetRange: Boolean) {
        this.gps=gps; this.wheel=wheel; origin=originNs
        minTime=start; maxTime=max(start+1,end)
        if(resetRange) { rangeStart=start; rangeEnd=maxTime; touched=null }
        invalidate()
    }
    fun range(start: Double,end: Double) {
        rangeStart=start.coerceIn(minTime,maxTime-0.1)
        rangeEnd=end.coerceIn(rangeStart+0.1,maxTime)
        touched=null
        invalidate()
    }
    fun zoom(factor: Double) {
        val center=(rangeStart+rangeEnd)/2
        val span=((rangeEnd-rangeStart)*factor).coerceIn(min(1.0,maxTime-minTime),maxTime-minTime)
        rangeStart=(center-span/2).coerceIn(minTime,maxTime-span)
        rangeEnd=rangeStart+span
        invalidate()
    }
    private fun seconds(point: ComparisonPoint)=(point.receivedNs-origin)*1e-9
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val density=resources.displayMetrics.density
        val left=40*density
        val right=width-12*density
        val top=25*density
        val bottom=height-34*density
        if(right<=left || bottom<=top) return
        val visible=(gps+wheel).filter { it.valid && seconds(it) in rangeStart..rangeEnd }
        val maximum=max(10.0,ceil((visible.maxOfOrNull { it.kmh ?: 0.0 } ?: 0.0)/10)*10)
        fun x(t: Double)=(left+(t-rangeStart)/(rangeEnd-rangeStart)*(right-left)).toFloat()
        fun y(v: Double)=(bottom-v/maximum*(bottom-top)).toFloat()
        paint.textSize=11*resources.displayMetrics.scaledDensity
        paint.strokeWidth=density
        val muted=ContextCompat.getColor(context,R.color.comparison_muted)
        val grid=ContextCompat.getColor(context,R.color.chart_grid)
        for(i in 0..4) {
            paint.color=grid
            canvas.drawLine(left,y(maximum*i/4),right,y(maximum*i/4),paint)
            paint.color=muted
            canvas.drawText("%.0f".format(maximum*i/4),0f,y(maximum*i/4)+4*density,paint)
            val time=rangeStart+(rangeEnd-rangeStart)*i/4
            val label="%.0f".format(time)
            canvas.drawText(label,(x(time)-paint.measureText(label)/2).coerceIn(0f,width-paint.measureText(label)),bottom+18*density,paint)
        }
        canvas.drawText("km/h",0f,top-8*density,paint)
        canvas.drawText("s",right-4*density,height-2*density,paint)
        canvas.save()
        canvas.clipRect(left,top,right,bottom)
        fun line(points: List<ComparisonPoint>,color: Int) {
            paint.color=color; paint.strokeWidth=2.5f*density
            var previous: ComparisonPoint?=null
            for(point in points) {
                if(!point.valid || point.kmh==null) { previous=null; continue }
                val old=previous
                if(old!=null && (point.receivedNs-old.receivedNs in 1..ComparisonData.STALE_NS ||
                        (point.reason.startsWith("plot_contiguous_") && point.reason==old.reason)) &&
                    (point.segment==null || point.segment==old.segment)) {
                    canvas.drawLine(x(seconds(old)),y(old.kmh!!),x(seconds(point)),y(point.kmh),paint)
                }
                if(seconds(point) in rangeStart..rangeEnd)
                    canvas.drawCircle(x(seconds(point)),y(point.kmh),2*density,paint)
                previous=point
            }
        }
        line(gps,ContextCompat.getColor(context,R.color.gps_blue))
        line(wheel,ContextCompat.getColor(context,R.color.wheel_orange))
        touched?.let {
            paint.color=muted; paint.strokeWidth=density
            canvas.drawLine(x(it),top,x(it),bottom,paint)
        }
        canvas.restore()
        if(gps.isEmpty() && wheel.isEmpty()) {
            paint.color=muted
            canvas.drawText("等待真实速度数据",left+12*density,(top+bottom)/2,paint)
        }
    }
    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaler.onTouchEvent(event)
        val left=ExperimentUi.dp(context,40).toFloat()
        val plotWidth=(width-left-ExperimentUi.dp(context,12)).coerceAtLeast(1f)
        when(event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX=event.x; downY=event.y; lastX=event.x; dragging=false
                parent.requestDisallowInterceptTouchEvent(true)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if(!scaler.isInProgress && abs(event.y-downY)>abs(event.x-downX)*1.2 && abs(event.y-downY)>ExperimentUi.dp(context,8)) {
                    parent.requestDisallowInterceptTouchEvent(false)
                    dragging=true
                    return true
                }
                if(interactive && !scaler.isInProgress) {
                    val shift=(lastX-event.x)/plotWidth*(rangeEnd-rangeStart)
                    val span=rangeEnd-rangeStart
                    rangeStart=(rangeStart+shift).coerceIn(minTime,maxTime-span)
                    rangeEnd=rangeStart+span
                    dragging=dragging || abs(event.x-downX)>ExperimentUi.dp(context,6)
                    lastX=event.x; invalidate()
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                parent.requestDisallowInterceptTouchEvent(false)
                if(!dragging) {
                    val time=rangeStart+((event.x-left)/plotWidth).coerceIn(0f,1f)*(rangeEnd-rangeStart)
                    touched=time
                    val ns=origin+(time*1e9).toLong()
                    val g=ComparisonData.nearest(inspectGps ?: gps,ns)
                    val w=ComparisonData.nearest(inspectWheel ?: wheel,ns)
                    fun value(p: ComparisonPoint?)=p?.kmh?.let { "%.2f".format(it) } ?: "—"
                    onInspect?.invoke("%.2f s · GPS %s / Garmin %s km/h（接收时间±1s最近值，无插值）".format(time,value(g),value(w)))
                    performClick(); invalidate()
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> parent.requestDisallowInterceptTouchEvent(false)
        }
        return true
    }
    override fun performClick(): Boolean { super.performClick(); return true }
}
