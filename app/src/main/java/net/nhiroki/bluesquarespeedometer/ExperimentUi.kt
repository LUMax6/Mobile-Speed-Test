package net.nhiroki.bluesquarespeedometer

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

/** Shared spacing and hierarchy for the collection screens. Dimensions use dp. */
object ExperimentUi {
    val ink=Color.rgb(30,32,35)
    val muted=Color.rgb(112,117,123)
    val background=Color.rgb(244,245,247)
    fun dp(context: Context,value: Int)=(value*context.resources.displayMetrics.density).toInt()
    fun column(context: Context)=LinearLayout(context).apply { orientation=LinearLayout.VERTICAL }
    fun text(context: Context,label: String,size: Float=15f,bold: Boolean=false)=TextView(context).apply {
        text=label; textSize=size; setTextColor(ComparisonUi.color(context,if(bold) R.color.app_text else R.color.comparison_muted))
        if(bold) setTypeface(typeface,Typeface.BOLD)
        setLineSpacing(dp(context,4).toFloat(),1f)
        setPadding(0,dp(context,4),0,dp(context,4))
    }
    fun rounded(color: Int,radius: Float)=GradientDrawable().apply {
        setColor(color); cornerRadius=radius
    }
    fun card(parent: LinearLayout): LinearLayout {
        val context=parent.context
        return column(context).apply {
            setPadding(dp(context,20),dp(context,16),dp(context,20),dp(context,16))
            background=rounded(ComparisonUi.color(context,R.color.app_surface),dp(context,20).toFloat())
            parent.addView(this,LinearLayout.LayoutParams(-1,-2).apply { bottomMargin=dp(context,14) })
        }
    }
    fun button(parent: LinearLayout,label: String,primary: Boolean=false,action: ()->Unit): Button {
        val context=parent.context
        return Button(context).apply {
            text=label; textSize=16f; isAllCaps=false; minHeight=dp(context,52)
            setTextColor(ComparisonUi.color(context,if(primary) R.color.comparison_on_primary else R.color.app_text))
            backgroundTintList=null
            background=android.graphics.drawable.RippleDrawable(ColorStateList.valueOf(Color.LTGRAY),
                rounded(ComparisonUi.color(context,if(primary) R.color.comparison_primary else R.color.comparison_control),dp(context,24).toFloat()),null)
            elevation=0f
            stateListAnimator=null
            setOnClickListener { action() }
            parent.addView(this,LinearLayout.LayoutParams(-1,-2).apply { topMargin=dp(context,4) })
        }
    }
    fun expandable(parent: LinearLayout,title: String): LinearLayout {
        val frame=card(parent)
        val body=column(parent.context).apply { visibility=View.GONE }
        val toggle=button(frame,"$title  ＋") {
            body.visibility=if(body.visibility==View.VISIBLE) View.GONE else View.VISIBLE
        }
        toggle.setOnClickListener {
            val opening=body.visibility!=View.VISIBLE
            body.visibility=if(opening) View.VISIBLE else View.GONE
            toggle.text=title+if(opening) "  −" else "  ＋"
        }
        frame.addView(body)
        return body
    }
    data class Screen(val root: LinearLayout,val content: LinearLayout,val actions: LinearLayout)
    fun screen(activity: AppCompatActivity,title: String,subtitle: String): Screen {
        val root=column(activity).apply { setBackgroundColor(ComparisonUi.color(activity,R.color.app_background)) }
        val header=column(activity).apply { setPadding(dp(activity,20),dp(activity,8),dp(activity,20),dp(activity,8)) }
        val back=text(activity,"‹  采集",16f,true).apply {
            minHeight=dp(activity,48); gravity=android.view.Gravity.CENTER_VERTICAL
            setOnClickListener { activity.finish() }
        }
        header.addView(back)
        header.addView(text(activity,title,28f,true))
        header.addView(text(activity,subtitle,13f))
        root.addView(header)
        val content=column(activity).apply { setPadding(dp(activity,16),dp(activity,8),dp(activity,16),dp(activity,16)) }
        root.addView(ScrollView(activity).apply { isFillViewport=true; addView(content) },LinearLayout.LayoutParams(-1,0,1f))
        val actions=column(activity).apply {
            setPadding(dp(activity,16),dp(activity,8),dp(activity,16),dp(activity,8))
            setBackgroundColor(ComparisonUi.color(activity,R.color.app_surface))
        }
        root.addView(actions)
        activity.setContentView(root)
        androidx.core.view.WindowInsetsControllerCompat(activity.window,root).apply {
            val dark=(activity.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK)==android.content.res.Configuration.UI_MODE_NIGHT_YES
            isAppearanceLightStatusBars=!dark
            isAppearanceLightNavigationBars=!dark
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { v,insets ->
            val bars=insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left,bars.top,bars.right,bars.bottom)
            insets
        }
        return Screen(root,content,actions)
    }
}
