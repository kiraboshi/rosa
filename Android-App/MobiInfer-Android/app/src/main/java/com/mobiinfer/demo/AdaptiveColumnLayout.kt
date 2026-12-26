package com.mobiinfer.demo

import android.app.Activity
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.util.AttributeSet
import android.widget.LinearLayout
import kotlin.math.roundToInt

/** Keep the manifest's portrait policy on phones, including during split-screen resize. */
internal fun Activity.updateWindowOrientation(config: Configuration) {
    val canRotate = config.smallestScreenWidthDp >= 600 ||
        packageManager.hasSystemFeature("android.hardware.sensor.hinge_angle")
    val desired = if (canRotate) {
        ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    } else {
        ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
    }
    if (requestedOrientation != desired) requestedOrientation = desired
}

/**
 * Center a column inside the space left by the parent's system-bar and IME insets.
 * Measure again on every resize, including when a folded window becomes narrow.
 * Child padding, the conversation drawer and the full-window loading overlay stay intact.
 *
 * A column makes room for the stage only where [roomForStage] is set, as the
 * chat's does: it then keeps its end clear for the stage, the pane beside the
 * chat, and is allowed to be wider itself. How wide the stage is, is
 * [stageWidthDp]'s to say; the screen is told through [onStage] and sizes the
 * stage, a sibling of the column, to match.
 */
class AdaptiveColumnLayout(context: Context, attrs: AttributeSet?) : LinearLayout(context, attrs) {
    var maxWidthDp = 0
        set(value) {
            field = value
            requestLayout()
        }

    /** The column's cap while the stage is beside it; the screen is wide enough then for more. */
    var wideMaxWidthDp = WIDE_MAX_WIDTH_DP

    /**
     * Whether this column makes room for the stage. Only the chat's does: a
     * settings screen stays a centred column, whatever the screen is.
     */
    var roomForStage = false
        set(value) {
            field = value
            requestLayout()
        }

    /**
     * Told the stage's width in pixels whenever it changes, after the layout
     * pass that found it: 0 when the chat has the screen to itself.
     */
    var onStage: ((widthPx: Int) -> Unit)? = null

    /** What [onStage] is to be told, so that it is not told the same twice. */
    private var toldStage = -1

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        requestLayout()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val density = resources.displayMetrics.density
        val stage = if (roomForStage) {
            (stageWidthDp((width / density).roundToInt(), resources.configuration.smallestScreenWidthDp) * density).roundToInt()
        } else {
            0
        }
        if (stage != toldStage) {
            toldStage = stage
            // Not from inside the measure: sizing a view here would ask for another pass right away.
            post { if (toldStage == stage) onStage?.invoke(stage) }
        }
        val maxWidth = ((if (stage > 0) wideMaxWidthDp else maxWidthDp) * density).roundToInt()
        val gutter = if (maxWidth > 0 && MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.EXACTLY) {
            // The stage stands at the end of the row: the chat is centred in what is left of it.
            ((width - stage - maxWidth) / 2).coerceAtLeast(0)
        } else 0
        if (paddingStart != gutter || paddingEnd != gutter + stage) {
            setPaddingRelative(gutter, paddingTop, gutter + stage, paddingBottom)
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    companion object {
        /** The column's cap while the stage is beside it. */
        const val WIDE_MAX_WIDTH_DP = 720

        /** From this smallest side up, a screen is an unfolded one or a tablet's, with room for the stage. */
        const val STAGE_FROM_SMALLEST_DP = 600

        const val STAGE_MIN_DP = 240

        const val STAGE_MOST_DP = 340

        /**
         * The stage's width in dp for a window [windowWidthDp] wide whose
         * smallest side is [smallestWidthDp]; 0 when the chat has the screen to
         * itself, as on a phone's cover. A third of the window, so that the
         * chat keeps about twice the stage's width, never under [STAGE_MIN_DP]
         * nor over [STAGE_MOST_DP].
         */
        fun stageWidthDp(windowWidthDp: Int, smallestWidthDp: Int): Int {
            // A window that narrow has no room for both, whatever the screen is: split screen on a wide phone.
            if (smallestWidthDp < STAGE_FROM_SMALLEST_DP || windowWidthDp < STAGE_FROM_SMALLEST_DP) return 0
            return (windowWidthDp / 3).coerceIn(STAGE_MIN_DP, STAGE_MOST_DP)
        }
    }
}
