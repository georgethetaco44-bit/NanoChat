package dev.nanochat.debug

import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.WindowManager
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.google.mlkit.genai.common.GenAiException
import com.google.mlkit.genai.prompt.Content
import com.google.mlkit.genai.prompt.GenerateContentRequest
import com.google.mlkit.genai.prompt.Generation
import com.google.mlkit.genai.prompt.GenerativeModel
import com.google.mlkit.genai.prompt.ModelPreference
import com.google.mlkit.genai.prompt.ModelReleaseStage
import com.google.mlkit.genai.prompt.content
import com.google.mlkit.genai.prompt.generationConfig
import com.google.mlkit.genai.prompt.modelConfig
import dev.nanochat.ai.NanoMode
import kotlinx.coroutines.launch
import kotlin.random.Random

/**
 * Debug-only context-window probe. For each target size it builds a haystack prompt with five
 * "locker code" needles at 5/25/50/75/95% depth, then checks (a) whether AICore accepts it and
 * (b) which needles the model can recall. Results go to logcat tag "CtxProbe".
 *
 *   adb shell am start -n dev.nanochat/.debug.ContextProbeActivity --es mode FULL --es sizes 1000,4000,8000
 */
class ContextProbeActivity : ComponentActivity() {
    private lateinit var out: TextView
    private var hard = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        out = TextView(this).apply { setPadding(32, 96, 32, 32); textSize = 11f }
        setContentView(ScrollView(this).apply { addView(out) })

        val parsed = NanoMode.parse(intent.getStringExtra("mode"))
        val sizes = (intent.getStringExtra("sizes") ?: "1000,2000,4000,6000,8000,12000,16000,24000,32000")
            .split(",").map { it.trim().toInt() }
        val bisect = intent.getBooleanExtra("bisect", true)
        hard = intent.getBooleanExtra("hard", false)

