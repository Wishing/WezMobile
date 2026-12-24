package com.wishing.wezmobile

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.material.button.MaterialButton

/**
 * Lightweight Tactical Obsidian overlay demonstrating 1-finger smart scroll
 * and 2-finger forced scrollback gestures using smooth native Canvas motion.
 */
internal class GestureHintOverlay(
    context: Context,
    private val onDismiss: () -> Unit,
) : FrameLayout(context) {
    private var dismissed = false

    init {
        setBackgroundColor(0xB8000000.toInt())
        isClickable = true
        isFocusable = true
        setOnClickListener { dismissWithFade() }

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = TerminalTheme.borderedBoxBackground(
                context = context,
                fillColor = TerminalTheme.MODAL,
                strokeColor = TerminalTheme.CYAN,
                radiusDp = 14f,
            )
            setPadding(dp(18), dp(18), dp(18), dp(16))
            isClickable = true
        }

        card.addView(
            TextView(context).apply {
                setText(R.string.gesture_guide_title)
                isAllCaps = true
                textSize = 11f
                letterSpacing = 0.12f
                typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                setTextColor(TerminalTheme.CYAN)
                gravity = Gravity.CENTER
                setPadding(0, 0, 0, dp(14))
            },
        )

        val tilesRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(
                buildTile(
                    fingerCount = 1,
                    titleRes = R.string.gesture_guide_one_finger_title,
                    descRes = R.string.gesture_guide_one_finger_desc,
                ),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(6)
                },
            )
            addView(
                buildTile(
                    fingerCount = 2,
                    titleRes = R.string.gesture_guide_two_finger_title,
                    descRes = R.string.gesture_guide_two_finger_desc,
                ),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(6)
                },
            )
        }
        card.addView(
            tilesRow,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )

        val imeBanner = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = TerminalTheme.borderedBoxBackground(
                context = context,
                fillColor = TerminalTheme.CANVAS,
                strokeColor = TerminalTheme.BORDER,
                radiusDp = 10f,
            )
            setPadding(dp(12), dp(10), dp(12), dp(10))
            addView(
                TextView(context).apply {
                    text = "↕"
                    textSize = 14f
                    typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                    setTextColor(TerminalTheme.CYAN)
                    gravity = Gravity.CENTER
                    background = TerminalTheme.borderedBoxBackground(
                        context = context,
                        fillColor = TerminalTheme.CYAN_TINT,
                        strokeColor = TerminalTheme.CYAN_DIM,
                        radiusDp = 6f,
                    )
                },
                LinearLayout.LayoutParams(dp(28), dp(28)).apply {
                    marginEnd = dp(10)
                },
            )
            addView(
                LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(
                        TextView(context).apply {
                            setText(R.string.gesture_guide_ime_title)
                            textSize = 12f
                            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                            setTextColor(TerminalTheme.INK_PRIMARY)
                        },
                    )
                    addView(
                        TextView(context).apply {
                            setText(R.string.gesture_guide_ime_desc)
                            textSize = 11f
                            setTextColor(TerminalTheme.INK_MUTED)
                        },
                    )
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
        }
        card.addView(
            imeBanner,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(10)
            },
        )

        val dismissButton = MaterialButton(context).apply {
            setText(R.string.gesture_guide_dismiss)
            textSize = 13f
            TerminalTheme.styleTacticalButton(
                this,
                fillColor = TerminalTheme.CYAN,
                strokeColor = TerminalTheme.CYAN,
                pressedColor = TerminalTheme.CYAN_DIM,
                textColor = TerminalTheme.INK_ON_ACCENT,
                radiusDp = 8f,
            )
            setOnClickListener { dismissWithFade() }
        }
        card.addView(
            dismissButton,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(40),
            ).apply {
                topMargin = dp(16)
            },
        )

        val maxCardWidth = (context.resources.displayMetrics.widthPixels - dp(40))
            .coerceAtMost(dp(336))
            .coerceAtLeast(dp(240))
        addView(
            card,
            LayoutParams(
                maxCardWidth,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            ),
        )
    }

    private fun buildTile(
        fingerCount: Int,
        titleRes: Int,
        descRes: Int,
    ): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        background = TerminalTheme.borderedBoxBackground(
            context = context,
            fillColor = TerminalTheme.CANVAS,
            strokeColor = TerminalTheme.BORDER,
            radiusDp = 10f,
        )
        setPadding(dp(10), dp(12), dp(10), dp(12))
        addView(
            ScrollGestureAnimationView(context, fingerCount),
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(88),
            ),
        )
        addView(
            TextView(context).apply {
                setText(titleRes)
                textSize = 12f
                typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                setTextColor(TerminalTheme.INK_PRIMARY)
                gravity = Gravity.CENTER
                setPadding(0, dp(8), 0, dp(4))
            },
        )
        addView(
            TextView(context).apply {
                setText(descRes)
                textSize = 11f
                setTextColor(TerminalTheme.INK_MUTED)
                gravity = Gravity.CENTER
                setLineSpacing(0f, 1.2f)
            },
        )
    }

    private fun dismissWithFade() {
        if (dismissed) return
        dismissed = true
        animate()
            .alpha(0f)
            .setDuration(160L)
            .withEndAction { onDismiss() }
            .start()
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    private class ScrollGestureAnimationView(
        context: Context,
        private val fingerCount: Int,
    ) : View(context) {
        private val density = resources.displayMetrics.density
        private var progress = 0f
        private var animator: ValueAnimator? = null

        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = TerminalTheme.BORDER
            strokeWidth = 1.5f * density
            strokeCap = Paint.Cap.ROUND
            style = Paint.Style.STROKE
        }
        private val chevronPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = TerminalTheme.INK_MUTED
            strokeWidth = 1.5f * density
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            style = Paint.Style.STROKE
        }
        private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x3839C5CF
            style = Paint.Style.FILL
        }
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = TerminalTheme.CYAN
            strokeWidth = 1.5f * density
            style = Paint.Style.STROKE
        }
        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = TerminalTheme.CYAN
            style = Paint.Style.FILL
        }
        private val chevronPath = Path()

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            animator?.cancel()
            animator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 1600L
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.REVERSE
                interpolator = AccelerateDecelerateInterpolator()
                addUpdateListener { anim ->
                    progress = anim.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }

        override fun onDetachedFromWindow() {
            animator?.cancel()
            animator = null
            super.onDetachedFromWindow()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return

            val topY = h * 0.22f
            val bottomY = h * 0.78f
            val currentY = bottomY - (bottomY - topY) * progress
            val centersX = if (fingerCount == 2) {
                floatArrayOf(w * 0.36f, w * 0.64f)
            } else {
                floatArrayOf(w * 0.5f)
            }

            val chevronSize = 4f * density
            for (cx in centersX) {
                canvas.drawLine(cx, topY, cx, bottomY, trackPaint)

                // Top chevron
                chevronPath.reset()
                chevronPath.moveTo(cx - chevronSize, topY + chevronSize)
                chevronPath.lineTo(cx, topY)
                chevronPath.lineTo(cx + chevronSize, topY + chevronSize)
                canvas.drawPath(chevronPath, chevronPaint)

                // Bottom chevron
                chevronPath.reset()
                chevronPath.moveTo(cx - chevronSize, bottomY - chevronSize)
                chevronPath.lineTo(cx, bottomY)
                chevronPath.lineTo(cx + chevronSize, bottomY - chevronSize)
                canvas.drawPath(chevronPath, chevronPaint)

                // Animated touch point
                canvas.drawCircle(cx, currentY, 11f * density, haloPaint)
                canvas.drawCircle(cx, currentY, 8.5f * density, ringPaint)
                canvas.drawCircle(cx, currentY, 3.5f * density, dotPaint)
            }
        }
    }
}
