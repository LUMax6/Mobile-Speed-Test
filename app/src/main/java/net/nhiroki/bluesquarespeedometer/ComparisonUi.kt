package net.nhiroki.bluesquarespeedometer

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.widget.*
import androidx.core.content.ContextCompat
import androidx.core.widget.TextViewCompat
import android.util.TypedValue

object ComparisonUi {
    fun dp(context: Context,value: Int)=ExperimentUi.dp(context,value)
    fun color(context: Context,id: Int)=ContextCompat.getColor(context,id)
    fun text(context: Context,value: String,size: Float=14f,bold: Boolean=false,colorId: Int=R.color.app_text)=TextView(context).apply {
        text=value; textSize=size; setTextColor(color(context,colorId))
        if(bold) setTypeface(typeface,Typeface.BOLD)
        setLineSpacing(dp(context,3).toFloat(),1f)
        setPadding(0,dp(context,3),0,dp(context,3))
    }
    fun column(context: Context)=LinearLayout(context).apply { orientation=LinearLayout.VERTICAL }
    fun card(parent: LinearLayout): LinearLayout {
        val context=parent.context
        return column(context).apply {
            background=GradientDrawable().apply { setColor(color(context,R.color.app_surface)); cornerRadius=dp(context,18).toFloat() }
            setPadding(dp(context,16),dp(context,14),dp(context,16),dp(context,14))
            parent.addView(this,LinearLayout.LayoutParams(-1,-2).apply { bottomMargin=dp(context,12) })
        }
    }
    fun button(parent: LinearLayout,value: String,primary: Boolean=false,action: ()->Unit): Button {
        val context=parent.context
        return Button(context).apply {
            text=value; textSize=15f; isAllCaps=false
            minHeight=dp(context,48); elevation=0f; stateListAnimator=null; backgroundTintList=null
            val backgroundColor=if(primary) R.color.comparison_primary else R.color.comparison_control
            background=RippleDrawable(ColorStateList.valueOf(color(context,R.color.chart_grid)),
                GradientDrawable().apply { setColor(color(context,backgroundColor)); cornerRadius=dp(context,14).toFloat() },null)
            setTextColor(color(context,if(primary) R.color.comparison_on_primary else R.color.app_text))
            setOnClickListener { action() }
            parent.addView(this,LinearLayout.LayoutParams(-1,-2).apply { topMargin=dp(context,6) })
        }
    }
    fun field(parent: LinearLayout,label: String,value: String="",numeric: Boolean=false): EditText {
        parent.addView(text(parent.context,label,14f,true))
        return EditText(parent.context).apply {
            setText(value); textSize=16f
            if(numeric) inputType=android.text.InputType.TYPE_CLASS_NUMBER
            parent.addView(this,LinearLayout.LayoutParams(-1,-2))
        }
    }
    fun legend(parent: LinearLayout) {
        val row=LinearLayout(parent.context)
        row.addView(text(parent.context,"━ GPS",14f,true,R.color.gps_blue),LinearLayout.LayoutParams(0,-2,1f))
        row.addView(text(parent.context,"━ Garmin",14f,true,R.color.wheel_orange),LinearLayout.LayoutParams(0,-2,1f))
        parent.addView(row)
    }
    data class SpeedViews(val number: TextView,val age: TextView)
    fun speedPair(parent: LinearLayout): Pair<SpeedViews,SpeedViews> {
        val row=LinearLayout(parent.context)
        parent.addView(row)
        fun speed(label: String,color: Int): SpeedViews {
            val cell=column(parent.context).apply { setPadding(dp(context,4),0,dp(context,4),0) }
            row.addView(cell,LinearLayout.LayoutParams(0,-2,1f))
            cell.addView(text(parent.context,label,16f,true,color))
            val number=text(parent.context,"—",36f,true,color).apply {
                maxLines=1
                TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(this,18,40,2,TypedValue.COMPLEX_UNIT_SP)
                minHeight=dp(context,56)
            }
            cell.addView(number,LinearLayout.LayoutParams(-1,dp(parent.context,64)))
            cell.addView(text(parent.context,"km/h",14f,false,color))
            val age=text(parent.context,"等待数据",12f,false,R.color.comparison_muted)
            cell.addView(age)
            return SpeedViews(number,age)
        }
        val gps=speed("GPS",R.color.gps_blue)
        val wheel=speed("Garmin 轮速",R.color.wheel_orange)
        return gps to wheel
    }
    fun duration(ns: Long): String {
        val seconds=(ns/1_000_000_000).coerceAtLeast(0)
        return "%02d:%02d:%02d".format(seconds/3600,seconds/60%60,seconds%60)
    }
}
