package dev.nanochat.debug

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.appfunctions.AppFunctionManager
import androidx.appfunctions.AppFunctionSearchSpec
import androidx.lifecycle.lifecycleScope
import com.google.mlkit.genai.common.FeatureStatus
import dev.nanochat.ai.GenerationOptions
import dev.nanochat.ai.NanoMode
import dev.nanochat.ai.Role
import dev.nanochat.ai.Turn
import dev.nanochat.ai.embeddings.SemanticRetriever
import dev.nanochat.ai.tools.CalculatorTool
import dev.nanochat.ai.tools.DateTimeTool
import dev.nanochat.ai.tools.ToolRegistry
import dev.nanochat.ai.wiki.WikiStatus
import dev.nanochat.appfunctions.ConversationSource
import dev.nanochat.appfunctions.NanoChatAppFunctionDelegate
import dev.nanochat.appfunctions.SavedMiniAppSource
import dev.nanochat.appfunctions.WikiArticleSource
import dev.nanochat.appfunctions.WikiHitSource
import dev.nanochat.container
import dev.nanochat.data.MlKitBitmapTextRecognizer
import kotlin.system.measureTimeMillis
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Debug-only on-device verification of all ML Kit & AppFunctions upgrades:
 *  1. Android AppFunctions platform discovery + [NanoChatAppFunctionDelegate]
 *  2. ML Kit GenAI Neural TTS voice discovery & status
 *  3. Play Services ML Kit OCR on a rendered synthetic document bitmap
 *  4. ML Kit GenAI Embeddings (EmbeddingGemma) status & cosine ordering
 *  5. ML Kit Prompt API `FULL` prefix caching + `camelCase` tool call
 *
 * Launch:
 *   adb shell am start -n dev.nanochat/.debug.MlKitUpgradeProbeActivity
 */
