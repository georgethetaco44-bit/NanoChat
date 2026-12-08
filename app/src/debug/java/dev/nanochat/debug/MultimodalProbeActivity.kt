package dev.nanochat.debug

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Bundle
import android.util.Log
import android.view.WindowManager
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.google.mlkit.genai.common.FunctionArgValue
import com.google.mlkit.genai.common.GenAiException
import com.google.mlkit.genai.prompt.Content
import com.google.mlkit.genai.prompt.Feature
import com.google.mlkit.genai.prompt.FunctionCallPart
import com.google.mlkit.genai.prompt.FunctionResponsePart
import com.google.mlkit.genai.prompt.GenerateContentRequest
import com.google.mlkit.genai.prompt.Generation
import com.google.mlkit.genai.prompt.GenerativeModel
import com.google.mlkit.genai.prompt.ModelPreference
import com.google.mlkit.genai.prompt.ModelReleaseStage
import com.google.mlkit.genai.prompt.content
import com.google.mlkit.genai.prompt.generationConfig
import com.google.mlkit.genai.prompt.modelConfig
import com.google.mlkit.genai.schema.tools.FunctionDeclaration
import com.google.mlkit.genai.schema.tools.FunctionSchema
import com.google.mlkit.genai.schema.tools.FunctionType
import com.google.mlkit.genai.speechrecognition.SpeechRecognition
import com.google.mlkit.genai.speechrecognition.SpeechRecognizerOptions
import com.google.mlkit.genai.speechrecognition.speechRecognizerOptions
import dev.nanochat.ai.NanoMode
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * Debug-only probe for multimodal features: images, function calling, speech status.
 *   adb shell am start -n dev.nanochat/.debug.MultimodalProbeActivity --es mode FULL
 * Logs to tag "MMProbe".
 */
