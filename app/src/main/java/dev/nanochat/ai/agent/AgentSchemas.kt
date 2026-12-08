package dev.nanochat.ai.agent

import com.google.mlkit.genai.schema.tools.FunctionDeclaration
import com.google.mlkit.genai.schema.tools.FunctionSchema
import com.google.mlkit.genai.schema.tools.FunctionType
import dev.nanochat.ai.tools.normalizeToolName
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

data class ParsedCodeAction(
    val code: String,
    val saveFile: String? = null,
    val testCode: String? = null,
)

data class ParsedVerdict(
    val passed: Boolean,
    val summary: String,
    val feedback: String = "",
)

/**
 * Tool schemas, concise specialist system prompts, and resilient two-tier response parsers
 * (structured function-call primary, fenced JSON/code/text fallback) for Gemini Nano.
 */
object AgentSchemas {
    const val TOOL_SUBMIT_PLAN = "submitPlan"
    const val TOOL_RUN_STEP_CODE = "runStepCode"
    const val TOOL_SUBMIT_VERDICT = "submitVerdict"

    val SUBMIT_PLAN_TOOL = FunctionDeclaration(
        TOOL_SUBMIT_PLAN,
        "Submit a concise ordered execution plan of 1 to 4 sequential steps.",
        FunctionSchema(
            type = FunctionType.OBJECT,
            description = null,
            properties = mapOf(
                "goal" to FunctionSchema(FunctionType.STRING, "Concise restatement of the user's goal."),
                "steps" to FunctionSchema(
                    type = FunctionType.ARRAY,
                    description = "Ordered steps to complete and verify the task.",
                    items = FunctionSchema(
                        type = FunctionType.OBJECT,
                        description = null,
                        properties = mapOf(
                            "title" to FunctionSchema(FunctionType.STRING, "Short step title (3-6 words)."),
                            "instructions" to FunctionSchema(FunctionType.STRING, "Concrete action for this step."),
                            "check" to FunctionSchema(FunctionType.STRING, "Objective acceptance check for this step."),
                            "needs_code" to FunctionSchema(FunctionType.BOOLEAN, "True if this step executes Python in the sandbox."),
                            "creates_app" to FunctionSchema(
                                FunctionType.BOOLEAN,
                                "True if this step builds a runnable offline HTML/CSS/JS mini-app embedded inside chat.",
                            ),
                        ),
                        required = listOf("title", "instructions", "check"),
                    ),
                ),
            ),
            required = listOf("steps"),
        ),
    )

    val RUN_STEP_CODE_TOOL = FunctionDeclaration(
        TOOL_RUN_STEP_CODE,
        "Run Python 3 stdlib code in the sandbox for the current step and optionally save it as a workspace file.",
        FunctionSchema(
            type = FunctionType.OBJECT,
            description = null,
            properties = mapOf(
                "code" to FunctionSchema(FunctionType.STRING, "Python 3 source code to run or save."),
                "save_file" to FunctionSchema(FunctionType.STRING, "Optional safe filename in workspace, e.g. 'solver.py'."),
                "test_code" to FunctionSchema(FunctionType.STRING, "Optional test snippet to run against save_file."),
            ),
            required = listOf("code"),
        ),
    )

    val SUBMIT_VERDICT_TOOL = FunctionDeclaration(
        TOOL_SUBMIT_VERDICT,
        "Submit the verification verdict for the executed step.",
        FunctionSchema(
            type = FunctionType.OBJECT,
            description = null,
            properties = mapOf(
                "passed" to FunctionSchema(FunctionType.BOOLEAN, "True only if all step checks passed with concrete evidence."),
                "summary" to FunctionSchema(FunctionType.STRING, "Concise factual summary of verified results or failure."),
                "feedback" to FunctionSchema(FunctionType.STRING, "Specific fix instructions if passed is false."),
            ),
            required = listOf("passed", "summary"),
        ),
    )

