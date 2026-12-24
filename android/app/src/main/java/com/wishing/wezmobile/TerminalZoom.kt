package com.wishing.wezmobile

import android.content.Context

/**
 * Terminal zoom state shared by the native renderer, the settings slider and
 * the grid preview. The percentage scales the terminal cell size; larger cells
 * mean fewer rows and columns (zoom in), smaller cells mean more (zoom out).
 */
internal object TerminalZoom {
    const val MIN_PERCENT = SharedAppConfig.ZOOM_MIN_PERCENT
    const val MAX_PERCENT = SharedAppConfig.ZOOM_MAX_PERCENT
    const val STEP_PERCENT = SharedAppConfig.ZOOM_STEP_PERCENT
    const val DEFAULT_PERCENT = SharedAppConfig.ZOOM_DEFAULT_PERCENT

    private const val PREFERENCES_NAME = "display"
    private const val KEY_PERCENT = "terminal_zoom_percent"

    fun clamp(percent: Int): Int = percent.coerceIn(MIN_PERCENT, MAX_PERCENT)

    fun scalePercent(startPercent: Int, cumulativeScaleFactor: Float): Int {
        if (!cumulativeScaleFactor.isFinite() || cumulativeScaleFactor <= 0f) {
            return clamp(startPercent)
        }
        val raw = startPercent * cumulativeScaleFactor
        val snapped = (kotlin.math.round(raw / STEP_PERCENT) * STEP_PERCENT).toInt()
        return clamp(snapped)
    }

    fun load(context: Context): Int =
        clamp(
            context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
                .getInt(KEY_PERCENT, DEFAULT_PERCENT),
        )

    fun save(context: Context, percent: Int) {
        context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_PERCENT, clamp(percent))
            .apply()
    }

    /**
     * Mirrors the native `cell_size()` math: 11 x 21 pixels at 160 dpi, scaled
     * by screen density and the zoom percentage.
     */
    fun cellSizePx(densityDpi: Int, percent: Int): FloatArray {
        val densityScale = densityDpi.coerceAtLeast(SharedAppConfig.ZOOM_MIN_DENSITY_DPI) / SharedAppConfig.ZOOM_BASE_DENSITY_DPI
        val zoom = clamp(percent) / 100f
        return floatArrayOf(SharedAppConfig.ZOOM_BASE_CELL_WIDTH * densityScale * zoom, SharedAppConfig.ZOOM_BASE_CELL_HEIGHT * densityScale * zoom)
    }

    /** Whole cell grid that fits inside the given pixel area. */
    fun gridDimensions(
        widthPx: Float,
        heightPx: Float,
        cellWidth: Float,
        cellHeight: Float,
    ): IntArray =
        intArrayOf(
            (widthPx / cellWidth).toInt().coerceAtLeast(1),
            (heightPx / cellHeight).toInt().coerceAtLeast(1),
        )
}
