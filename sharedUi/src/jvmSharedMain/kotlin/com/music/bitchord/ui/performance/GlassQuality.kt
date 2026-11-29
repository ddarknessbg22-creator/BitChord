package com.music.bitchord.ui.performance

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.withFrameNanos
import kotlinx.coroutines.isActive

/**
 * Frame-budget governor for the liquid-glass surfaces, tuned for performance
 * first rather than quality first.
 *
 * The fork starts at [PERFORMANCE] and will never climb above it while the
 * governor is on: full-resolution refraction, dispersion and shadows are not
 * affordable at 120 Hz, and the blur hides the difference. The lens itself is
 * kept — with a smaller backdrop and no dispersion/depth passes — so the glass
 * still *reads* as liquid glass. [MINIMAL] is the emergency floor if even that
 * misses frames. Turning the setting off restores the stock [FULL] budget.
 *
 * One `withFrameNanos` callback per frame drives the governor, and a tier
 * change happens at most once per cooldown, so reading [GlassQuality.tier]
 * during composition never adds per-frame recomposition or allocation.
 */
object GlassQuality {
    /** Stock quality: full lens with dispersion and depth. Only when the governor is off. */
    const val FULL = 0

    /** Cheap lens, no shadow, slightly smaller backdrop. Intermediate, not used by default. */
    const val BALANCED = 1

    /** Performance ceiling and default: cheap refraction, no shadow, ~4% of backdrop pixels. */
    const val PERFORMANCE = 2

    /** Emergency floor: frosted glass, no lens, no colour matrix, ~1.7% of pixels. */
    const val MINIMAL = 3

    /** The governor never produces a tier above this while enabled. */
    const val CEILING = PERFORMANCE

    /** Read during composition; written only by the governor. */
    val tier = mutableIntStateOf(PERFORMANCE)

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
            glassScale = 0.26f, frostScale = 0.20f, blurMultiplier = 0.85f, hazeScale = 0.26f,
            lens = true, chromaticAberration = false, depthEffect = false,
            highlight = true, shadow = false, colorControls = true,
        )
        PERFORMANCE -> Budget(
            glassScale = 0.20f, frostScale = 0.16f, blurMultiplier = 0.65f, hazeScale = 0.18f,
            // The lens stays: refraction is what makes the glass liquid. What
            // goes is dispersion, depth and the shadow's extra offscreen layer.
            lens = true, chromaticAberration = false, depthEffect = false,
            highlight = true, shadow = false, colorControls = true,
        )
        else -> Budget(
            glassScale = 0.13f, frostScale = 0.10f, blurMultiplier = 0.5f, hazeScale = 0.12f,
            lens = false, chromaticAberration = false, depthEffect = false,
            highlight = true, shadow = false, colorControls = false,
        )
    }

    /** Convenience for Haze call sites that only need the sampling fraction. */
    fun hazeScale(): Float = budget(frosted = false).hazeScale

    /** Convenience for blur radii that are expressed in dp rather than pixels. */
    fun blurMultiplier(): Float = budget(frosted = false).blurMultiplier

    internal fun resetToCeiling() {
        tier.intValue = CEILING
    }

    internal fun resetToStock() {
        tier.intValue = FULL
    }
}

private const val SAMPLE_FRAMES = 36
private const val COOLDOWN_FRAMES = 120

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
            GlassQuality.resetToStock()
            return@LaunchedEffect
        }
        GlassQuality.resetToCeiling()

        val targetNs = (1_000_000_000.0 / targetHz.coerceIn(30f, 240f)).toLong()
        val slowNs = (targetNs * 1.18).toLong()
        val fastNs = (targetNs * 1.03).toLong()
        val stallNs = targetNs * 4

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
                            // Degrade eagerly: one missed frame in twelve is
                            // already a stutter at 120 Hz.
                            slowRatio >= 0.08f -> (current + 1).coerceAtMost(GlassQuality.MINIMAL)
                            // Recover only from the emergency floor, and only
                            // after an almost perfect window. The ceiling
                            // keeps the default from ever drifting upward.
                            slowRatio == 0f && fast >= samples - 1 ->
                                (current - 1).coerceAtLeast(GlassQuality.CEILING)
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