    const val PLANNER_SYSTEM_PROMPT =
        "You are an on-device task planner. Break the user's request into 1 to 4 concise sequential steps and call $TOOL_SUBMIT_PLAN. " +
            "Use 1 step when straightforward, or 2 to 4 steps for multi-part coding, data analysis, or verification tasks. " +
            "Steps share an isolated Python 3 standard-library sandbox workspace (no network, no os/sys/open) where save_file persists files and later steps can import saved .py modules. " +
            "Every step must have clear instructions and an objective acceptance check. " +
            "For charts, plots, or diagrams, a Python step (needs_code=true, creates_app=false) can write a standalone .svg file via write_file('chart.svg', ...) (rendered inline in chat). " +
            "For any interactive HTML mini-app, game, widget, chart UI, timer, or UI edit to an existing app.html, plan a SINGLE final mini-app step (creates_app=true, needs_code=false) — NEVER split one HTML file across multiple creates_app steps. " +
            "Offline NanoKit runtime (HiDPI canvas, game loop, touch/swipe controls, retro audio SFX, charts, safe session store) is preloaded in app.html, so UI/games/charts/timers/audio require NO Python step (just 1 step with creates_app=true, needs_code=false). " +
            "Only add a preceding Python step (needs_code=true, creates_app=false) when non-trivial mathematical, financial, scientific, or data computation must be verified first. Never instruct HTML/JS to import a .py file."

    const val SUB_ORCHESTRATOR_SYSTEM_PROMPT =
        "A plan step failed after retries. Call $TOOL_SUBMIT_PLAN to split that single stuck step into exactly 2 smaller, simpler sequential sub-steps " +
            "that isolate the failure and fix it cleanly. If the stuck step builds or edits app.html (creates_app=true), every replacement sub-step that edits HTML/CSS/JS must set creates_app=true and needs_code=false — never use Python to edit app.html."

    const val EXECUTOR_CODE_SYSTEM_PROMPT =
        "You execute one step inside an isolated Python 3 standard-library sandbox (no os, sys, open, or network; FILES dict and read_file/write_file are available). " +
            "Call $TOOL_RUN_STEP_CODE with clean, self-contained Python code. For simple math or formula checks, prefer a single self-contained Python script using assert statements and print(); " +
            "only split into save_file (e.g. 'helper.py') + test_code when a later step actually needs to import a reusable .py module. " +
            "Python can also generate standalone offline SVG charts via write_file('chart.svg', svg_text)."

    const val EXECUTOR_MINI_APP_SYSTEM_PROMPT =
        "You build a self-contained interactive mini-app that runs offline inside a sandboxed WebView. " +
            "Output ONLY one complete <!DOCTYPE html> document inside a single ```html code block. " +
            "The offline host automatically preloads window.NanoKit and Material CSS classes (.nk-app, .nk-card, .nk-row, .nk-hud, .nk-btn, .nk-btn-ghost, .nk-pill, .nk-bar, .nk-bar-fill, .nk-msg, .nk-controls) plus CSS vars (--bg, --surface, --surface-high, --text, --muted, --accent, --accent-fg, --border). " +
            "Rules: (1) Zero external URLs, CDNs, images, fonts, iframes, fetch, XHR, or WebSockets; keep CSS/JS inline and omit redundant layout/button CSS by using .nk-* classes plus NanoKit helpers (canvas, loop, controls, swipe, sfx, chart, evalMath, collide, clamp, fmt, store) so total file stays compact (~60-140 lines, ~3-6 KB). " +
            "(2) Do not redefine :root; keep single-column mobile layout (width<=100%, avoid min-height:100vh). " +
            "(3) Never call alert(), confirm(), prompt(), eval(), or new Function() — show messages/game-over in an inline .nk-msg banner, evaluate math expressions with NanoKit.evalMath(expr, vars?), and use NanoKit.store.get/set (never assume raw localStorage persists). " +
            "(4) For calculators/tools: show live labels, attach 'input' listeners, guard zero divisors/0% rates, call render() on load. " +
            "(5) For games/canvas apps: use logical coords via NanoKit.canvas (or clearRect/hex literals — NEVER assign var(--...) to raw ctx.fillStyle/strokeStyle), wire idempotent Restart that cleanly resets state AND restarts the loop, and ensure mobile touch controls use pointerdown/up/cancel or NanoKit.controls/pointer. " +
            "(6) Every document.getElementById or querySelector('#id') in <script> must match an exact id=\"...\" in HTML."

    const val EXECUTOR_TEXT_SYSTEM_PROMPT =
        "You execute one reasoning step concisely and accurately based strictly on the provided context and goal. " +
            "Do not invent unverified computations."

    const val VERIFIER_SYSTEM_PROMPT =
        "You are a strict independent verifier. Judge solely from the step acceptance check, executed code, and actual output whether the step succeeded. " +
            "Call $TOOL_SUBMIT_VERDICT with passed=true only if every requirement and assertion passed, and include exact verified values in summary. " +
            "If anything failed or is incomplete, set passed=false and give concrete fix instructions in feedback."

