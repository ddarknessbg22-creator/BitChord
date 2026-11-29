package com.music.bitchord.ui.performance

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.withFrameNanos
import kotlinx.coroutines.isActive

/**
 * The frame-budget governor for the liquid-glass surfaces.
 *
 * Blur, refraction and backdrop recording are paid for in GPU time every frame,
 * whether the page underneath is moving or not. At 120 Hz the whole budget is
 * 8.3 ms, so a surface that is cheap at 60 Hz can miss frames outright. Rather
 * than picking one fixed quality for every phone, [AdaptiveGlassQuality] watches
 * the real frame cadence and moves a single tier up or down; every glass surface
 * reads that tier and sheds the most expensive work first.
 *
 * Only four tiers exist, and a tier change is rare (a window of frames plus a
 * cooldown), so reading [GlassQuality.tier] during composition does not add a
 * per-frame recomposition. The governor itself is one `withFrameNanos` callback
 * per frame and allocates nothing.
 */
object GlassQuality {
    /** Every effect, including the lens and its depth/dispersion passes. */
    const val FULL = 0

    /** Still refracts, but drops the dispersion pass and shadow. The default. */
    const val BALANCED = 1

    /** Frosted glass: no lens, no shadow, smaller blur and backdrop. */
    const val PERFORMANCE = 2

    /** Last resort before the glass becomes a flat slab: no lens, no colour matrix. */
    const val MINIMAL = 3

    /** Read during composition; writes only when the measured budget demands it. */
    val tier = mutableIntStateOf(BALANCED)

    data class Budget(
        /** Fraction of the surface resolution the backdrop is recorded at. */
        val glassScale: Float,
        val frostScale: Float,
        /** Multiplier on the caller's blur radius, in the same pixel space. */
        val blurMultiplier: Float,
        /** Fraction of source pixels Haze effects sample. */
        val hazeScale: Float,
        val lens: Boolean,
        val chromaticAberration: Boolean,
        val depthEffect: Boolean,
        val highlight: Boolean,
        val shadow: Boolean,
        val colorControls: Boolean,
    )

    fun budget(frosted: Boolean): Budget = when (tier.intValue) {
        FULL -> Budget(
            glassScale = 0.33f, frostScale = 0.25f, blurMultiplier = 1f, hazeScale = 0.33f,
            lens = true, chromaticAberration = true, depthEffect = true,
            highlight = true, shadow = true, colorControls = true,
        )
        BALANCED -> Budget(
            glassScale = 0.28f, frostScale = 0.22f, blurMultiplier = 0.9f, hazeScale = 0.28f,
            lens = true, chromaticAberration = false, depthEffect = false,
            highlight = true, shadow = true, colorControls = true,
        )
        PERFORMANCE -> Budget(
            glassScale = 0.22f, frostScale = 0.18f, blurMultiplier = 0.75f, hazeScale = 0.22f,
            lens = false, chromaticAberration = false, depthEffect = false,
            highlight = true, shadow = false, colorControls = true,
        )
        else -> Budget(
            glassScale = 0.16f, frostScale = 0.13f, blurMultiplier = 0.6f, hazeScale = 0.16f,
            lens = false, chromaticAberration = false, depthEffect = false,
            highlight = true, shadow = false, colorControls = false,
        )
    }

    /** Convenience for Haze call sites that only need the sampling fraction. */
    fun hazeScale(): Float = budget(frosted = false).hazeScale

    /** Convenience for blur radii that are expressed in dp rather than pixels. */
    fun blurMultiplier(): Float = budget(frosted = false).blurMultiplier

    internal fun reset() {
        tier.intValue = BALANCED
    }
}

private const val SAMPLE_FRAMES = 60
private const val COOLDOWN_FRAMES = 180

/**
 * Drive [GlassQuality] from the cadence the display is actually delivering.
 * Call once, near the root of the composition.
 *
 * [targetHz] should be the display's refresh rate (or the user's chosen
 * performance rate), so a 60 Hz phone is not pushed into degrading itself for
 * missing a 120 Hz budget it was never asked to meet. Frames after a long stall
 * are ignored: a background resume is not a glass problem.
 */
@Composable
fun AdaptiveGlassQuality(enabled: Boolean, targetHz: Float) {
    LaunchedEffect(enabled, targetHz) {
        if (!enabled) {
            GlassQuality.reset()
            return@LaunchedEffect
        }
        val targetNs = (1_000_000_000.0 / targetHz.coerceIn(30f, 240f)).toLong()
        val slowNs = (targetNs * 1.30).toLong()
        val fastNs = (targetNs * 1.05).toLong()
        val stallNs = targetNs * 5

        var last = -1L
        var samples = 0
        var slow = 0
        var fast = 0
        var cooldown = 0

        while (isActive) {
            val now = withFrameNanos { it }
            if (cooldown > 0) {
                cooldown--
                last = now
                continue
            }
            if (last >= 0L) {
                val delta = now - last
                if (delta > 0 && delta < stallNs) {
                    samples++
                    if (delta > slowNs) slow++ else if (delta < fastNs) fast++
                    if (samples >= SAMPLE_FRAMES) {
                        val current = GlassQuality.tier.intValue
                        val slowRatio = slow.toFloat() / samples
                        val next = when {
                            slowRatio >= 0.15f -> (current + 1).coerceAtMost(GlassQuality.MINIMAL)
                            slowRatio <= 0.02f && fast >= samples - 2 ->
                                (current - 1).coerceAtLeast(GlassQuality.FULL)
                            else -> current
                        }
                        if (next != current) {
                            GlassQuality.tier.intValue = next
                            cooldown = COOLDOWN_FRAMES
                        }
                        samples = 0
                        slow = 0
                        fast = 0
                    }
                }
            }
            last = now
        }
    }
}
