package io.github.ccch1mneyyy.dsh_app.pet

import org.junit.Assert.*
import org.junit.Test

class CompanionBrowseCardPolicyTest {
    @Test fun effectiveModeChoosesVisionOnlyWhenEnabledConfiguredAndSupported() {
        val visionReady = CompanionBrowseState(
            watching = true,
            visionEnabled = true,
            visionConfigured = true,
            imageCaptureSupported = true,
            imageCaptureOs = true,
            accessibility = true,
        )
        assertEquals(CompanionBrowseMode.VISION, CompanionBrowsePolicy.effectiveMode(visionReady))

        // Deliberately toggled off -> token-saving OCR mode.
        assertEquals(
            CompanionBrowseMode.OCR,
            CompanionBrowsePolicy.effectiveMode(visionReady.copy(visionEnabled = false)),
        )

        // Vision wanted, but missing model or accessibility -> falls back to OCR if projection runs.
        assertEquals(
            CompanionBrowseMode.OCR,
            CompanionBrowsePolicy.effectiveMode(visionReady.copy(visionConfigured = false)),
        )
        assertEquals(
            CompanionBrowseMode.OCR,
            CompanionBrowsePolicy.effectiveMode(
                visionReady.copy(accessibility = false, imageCaptureSupported = false, projectionActive = true),
            ),
        )

        // Neither accessibility nor projection active -> unavailable.
        assertEquals(
            CompanionBrowseMode.UNAVAILABLE,
            CompanionBrowsePolicy.effectiveMode(
                visionReady.copy(accessibility = false, imageCaptureSupported = false, projectionActive = false),
            ),
        )
    }

    @Test fun visionEnableBlockReportsExactMissingRequirementInOrder() {
        assertEquals(
            CompanionBrowsePolicy.BLOCK_UNSUPPORTED_OS,
            CompanionBrowsePolicy.visionEnableBlock(imageCaptureOs = false, accessibility = false, visionConfigured = false),
        )
        assertEquals(
            CompanionBrowsePolicy.BLOCK_NEEDS_ACCESSIBILITY,
            CompanionBrowsePolicy.visionEnableBlock(imageCaptureOs = true, accessibility = false, visionConfigured = false),
        )
        assertEquals(
            CompanionBrowsePolicy.BLOCK_NEEDS_MODEL,
            CompanionBrowsePolicy.visionEnableBlock(imageCaptureOs = true, accessibility = true, visionConfigured = false),
        )
        assertNull(
            CompanionBrowsePolicy.visionEnableBlock(imageCaptureOs = true, accessibility = true, visionConfigured = true),
        )
    }

    @Test fun stateFromMapParsesWatchingAndVisionFlagsSafely() {
        val future = System.currentTimeMillis() + 60_000L
        val muted = CompanionBrowseState.fromMap(
            mapOf(
                "enabled" to true,
                "muted_until_ms" to future,
                "vision_enabled" to true,
                "vision_selection" to mapOf("provider" to "p", "model" to "m"),
                "vision_host" to "local",
                "accessibility" to true,
                "image_capture_supported" to true,
                "image_capture_os" to true,
                "frequency" to "live",
            ),
            emotion = "smug",
            roaming = true,
            peeking = false,
        )
        assertFalse(muted.watching)
        assertTrue(muted.visionEnabled)
        assertTrue(muted.visionConfigured)
        assertEquals("live", muted.frequency)
        assertEquals("smug", muted.emotion)
        assertTrue(muted.roaming)

        val active = CompanionBrowseState.fromMap(
            mapOf("enabled" to true, "muted_until_ms" to 0L, "watching" to true, "frequency" to "bogus"),
        )
        assertTrue(active.watching)
        assertEquals("normal", active.frequency)
    }

    @Test fun emotionAndInitialGlyphNormalizeUnexpectedInputs() {
        assertEquals("happy", CompanionBrowsePolicy.normalizeEmotion(null))
        assertEquals("happy", CompanionBrowsePolicy.normalizeEmotion("unknown"))
        assertEquals("surprised", CompanionBrowsePolicy.normalizeEmotion(" Surprised "))
        assertEquals("星", CompanionBrowsePolicy.initialGlyph("星喵"))
        assertEquals("D", CompanionBrowsePolicy.initialGlyph("  Deepy"))
        assertEquals("伴", CompanionBrowsePolicy.initialGlyph("   "))
    }

    @Test fun roamPlannerMovesNoticeablyInsideSafeVerticalRange() {
        val start = Dock(Side.RIGHT, 0.5f)
        val sameSide = CompanionRoamPlanner.nextDock(start, flipSide = false, randomUnit = 0.52f)
        assertEquals(Side.RIGHT, sameSide.side)
        assertTrue(kotlin.math.abs(sameSide.yFraction - start.yFraction) >= 0.13f)
        assertTrue(sameSide.yFraction in 0.16f..0.78f)

        val flipped = CompanionRoamPlanner.nextDock(start, flipSide = true, randomUnit = 0.0f)
        assertEquals(Side.LEFT, flipped.side)
        assertEquals(0.16f, flipped.yFraction, 0.001f)
    }
}