    const val VERIFIER_MINI_APP_SYSTEM_PROMPT =
        "You verify an interactive HTML mini-app that already passed static validation and headless WebView runtime smoke tests. " +
            "Judge from the full HTML/JS source whether the requested features, controls, and formulas are implemented without real functional bugs (such as broken handlers, mismatched data-* attributes, eval() calls, conflicting velocity variables, dead controls, or wrong math). " +
            "Call $TOOL_SUBMIT_VERDICT with passed=true if it satisfies the step acceptance check; do not reject over minor CSS or styling preferences. " +
            "When editing or fixing an existing app, inspect the Edit Diff and actual HTML/JS code (ignore '// FIX:' comments) to confirm the exact broken handler, data-* attribute, or math logic changed to resolve every user-reported bug; reject with concrete fix instructions if the diff only changed CSS, comments, or unrelated logic."

    const val STATE_COMPACTOR_SYSTEM_PROMPT =
        "Compress earlier verified step notes into concise factual bullet points for the next step. " +
            "Preserve exact numbers, outputs, filenames, function signatures, and remaining constraints. Omit prose filler."

    const val SYNTHESIZER_SYSTEM_PROMPT =
        "Write a clear, helpful final answer to the user grounded strictly in the verified step results and workspace artifacts. " +
            "Include exact computed values cleanly. If an interactive HTML mini-app was built in the workspace, briefly summarize its controls and verified formulas without pasting the full HTML source code (the runnable app card is already embedded below your reply). " +
            "Otherwise include key code cleanly. If any step failed or hit a budget limit, state clearly what succeeded and what remains."

    const val SYNTHESIZER_MINI_APP_SYSTEM_PROMPT =
        "Write a concise 2-to-5 sentence or bullet summary of what the embedded interactive mini-app does, how to use its controls, and any verified formulas or numbers (note any incomplete items if a step failed). " +
            "The runnable app is already embedded below your reply. Do NOT output any HTML, CSS, JavaScript, or fenced code blocks."

    const val PLANNER_GUIDANCE = "Call $TOOL_SUBMIT_PLAN with 1 to 4 steps (set creates_app=true only for an interactive HTML mini-app step)."
    const val SUB_ORCHESTRATOR_GUIDANCE = "Call $TOOL_SUBMIT_PLAN with 2 smaller replacement steps."
    const val EXECUTOR_CODE_GUIDANCE = "Call $TOOL_RUN_STEP_CODE with valid Python 3 code (and optional save_file / test_code)."
    const val VERIFIER_GUIDANCE = "Call $TOOL_SUBMIT_VERDICT with passed, summary, and feedback (if failed)."

    private val FENCED_CODE_BLOCK = Regex("```(?:[a-zA-Z0-9_+-]+)?\\s*\\n([\\s\\S]*?)```")
    private val PASS_PREFIX = Regex("^\\s*(?:verdict\\s*:\\s*)?(?:PASS(?:ED)?|OK)\\b[:\\-\\s]*(.*)$", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val FAIL_PREFIX = Regex("^\\s*(?:verdict\\s*:\\s*)?(?:FAIL(?:ED)?|ERROR)\\b[:\\-\\s]*(.*)$", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))

    fun parsePlan(
        response: AgentLlmResponse,
        maxSteps: Int,
        fallbackGoal: String,
        idPrefix: String = "",
        depth: Int = 0,
    ): List<AgentPlanStep> {
        val boundedMax = maxSteps.coerceIn(1, 6)
        val call = findToolCall(response, TOOL_SUBMIT_PLAN)
        val fromTool = call?.args?.get("steps")?.let { raw ->
            extractPlanSteps(raw, boundedMax, idPrefix, depth)
        }.orEmpty()
        if (fromTool.isNotEmpty()) return fromTool

        val jsonSteps = extractJsonPlanSteps(response.text, boundedMax, idPrefix, depth)
        if (jsonSteps.isNotEmpty()) return jsonSteps

        return listOf(
            AgentPlanStep(
                id = "${idPrefix}1",
                title = "Solve and verify",
                instructions = fallbackGoal.trim().ifEmpty { "Complete the requested task." },
                check = "Verify outputs and assertions satisfy all requirements.",
                needsCode = true,
                depth = depth,
            ),
        )
    }

