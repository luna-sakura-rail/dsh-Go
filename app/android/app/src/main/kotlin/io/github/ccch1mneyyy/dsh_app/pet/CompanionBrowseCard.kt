package io.github.ccch1mneyyy.dsh_app.pet

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

/** Effective screen-reading mode displayed on the floating companion card. */
enum class CompanionBrowseMode {
    VISION,
    OCR,
    UNAVAILABLE,
}

/**
 * Snapshot of screen-watching and playful controls shown on the floating companion card.
 * Pure data so unit tests can verify mode transitions and messaging without Android Views.
 */
data class CompanionBrowseState(
    val watching: Boolean = false,
    val visionEnabled: Boolean = false,
    val visionConfigured: Boolean = false,
    val imageCaptureSupported: Boolean = false,
    val imageCaptureOs: Boolean = false,
    val accessibility: Boolean = false,
    val projectionActive: Boolean = false,
    val frequency: String = "normal",
    val emotion: String = "happy",
    val roaming: Boolean = false,
    val peeking: Boolean = false,
) {
    val canReadScreen: Boolean get() = accessibility || projectionActive

    companion object {
        fun fromMap(
            raw: Map<*, *>?,
            emotion: String = "happy",
            roaming: Boolean = false,
            peeking: Boolean = false,
        ): CompanionBrowseState {
            if (raw == null) {
                return CompanionBrowseState(emotion = emotion, roaming = roaming, peeking = peeking)
            }
            val now = System.currentTimeMillis()
            val enabled = raw["enabled"] == true
            val mutedUntil = (raw["muted_until_ms"] as? Number)?.toLong() ?: 0L
            val watching = raw["watching"] as? Boolean ?: (enabled && mutedUntil <= now)
            return CompanionBrowseState(
                watching = watching,
                visionEnabled = raw["vision_enabled"] == true,
                visionConfigured = raw["vision_configured"] as? Boolean
                    ?: (raw["vision_selection"] != null && raw["vision_host"] != null),
                imageCaptureSupported = raw["image_capture_supported"] == true,
                imageCaptureOs = raw["image_capture_os"] == true,
                accessibility = raw["accessibility"] == true,
                projectionActive = raw["projection_active"] == true,
                frequency = (raw["frequency"] as? String)?.takeIf {
                    it in setOf("quiet", "normal", "chatty", "live")
                } ?: "normal",
                emotion = emotion.ifBlank { "happy" },
                roaming = roaming,
                peeking = peeking,
            )
        }
    }
}

/** Pure policy rules for the floating companion card's dual Vision / OCR controls. */
object CompanionBrowsePolicy {
    const val BLOCK_UNSUPPORTED_OS = "unsupported_os"
    const val BLOCK_NEEDS_ACCESSIBILITY = "needs_accessibility"
    const val BLOCK_NEEDS_MODEL = "needs_model"

    /**
     * What mode the card actually uses right now:
     * - [CompanionBrowseMode.VISION] only when vision is switched on, a vision model is chosen,
     *   and Android 14+ accessibility image capture is ready;
     * - [CompanionBrowseMode.OCR] whenever screen reading is available on text/OCR (including
     *   when vision is turned off deliberately for token savings);
     * - [CompanionBrowseMode.UNAVAILABLE] when neither accessibility nor screen recording is active.
     */
    fun effectiveMode(state: CompanionBrowseState): CompanionBrowseMode = when {
        state.visionEnabled && state.visionConfigured && state.imageCaptureSupported -> CompanionBrowseMode.VISION
        state.canReadScreen -> CompanionBrowseMode.OCR
        else -> CompanionBrowseMode.UNAVAILABLE
    }

    /**
     * Why switching to Vision mode cannot succeed right now, or null when Vision can be turned on.
     * Turning Vision OFF (to token-saving OCR mode) is always allowed.
     */
    fun visionEnableBlock(
        imageCaptureOs: Boolean,
        accessibility: Boolean,
        visionConfigured: Boolean,
    ): String? = when {
        !imageCaptureOs -> BLOCK_UNSUPPORTED_OS
        !accessibility -> BLOCK_NEEDS_ACCESSIBILITY
        !visionConfigured -> BLOCK_NEEDS_MODEL
        else -> null
    }

    fun visionEnableBlock(state: CompanionBrowseState): String? =
        visionEnableBlock(state.imageCaptureOs, state.accessibility, state.visionConfigured)

    /** Normalizes emotion codes from Dart / companion replies into known display keys. */
    fun normalizeEmotion(raw: String?): String = when (raw?.trim()?.lowercase()) {
        "happy", "shy", "sad", "angry", "surprised", "confused", "smug", "sleepy", "worried", "calm" ->
            raw.trim().lowercase()
        else -> "happy"
    }

    /** First visible glyph for the compact avatar badge on her chat bubbles. */
    fun initialGlyph(name: String?): String {
        val trimmed = name?.trim().orEmpty()
        if (trimmed.isEmpty()) return "伴"
        val cp = trimmed.codePointAt(0)
        return String(Character.toChars(cp))
    }
}

/**
 * Pure geometry planner for 「跑屏互动」: picks the next gentle perch along the screen edges
 * inside [area] while moving far enough to feel lively without leaving the safe bounds.
 */
