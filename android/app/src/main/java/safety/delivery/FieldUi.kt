package safety.delivery

import android.app.Activity
import android.os.Build
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.Color
import android.content.res.ColorStateList
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.ScrollView
import kotlin.math.roundToInt

internal object FieldUi {
    val ink = Color.rgb(24, 54, 47)
    val action = Color.rgb(22, 87, 72)
    val canvas = Color.rgb(243, 247, 245)
    fun panel(view: LinearLayout) = with(view) {
        val space = (16 * resources.displayMetrics.density).roundToInt()
        setPadding(space, space, space, space)
        setBackgroundColor(canvas)
    }
    fun text(view: TextView, size: Float = 16f) = with(view) {
        textSize = size
        setTextColor(ink)
    }
    fun present(activity: Activity, root: View) {
        root.setBackgroundColor(canvas)
        activity.setContentView(root)
        if (Build.VERSION.SDK_INT >= 30) {
            val flags = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            root.post { root.windowInsetsController?.setSystemBarsAppearance(flags, flags) }
            root.setOnApplyWindowInsetsListener { view, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                insets
            }
        } else {
            root.fitsSystemWindows = true
            activity.window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        }
        root.requestApplyInsets()
    }

    fun scroll(activity: Activity, content: LinearLayout) {
        present(activity, ScrollView(activity).apply {
            isFillViewport = true
            addView(content)
        })
    }

    fun button(view: Button, primary: Boolean = false) = with(view) {
        val density = resources.displayMetrics.density
        minimumHeight = (52 * density).roundToInt()
        textSize = 16f
        isAllCaps = false
        setPadding((12*density).roundToInt(), (8*density).roundToInt(), (12*density).roundToInt(), (8*density).roundToInt())
        val states = arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf())
        setTextColor(ColorStateList(states, intArrayOf(ink, if (primary) Color.WHITE else action)))
        val face = GradientDrawable().apply {
            cornerRadius = 12*density
            setColor(ColorStateList(states, intArrayOf(Color.rgb(225,232,228), if (primary) action else Color.WHITE)))
            setStroke(density.roundToInt(), Color.rgb(98,127,115))
        }
        backgroundTintList = null
        background = RippleDrawable(ColorStateList.valueOf(0x30165748), face, null)
        stateListAnimator = null
        layoutParams = LinearLayout.LayoutParams(-1,-2).apply { topMargin = (6*density).roundToInt() }
    }
}