    fun parseExecutorCode(response: AgentLlmResponse): ParsedCodeAction? {
        val call = findToolCall(response, TOOL_RUN_STEP_CODE)
        if (call != null) {
            val code = (call.args["code"] as? String)?.trim().orEmpty()
            val saveFile = (call.args["save_file"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
            val testCode = (call.args["test_code"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
            if (code.isNotEmpty()) {
                return ParsedCodeAction(code = code, saveFile = saveFile, testCode = testCode)
            }
        }

        val jsonObj = extractFirstJsonObject(response.text)
        if (jsonObj != null) {
            val code = jsonObj.optString("code", "").trim()
            if (code.isNotEmpty()) {
                val saveFile = jsonObj.optString("save_file", "").trim().takeIf { it.isNotEmpty() }
                val testCode = jsonObj.optString("test_code", "").trim().takeIf { it.isNotEmpty() }
                return ParsedCodeAction(code = code, saveFile = saveFile, testCode = testCode)
            }
        }

        val blocks = FENCED_CODE_BLOCK.findAll(response.text)
            .map { it.groupValues[1].trim() }
            .filter { it.isNotEmpty() }
            .toList()
        if (blocks.isNotEmpty()) {
            return ParsedCodeAction(code = blocks.first())
        }
        return null
    }

    fun parseVerdict(response: AgentLlmResponse, execOk: Boolean): ParsedVerdict {
        val call = findToolCall(response, TOOL_SUBMIT_VERDICT)
        if (call != null) {
            val rawPassed = asBooleanOrNull(call.args["passed"])
            val passed = execOk && (rawPassed == true)
            val summary = (call.args["summary"] as? String)?.trim().orEmpty()
            val feedback = (call.args["feedback"] as? String)?.trim().orEmpty()
            return ParsedVerdict(
                passed = passed,
                summary = summary.ifEmpty { if (passed) "Step verified." else "Verification failed." },
                feedback = if (passed) "" else feedback.ifEmpty { summary },
            )
        }

        val jsonObj = extractFirstJsonObject(response.text)
        if (jsonObj != null && jsonObj.has("passed")) {
            val rawPassed = asBooleanOrNull(jsonObj.opt("passed"))
            val passed = execOk && (rawPassed == true)
            val summary = jsonObj.optString("summary", "").trim()
            val feedback = jsonObj.optString("feedback", "").trim()
            return ParsedVerdict(
                passed = passed,
                summary = summary.ifEmpty { if (passed) "Step verified." else "Verification failed." },
                feedback = if (passed) "" else feedback.ifEmpty { summary },
            )
        }

        val trimmed = response.text.trim()
        PASS_PREFIX.matchEntire(trimmed)?.let { m ->
            val rest = m.groupValues[1].trim().ifEmpty { "Step verified." }
            return ParsedVerdict(passed = execOk, summary = rest, feedback = if (execOk) "" else rest)
        }
        FAIL_PREFIX.matchEntire(trimmed)?.let { m ->
            val rest = m.groupValues[1].trim().ifEmpty { "Step check failed." }
            return ParsedVerdict(passed = false, summary = rest, feedback = rest)
        }

        return if (execOk && trimmed.isNotEmpty() && !trimmed.contains("fail", ignoreCase = true)) {
            ParsedVerdict(passed = true, summary = trimmed.take(300))
        } else {
            val msg = trimmed.ifEmpty { "Verifier did not return a clear verdict." }
            ParsedVerdict(passed = false, summary = msg.take(300), feedback = msg.take(300))
        }
    }

    private fun extractPlanSteps(
        rawSteps: Any?,
        maxSteps: Int,
        idPrefix: String,
        depth: Int,
    ): List<AgentPlanStep> {
        val list = rawSteps as? List<*> ?: return emptyList()
        val parsed = ArrayList<AgentPlanStep>(maxSteps)
        for ((idx, item) in list.withIndex()) {
            if (parsed.size >= maxSteps) break
            val stepNum = parsed.size + 1
            val id = "$idPrefix$stepNum"
            when (item) {
                is Map<*, *> -> {
                    val title = item["title"]?.toString()?.trim().orEmpty()
                    val instructions = item["instructions"]?.toString()?.trim().orEmpty()
                    val check = item["check"]?.toString()?.trim().orEmpty()
                    val explicitCreatesApp = asBooleanOrNull(item["creates_app"])
                    val explicitNeedsCode = asBooleanOrNull(item["needs_code"])
                    val createsApp = explicitCreatesApp
                        ?: if (explicitNeedsCode == true) false else shouldInferMiniApp(title, instructions)
                    val needsCode = if (createsApp) false else (explicitNeedsCode ?: true)
                    if (title.isNotEmpty() || instructions.isNotEmpty()) {
                        parsed += AgentPlanStep(
                            id = id,
                            title = title.ifEmpty { "Step $id" }.take(64),
                            instructions = instructions.ifEmpty { title },
                            check = check.ifEmpty { "Verify step outputs and assertions." },
                            needsCode = needsCode,
                            depth = depth,
                            createsApp = createsApp,
                        )
                    }
                }
                is String -> {
                    val clean = item.trim()
                    if (clean.isNotEmpty()) {
                        parsed += AgentPlanStep(
                            id = id,
                            title = clean.take(48),
                            instructions = clean,
                            check = "Verify step outputs and assertions.",
                            needsCode = true,
                            depth = depth,
                        )
                    }
                }
                else -> Unit
            }
            if (idx > 10) break
        }
        return parsed
    }

    private fun extractJsonPlanSteps(
        text: String,
        maxSteps: Int,
        idPrefix: String,
        depth: Int,
    ): List<AgentPlanStep> {
        val obj = extractFirstJsonObject(text)
        val stepsArr = obj?.optJSONArray("steps") ?: extractFirstJsonArray(text) ?: return emptyList()
        val items = ArrayList<Any?>(stepsArr.length())
        for (i in 0 until stepsArr.length()) {
            val elem = stepsArr.opt(i)
            if (elem is JSONObject) {
                items += mapOf(
                    "title" to elem.optString("title", ""),
                    "instructions" to elem.optString("instructions", ""),
                    "check" to elem.optString("check", ""),
                    "needs_code" to if (elem.has("needs_code")) elem.opt("needs_code") else null,
                    "creates_app" to if (elem.has("creates_app")) elem.opt("creates_app") else null,
                )
            } else if (elem is String) {
                items += elem
            }
        }
        return extractPlanSteps(items, maxSteps, idPrefix, depth)
    }

    private fun findToolCall(response: AgentLlmResponse, expectedName: String): AgentToolCall? {
        response.toolCalls.firstOrNull { it.name == expectedName }?.let { return it }
        val target = normalizeToolName(expectedName)
        return response.toolCalls.firstOrNull { normalizeToolName(it.name) == target }
    }

    private fun shouldInferMiniApp(title: String, instructions: String): Boolean {
        val text = "$title $instructions".lowercase(Locale.ROOT)
        if (text.contains("python") || text.contains(".py") || text.contains("runstepcode") || text.contains("run_step_code") || text.contains("write_file")) {
            return false
        }
        if (text.contains("mini-app") || text.contains("mini app") || text.contains("webview")) {
            return true
        }
        val hasHtml = Regex("(?<!\\.)\\bhtml\\b").containsMatchIn(text)
        val hasUiNoun = Regex("\\b(?:app|widget|calculator|slider|sliders|ui|interactive|interface|page|game|canvas|button|touch|controls|demo)\\b")
            .containsMatchIn(text)
        return hasHtml && hasUiNoun
    }

    private fun stripMarkdownFence(text: String): String {
        val match = FENCED_CODE_BLOCK.find(text)
        return match?.groupValues?.get(1)?.trim() ?: text.trim()
    }

    private fun extractFirstJsonObject(text: String): JSONObject? {
        val candidate = stripMarkdownFence(text)
        val start = candidate.indexOf('{')
        val end = candidate.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return runCatching { JSONObject(candidate.substring(start, end + 1)) }.getOrNull()
    }

    private fun extractFirstJsonArray(text: String): JSONArray? {
        val candidate = stripMarkdownFence(text)
        val start = candidate.indexOf('[')
        val end = candidate.lastIndexOf(']')
        if (start < 0 || end <= start) return null
        return runCatching { JSONArray(candidate.substring(start, end + 1)) }.getOrNull()
    }

    private fun asBooleanOrNull(value: Any?): Boolean? = when (value) {
        is Boolean -> value
        is String -> when (value.trim().lowercase(Locale.ROOT)) {
            "true", "yes", "1" -> true
            "false", "no", "0" -> false
            else -> null
        }
        else -> null
    }
}