class MultimodalProbeActivity : ComponentActivity() {
    private lateinit var out: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        out = TextView(this).apply { setPadding(32, 96, 32, 32); textSize = 11f }
        setContentView(ScrollView(this).apply { addView(out) })
        val modes = (intent.getStringExtra("mode") ?: "FAST,FULL").split(",")
        lifecycleScope.launch {
            probeSpeech()
            modes.forEach { probe(it.trim()) }
            log("ALL DONE")
        }
    }

    private fun log(s: String) {
        Log.i(TAG, s)
        runOnUiThread { out.append(s + "\n") }
    }

    private suspend fun probeSpeech() {
        for ((name, mode) in listOf("ADVANCED" to SpeechRecognizerOptions.Mode.MODE_ADVANCED, "BASIC" to SpeechRecognizerOptions.Mode.MODE_BASIC)) {
            try {
                SpeechRecognition.getClient(speechRecognizerOptions {
                    locale = Locale.getDefault()
                    preferredMode = mode
                }).use { r ->
                    log("SPEECH $name status=${r.checkStatus()} (0=UNAVAILABLE 1=DOWNLOADABLE 2=DOWNLOADING 3=AVAILABLE)")
                }
            } catch (e: Throwable) {
                log("SPEECH $name ERROR ${e::class.simpleName}: ${e.message?.take(200)}")
            }
        }
    }

    private suspend fun probe(mode: String) {
        val parsed = NanoMode.parse(mode)
        val model = Generation.getClient(generationConfig {
            modelConfig = modelConfig {
                releaseStage = ModelReleaseStage.PREVIEW
                preference = if (parsed == NanoMode.FAST) ModelPreference.FAST else ModelPreference.FULL
            }
        })
        try {
            val features = runCatching { model.getAvailableFeatures() }.getOrNull()
            log("[$mode] base=${runCatching { model.getBaseModelName() }.getOrNull()} features=$features " +
                "(SYSTEM_PROMPT=${Feature.SYSTEM_PROMPT} THINKING=${Feature.THINKING_MODE} PREFIX=${Feature.PREFIX_CACHING} " +
                "STRUCT=${Feature.STRUCTURED_OUTPUT} FUNC=${Feature.FUNCTION_CALLING})")
            runCatching { model.warmup() }

            // Images: read text, token cost, and count limit.
            val bmp512 = textBitmap("BLUE 742", 512)
            val bmp1024 = textBitmap("BLUE 742", 1024)
            step("[$mode] tokens text-only") {
                model.countTokens(req(listOf(userText("Hello")))).totalTokens.toString()
            }
            step("[$mode] tokens +1 image 512") {
                model.countTokens(req(listOf(userImgs(listOf(bmp512), "Hello")))).totalTokens.toString()
            }
            step("[$mode] tokens +1 image 1024") {
                model.countTokens(req(listOf(userImgs(listOf(bmp1024), "Hello")))).totalTokens.toString()
            }
            step("[$mode] read image 512") {
                gen(model, req(listOf(userImgs(listOf(bmp512), "What text is written in this image? Reply with just the text."))))
            }
            step("[$mode] read image 1024") {
                gen(model, req(listOf(userImgs(listOf(bmp1024), "What text is written in this image? Reply with just the text."))))
            }
            for (n in listOf(3, 5)) {
                val imgs = (1..n).map { textBitmap("IMG $it", 512) }
                step("[$mode] $n images") {
                    val tok = model.countTokens(req(listOf(userImgs(imgs, "List the labels of the images in order, comma separated.")))).totalTokens
                    "tokens=$tok " + gen(model, req(listOf(userImgs(imgs, "List the labels of the images in order, comma separated."))))
                }
            }

            // Function calling.
            val tool = FunctionDeclaration(
                "webSearch",
                "Search the web for current information. Use for news, weather, prices and recent events.",
                FunctionSchema(
                    FunctionType.OBJECT,
                    null,
                    mapOf("query" to FunctionSchema(FunctionType.STRING, "The search query")),
                    listOf("query"),
                ),
            )
            for (thinking in listOf(false, true)) {
                val q = userText("What's the weather in Oslo right now?")
                step("[$mode] func call think=$thinking (generateContent)") {
                    val r = model.generateContent(req(listOf(q), tool, thinking))
                    val c = r.candidates.firstOrNull()
                    "text='${c?.text?.take(80)}' calls=${c?.functionCalls?.map { it.name to it.arguments.mapValues { (_, v) -> (v as? FunctionArgValue.StringValue)?.value } }} finish=${c?.finishReason}"
                }
                step("[$mode] func call think=$thinking (stream)") {
                    val chunks = model.generateContentStream(req(listOf(q), tool, thinking)).toList()
                    val calls = chunks.flatMap { it.candidates.firstOrNull()?.functionCalls.orEmpty() }
                    "chunks=${chunks.size} text='${chunks.joinToString("") { it.candidates.firstOrNull()?.text.orEmpty() }.take(80)}' calls=${calls.map { it.name }}"
                }
                step("[$mode] func response think=$thinking") {
                    val first = model.generateContent(req(listOf(q), tool, thinking)).candidates.firstOrNull()?.functionCalls?.firstOrNull()
                        ?: return@step "no function call to answer"
                    val history = listOf(
                        q,
                        content(Content.Role.MODEL) { addPart(FunctionCallPart(first)) },
                        content(Content.Role.USER) {
                            addPart(FunctionResponsePart(first.id, first.name, mapOf(
                                "results" to listOf(mapOf("title" to "Oslo weather", "url" to "https://example.com",
                                    "snippet" to "Oslo: light rain, 7 degrees Celsius, wind 12 km/h from the west.")),
                            )))
                        },
                    )
                    gen(model, req(history, tool, thinking))
                }
            }
            log("[$mode] DONE")
        } finally {
            model.close()
        }
    }

    private suspend fun step(name: String, block: suspend () -> String) {
        val t0 = System.currentTimeMillis()
        val r = try { block() } catch (e: GenAiException) {
            "GenAiException code=${e.errorCode} aicore=${e.aiCoreErrorCode} ${e.message?.take(160)}"
        } catch (e: Throwable) {
            "${e::class.simpleName}: ${e.message?.take(160)}"
        }
        log("$name -> $r  (${System.currentTimeMillis() - t0} ms)")
    }

    private suspend fun gen(model: GenerativeModel, request: GenerateContentRequest): String {
        val r = model.generateContent(request)
        val c = r.candidates.firstOrNull()
        return "'${c?.text?.replace("\n", " ")?.take(160)}' calls=${c?.functionCalls?.size}"
    }

    private fun userText(t: String) = content(Content.Role.USER) { text(t) }
    private fun userImgs(imgs: List<Bitmap>, t: String) = content(Content.Role.USER) {
        imgs.forEach { image(it) }
        text(t)
    }

    private fun req(contents: List<Content>, tool: FunctionDeclaration? = null, thinking: Boolean = false) =
        GenerateContentRequest.Builder(contents).apply {
            temperature = 0f
            maxOutputTokens = 96
            enableThinking = thinking
            tool?.let { setTools(listOf(it)) }
        }.build()

    private fun textBitmap(label: String, size: Int): Bitmap {
        val b = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        c.drawColor(Color.WHITE)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = size / 5f
            textAlign = Paint.Align.CENTER
        }
        c.drawText(label, size / 2f, size / 2f, p)
        return b
    }

    companion object { private const val TAG = "MMProbe" }
}
