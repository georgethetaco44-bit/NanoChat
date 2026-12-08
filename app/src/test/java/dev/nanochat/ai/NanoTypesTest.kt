package dev.nanochat.ai

import com.google.mlkit.genai.common.FeatureStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NanoTypesTest {
    @Test fun nanoModeParseHandlesValidNullAndUnknown() {
        assertEquals(NanoMode.FAST, NanoMode.parse("FAST"))
        assertEquals(NanoMode.FULL, NanoMode.parse("FULL"))
        assertEquals(NanoMode.FULL, NanoMode.parse(null))
        assertEquals(NanoMode.FULL, NanoMode.parse("unknown"))
    }

    @Test fun nanoModeToggledFlipsBetweenFastAndFull() {
        assertEquals(NanoMode.FULL, NanoMode.FAST.toggled())
        assertEquals(NanoMode.FAST, NanoMode.FULL.toggled())
    }

    @Test fun documentCharBudgetScalesWithHistoryCap() {
        assertEquals(16_800, PromptFormat.documentCharBudget(NanoMode.FAST.historyCap))
        assertEquals(50_400, PromptFormat.documentCharBudget(NanoMode.FULL.historyCap))
    }

    @Test fun modelInfoIsReadyOnlyWhenStatusAvailable() {
        assertTrue(ModelInfo(NanoMode.FULL, Channel.STABLE, FeatureStatus.AVAILABLE).isReady)
        assertFalse(ModelInfo(NanoMode.FULL, Channel.STABLE, FeatureStatus.DOWNLOADABLE).isReady)
        assertFalse(ModelInfo(NanoMode.FAST, Channel.PREVIEW, FeatureStatus.DOWNLOADING).isReady)
        assertFalse(ModelInfo(NanoMode.FAST, Channel.STABLE, FeatureStatus.UNAVAILABLE).isReady)
    }

    @Test fun prefixCachingDefaultsAndOverridesOnModelInfoAndGenerationOptions() {
        val defaultInfo = ModelInfo(NanoMode.FULL, Channel.PREVIEW, FeatureStatus.AVAILABLE)
        assertNull(defaultInfo.prefixCachingAvailable)
        val cachedInfo = defaultInfo.copy(prefixCachingAvailable = true)
        assertEquals(true, cachedInfo.prefixCachingAvailable)

        val defaultOpts = GenerationOptions(mode = NanoMode.FULL, thinking = false)
        assertFalse(defaultOpts.enablePrefixCaching)
        val enabledOpts = GenerationOptions(mode = NanoMode.FULL, thinking = false, enablePrefixCaching = true)
        assertTrue(enabledOpts.enablePrefixCaching)
    }
}