class MlKitUpgradeProbeActivity : ComponentActivity() {
    private lateinit var out: TextView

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
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            addView(out)
        }
        root.addView(scroll)
        setContentView(root)

        lifecycleScope.launch {
            fun log(line: String) {
                Log.i(TAG, line)
                out.append(line + "\n")
            }

            try {
                runStage1AppFunctions(::log)
                runStage2NeuralTts(::log)
                runStage3Ocr(::log)
                runStage4Embeddings(::log)
                runStage5PrefixCacheAndTools(::log)
                log("ALL DONE")
            } catch (t: Throwable) {
                Log.e(TAG, "FATAL", t)
                out.append("FATAL: ${t::class.java.simpleName}: ${t.message}\n")
                out.append("ALL DONE\n")
            }
        }
    }

    @SuppressLint("NewApi")
    private suspend fun runStage1AppFunctions(log: (String) -> Unit) {
        val manager = AppFunctionManager.getInstance(this)
        val discoveredIds = if (manager != null) {
            withTimeoutOrNull(4_000L) {
                runCatching {
                    manager.searchAppFunctions(
                        AppFunctionSearchSpec(packageNames = setOf(packageName)),
                    ).map { it.id }
                }.getOrElse { listOf("searchError:${it::class.java.simpleName}:${it.message}") }
            } ?: listOf("timeout")
        } else {
            emptyList()
        }

        val c = container
        val delegate = NanoChatAppFunctionDelegate(
            isBiometricLockEnabled = {
                withContext(Dispatchers.IO) { c.settings.current().biometricLockEnabled }
            },
            queryConversations = { q, limit ->
                withContext(Dispatchers.IO) {
                    val flow = if (q.isBlank()) c.repo.conversations else c.repo.search(q)
                    flow.first().take(limit).map {
                        ConversationSource(it.id, it.title, it.preview, it.updatedAt)
                    }
                }
            },
            querySavedMiniApps = { limit ->
                withContext(Dispatchers.IO) {
                    c.savedMiniApps.apps.value.take(limit).map {
                        SavedMiniAppSource(it.id, it.title, it.updatedAt)
                    }
                }
            },
            ensureWikiAvailable = {
                withContext(Dispatchers.IO) {
                    if (!c.wiki.isAvailable && c.wiki.status.value is WikiStatus.NotInstalled) {
                        c.wiki.refresh()
                    }
                    c.wiki.isAvailable
                }
            },
            searchWiki = { q, limit ->
                withContext(Dispatchers.IO) {
                    c.wiki.search(q, limit).map { WikiHitSource(it.title, it.snippet) }
                }
            },
            readWikiArticle = { title, maxChars ->
                withContext(Dispatchers.IO) {
                    c.wiki.readArticle(title, null, 0, maxChars)?.let {
                        WikiArticleSource(it.title, it.content, it.hasMore)
                    }
                }
            },
            generateReply = { prompt ->
                val s = c.settings.current()
                c.engine.generateOnce(
                    history = listOf(Turn(Role.USER, prompt)),
                    options = GenerationOptions(mode = NanoMode.FAST, thinking = false, maxOutputTokens = 256),
                    preferPreview = s.preferPreview,
                ).text
            },
        )
        val convs = delegate.searchConversations("", 3)
        val apps = delegate.listSavedMiniApps(5)
        val wiki = delegate.searchOfflineWiki("Android", 2)
        log(
            "1.AppFunctions sdk=${Build.VERSION.SDK_INT} managerNonNull=${manager != null} " +
                "discoveredCount=${discoveredIds.size} discovered=${discoveredIds.joinToString(",")} " +
                "convResp=[locked=${convs.locked}, count=${convs.matches.size}] " +
                "appsResp=[locked=${apps.locked}, count=${apps.apps.size}] " +
                "wikiResp=[avail=${wiki.available}, count=${wiki.matches.size}]",
        )
    }

    private suspend fun runStage2NeuralTts(log: (String) -> Unit) {
        val voices = container.voiceOutput.availableVoices()
        val neural = voices.filter { it.name.startsWith("genai:") }
        val platform = voices.filterNot { it.name.startsWith("genai:") }
        val availNeural = neural.count { it.status == FeatureStatus.AVAILABLE }
        val dlNeural = neural.count { it.status == FeatureStatus.DOWNLOADABLE }
        val sample = neural.take(4).joinToString(" | ") { "${it.name}(st=${it.status})" }
        log(
            "2.NeuralTTS total=${voices.size} neural=${neural.size} (avail=$availNeural, downloadable=$dlNeural) " +
                "platform=${platform.size} sample=[$sample]",
        )
    }

    private suspend fun runStage3Ocr(log: (String) -> Unit) {
        val bmp = Bitmap.createBitmap(960, 220, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bmp)
            canvas.drawColor(Color.WHITE)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.BLACK
                textSize = 54f
            }
            canvas.drawText("NanoChat OCR Check 2026", 48f, 128f, paint)
            val recognized = withContext(Dispatchers.IO) {
                MlKitBitmapTextRecognizer().use { it.recognize(bmp) }
            }.orEmpty().trim().replace('\n', ' ')
            val matched = recognized.contains("NanoChat", ignoreCase = true) &&
                recognized.contains("2026")
            log("3.PdfOcr matched=$matched text=\"$recognized\"")
        } finally {
            bmp.recycle()
        }
    }

    private suspend fun runStage4Embeddings(log: (String) -> Unit) {
        val client = container.embeddingClient
        val initialSummary = client.statusSummary()
        val initialStatus = client.status()
        var ready = initialStatus.available
        var afterAction = initialSummary
        if (!ready && initialStatus.status == FeatureStatus.DOWNLOADABLE) {
            val downloaded = withTimeoutOrNull(45_000L) { client.downloadAndWarmup() } ?: false
            ready = downloaded && client.isReady()
            afterAction = client.statusSummary()
        }
        if (ready) {
            val a = client.embedSimilarity("golden retriever puppy")
            val b = client.embedSimilarity("friendly young dog")
            val cVec = client.embedSimilarity("quadratic matrix eigenvalue decomposition")
            if (a != null && b != null && cVec != null) {
                val simRelated = SemanticRetriever.cosineSimilarity(a, b)
                val simUnrelated = SemanticRetriever.cosineSimilarity(a, cVec)
                val orderedOk = simRelated > simUnrelated
                log(
                    "4.Embeddings status=\"$afterAction\" orderedOk=$orderedOk " +
                        "simRelated=${"%.4f".format(simRelated)} simUnrelated=${"%.4f".format(simUnrelated)} dim=${a.size}",
                )
                return
            }
        }
        log("4.Embeddings initial=\"$initialSummary\" after=\"$afterAction\" ready=$ready")
    }

    private suspend fun runStage5PrefixCacheAndTools(log: (String) -> Unit) {
        val engine = container.engine
        val preferPreview = container.settings.current().preferPreview
        val infoFull = engine.info(NanoMode.FULL, preferPreview)
        val infoFast = engine.info(NanoMode.FAST, preferPreview)
        log(
            "5a.EngineInfo FULL[ch=${infoFull.channel} base=${infoFull.baseModelName} " +
                "ready=${infoFull.isReady} fc=${infoFull.functionCallingAvailable} thinking=${infoFull.thinkingAvailable} " +
                "prefixCache=${infoFull.prefixCachingAvailable}] " +
                "FAST[ch=${infoFast.channel} base=${infoFast.baseModelName} " +
                "ready=${infoFast.isReady} fc=${infoFast.functionCallingAvailable} thinking=${infoFast.thinkingAvailable} " +
                "prefixCache=${infoFast.prefixCachingAvailable}]",
        )
        if (!infoFull.isReady) {
            log("5b.Skipped live inference: FULL model not ready")
            return
        }

        // Test camelCase tool calling
        var toolAnswer = ""
        var toolActivity: String? = null
        var toolErr = ""
        val registry = ToolRegistry(listOf(CalculatorTool(), DateTimeTool()))
        val toolMs = measureTimeMillis {
            try {
                withTimeoutOrNull(45_000L) {
                    engine.stream(
                        history = listOf(
                            Turn(
                                Role.USER,
                                "Use the calculate tool to compute (17 * 23) + 9 and reply with only the number.",
                            ),
                        ),
                        options = GenerationOptions(
                            mode = NanoMode.FULL,
                            thinking = false,
                            temperature = 0f,
                            maxOutputTokens = 128,
                        ),
                        preferPreview = preferPreview,
                        tools = registry,
                    ).collect { snap ->
                        if (snap.activity != null) toolActivity = snap.activity
                        if (snap.text.isNotEmpty()) toolAnswer = snap.text
                    }
                }
            } catch (t: Throwable) {
                toolErr = "${t::class.java.simpleName}: ${t.message}"
            }
        }
        log(
            "5b.CamelCaseTool toolMs=$toolMs activity=\"${toolActivity.orEmpty()}\" " +
                "answer=\"${toolAnswer.trim().take(120)}\" err=\"$toolErr\"",
        )

        // Test text-only FULL Prefix Caching cold vs warm
        val sharedSystemPrompt = buildString {
            append("## Reference Architecture\n")
            repeat(18) { i ->
                append("Rule ${i + 1}: NanoChat processes all user messages locally via Android AICore without external cloud telemetry. ")
            }
            append("\nAnswer in one short sentence.")
        }
        var coldReply = ""
        var coldErr = ""
        val coldMs = measureTimeMillis {
            try {
                withTimeoutOrNull(45_000L) {
                    engine.stream(
                        history = listOf(Turn(Role.USER, "Does NanoChat send chat messages to external cloud servers?")),
                        options = GenerationOptions(
                            mode = NanoMode.FULL,
                            thinking = false,
                            systemPrompt = sharedSystemPrompt,
                            temperature = 0.2f,
                            maxOutputTokens = 96,
                            enablePrefixCaching = true,
                        ),
                        preferPreview = preferPreview,
                    ).collect { snap ->
                        if (snap.text.isNotEmpty()) coldReply = snap.text
                    }
                }
            } catch (t: Throwable) {
                coldErr = "${t::class.java.simpleName}: ${t.message}"
            }
        }
        var warmReply = ""
        var warmErr = ""
        val warmMs = measureTimeMillis {
            try {
                withTimeoutOrNull(45_000L) {
                    engine.stream(
                        history = listOf(Turn(Role.USER, "Which Android system service runs Gemini Nano for NanoChat?")),
                        options = GenerationOptions(
                            mode = NanoMode.FULL,
                            thinking = false,
                            systemPrompt = sharedSystemPrompt,
                            temperature = 0.2f,
                            maxOutputTokens = 96,
                            enablePrefixCaching = true,
                        ),
                        preferPreview = preferPreview,
                    ).collect { snap ->
                        if (snap.text.isNotEmpty()) warmReply = snap.text
                    }
                }
            } catch (t: Throwable) {
                warmErr = "${t::class.java.simpleName}: ${t.message}"
            }
        }
        log(
            "5c.PrefixCache coldMs=$coldMs warmMs=$warmMs " +
                "coldLen=${coldReply.trim().length} warmLen=${warmReply.trim().length} " +
                "warm=\"${warmReply.trim().take(100)}\" coldErr=\"$coldErr\" warmErr=\"$warmErr\"",
        )
    }

    companion object {
        private const val TAG = "MlKitUpgradeProbe"
    }
}