object CompanionRoamPlanner {
    private const val MIN_Y = 0.16f
    private const val MAX_Y = 0.78f
    private const val MIN_DELTA = 0.14f

    fun nextDock(current: Dock, flipSide: Boolean, randomUnit: Float): Dock {
        val u = randomUnit.coerceIn(0f, 1f)
        val side = if (flipSide) {
            if (current.side == Side.LEFT) Side.RIGHT else Side.LEFT
        } else {
            current.side
        }
        var nextY = MIN_Y + u * (MAX_Y - MIN_Y)
        if (!flipSide && kotlin.math.abs(nextY - current.yFraction) < MIN_DELTA) {
            nextY = if (current.yFraction > (MIN_Y + MAX_Y) / 2f) {
                (current.yFraction - MIN_DELTA).coerceAtLeast(MIN_Y)
            } else {
                (current.yFraction + MIN_DELTA).coerceAtMost(MAX_Y)
            }
        }
        return Dock(side, nextY.coerceIn(MIN_Y, MAX_Y))
    }

    fun nextDock(current: Dock, random: Random = Random.Default): Dock =
        nextDock(current, flipSide = random.nextFloat() < 0.35f, randomUnit = random.nextFloat())
}

/**
 * Ephemeral translucent soap-bubble particle burst for 「吹泡泡」.
 * Zero bitmaps, zero per-frame allocations, auto-completes and calls [onFinished] so its
 * [OverlayWindowOwner.Role.FX] window is removed immediately when done.
 */
@SuppressLint("ViewConstructor")
internal class BubbleBurstView(
    context: Context,
    private val motion: Boolean,
    private val onFinished: () -> Unit,
) : View(context) {
    private data class Particle(
        val startX: Float,
        val startY: Float,
        val radius: Float,
        val rise: Float,
        val swayAmp: Float,
        val swayFreq: Float,
        val phase: Float,
        val delay: Float,
        val tint: Int,
    )

    private val density = context.resources.displayMetrics.density
    private val particles: List<Particle>
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = (1.25f * density).coerceAtLeast(1f)
    }
    private val glintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }
    private var progress = 0f
    private var animator: ValueAnimator? = null
    private val finishRunnable = Runnable { onFinished() }

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        val palette = intArrayOf(
            0xFF9AD8FF.toInt(),
            0xFFF8B7E8.toInt(),
            0xFFB8E8D8.toInt(),
            0xFFFFD6A5.toInt(),
            0xFFCBB8FF.toInt(),
        )
        val rng = Random(System.nanoTime())
        particles = List(11) { i ->
            Particle(
                startX = 0.28f + rng.nextFloat() * 0.44f,
                startY = 0.72f + rng.nextFloat() * 0.18f,
                radius = (6f + rng.nextFloat() * 9f) * density,
                rise = (0.45f + rng.nextFloat() * 0.36f),
                swayAmp = (8f + rng.nextFloat() * 14f) * density,
                swayFreq = 1.4f + rng.nextFloat() * 1.4f,
                phase = rng.nextFloat() * (2f * PI.toFloat()),
                delay = (i * 0.035f).coerceAtMost(0.32f),
                tint = palette[i % palette.size],
            )
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        animator?.cancel()
        if (!motion) {
            progress = 0.45f
            invalidate()
            postDelayed(finishRunnable, 700L)
            return
        }
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = DURATION_MS
            interpolator = LinearInterpolator()
            addUpdateListener {
                progress = it.animatedValue as Float
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: Animator) { cancelled = true }
                override fun onAnimationEnd(animation: Animator) {
                    if (!cancelled) onFinished()
                }
            })
            start()
        }
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(finishRunnable)
        animator?.cancel()
        animator = null
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        for (p in particles) {
            val local = ((progress - p.delay) / (1f - p.delay)).coerceIn(0f, 1f)
            if (local <= 0f || local >= 1f) continue
            val fadeIn = (local / 0.16f).coerceIn(0f, 1f)
            val fadeOut = ((1f - local) / 0.28f).coerceIn(0f, 1f)
            val alpha = fadeIn * fadeOut
            val scale = 0.65f + 0.45f * kotlin.math.min(1f, local * 2.2f)
            val r = p.radius * scale
            val cx = p.startX * w + sin((local * p.swayFreq * 2f * PI + p.phase).toDouble()).toFloat() * p.swayAmp
            val cy = p.startY * h - local * p.rise * h

            fillPaint.color = p.tint
            fillPaint.alpha = (alpha * 78f).roundToInt().coerceIn(0, 255)
            canvas.drawCircle(cx, cy, r, fillPaint)

            rimPaint.color = p.tint
            rimPaint.alpha = (alpha * 190f).roundToInt().coerceIn(0, 255)
            canvas.drawCircle(cx, cy, r, rimPaint)

            glintPaint.alpha = (alpha * 200f).roundToInt().coerceIn(0, 255)
            canvas.drawCircle(cx - r * 0.32f, cy - r * 0.32f, (r * 0.22f).coerceAtLeast(1.5f), glintPaint)
        }
    }

    companion object {
        const val WIDTH_DP = 176f
        const val HEIGHT_DP = 210f
        private const val DURATION_MS = 1_550L
    }
}
