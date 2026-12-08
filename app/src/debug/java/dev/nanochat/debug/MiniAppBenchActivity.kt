package dev.nanochat.debug

import android.os.Bundle
import android.util.Log
import android.view.ViewGroup
import android.view.WindowManager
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
import dev.nanochat.ai.miniapp.MiniAppRuntimeCheckResult
import dev.nanochat.container
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Debug-only benchmark harness running 7 offline mini-app generation/edit tasks through
 * [AgentOrchestrator] + [AndroidMiniAppRuntimeVerifier], scoring each /100, and writing a
 * structured JSON report to `cacheDir/bench_<tag>.json`.
 *
 *   adb shell am start -n dev.nanochat/.debug.MiniAppBenchActivity \
 *     --es tag baseline --ei maxCalls 10 --es tasks platformer,snake
 * Logs to tag "MiniAppBench".
 */
class MiniAppBenchActivity : ComponentActivity() {
    private lateinit var out: TextView

    private data class BenchTask(val id: String, val goal: String)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 72, 24, 24)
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
        root.addView(scroll)
        setContentView(root)

        val rawTasks = intent.getStringExtra("tasks")
        val requestedIds = rawTasks
            ?.split(',')
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?.toSet()
            .orEmpty()
        val selectedTasks = if (requestedIds.isEmpty()) ALL_TASKS else ALL_TASKS.filter { it.id in requestedIds }
        val tag = intent.getStringExtra("tag")?.takeIf { it.isNotBlank() } ?: "baseline"
        val maxCalls = intent.getIntExtra("maxCalls", 10)

        lifecycleScope.launch {
            val sandbox = container.codeSandbox
            val engine = container.engine
            val preferPreview = container.settings.current().preferPreview
            val runtimeVerifier = AndroidMiniAppRuntimeVerifier(this@MiniAppBenchActivity)

            try {
                val fullReady = runCatching { engine.info(NanoMode.FULL, preferPreview).isReady }.getOrDefault(false)
                if (!fullReady) {
                    log("FATAL Gemini Nano FULL model not ready")
                    return@launch
                }

                log("START tag=$tag maxCalls=$maxCalls tasks=${selectedTasks.joinToString(",") { it.id }}")

                val taskReports = JSONArray()
                val scores = mutableListOf<Int>()
                var totalCalls = 0
                var totalSec = 0f
                var seededPlatformerHtml: String? = null

                for ((idx, task) in selectedTasks.withIndex()) {
                    if (idx > 0) delay(5_000L)
                    val initialFiles = if (task.id == "iterative_edit") {
                        mapOf(MiniAppHtml.DEFAULT_FILENAME to (seededPlatformerHtml ?: PHASE1_PLATFORMER_FALLBACK_HTML))
                    } else {
                        emptyMap()
                    }
                    val startedAt = System.currentTimeMillis()
                    try {
                        val orchestrator = AgentOrchestrator(
                            llm = NanoAgentLlm(engine, preferPreview),
                            sandbox = sandbox,
                            config = OrchestratorConfig(mode = NanoMode.FULL, maxInferenceCalls = maxCalls),
                            miniAppVerifier = runtimeVerifier,
                        )
                        val outcome = orchestrator.run(
                            userGoal = task.goal,
                            conversationId = 10_000L + idx,
                            initialFiles = initialFiles,
                        )
                        val sec = ((System.currentTimeMillis() - startedAt).coerceAtLeast(0L)) / 1000f
                        val miniAppCard = outcome.actionCards.firstOrNull { it.kind == ActionCardKind.MINI_APP }
                        val traceCard = outcome.actionCards.firstOrNull { it.kind == ActionCardKind.AGENT_TRACE }
                        val generatedHtml = miniAppCard?.params?.get("html").orEmpty()
                        val leakedHtml = outcome.finalText.contains("```html", ignoreCase = true) ||
                            outcome.finalText.contains("<!doctype html", ignoreCase = true)
                        val rt = if (generatedHtml.isNotBlank()) runtimeVerifier.verify(generatedHtml) else null

                        if (task.id == "platformer" &&
                            generatedHtml.isNotBlank() &&
                            rt != null &&
                            !rt.skipped &&
                            rt.ok &&
                            rt.jsErrors.isEmpty()
                        ) {
                            seededPlatformerHtml = generatedHtml
                        }

                        val score = computeScore(
                            completed = outcome.completed,
                            hasMiniAppCard = miniAppCard != null,
                            leakedHtml = leakedHtml,
                            stepsPassed = outcome.stepsPassed,
                            totalLeafSteps = outcome.totalLeafSteps,
                            rt = rt,
                        )

                        scores += score
                        totalCalls += outcome.callsUsed
                        totalSec += sec

                        log(
                            "TASK ${task.id} score=$score/100 calls=${outcome.callsUsed}/$maxCalls " +
                                "sec=${"%.1f".format(Locale.US, sec)} passed=${outcome.stepsPassed}/${outcome.totalLeafSteps} " +
                                "jsErr=${rt?.jsErrors?.size ?: -1} canvasColors=${rt?.canvasUniqueColors ?: -1} " +
                                "canvasChg=${rt?.canvasChanged ?: false} domChg=${rt?.domChanged ?: false} " +
                                "overflow=${rt?.horizontalOverflowPx ?: -1} warnings=${rt?.warnings ?: emptyList<String>()}",
                        )

                        taskReports.put(
                            buildTaskJson(
                                task = task,
                                score = score,
                                completed = outcome.completed,
                                callsUsed = outcome.callsUsed,
                                maxCalls = maxCalls,
                                durationSec = sec,
                                stepsPassed = outcome.stepsPassed,
                                totalLeafSteps = outcome.totalLeafSteps,
                                hasMiniAppCard = miniAppCard != null,
                                leakedHtml = leakedHtml,
                                title = miniAppCard?.title.orEmpty(),
                                html = generatedHtml,
                                stepsJson = traceCard?.params?.get("steps_json").orEmpty(),
                                finalText = outcome.finalText,
                                thoughts = outcome.thoughts,
                                rt = rt,
                            ),
                        )
                    } catch (t: Throwable) {
                        if (t is CancellationException) throw t
                        val sec = ((System.currentTimeMillis() - startedAt).coerceAtLeast(0L)) / 1000f
                        scores += 0
                        totalSec += sec
                        val errMsg = "${t::class.simpleName}: ${t.message}"
                        log("TASK ${task.id} score=0/100 calls=0/$maxCalls sec=${"%.1f".format(Locale.US, sec)} FATAL $errMsg")
                        taskReports.put(
                            buildTaskJson(
                                task = task,
                                score = 0,
                                completed = false,
                                callsUsed = 0,
                                maxCalls = maxCalls,
                                durationSec = sec,
                                stepsPassed = 0,
                                totalLeafSteps = 0,
                                hasMiniAppCard = false,
                                leakedHtml = false,
                                title = "",
                                html = "",
                                stepsJson = "",
                                finalText = errMsg,
                                thoughts = "",
                                rt = null,
                            ),
                        )
                    }
                }

                val avgScore = if (scores.isEmpty()) 0.0 else scores.average()
                val reportJson = JSONObject().apply {
                    put("tag", tag)
                    put("maxCalls", maxCalls)
                    put("avgScore", round1(avgScore))
                    put("totalCalls", totalCalls)
                    put("totalSec", round1(totalSec.toDouble()))
                    put("tasks", taskReports)
                }

                val reportFile = File(cacheDir, "bench_${tag}.json")
                withContext(Dispatchers.IO) {
                    writeAtomically(reportFile, reportJson.toString(2))
                }

                log(
                    "SUMMARY tag=$tag avgScore=${"%.1f".format(Locale.US, avgScore)} " +
                        "totalCalls=$totalCalls totalSec=${"%.1f".format(Locale.US, totalSec)} " +
                        "reportPath=${reportFile.absolutePath}",
                )
            } catch (t: Throwable) {
                log("FATAL ${t::class.simpleName}: ${t.message}")
            } finally {
                log("BENCH DONE")
            }
        }
    }

    private fun computeScore(
        completed: Boolean,
        hasMiniAppCard: Boolean,
        leakedHtml: Boolean,
        stepsPassed: Int,
        totalLeafSteps: Int,
        rt: MiniAppRuntimeCheckResult?,
    ): Int {
        var score = 0
        if (completed && hasMiniAppCard && !leakedHtml) score += 20
        if (totalLeafSteps > 0 && stepsPassed == totalLeafSteps) score += 20
        if (rt != null && !rt.skipped && rt.ok && rt.jsErrors.isEmpty()) score += 20
        if (rt != null &&
            !rt.skipped &&
            (if (rt.canvasCount > 0) rt.canvasUniqueColors >= 2 else rt.bodyTextLength > 10) &&
            rt.horizontalOverflowPx <= 12
        ) {
            score += 20
        }
        if (rt != null && !rt.skipped && (rt.domChanged || rt.canvasChanged)) score += 20
        return score
    }

    private fun buildTaskJson(
        task: BenchTask,
        score: Int,
        completed: Boolean,
        callsUsed: Int,
        maxCalls: Int,
        durationSec: Float,
        stepsPassed: Int,
        totalLeafSteps: Int,
        hasMiniAppCard: Boolean,
        leakedHtml: Boolean,
        title: String,
        html: String,
        stepsJson: String,
        finalText: String,
        thoughts: String,
        rt: MiniAppRuntimeCheckResult?,
    ): JSONObject = JSONObject().apply {
        put("id", task.id)
        put("goal", task.goal)
        put("score", score)
        put("completed", completed)
        put("callsUsed", callsUsed)
        put("maxCalls", maxCalls)
        put("durationSec", round1(durationSec.toDouble()))
        put("stepsPassed", stepsPassed)
        put("totalLeafSteps", totalLeafSteps)
        put("hasMiniAppCard", hasMiniAppCard)
        put("leakedHtml", leakedHtml)
        put("title", title)
        put("htmlLen", html.length)
        put("html", html)
        put("steps_json", stepsJson)
        put("finalText", finalText)
        put("thoughts", thoughts)
        put("rtSkipped", rt?.skipped ?: true)
        put("rtOk", rt?.ok ?: false)
        put("interactiveCount", rt?.interactiveCount ?: 0)
        put("bodyTextLength", rt?.bodyTextLength ?: 0)
        put("canvasCount", rt?.canvasCount ?: 0)
        put("canvasUniqueColors", rt?.canvasUniqueColors ?: -1)
        put("canvasChanged", rt?.canvasChanged ?: false)
        put("domChanged", rt?.domChanged ?: false)
        put("horizontalOverflowPx", rt?.horizontalOverflowPx ?: -1)
        put("jsErrors", JSONArray(rt?.jsErrors ?: emptyList<String>()))
        put("warnings", JSONArray(rt?.warnings ?: emptyList<String>()))
    }

    private fun writeAtomically(target: File, content: String) {
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeText(content)
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
    }

    private fun round1(value: Double): Double = (value * 10.0).roundToInt() / 10.0

    private fun log(s: String) {
        Log.i(LOG_TAG, s)
        runOnUiThread { out.append("$s\n\n") }
    }

    private companion object {
        private const val LOG_TAG = "MiniAppBench"

        private val ALL_TASKS = listOf(
            BenchTask(
                id = "platformer",
                goal = "Build a 2D platformer game with a player, platforms, collectible coins, score, mobile touch controls, and a restart button.",
            ),
            BenchTask(
                id = "snake",
                goal = "Build a playable Snake game with score, high score, swipe and on-screen D-pad controls, game over screen, and restart.",
            ),
            BenchTask(
                id = "breakout",
                goal = "Build a Breakout brick breaker game with touch/drag paddle control, bouncing ball, colorful bricks, score, lives, and restart.",
            ),
            BenchTask(
                id = "pomodoro_todo",
                goal = "Build a Pomodoro focus timer (25/5 min) with start, pause, reset, progress bar, and a quick task checklist where I can add and check off tasks.",
            ),
            BenchTask(
                id = "compound_chart",
                goal = "Build a compound interest calculator with sliders for initial deposit, monthly contribution, annual return rate (0% to 15%), and years (1 to 30), showing final balance, total interest, and a growth bar chart.",
            ),
            BenchTask(
                id = "pixel_pad",
                goal = "Build a pixel art drawing pad on a 16x16 grid with color swatches, eraser, grid toggle, undo, and clear button.",
            ),
            BenchTask(
                id = "iterative_edit",
                goal = "Add a patrolling enemy hazard, a jump sound effect, and a Restart button that resets score and player position.",
            ),
        )

        private val PHASE1_PLATFORMER_FALLBACK_HTML = """
            <!DOCTYPE html>
            <html lang="en">
            <head>
              <meta charset="UTF-8">
              <meta name="viewport" content="width=device-width, initial-scale=1.0">
              <title>Platformer</title>
              <style>
                * { box-sizing: border-box; }
                body { margin: 0; padding: 12px; font-family: sans-serif; background: #111827; color: #f9fafb; display: flex; flex-direction: column; align-items: center; gap: 10px; }
                #hud { font-size: 16px; font-weight: 600; }
                #gameCanvas { width: 100%; max-width: 480px; height: auto; background: #1e293b; border: 2px solid #38bdf8; border-radius: 8px; display: block; }
                .controls { display: flex; gap: 12px; }
                button { padding: 10px 18px; font-size: 15px; border: none; border-radius: 8px; background: #38bdf8; color: #0f172a; font-weight: 700; touch-action: manipulation; }
              </style>
            </head>
            <body>
              <div id="hud">Score: <span id="score">0</span></div>
              <canvas id="gameCanvas" width="480" height="280"></canvas>
              <div class="controls">
                <button id="leftBtn">Left</button>
                <button id="jumpBtn">Jump</button>
                <button id="rightBtn">Right</button>
              </div>
              <script>
                const canvas = document.getElementById('gameCanvas');
                const ctx = canvas.getContext('2d');
                const scoreEl = document.getElementById('score');
                const keys = { left: false, right: false };
                let score = 0;
                const player = { x: 40, y: 200, w: 24, h: 24, vx: 0, vy: 0, grounded: false };
                const platforms = [
                  { x: 0, y: 248, w: 480, h: 32 },
                  { x: 110, y: 190, w: 110, h: 14 },
                  { x: 270, y: 140, w: 120, h: 14 }
                ];
                const coins = [
                  { x: 155, y: 162, r: 8, collected: false },
                  { x: 320, y: 112, r: 8, collected: false },
                  { x: 410, y: 222, r: 8, collected: false }
                ];
                function jump() {
                  if (player.grounded) {
                    player.vy = -10.5;
                    player.grounded = false;
                  }
                }
                function bindHold(id, dir) {
                  const btn = document.getElementById(id);
                  btn.addEventListener('pointerdown', (e) => { e.preventDefault(); keys[dir] = true; });
                  btn.addEventListener('pointerup', () => { keys[dir] = false; });
                  btn.addEventListener('pointercancel', () => { keys[dir] = false; });
                  btn.addEventListener('pointerleave', () => { keys[dir] = false; });
                }
                bindHold('leftBtn', 'left');
                bindHold('rightBtn', 'right');
                document.getElementById('jumpBtn').addEventListener('pointerdown', (e) => { e.preventDefault(); jump(); });
                window.addEventListener('keydown', (e) => {
                  if (e.code === 'ArrowLeft' || e.code === 'KeyA') keys.left = true;
                  if (e.code === 'ArrowRight' || e.code === 'KeyD') keys.right = true;
                  if (e.code === 'Space' || e.code === 'ArrowUp' || e.code === 'KeyW') jump();
                });
                window.addEventListener('keyup', (e) => {
                  if (e.code === 'ArrowLeft' || e.code === 'KeyA') keys.left = false;
                  if (e.code === 'ArrowRight' || e.code === 'KeyD') keys.right = false;
                });
                function update() {
                  player.vx = (keys.right ? 3.5 : 0) - (keys.left ? 3.5 : 0);
                  player.x = Math.max(0, Math.min(canvas.width - player.w, player.x + player.vx));
                  player.vy += 0.5;
                  player.y += player.vy;
                  player.grounded = false;
                  for (const p of platforms) {
                    if (player.x < p.x + p.w && player.x + player.w > p.x &&
                        player.y + player.h >= p.y && player.y + player.h - player.vy <= p.y + 6 && player.vy >= 0) {
                      player.y = p.y - player.h;
                      player.vy = 0;
                      player.grounded = true;
                    }
                  }
                  for (const c of coins) {
                    if (!c.collected) {
                      const dx = (player.x + player.w / 2) - c.x;
                      const dy = (player.y + player.h / 2) - c.y;
                      if (dx * dx + dy * dy < (c.r + 14) * (c.r + 14)) {
                        c.collected = true;
                        score += 10;
                        scoreEl.textContent = String(score);
                      }
                    }
                  }
                }
                function draw() {
                  ctx.fillStyle = '#1e293b';
                  ctx.fillRect(0, 0, canvas.width, canvas.height);
                  ctx.fillStyle = '#22c55e';
                  for (const p of platforms) ctx.fillRect(p.x, p.y, p.w, p.h);
                  ctx.fillStyle = '#facc15';
                  for (const c of coins) {
                    if (!c.collected) {
                      ctx.beginPath();
                      ctx.arc(c.x, c.y, c.r, 0, Math.PI * 2);
                      ctx.fill();
                    }
                  }
                  ctx.fillStyle = '#38bdf8';
                  ctx.fillRect(player.x, player.y, player.w, player.h);
                }
                function loop() {
                  update();
                  draw();
                  requestAnimationFrame(loop);
                }
                loop();
              </script>
            </body>
            </html>
        """.trimIndent()
    }
}
