package com.rysal.happytv.ui.feedback

import android.app.Activity
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.compose.ui.graphics.toArgb
import androidx.core.content.res.ResourcesCompat
import com.rysal.happytv.R
import com.rysal.happytv.ui.theme.HappyTvDarkColors

/**
 * #267: a short line over any screen, styled like the player's "Retrying…" message (a pill on the
 * Raised surface, caption semibold text, the same place: 876 px down a 1080 px canvas, centered).
 * A native view rather than Compose so one helper serves every activity, whatever it draws.
 *
 * It takes no focus and no key events. A second line replaces the first.
 */
internal object TransientLine {

    const val SHOW_MILLIS = 3_000L

    /** "Saving report…" stays until the result replaces it; this only bounds a save that never answers. */
    const val SAVING_MILLIS = 15_000L
    private const val CANVAS_HEIGHT = 1080f
    private const val TOP_PX = 876f
    private const val TEXT_PX = 28f
    private const val RADIUS_PX = 22f
    private const val PAD_X_PX = 28f
    private const val PAD_Y_PX = 12f

    /** Shows [text] for [SHOW_MILLIS]. Main thread. Never throws. */
    fun show(activity: Activity, text: String, millis: Long = SHOW_MILLIS) {
        try {
            val content = activity.findViewById<ViewGroup>(android.R.id.content) as? FrameLayout ?: return
            content.findViewWithTag<View>(TAG)?.let { content.removeView(it) }

            val unit = (content.height.takeIf { it > 0 } ?: activity.resources.displayMetrics.heightPixels) / CANVAS_HEIGHT
            val view = TextView(activity).apply {
                tag = TAG
                this.text = text
                setTextColor(HappyTvDarkColors.TextPrimary.toArgb())
                setTextSize(TypedValue.COMPLEX_UNIT_PX, TEXT_PX * unit)
                typeface = manrope(activity)
                includeFontPadding = false
                background = GradientDrawable().apply {
                    setColor(HappyTvDarkColors.Raised.toArgb())
                    cornerRadius = RADIUS_PX * unit
                }
                setPadding((PAD_X_PX * unit).toInt(), (PAD_Y_PX * unit).toInt(), (PAD_X_PX * unit).toInt(), (PAD_Y_PX * unit).toInt())
                isFocusable = false
                isClickable = false
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                elevation = 100f
            }
            val params = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL,
            ).apply { topMargin = (TOP_PX * unit).toInt() }
            content.addView(view, params)
            view.postDelayed({ (view.parent as? ViewGroup)?.removeView(view) }, millis)
        } catch (e: Throwable) {
            // A missing confirmation must never break the screen.
        }
    }

    private const val TAG = "htv-transient-line"

    private fun manrope(activity: Activity): Typeface {
        val font = try {
            ResourcesCompat.getFont(activity, R.font.manrope)
        } catch (e: Throwable) {
            null
        }
        return Typeface.create(font ?: Typeface.DEFAULT, Typeface.BOLD)
    }
}