        lifecycleScope.launch { runProbe(parsed, sizes, bisect) }
    }

    private fun log(s: String) {
        Log.i(TAG, s)
        runOnUiThread { out.append(s + "\n") }
    }

    private suspend fun runProbe(parsed: NanoMode, sizes: List<Int>, bisect: Boolean) {
        val model = Generation.getClient(generationConfig {
            modelConfig = modelConfig {
                releaseStage = ModelReleaseStage.PREVIEW
                preference = if (parsed == NanoMode.FAST) ModelPreference.FAST else ModelPreference.FULL
            }
        })
        try {
            log("START mode=$parsed hard=$hard base=${runCatching { model.getBaseModelName() }.getOrNull()} " +
                "tokenLimit=${runCatching { model.getTokenLimit() }.getOrNull()}")
            runCatching { model.warmup() }

            var lastOk = 0
            var firstFail = Int.MAX_VALUE
            for (target in sizes) {
                val r = trial(model, target, maxOut = 48)
                if (r.accepted) lastOk = maxOf(lastOk, r.tokens) else firstFail = minOf(firstFail, r.tokens)
            }

            if (bisect && firstFail != Int.MAX_VALUE && lastOk < firstFail) {
                log("BISECT between $lastOk and $firstFail")
                var lo = lastOk
                var hi = firstFail
                while (hi - lo > 256) {
                    val mid = (lo + hi) / 2
                    val r = trial(model, mid, maxOut = 8)
                    if (r.accepted) lo = r.tokens else hi = r.tokens
                }
                log("HARD_LIMIT mode=$parsed lastAccepted=$lo firstRejected=$hi")
            }
            log("DONE mode=$parsed")
        } finally {
            model.close()
        }
    }

    private class Result(val tokens: Int, val accepted: Boolean)

    private suspend fun trial(model: GenerativeModel, target: Int, maxOut: Int): Result {
        // Code 9 = per-app quota exhausted; wait it out rather than recording a bogus failure.
        repeat(40) { attempt ->
            val r = trialOnce(model, target, maxOut)
            if (r != null) return r
            log("QUOTA wait (attempt ${attempt + 1}) before target=$target")
            kotlinx.coroutines.delay(30_000)
        }
        return Result(-1, false)
    }

    private suspend fun trialOnce(model: GenerativeModel, target: Int, maxOut: Int): Result? {
        val (request, tokens, expected) = try {
            buildCalibrated(model, target, maxOut)
        } catch (e: GenAiException) {
            if (e.errorCode == 9) return null
            throw e
        }
        val t0 = SystemClock.elapsedRealtime()
        return try {
            val resp = model.generateContent(request)
            val ms = SystemClock.elapsedRealtime() - t0
            val text = resp.candidates.firstOrNull()?.text.orEmpty()
            val hits = NEEDLES.mapIndexed { i, (_, key, _) ->
                Regex("""$key\s*[=:]\s*${expected[i]}\b""").containsMatchIn(text)
            }
            log("TRIAL target=$target tokens=$tokens OK ms=$ms recall=${hits.count { it }}/5 " +
                "byDepth=${NEEDLES.zip(hits).joinToString(" ") { (n, h) -> "${(n.first * 100).toInt()}%:${if (h) "Y" else "n"}" }} " +
                "reply=${text.replace("\n", " ").take(120)}")
            Result(tokens, true)
        } catch (e: GenAiException) {
            if (e.errorCode == 9) return null
            val ms = SystemClock.elapsedRealtime() - t0
            log("TRIAL target=$target tokens=$tokens FAIL ms=$ms code=${e.errorCode} aicore=${e.aiCoreErrorCode} msg=${e.message?.take(160)}")
            Result(tokens, false)
        } catch (e: Throwable) {
            log("TRIAL target=$target tokens=$tokens CRASH ${e::class.simpleName}: ${e.message?.take(160)}")
            Result(tokens, false)
        }
    }

    /** Builds a prompt whose countTokens total is close to [target]. */
    private suspend fun buildCalibrated(model: GenerativeModel, target: Int, maxOut: Int): Triple<GenerateContentRequest, Int, List<String>> {
        suspend fun count(req: GenerateContentRequest) =
            model.countTokens(req).totalTokens

        var n = (target / 22).coerceAtLeast(5)
        var (req, expected) = request(n, maxOut)
        var tokens = count(req)
        repeat(3) {
            if (tokens <= 0 || kotlin.math.abs(tokens - target) < target / 100 + 20) return Triple(req, tokens, expected)
            val base = count(request(0, maxOut).first).coerceAtLeast(0)
            val perEntry = (tokens - base).toDouble() / n
            n = ((target - base) / perEntry).toInt().coerceAtLeast(5)
            val next = request(n, maxOut)
            req = next.first
            expected = next.second
            tokens = count(req)
        }
        return Triple(req, tokens, expected)
    }

    private fun request(entries: Int, maxOut: Int): Pair<GenerateContentRequest, List<String>> {
        val rnd = Random(42)
        val needleAt = NEEDLES.associateBy { (f, _, _) -> (f * entries).toInt().coerceIn(0, maxOf(entries - 1, 0)) }
        val sb = StringBuilder("Below is a log of warehouse records. Read it carefully.\n\n")
        val counts = IntArray(entries)
        for (i in 0 until entries) {
            if (!hard) needleAt[i]?.let { (_, key, code) -> sb.append("NOTE: the code for locker $key is $code.\n") }
            counts[i] = rnd.nextInt(2, 999)
            sb.append("Record ").append(i + 1).append(": a ").append(COLORS.random(rnd)).append(' ')
                .append(ANIMALS.random(rnd)).append(" from ").append(CITIES.random(rnd)).append(" delivered ")
                .append(counts[i]).append(' ').append(OBJECTS.random(rnd)).append(" to bay ")
                .append(rnd.nextInt(1, 60)).append(".\n")
        }
        val expected = if (hard && entries > 0) {
            // Ask for the delivered quantity of specific records at each depth: pure positional retrieval.
            val idx = NEEDLES.map { (f, _, _) -> (f * entries).toInt().coerceIn(0, entries - 1) }
            sb.append("\nQuestion: how many items did each of these records deliver? ")
            NEEDLES.forEachIndexed { k, (_, key, _) -> sb.append("$key = Record ${idx[k] + 1}; ") }
            sb.append("\nAnswer only in the form A=<number>, B=<number>, C=<number>, D=<number>, E=<number>.")
            idx.map { counts[it].toString() }
        } else {
            if (entries == 0) NEEDLES.forEach { (_, key, code) -> sb.append("NOTE: the code for locker $key is $code.\n") }
            sb.append("\nQuestion: according to the NOTE lines in the log above, what are the codes for lockers ")
                .append("A, B, C, D and E? Answer only in the form A=####, B=####, C=####, D=####, E=####.")
            NEEDLES.map { it.third }
        }
        val prompt = sb.toString()
        val req = GenerateContentRequest.Builder(listOf(content(Content.Role.USER) { text(prompt) })).apply {
            temperature = 0f
            maxOutputTokens = maxOut
            enableThinking = false
        }.build()
        return req to expected
    }

    companion object {
        private const val TAG = "CtxProbe"
        private val NEEDLES = listOf(
            Triple(0.05, "A", "4821"), Triple(0.25, "B", "7390"), Triple(0.50, "C", "1564"),
            Triple(0.75, "D", "9037"), Triple(0.95, "E", "2618"),
        )
        private val COLORS = listOf("red", "blue", "green", "amber", "violet", "grey", "teal", "ochre", "white", "black")
        private val ANIMALS = listOf("fox", "heron", "otter", "badger", "lynx", "moose", "gecko", "crane", "yak", "seal")
        private val CITIES = listOf("Lisbon", "Osaka", "Quito", "Tromsø", "Nairobi", "Hobart", "Tbilisi", "Cusco", "Perth", "Oulu")
        private val OBJECTS = listOf("crates", "barrels", "sacks", "pallets", "drums", "boxes", "bales", "tins", "jars", "rolls")
    }
}
