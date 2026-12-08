package dev.nanochat.debug

import android.os.Bundle
import android.util.Log
import android.view.WindowManager
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import dev.nanochat.ai.NanoMode
import dev.nanochat.ai.agent.AgentCheckpointStore
import dev.nanochat.ai.agent.AgentOrchestrator
import dev.nanochat.ai.agent.AgentPlanStep
import dev.nanochat.ai.agent.AgentCheckpoint
import dev.nanochat.ai.agent.NanoAgentLlm
import dev.nanochat.ai.agent.OrchestratorConfig
import dev.nanochat.ai.sandbox.CodeExecutionRequest
import dev.nanochat.container
import java.io.File
import kotlinx.coroutines.launch

/**
 * Debug-only end-to-end verification of Phase 2:
 *  Stage 1: Sandbox workspace `write_file`, virtual module `import`, and security block inside workspace `.py`.
 *  Stage 2: Live [AgentOrchestrator] sequential pipeline on Gemini Nano FULL.
 *  Stage 3: [AgentCheckpointStore] atomic save / load / delete round-trip.
 *
 *   adb shell am start -n dev.nanochat/.debug.OrchestratorProbeActivity
 * Logs to tag "OrchestratorProbe".
 */
class OrchestratorProbeActivity : ComponentActivity() {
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
                // Stage 1: Sandbox workspace write_file + virtual import + security check
                val writeRes = sandbox.execute(
                    CodeExecutionRequest(
                        code = """
write_file("primes_mod.py", "def is_prime(n):\n    return n > 1 and all(n % d != 0 for d in range(2, int(n**0.5) + 1))\n")
read_file("primes_mod.py")[:18]
""".trimIndent(),
                    ),
                )
                val savedMod = writeRes.writtenFiles["primes_mod.py"].orEmpty()
                val importRes = sandbox.execute(
                    CodeExecutionRequest(
                        code = "import primes_mod\nsum(n for n in range(100) if primes_mod.is_prime(n))",
                        files = mapOf("primes_mod.py" to savedMod),
                    ),
                )
                val secRes = sandbox.execute(
                    CodeExecutionRequest(
                        code = "import bad_mod",
                        files = mapOf("bad_mod.py" to "import os\nos.listdir('.')"),
                    ),
                )
                log(
                    "1.Workspace: writeOk=${writeRes.ok} writtenKeys=${writeRes.writtenFiles.keys} " +
                        "importOk=${importRes.ok} primeSum100=${importRes.result} " +
                        "wsSecurityBlocked=${!secRes.ok && secRes.error?.contains("SecurityError") == true}",
                )

                // Stage 2: Full live AgentOrchestrator on Gemini Nano FULL
                val fullReady = runCatching { engine.info(NanoMode.FULL, preferPreview).isReady }.getOrDefault(false)
                if (!fullReady) {
                    log("2.Orchestrator: SKIPPED (FULL model not ready)")
                } else {
                    val phases = mutableListOf<String>()
                    val orchestrator = AgentOrchestrator(
                        llm = NanoAgentLlm(engine, preferPreview),
                        sandbox = sandbox,
                        config = OrchestratorConfig(mode = NanoMode.FULL, maxInferenceCalls = 14),
                    )
                    val outcome = orchestrator.run(
                        userGoal = "Create a reusable Python function for Fibonacci numbers, verify fib(10) == 55 and fib(15) == 610 using assertions, and compute the sum of all Fibonacci numbers <= 1000.",
                        conversationId = 9999L,
                        onUpdate = { upd ->
                            if (phases.lastOrNull() != upd.progress.phase) {
                                phases += upd.progress.phase
                                log("2.Progress: phase='${upd.progress.phase}' calls=${upd.progress.callsUsed}/${upd.progress.maxCalls}")
                            }
                        },
                    )
                    log(
                        "2.Orchestrator: completed=${outcome.completed} calls=${outcome.callsUsed} " +
                            "passed=${outcome.stepsPassed}/${outcome.totalLeafSteps} cards=${outcome.actionCards.size} " +
                            "final='${outcome.finalText.replace("\n", " ").take(280)}'",
                    )
                }

                // Stage 3: AgentCheckpointStore round-trip
                val store = AgentCheckpointStore(File(cacheDir, "probe_checkpoints"))
                val probeCp = AgentCheckpoint(
                    conversationId = 8888L,
                    userGoal = "Probe checkpoint",
                    backgroundContext = null,
                    mode = NanoMode.FULL,
                    steps = listOf(AgentPlanStep("1", "Step 1", "Do work", "Check")),
                    nextStepIndex = 0,
                    traces = emptyList(),
                    verifiedNotes = emptyList(),
                    compactedMemory = null,
                    workspaceFiles = mapOf("a.py" to "print(1)"),
                    splitsUsed = 0,
                    callsUsedSoFar = 1,
                )
                store.save(probeCp)
                val loaded = store.load(8888L)
                store.delete(8888L)
                val afterDelete = store.load(8888L)
                log("3.Checkpoint: savedAndLoaded=${loaded == probeCp} deleted=${afterDelete == null}")

                log("ALL DONE")
            } catch (t: Throwable) {
                log("FATAL ${t::class.simpleName}: ${t.message}")
            }
        }
    }

    private fun log(s: String) {
        Log.i("OrchestratorProbe", s)
        runOnUiThread { out.append("$s\n\n") }
    }
}
