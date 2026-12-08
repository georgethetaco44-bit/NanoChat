package dev.nanochat.ai.miniapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MiniAppRuntimeVerifierTest {
    @Test fun parseProbeMetricsDecodesQuotedCanvasGameJsonCleanly() {
        val raw = "\"{\\\"cnt\\\":4,\\\"txt\\\":42,\\\"canvasCount\\\":1,\\\"uniqueColors\\\":5,\\\"canvasChanged\\\":true,\\\"domChanged\\\":false,\\\"overflow\\\":0}\""
        val res = AndroidMiniAppRuntimeVerifier.parseProbeMetrics(raw, emptyList())
        assertTrue(res.ok)
        assertFalse(res.skipped)
        assertEquals(4, res.interactiveCount)
        assertEquals(42, res.bodyTextLength)
        assertEquals(1, res.canvasCount)
        assertEquals(5, res.canvasUniqueColors)
        assertTrue(res.canvasChanged)
        assertFalse(res.domChanged)
        assertEquals(0, res.horizontalOverflowPx)
        assertTrue(res.warnings.isEmpty())
    }

    @Test fun parseProbeMetricsFlagsMonochromeCanvasOverflowAndNoReactivity() {
        val raw = "\"{\\\"cnt\\\":3,\\\"txt\\\":18,\\\"canvasCount\\\":1,\\\"uniqueColors\\\":1,\\\"canvasChanged\\\":false,\\\"domChanged\\\":false,\\\"overflow\\\":48}\""
        val res = AndroidMiniAppRuntimeVerifier.parseProbeMetrics(raw, emptyList())
        assertTrue(res.ok)
        assertEquals(1, res.canvasUniqueColors)
        assertEquals(48, res.horizontalOverflowPx)
        assertEquals(3, res.warnings.size)
        assertTrue(res.warnings.any { it.contains("blank or single solid color") })
        assertTrue(res.warnings.any { it.contains("Horizontal overflow (48px)") })
        assertTrue(res.warnings.any { it.contains("no visible DOM or canvas change") })
    }

    @Test fun parseProbeMetricsHandlesMalformedEvalAndPreservesJsErrors() {
        val res = AndroidMiniAppRuntimeVerifier.parseProbeMetrics("null", listOf("ReferenceError: x is not defined"))
        assertFalse(res.ok)
        assertFalse(res.skipped)
        assertEquals(1, res.jsErrors.size)
        assertEquals(0, res.interactiveCount)

        val garbage = AndroidMiniAppRuntimeVerifier.parseProbeMetrics("{not json", listOf("SyntaxError"))
        assertFalse(garbage.ok)
        assertEquals(1, garbage.jsErrors.size)
    }

    @Test fun parseProbeMetricsReportsUiErrorWarningOnlyWhenNonEmpty() {
        val withErrRaw = "\"{\\\"cnt\\\":5,\\\"txt\\\":20,\\\"canvasCount\\\":0,\\\"uniqueColors\\\":-1,\\\"canvasChanged\\\":false,\\\"domChanged\\\":true,\\\"overflow\\\":0,\\\"uiError\\\":\\\"NaN\\\"}\""
        val withErr = AndroidMiniAppRuntimeVerifier.parseProbeMetrics(withErrRaw, emptyList())
        assertTrue(withErr.ok)
        assertTrue(withErr.warnings.any { it.contains("UI displayed runtime error text") && it.contains("NaN") })

        val cleanRaw = "\"{\\\"cnt\\\":5,\\\"txt\\\":20,\\\"canvasCount\\\":0,\\\"uniqueColors\\\":-1,\\\"canvasChanged\\\":false,\\\"domChanged\\\":true,\\\"overflow\\\":0,\\\"uiError\\\":\\\"\\\"}\""
        val clean = AndroidMiniAppRuntimeVerifier.parseProbeMetrics(cleanRaw, emptyList())
        assertTrue(clean.ok)
        assertTrue(clean.warnings.isEmpty())
    }

    @Test fun parseProbeMetricsDecodesCanvasOverflowAndWarnsWhenExceedingViewport() {
        val overflowRaw = "\"{\\\"cnt\\\":4,\\\"txt\\\":40,\\\"canvasCount\\\":1,\\\"uniqueColors\\\":6,\\\"canvasChanged\\\":true,\\\"domChanged\\\":false,\\\"overflow\\\":0,\\\"canvasOverflow\\\":400}\""
        val overflowRes = AndroidMiniAppRuntimeVerifier.parseProbeMetrics(overflowRaw, emptyList())
        assertTrue(overflowRes.ok)
        assertEquals(0, overflowRes.horizontalOverflowPx)
        assertEquals(400, overflowRes.canvasOverflowPx)
        assertEquals(1, overflowRes.warnings.size)
        assertTrue(overflowRes.warnings.any { it == "Canvas width overflows mobile viewport by 400px." })

        val edgeRaw = "\"{\\\"cnt\\\":4,\\\"txt\\\":40,\\\"canvasCount\\\":1,\\\"uniqueColors\\\":6,\\\"canvasChanged\\\":true,\\\"domChanged\\\":false,\\\"overflow\\\":0,\\\"canvasOverflow\\\":12}\""
        val edgeRes = AndroidMiniAppRuntimeVerifier.parseProbeMetrics(edgeRaw, emptyList())
        assertEquals(12, edgeRes.canvasOverflowPx)
        assertTrue(edgeRes.warnings.isEmpty())
    }

    @Test fun parseProbeMetricsDecodesControlsTestedAndControlResponsive() {
        val responsiveRaw = "\"{\\\"cnt\\\":4,\\\"txt\\\":30,\\\"canvasCount\\\":1,\\\"uniqueColors\\\":4,\\\"canvasChanged\\\":true,\\\"domChanged\\\":false,\\\"overflow\\\":0,\\\"controlsTested\\\":3,\\\"controlResponsive\\\":true}\""
        val responsiveRes = AndroidMiniAppRuntimeVerifier.parseProbeMetrics(responsiveRaw, emptyList())
        assertEquals(3, responsiveRes.controlsTested)
        assertTrue(responsiveRes.controlResponsive)

        val unresponsiveRaw = "\"{\\\"cnt\\\":4,\\\"txt\\\":30,\\\"canvasCount\\\":1,\\\"uniqueColors\\\":4,\\\"canvasChanged\\\":false,\\\"domChanged\\\":true,\\\"overflow\\\":0,\\\"controlsTested\\\":2,\\\"controlResponsive\\\":false}\""
        val unresponsiveRes = AndroidMiniAppRuntimeVerifier.parseProbeMetrics(unresponsiveRaw, emptyList())
        assertEquals(2, unresponsiveRes.controlsTested)
        assertFalse(unresponsiveRes.controlResponsive)
    }

    @Test fun parseProbeMetricsFlagsRestartFailureAndPreservesNullOrTrueRestart() {
        val baseRaw = "\"{\\\"cnt\\\":4,\\\"txt\\\":30,\\\"canvasCount\\\":1,\\\"uniqueColors\\\":4,\\\"canvasChanged\\\":true,\\\"domChanged\\\":false,\\\"overflow\\\":0}\""

        val failedRes = AndroidMiniAppRuntimeVerifier.parseProbeMetrics(
            rawEval = baseRaw,
            jsErrors = emptyList(),
            restartOk = false,
        )
        assertTrue(failedRes.ok)
        assertEquals(false, failedRes.restartOk)
        assertTrue(failedRes.warnings.any { it == "Restart/Reset button caused an error or blanked the canvas." })

        val passedRes = AndroidMiniAppRuntimeVerifier.parseProbeMetrics(
            rawEval = baseRaw,
            jsErrors = emptyList(),
            restartOk = true,
        )
        assertEquals(true, passedRes.restartOk)
        assertTrue(passedRes.warnings.isEmpty())

        val absentRes = AndroidMiniAppRuntimeVerifier.parseProbeMetrics(
            rawEval = baseRaw,
            jsErrors = emptyList(),
            restartOk = null,
        )
        assertNull(absentRes.restartOk)
        assertTrue(absentRes.warnings.isEmpty())
    }

    @Test fun parseProbeMetricsIncludesTouchControlIssuesAndScreenshotPath() {
        val baseRaw = "\"{\\\"cnt\\\":2,\\\"txt\\\":10,\\\"canvasCount\\\":1,\\\"uniqueColors\\\":3,\\\"canvasChanged\\\":true,\\\"domChanged\\\":false,\\\"overflow\\\":0}\""
        val issues = listOf("Touch issue A", "Touch issue B")
        val res = AndroidMiniAppRuntimeVerifier.parseProbeMetrics(
            rawEval = baseRaw,
            jsErrors = emptyList(),
            touchControlIssues = issues,
            screenshotPath = "/data/cache/miniapp_qa_shots/shot_1.jpg",
        )
        assertEquals(issues, res.touchControlIssues)
        assertEquals("/data/cache/miniapp_qa_shots/shot_1.jpg", res.screenshotPath)
        assertTrue(res.warnings.containsAll(issues))
    }

    @Test fun detectTouchControlIssuesFlagsBrokenDivAndTouchstartWithoutCancelOrPointerdown() {
        val brokenHtml = """
            <!doctype html>
            <html><body>
              <canvas id="c" width="800" height="500"></canvas>
              <div class="controls">
                <div class="control-btn" id="leftBtn">◀</div>
                <div class="control-btn" id="rightBtn">▶</div>
                <div class="control-btn" id="jumpBtn">▲</div>
              </div>
              <script>
                document.getElementById('leftBtn').addEventListener('touchstart', function() { left = true; });
                document.getElementById('leftBtn').addEventListener('touchend', function() { left = false; });
              </script>
            </body></html>
        """.trimIndent()

        val issues = AndroidMiniAppRuntimeVerifier.detectTouchControlIssues(brokenHtml)
        assertEquals(2, issues.size)
        assertTrue(issues.any { it.contains("touchstart without pointerdown or touchcancel") })
        assertTrue(issues.any { it.contains("non-<button> elements (<div>)") })

        val spanOntouchHtml = """
            <html><body>
              <span class="touch-btn" id="btn">Go</span>
              <script>
                document.getElementById('btn').ontouchstart = function() {};
              </script>
            </body></html>
        """.trimIndent()
        val spanIssues = AndroidMiniAppRuntimeVerifier.detectTouchControlIssues(spanOntouchHtml)
        assertEquals(2, spanIssues.size)
    }

    @Test fun detectTouchControlIssuesPassesCleanNanoKitControlsAndPointerdownButtons() {
        val nanoKitHtml = """
            <!doctype html>
            <html><body>
              <canvas id="c"></canvas>
              <div id="dpad"></div>
              <script>
                const ctrl = NanoKit.controls('dpad', 'platformer');
              </script>
            </body></html>
        """.trimIndent()
        assertTrue(AndroidMiniAppRuntimeVerifier.detectTouchControlIssues(nanoKitHtml).isEmpty())

        val pointerButtonHtml = """
            <!doctype html>
            <html><body>
              <canvas id="c"></canvas>
              <div class="dpad">
                <button id="leftBtn">◀</button>
                <button id="rightBtn">▶</button>
              </div>
              <script>
                document.getElementById('leftBtn').addEventListener('pointerdown', function() {});
              </script>
            </body></html>
        """.trimIndent()
        assertTrue(AndroidMiniAppRuntimeVerifier.detectTouchControlIssues(pointerButtonHtml).isEmpty())

        val touchCancelButtonHtml = """
            <!doctype html>
            <html><body>
              <button id="leftBtn">◀</button>
              <script>
                const b = document.getElementById('leftBtn');
                b.addEventListener('touchstart', function() {});
                b.addEventListener('touchcancel', function() {});
                // <div class="control-btn">ignored comment</div>
              </script>
            </body></html>
        """.trimIndent()
        assertTrue(AndroidMiniAppRuntimeVerifier.detectTouchControlIssues(touchCancelButtonHtml).isEmpty())
    }

    @Test fun detectTouchControlIssuesFlagsDivRestartButtonButPassesRealButton() {
        val divRestart = """
            <!doctype html>
            <html><body>
              <div class="nk-btn" id="restartBtn">Restart</div>
              <canvas id="c"></canvas>
              <script>document.getElementById('restartBtn').addEventListener('click', function() {});</script>
            </body></html>
        """.trimIndent()
        val bad = AndroidMiniAppRuntimeVerifier.detectTouchControlIssues(divRestart)
        assertTrue(bad.any { it.contains("Restart/Reset control uses <div> instead of <button>") })

        val buttonRestart = """
            <!doctype html>
            <html><body>
              <button class="nk-btn" id="restartBtn">Restart</button>
              <canvas id="c"></canvas>
              <script>document.getElementById('restartBtn').addEventListener('click', function() {});</script>
            </body></html>
        """.trimIndent()
        val good = AndroidMiniAppRuntimeVerifier.detectTouchControlIssues(buttonRestart)
        assertFalse(good.any { it.contains("Restart/Reset control") })
    }
}
