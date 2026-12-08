package dev.nanochat.debug

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Bundle
import android.util.Log
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.WebView
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import dev.nanochat.ai.ActionCardKind
import dev.nanochat.ai.NanoMode
import dev.nanochat.ai.agent.AgentOrchestrator
import dev.nanochat.ai.agent.NanoAgentLlm
import dev.nanochat.ai.agent.OrchestratorConfig
import dev.nanochat.ai.miniapp.AndroidMiniAppRuntimeVerifier
import dev.nanochat.ai.miniapp.MiniAppHtml
import dev.nanochat.ai.miniapp.MiniAppThemeColors
import dev.nanochat.ai.miniapp.SvgSanitizer
import dev.nanochat.ai.sandbox.CodeExecutionRequest
import dev.nanochat.container
import dev.nanochat.data.SavedMiniAppStore
import dev.nanochat.ui.common.configureMiniAppWebView
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

/**
 * Debug-only end-to-end verification of Option 1 + Wave 1–3 Mini-App / SVG enhancements:
 *  Stage 1: Headless [AndroidMiniAppRuntimeVerifier] catching runtime ReferenceError vs passing clean app.
 *  Stage 2: [SavedMiniAppStore] save / rename / delete persistence round-trip.
 *  Stage 3: Python sandbox writing `chart.svg` + [SvgSanitizer] stripping unsafe script tags.
 *  Stage 4: Live [AgentOrchestrator] with runtime verifier on Gemini Nano FULL + real interactive WebView check.
 *
 *   adb shell am start -n dev.nanochat/.debug.MiniAppProbeActivity
 * Logs to tag "MiniAppProbe".
 */
