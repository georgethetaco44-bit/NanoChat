package dev.nanochat.debug

import android.os.Bundle
import android.util.Log
import android.view.WindowManager
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import dev.nanochat.ai.GenerationOptions
import dev.nanochat.ai.NanoMode
import dev.nanochat.ai.Role
import dev.nanochat.ai.Turn
import dev.nanochat.ai.sandbox.CodeExecutionRequest
import dev.nanochat.ai.sandbox.OutputScraper
import dev.nanochat.ai.tools.PythonTool
import dev.nanochat.ai.tools.ToolRegistry
import dev.nanochat.container
import kotlinx.coroutines.launch

/**
 * Debug-only end-to-end check of the isolated `:python_sandbox` process, sequential Nano
 * [OutputScraper], and native `runPython` tool calling via [dev.nanochat.ai.NanoEngine].
 *
 *   adb shell am start -n dev.nanochat/.debug.SandboxProbeActivity
 * Logs to tag "SandboxProbe".
 */
class SandboxProbeActivity : ComponentActivity() {
    private lateinit var out: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        out = TextView(this).apply { setPadding(32, 96, 32, 32); textSize = 11f }
        setContentView(ScrollView(this).apply { addView(out) })

        lifecycleScope.launch {
            val sandbox = container.codeSandbox
            val engine = container.engine
            val preferPreview = container.settings.current().preferPreview

            try {
                // 1. Basic Python + stdlib + Jupyter last-expression return
                val stage1 = sandbox.execute(
                    CodeExecutionRequest(
                        code = """
import math, statistics, json
vals = [2, 4, 4, 4, 5, 5, 7, 9]
json.dumps({"hypot": math.hypot(3, 4), "stdev": round(statistics.pstdev(vals), 4)})
""".trimIndent(),
                    ),
                )
                log("1.Basic: ok=${stage1.ok} result=${stage1.result} err=${stage1.error} (${stage1.durationMs} ms)")

                // 2. Security blocks
                val blocked = listOf("import os", "import java", "open('/etc/passwd')", "().__class__.__mro__[1].__subclasses__()")
                val secResults = blocked.map { snippet ->
                    val r = sandbox.execute(CodeExecutionRequest(code = snippet))
                    !r.ok && (r.error?.contains("SecurityError") == true)
                }
                log("2.Security: allBlocked=${secResults.all { it }} details=$secResults")

                // 3. Timeout kill + immediate recovery respawn
                val timeoutRes = sandbox.execute(
                    CodeExecutionRequest(code = "while True:\n    pass", timeoutMs = 400L),
                )
                val recoveryRes = sandbox.execute(
                    CodeExecutionRequest(code = "1 + 1"),
                )
                log(
                    "3.Timeout+Respawn: timedOut=${timeoutRes.timedOut} err=${timeoutRes.error} | " +
                        "recoveryOk=${recoveryRes.ok} recoveryResult=${recoveryRes.result}",
                )

                // 4. Oversized stdout (> 3 KB) -> sequential Nano OutputScraper
                val bigRes = sandbox.execute(
                    CodeExecutionRequest(
                        code = """
for i in range(1, 251):
    print(f"iteration={i} square={i*i} status=ok")
print("FINAL_ANSWER=62500")
""".trimIndent(),
                    ),
                )
                val fullReady = runCatching { engine.info(NanoMode.FULL, preferPreview).isReady }.getOrDefault(false)
                val scraper = OutputScraper(
                    runNano = if (fullReady) {
                        { sys, user ->
                            var text = ""
                            engine.stream(
                                history = listOf(Turn(Role.USER, user)),
                                options = GenerationOptions(
                                    mode = NanoMode.FULL,
                                    thinking = false,
                                    systemPrompt = sys,
                                    temperature = 0.1f,
                                    maxOutputTokens = 240,
                                ),
                                preferPreview = preferPreview,
                            ).collect { snap -> text = snap.text }
                            text
                        }
                    } else {
                        null
                    },
                )
                val scraped = scraper.process("big loop", bigRes)
                log(
                    "4.Scraper: rawLen=${bigRes.stdout.length} scrapedByModel=${scraped.scrapedByModel} " +
                        "len=${scraped.text.length} text='${scraped.text.replace("\n", " ").take(200)}'",
                )

                // 5. End-to-end NanoEngine.stream with PythonTool
                if (!fullReady) {
                    log("5.NanoTool: SKIPPED (FULL model not ready)")
                } else {
                    val tool = PythonTool(sandbox, scraper)
                    val registry = ToolRegistry(listOf(tool))
                    var lastSnap: dev.nanochat.ai.ChatSnapshot? = null
                    val activities = mutableListOf<String>()
                    engine.stream(
                        history = listOf(
                            Turn(
                                Role.USER,
                                "Use ${PythonTool.NAME} to compute the exact sum of all prime numbers below 1000, then reply with the number.",
                            ),
                        ),
                        options = GenerationOptions(
                            mode = NanoMode.FULL,
                            thinking = false,
                            maxOutputTokens = 256,
                        ),
                        preferPreview = preferPreview,
                        tools = registry,
                    ).collect { snap ->
                        lastSnap = snap
                        snap.activity?.let { act -> if (activities.lastOrNull() != act) activities += act }
                    }
                    log(
                        "5.NanoTool: activities=$activities cards=${lastSnap?.actionCards?.size} " +
                            "text='${lastSnap?.text?.replace("\n", " ")?.take(220)}'",
                    )
                }

                log("ALL DONE")
            } catch (t: Throwable) {
                log("FATAL ${t::class.simpleName}: ${t.message}")
            }
        }
    }

    private fun log(s: String) {
        Log.i("SandboxProbe", s)
        runOnUiThread { out.append("$s\n\n") }
    }
}