class MiniAppProbeActivity : ComponentActivity() {
    private lateinit var out: TextView
    private lateinit var webHost: FrameLayout
    private var activeWebView: WebView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 72, 24, 24)
        }
        webHost = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (340 * resources.displayMetrics.density).toInt(),
            )
        }
        out = TextView(this).apply { textSize = 11f }
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
            addView(out)
        }
        root.addView(webHost)
        root.addView(scroll)
        setContentView(root)

        lifecycleScope.launch {
            val sandbox = container.codeSandbox
            val engine = container.engine
            val preferPreview = container.settings.current().preferPreview
            val runtimeVerifier = AndroidMiniAppRuntimeVerifier(this@MiniAppProbeActivity)
            val requestedStages = intent.getStringExtra("stages")?.trim()?.lowercase().orEmpty()
            val stageTokens = requestedStages.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
            fun shouldRunStage(key: String): Boolean =
                requestedStages.isEmpty() || requestedStages == "all" || key in stageTokens

            try {
                // Stage 1: Headless WebView runtime verifier (error catch vs clean pass)
                val badRuntimeHtml = """
                    <!DOCTYPE html><html><head><title>Bad</title></head><body>
                      <input id="x" type="range" min="1" max="10" value="5">
                      <div id="y">0</div>
                      <script>unknownRuntimeHelper();</script>
                    </body></html>
                """.trimIndent()
                val goodRuntimeHtml = """
                    <!DOCTYPE html><html><head><title>Good</title></head><body>
                      <input id="x" type="range" min="1" max="10" value="5">
                      <div id="y">5</div>
                      <script>
                        const inp = document.getElementById('x');
                        inp.addEventListener('input', () => { document.getElementById('y').textContent = inp.value; });
                      </script>
                    </body></html>
                """.trimIndent()
                val badButtonHtml = """
                    <!DOCTYPE html><html><head><title>BadBtn</title></head><body>
                      <button id="go">Go</button>
                      <div id="out">0</div>
                      <script>
                        document.getElementById('go').addEventListener('pointerdown', () => {
                          missingButtonHelper();
                        });
                      </script>
                    </body></html>
                """.trimIndent()
                val badNanUiHtml = """
                    <!DOCTYPE html><html><head><title>BadNaN</title></head><body>
                      <button id="calc">Calc</button>
                      <div id="out">0</div>
                      <script>
                        document.getElementById('calc').onclick = () => {
                          document.getElementById('out').textContent = String(parseFloat('abc'));
                        };
                      </script>
                    </body></html>
                """.trimIndent()
                val badRes = runtimeVerifier.verify(badRuntimeHtml)
                val badBtnRes = runtimeVerifier.verify(badButtonHtml)
                val goodRes = runtimeVerifier.verify(goodRuntimeHtml)
                val nanRes = runtimeVerifier.verify(badNanUiHtml)

                val evalMathPageReady = CompletableDeferred<Unit>()
                val evalMathErrors = mutableListOf<String>()
                val evalWv = WebView(this@MiniAppProbeActivity).apply {
                    layoutParams = FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    )
                    configureMiniAppWebView(
                        webView = this,
                        surfaceBgArgb = Color.WHITE,
                        onJsError = { msg -> evalMathErrors += msg },
                        onPageLoaded = {
                            if (!evalMathPageReady.isCompleted) evalMathPageReady.complete(Unit)
                        },
                    )
                }
                activeWebView = evalWv
                webHost.removeAllViews()
                webHost.addView(evalWv)
                evalWv.loadDataWithBaseURL(
                    null,
                    MiniAppHtml.wrapForSandbox(goodRuntimeHtml, lightThemeColors()),
                    "text/html",
                    "UTF-8",
                    null,
                )
                withTimeout(5_000L) { evalMathPageReady.await() }
                delay(150L)
                val evalMathProbe = evalJs(
                    evalWv,
                    """
                    (function() {
                      var close = function(a, b) { return Math.abs(a - b) < 1e-9; };
                      var checks = {
                        mul: NanoKit.evalMath('2*2') === 4,
                        sinDeg: close(NanoKit.evalMath('sin(30)', { deg: true }), 0.5),
                        powAssoc: NanoKit.evalMath('2^3^2') === 512,
                        impMulPi: close(NanoKit.evalMath('2pi'), 2 * Math.PI),
                        sciExp: close(NanoKit.evalMath('1e-2 + 0.5'), 0.51),
                        varExpr: NanoKit.evalMath('x^2+1', { x: 3 }) === 10,
                        sqrtOk: NanoKit.evalMath('sqrt(9)') === 3,
                        sqrtNeg: Number.isNaN(NanoKit.evalMath('sqrt(-1)')),
                        divZero: Number.isNaN(NanoKit.evalMath('1/0')),
                        badSyntax: Number.isNaN(NanoKit.evalMath('2 3'))
                      };
                      var allOk = Object.keys(checks).every(function(k) { return checks[k]; });
                      return JSON.stringify({ allOk: allOk, checks: checks });
                    })();
                    """.trimIndent(),
                )
                log(
                    "1.RuntimeVerifier: badCaught=${!badRes.ok && badRes.jsErrors.isNotEmpty()} " +
                        "badBtnCaught=${!badBtnRes.ok && badBtnRes.jsErrors.isNotEmpty()} " +
                        "nanWarnCaught=${nanRes.warnings.any { it.contains("NaN") }} " +
                        "evalMathErrors=${evalMathErrors.size} evalMath=$evalMathProbe " +
                        "goodOk=${goodRes.ok && !goodRes.skipped && goodRes.jsErrors.isEmpty()} " +
                        "goodControls=${goodRes.interactiveCount}",
                )

                // Stage 2: SavedMiniAppStore save / rename / delete round-trip
                val storeFile = File(cacheDir, "probe_saved_apps.json").apply { delete() }
                val store = SavedMiniAppStore(storeFile)
                val saved = store.save("Loan Calc", goodRuntimeHtml, sourceConversationId = 10L)
                store.rename(saved.id, "Renamed Calc")
                val reloaded = SavedMiniAppStore(storeFile).apps.value
                val renamedOk = reloaded.size == 1 && reloaded.first().title == "Renamed Calc"
                store.delete(saved.id)
                val deletedOk = SavedMiniAppStore(storeFile).apps.value.isEmpty()
                storeFile.delete()
                log("2.SavedStore: renamedOk=$renamedOk deletedOk=$deletedOk")

                // Stage 3: Python sandbox chart.svg + SvgSanitizer
                val svgRes = sandbox.execute(
                    CodeExecutionRequest(
                        code = """
svg = '<svg viewBox="0 0 100 40"><title>Quarterly Revenue</title><script>evil()</script><rect x="5" y="10" width="20" height="25"/></svg>'
write_file("chart.svg", svg)
"ok"
""".trimIndent(),
                    ),
                )
                val rawSvg = svgRes.writtenFiles["chart.svg"].orEmpty()
                val sanitizedSvg = SvgSanitizer.sanitize(rawSvg, SvgSanitizer.titleFromFilename("chart.svg"))
                val scriptStripped = !sanitizedSvg.svg.contains("<script", ignoreCase = true)
                log(
                    "3.SvgChart: pyOk=${svgRes.ok} sanitizedOk=${sanitizedSvg.ok} " +
                        "title='${sanitizedSvg.title}' scriptStripped=$scriptStripped",
                )

                // Stage 4: Live AgentOrchestrator with runtime verifier + WebView interaction
                val fullReady = runCatching { engine.info(NanoMode.FULL, preferPreview).isReady }.getOrDefault(false)
                if (!fullReady) {
                    log("4.AgentMiniApp: SKIPPED (FULL model not ready)")
                    log("ALL DONE")
                    return@launch
                }

                val stage4Phases = mutableListOf<String>()
                val orchestrator = AgentOrchestrator(
                    llm = NanoAgentLlm(engine, preferPreview),
                    sandbox = sandbox,
                    config = OrchestratorConfig(mode = NanoMode.FULL, maxInferenceCalls = 14),
                    miniAppVerifier = runtimeVerifier,
                )
                if (shouldRunStage("4")) {
                val stage4Started = System.currentTimeMillis()
                val outcome = orchestrator.run(
                    userGoal = "Build a simple interactive loan calculator mini-app with sliders for loan amount ($10,000 to $500,000), annual interest rate (0% to 15%), and loan term (1 to 30 years) that shows the monthly payment and total interest.",
                    conversationId = 9998L,
                    onUpdate = { upd ->
                        if (stage4Phases.lastOrNull() != upd.progress.phase) {
                            stage4Phases += upd.progress.phase
                            val stepsInfo = upd.progress.steps.joinToString(",") { "${it.id}:${it.state.name}" }
                            log("4.Progress: phase='${upd.progress.phase}' calls=${upd.progress.callsUsed}/${upd.progress.maxCalls} steps=[$stepsInfo]")
                        }
                    },
                )
                val stage4Sec = (System.currentTimeMillis() - stage4Started) / 1000f
                val miniAppCard = outcome.actionCards.firstOrNull { it.kind == ActionCardKind.MINI_APP }
                val traceCard = outcome.actionCards.firstOrNull { it.kind == ActionCardKind.AGENT_TRACE }
                val generatedHtml = miniAppCard?.params?.get("html").orEmpty()
                val stage4LeakedHtml = outcome.finalText.contains("```html", ignoreCase = true) ||
                    outcome.finalText.contains("<!doctype html", ignoreCase = true)
                log(
                    "4.AgentMiniApp: completed=${outcome.completed} calls=${outcome.callsUsed} " +
                        "durationSec=${"%.1f".format(java.util.Locale.US, stage4Sec)} " +
                        "passed=${outcome.stepsPassed}/${outcome.totalLeafSteps} " +
                        "hasMiniAppCard=${miniAppCard != null} leakedHtml=$stage4LeakedHtml title='${miniAppCard?.title.orEmpty()}' " +
                        "htmlLen=${generatedHtml.length} final='${outcome.finalText.replace("\n", " ").take(180)}'",
                )
                if (miniAppCard == null) {
                    log("4.TraceDebug: steps=${traceCard?.params?.get("steps_json")}")
                    log("ALL DONE")
                    return@launch
                }

                val jsErrors = mutableListOf<String>()
                val pageReady = CompletableDeferred<Unit>()
                val lightTheme = MiniAppThemeColors(
                    isDark = false,
                    backgroundHex = "#FFFFFF",
                    surfaceHex = "#F7F7FA",
                    surfaceHighHex = "#ECECF2",
                    onSurfaceHex = "#1A1C1E",
                    onSurfaceVariantHex = "#5F6368",
                    primaryHex = "#1A73E8",
                    onPrimaryHex = "#FFFFFF",
                    outlineHex = "#C4C7C5",
                    errorHex = "#B3261E",
                )
                val wrapped = MiniAppHtml.wrapForSandbox(generatedHtml, lightTheme)
                val wv = WebView(this@MiniAppProbeActivity).apply {
                    layoutParams = FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    )
                    configureMiniAppWebView(
                        webView = this,
                        surfaceBgArgb = Color.WHITE,
                        onJsError = { msg -> jsErrors += msg },
                        onPageLoaded = {
                            if (!pageReady.isCompleted) pageReady.complete(Unit)
                        },
                    )
                }
                activeWebView = wv
                webHost.removeAllViews()
                webHost.addView(wv)
                wv.loadDataWithBaseURL(null, wrapped, "text/html", "UTF-8", null)

                withTimeout(8_000L) { pageReady.await() }
                delay(250L)

                val domProbeJson = evalJs(
                    wv,
                    """
                    (function() {
                      var sliders = document.querySelectorAll('input[type="range"]');
                      var before = (document.body.innerText || '').trim();
                      var changed = false;
                      if (sliders.length > 0) {
                        var s = sliders[0];
                        var min = parseFloat(s.min || '0');
                        var max = parseFloat(s.max || '100');
                        var cur = parseFloat(s.value || '0');
                        var target = Math.abs(cur - max) > 0.001 ? max : min;
                        s.value = String(target);
                        s.dispatchEvent(new Event('input', { bubbles: true }));
                        s.dispatchEvent(new Event('change', { bubbles: true }));
                        var after = (document.body.innerText || '').trim();
                        changed = before.length > 0 && after.length > 0 && before !== after;
                      }
                      return JSON.stringify({ sliders: sliders.length, changed: changed, beforeLen: before.length });
                    })();
                    """.trimIndent(),
                )
                val appJsErrorCount = jsErrors.size
                evalJs(
                    wv,
                    """
                    (function() {
                      window.__probeNet = 'pending';
                      try {
                        fetch('https://example.com')
                          .then(function() { window.__probeNet = 'allowed'; })
                          .catch(function() { window.__probeNet = 'blocked'; });
                      } catch (e) {
                        window.__probeNet = 'blocked';
                      }
                    })();
                    """.trimIndent(),
                )
                delay(350L)
                val netState = evalJs(wv, "window.__probeNet")
                log("5.WebViewRun: appJsErrors=$appJsErrorCount dom=$domProbeJson net=$netState appErrors=${jsErrors.take(appJsErrorCount)}")
                } // end Stage 4-5

                if (shouldRunStage("6")) {
                // Stage 6: Seed Phase 1 platformer HTML and add on-screen touch controls via AgentOrchestrator
                val phase1PlatformerHtml = """
                    <!DOCTYPE html>
                    <html lang="en">
                    <head>
                      <meta charset="UTF-8">
                      <meta name="viewport" content="width=device-width, initial-scale=1.0">
                      <title>Platformer Demo</title>
                      <style>
                        body { background: var(--bg); color: var(--text); font-family: sans-serif; display: flex; flex-direction: column; align-items: center; margin: 0; padding: 10px; }
                        #gameCanvas { background-color: #16213e; border: 2px solid var(--accent); max-width: 100%; height: auto; }
                      </style>
                    </head>
                    <body>
                      <canvas id="gameCanvas" width="800" height="400"></canvas>
                      <script>
                        const canvas = document.getElementById('gameCanvas');
                        const ctx = canvas.getContext('2d');
                        const keys = {};
                        const player = { x: 50, y: 300, width: 30, height: 30, color: '#ffeb3b', velocityY: 0, gravity: 0.8, jumpStrength: -15, isGrounded: false, speed: 5 };
                        const platforms = [
                          { x: 0, y: 350, width: 800, height: 50, color: '#4caf50' },
                          { x: 200, y: 250, width: 150, height: 20, color: '#8bc34a' }
                        ];
                        window.addEventListener('keydown', (e) => { keys[e.code] = true; if (e.code === 'Space' && player.isGrounded) { player.velocityY = player.jumpStrength; player.isGrounded = false; } });
                        window.addEventListener('keyup', (e) => { keys[e.code] = false; });
                        function updatePlayerMovement() {
                          let vx = 0;
                          if (keys['ArrowRight'] || keys['KeyD']) vx = player.speed;
                          if (keys['ArrowLeft'] || keys['KeyA']) vx = -player.speed;
                          player.x += vx;
                          player.velocityY += player.gravity;
                          player.y += player.velocityY;
                          player.isGrounded = false;
                          platforms.forEach(p => {
                            if (player.x < p.x + p.width && player.x + player.width > p.x && player.y + player.height > p.y && player.y < p.y + p.height && player.velocityY > 0) {
                              player.y = p.y - player.height;
                              player.velocityY = 0;
                              player.isGrounded = true;
                            }
                          });
                        }
                        function gameLoop() {
                          ctx.clearRect(0, 0, canvas.width, canvas.height);
                          updatePlayerMovement();
                          platforms.forEach(p => { ctx.fillStyle = p.color; ctx.fillRect(p.x, p.y, p.width, p.height); });
                          ctx.fillStyle = player.color;
                          ctx.fillRect(player.x, player.y, player.width, player.height);
                          requestAnimationFrame(gameLoop);
                        }
                        gameLoop();
                      </script>
                    </body>
                    </html>
                """.trimIndent()
                val stage6Phases = mutableListOf<String>()
                val stage6Started = System.currentTimeMillis()
                val stage6Outcome = orchestrator.run(
                    userGoal = "add on screen touch controls (left, right, jump)",
                    conversationId = 9997L,
                    initialFiles = mapOf(MiniAppHtml.DEFAULT_FILENAME to phase1PlatformerHtml),
                    onUpdate = { upd ->
                        if (stage6Phases.lastOrNull() != upd.progress.phase) {
                            stage6Phases += upd.progress.phase
                            val stepsInfo = upd.progress.steps.joinToString(",") { "${it.id}:${it.state.name}" }
                            log("6.Progress: phase='${upd.progress.phase}' calls=${upd.progress.callsUsed}/${upd.progress.maxCalls} steps=[$stepsInfo]")
                        }
                    },
                )
                val stage6Sec = (System.currentTimeMillis() - stage6Started) / 1000f
                val stage6Card = stage6Outcome.actionCards.firstOrNull { it.kind == ActionCardKind.MINI_APP }
                val stage6Trace = stage6Outcome.actionCards.firstOrNull { it.kind == ActionCardKind.AGENT_TRACE }
                val stage6Html = stage6Card?.params?.get("html").orEmpty()
                val hasCanvasVarBug = stage6Html.contains("fillStyle = 'var(", ignoreCase = true) ||
                    stage6Html.contains("fillStyle = \"var(", ignoreCase = true)
                val hasPointerOrTouch = stage6Html.contains("pointerdown", ignoreCase = true) ||
                    stage6Html.contains("touchstart", ignoreCase = true)
                val stage6LeakedHtml = stage6Outcome.finalText.contains("```html", ignoreCase = true) ||
                    stage6Outcome.finalText.contains("<!doctype html", ignoreCase = true)
                val stage6Check = if (stage6Html.isNotBlank()) runtimeVerifier.verify(stage6Html) else null
                log(
                    "6.PlatformerTouch: completed=${stage6Outcome.completed} calls=${stage6Outcome.callsUsed} " +
                        "durationSec=${"%.1f".format(java.util.Locale.US, stage6Sec)} " +
                        "passed=${stage6Outcome.stepsPassed}/${stage6Outcome.totalLeafSteps} " +
                        "hasMiniAppCard=${stage6Card != null} hasCanvasVarBug=$hasCanvasVarBug " +
                        "hasPointerOrTouch=$hasPointerOrTouch leakedHtml=$stage6LeakedHtml " +
                        "runtimeOk=${stage6Check?.ok} controls=${stage6Check?.interactiveCount} " +
                        "jsErrors=${stage6Check?.jsErrors}",
                )
                if (stage6Outcome.stepsPassed == 0) {
                    log("6.TraceDebug: steps=${stage6Trace?.params?.get("steps_json")}")
                }
                } // end Stage 6

                if (shouldRunStage("7") || shouldRunStage("7a")) {
                // Stage 7a: Live scientific calculator creation (from scratch)
                val stage7aPhases = mutableListOf<String>()
                val stage7aStarted = System.currentTimeMillis()
                val stage7aOutcome = orchestrator.run(
                    userGoal = "make me a scientific calculator .  no graphing needed, plots can be shown as a table of points instead.",
                    conversationId = 9996L,
                    onUpdate = { upd ->
                        if (stage7aPhases.lastOrNull() != upd.progress.phase) {
                            stage7aPhases += upd.progress.phase
                            val stepsInfo = upd.progress.steps.joinToString(",") { "${it.id}:${it.state.name}" }
                            log("7a.Progress: phase='${upd.progress.phase}' calls=${upd.progress.callsUsed}/${upd.progress.maxCalls} steps=[$stepsInfo]")
                        }
                    },
                )
                val stage7aSec = (System.currentTimeMillis() - stage7aStarted) / 1000f
                val stage7aCard = stage7aOutcome.actionCards.firstOrNull { it.kind == ActionCardKind.MINI_APP }
                val stage7aHtml = stage7aCard?.params?.get("html").orEmpty()
                val valid7a = MiniAppHtml.validate(stage7aHtml)
                val check7a = if (stage7aHtml.isNotBlank()) runtimeVerifier.verify(stage7aHtml) else null
                val hasEval7a = Regex("(?<![.\\w$])\\beval\\s*\\(").containsMatchIn(stage7aHtml)
                log(
                    "7a.SciCalcCreate: completed=${stage7aOutcome.completed} calls=${stage7aOutcome.callsUsed} " +
                        "durationSec=${"%.1f".format(java.util.Locale.US, stage7aSec)} " +
                        "passed=${stage7aOutcome.stepsPassed}/${stage7aOutcome.totalLeafSteps} " +
                        "validOk=${valid7a.ok} hasEval=$hasEval7a usesEvalMath=${stage7aHtml.contains("evalMath")} " +
                        "runtimeOk=${check7a?.ok} jsErrors=${check7a?.jsErrors} warnings=${check7a?.warnings}",
                )
                } // end Stage 7a

                if (shouldRunStage("7") || shouldRunStage("7b")) {
                // Stage 7b: Live Conversation #89 broken calculator + screenshot repair + real DOM interaction check
                val shotFile = File(cacheDir, "probe_calc_err.jpg")
                createBrokenCalcScreenshot(shotFile)
                val brokenCalcHtml = """
                    <!DOCTYPE html>
                    <html lang="en">
                    <head>
                      <meta charset="UTF-8">
                      <title>Scientific Calculator</title>
                    </head>
                    <body>
                      <div class="nk-app"><div class="nk-card">
                        <div id="display">0</div>
                        <div class="nk-row" id="calc-buttons">
                          <button class="nk-btn" data-val="2">2</button>
                          <button class="nk-btn" data-val="*">×</button>
                          <button class="nk-btn" data-val="=">=</button>
                          <button class="nk-btn" data-val="clear">C</button>
                        </div>
                        <div class="nk-msg" id="messageBanner"></div>
                      </div></div>
                      <script>
                        const displayEl = document.getElementById('display');
                        const buttons = document.querySelectorAll('.nk-btn');
                        let currentInput = '0';
                        let isWaitingForNewNumber = true;
                        function updateDisplay() { displayEl.textContent = currentInput; }
                        function handleInput(val) {
                          if (val === 'C') { currentInput = '0'; isWaitingForNewNumber = true; return; }
                          if (isWaitingForNewNumber) { currentInput = val; isWaitingForNewNumber = false; }
                          else { currentInput += val; }
                          updateDisplay();
                        }
                        function calculateResult() {
                          try {
                            let result = eval(currentInput);
                            currentInput = String(result);
                            isWaitingForNewNumber = true;
                          } catch (e) {
                            currentInput = 'Error';
                            updateDisplay();
                          }
                        }
                        buttons.forEach(button => {
                          button.addEventListener('pointerdown', () => {
                            const val = button.dataset.val;
                            if (val === '=') calculateResult();
                            else if (val === 'C') { currentInput = '0'; isWaitingForNewNumber = true; updateDisplay(); }
                            else handleInput(val);
                          });
                        });
                      </script>
                    </body>
                    </html>
                """.trimIndent()
                val stage7bPhases = mutableListOf<String>()
                val stage7bStarted = System.currentTimeMillis()
                val stage7bOutcome = orchestrator.run(
                    userGoal = "here are some screenshots of the problems the app has. I attempted 2*2, which gave an error. I then pressed clear 2 times, which just put \"clear\" in the text box",
                    conversationId = 9995L,
                    initialFiles = mapOf(MiniAppHtml.DEFAULT_FILENAME to brokenCalcHtml),
                    userImages = listOf(shotFile.absolutePath),
                    onUpdate = { upd ->
                        if (stage7bPhases.lastOrNull() != upd.progress.phase) {
                            stage7bPhases += upd.progress.phase
                            val stepsInfo = upd.progress.steps.joinToString(",") { "${it.id}:${it.state.name}" }
                            log("7b.Progress: phase='${upd.progress.phase}' calls=${upd.progress.callsUsed}/${upd.progress.maxCalls} steps=[$stepsInfo]")
                        }
                    },
                )
                shotFile.delete()
                val stage7bSec = (System.currentTimeMillis() - stage7bStarted) / 1000f
                val stage7bCard = stage7bOutcome.actionCards.firstOrNull { it.kind == ActionCardKind.MINI_APP }
                val stage7bHtml = stage7bCard?.params?.get("html").orEmpty()
                val valid7b = MiniAppHtml.validate(stage7bHtml)
                val check7b = if (stage7bHtml.isNotBlank()) runtimeVerifier.verify(stage7bHtml) else null
                val hasEval7b = Regex("(?<![.\\w$])\\beval\\s*\\(").containsMatchIn(stage7bHtml)
                var liveCalcCheck = "{}"
                if (stage7bHtml.isNotBlank()) {
                    val ready7b = CompletableDeferred<Unit>()
                    val errs7b = mutableListOf<String>()
                    val wv7b = WebView(this@MiniAppProbeActivity).apply {
                        layoutParams = FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        )
                        configureMiniAppWebView(
                            webView = this,
                            surfaceBgArgb = Color.WHITE,
                            onJsError = { msg -> errs7b += msg },
                            onPageLoaded = {
                                if (!ready7b.isCompleted) ready7b.complete(Unit)
                            },
                        )
                    }
                    activeWebView = wv7b
                    webHost.removeAllViews()
                    webHost.addView(wv7b)
                    wv7b.loadDataWithBaseURL(
                        null,
                        MiniAppHtml.wrapForSandbox(stage7bHtml, lightThemeColors()),
                        "text/html",
                        "UTF-8",
                        null,
                    )
                    withTimeout(6_000L) { ready7b.await() }
                    delay(200L)
                    liveCalcCheck = evalJs(
                        wv7b,
                        """
                        (function() {
                          var btns = Array.from(document.querySelectorAll('button'));
                          var findBtn = function(pred) {
                            return btns.find(function(b) {
                              var dv = (b.getAttribute('data-val') || '').trim().toLowerCase();
                              var tx = (b.textContent || '').trim().toLowerCase();
                              return pred(dv, tx);
                            });
                          };
                          var tap = function(b) {
                            if (!b) return false;
                            b.dispatchEvent(new PointerEvent('pointerdown', { bubbles: true, cancelable: true }));
                            b.dispatchEvent(new PointerEvent('pointerup', { bubbles: true, cancelable: true }));
                            b.click();
                            return true;
                          };
                          var b2 = findBtn(function(d, t) { return d === '2' || t === '2'; });
                          var bMul = findBtn(function(d, t) { return d === '*' || t === '×' || t === '*'; });
                          var bEq = findBtn(function(d, t) { return d === '=' || t === '='; });
                          var bClr = findBtn(function(d, t) { return d === 'clear' || d === 'c' || t === 'c' || t === 'clear'; });
                          var disp = document.getElementById('display') || document.querySelector('#result, input, .display');
                          tap(b2); tap(bMul); tap(b2); tap(bEq);
                          var afterEq = disp ? (disp.textContent || disp.value || '').trim() : 'MISSING';
                          tap(bClr); tap(bClr);
                          var afterClear = disp ? (disp.textContent || disp.value || '').trim() : 'MISSING';
                          return JSON.stringify({ afterEq: afterEq, afterClear: afterClear });
                        })();
                        """.trimIndent(),
                    )
                    log("7b.LiveCalcDom: liveCalc=$liveCalcCheck liveJsErrs=$errs7b")
                } else {
                    log("7b.LiveCalcDom: SKIPPED (empty html)")
                }
                log(
                    "7b.SciCalcFix: completed=${stage7bOutcome.completed} calls=${stage7bOutcome.callsUsed} " +
                        "durationSec=${"%.1f".format(java.util.Locale.US, stage7bSec)} " +
                        "passed=${stage7bOutcome.stepsPassed}/${stage7bOutcome.totalLeafSteps} " +
                        "thoughtsLen=${stage7bOutcome.thoughts.length} " +
                        "validOk=${valid7b.ok} validErrs=${valid7b.errors} hasEval=$hasEval7b " +
                        "usesEvalMath=${stage7bHtml.contains("evalMath")} " +
                        "runtimeOk=${check7b?.ok} jsErrors=${check7b?.jsErrors} warnings=${check7b?.warnings} liveCalc=$liveCalcCheck",
                )
                } // end Stage 7b
                log("ALL DONE")
            } catch (t: Throwable) {
                log("FATAL ${t::class.simpleName}: ${t.message}")
            }
        }
    }

    override fun onDestroy() {
        activeWebView?.apply {
            stopLoading()
            loadUrl("about:blank")
            removeAllViews()
            destroy()
        }
        activeWebView = null
        super.onDestroy()
    }

    private suspend fun evalJs(webView: WebView, script: String): String {
        val deferred = CompletableDeferred<String>()
        runOnUiThread {
            webView.evaluateJavascript(script) { raw ->
                deferred.complete(raw.orEmpty())
            }
        }
        return withTimeout(4_000L) { deferred.await() }
    }

    private fun lightThemeColors() = MiniAppThemeColors(
        isDark = false,
        backgroundHex = "#FFFFFF",
        surfaceHex = "#F7F7FA",
        surfaceHighHex = "#ECECF2",
        onSurfaceHex = "#1A1C1E",
        onSurfaceVariantHex = "#5F6368",
        primaryHex = "#1A73E8",
        onPrimaryHex = "#FFFFFF",
        outlineHex = "#C4C7C5",
        errorHex = "#B3261E",
    )

    private fun createBrokenCalcScreenshot(outFile: File) {
        val bmp = Bitmap.createBitmap(420, 620, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(Color.parseColor("#1A1C1E"))
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.color = Color.parseColor("#2A2D32")
        c.drawRect(24f, 40f, 396f, 120f, p)
        p.color = Color.WHITE
        p.textSize = 36f
        p.textAlign = Paint.Align.RIGHT
        c.drawText("Errorclearclear", 380f, 92f, p)
        p.color = Color.parseColor("#A8C7FA")
        c.drawRect(24f, 420f, 396f, 490f, p)
        p.color = Color.BLACK
        p.textAlign = Paint.Align.CENTER
        p.textSize = 28f
        c.drawText("C", 210f, 465f, p)
        outFile.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 85, it) }
        bmp.recycle()
    }

    private fun log(s: String) {
        Log.i("MiniAppProbe", s)
        runOnUiThread { out.append("$s\n\n") }
    }
}
