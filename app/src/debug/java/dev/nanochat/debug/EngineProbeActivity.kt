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
import dev.nanochat.ai.GenerationOptions
import dev.nanochat.ai.NanoMode
import dev.nanochat.ai.Role
import dev.nanochat.ai.Turn
import dev.nanochat.ai.WebSource
import dev.nanochat.ai.search.WebSearch
import dev.nanochat.container
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream

/**
 * Debug-only end-to-end check of NanoEngine with a fake web search and an image turn.
 *   adb shell am start -n dev.nanochat/.debug.EngineProbeActivity
 * Logs to tag "EngineProbe".
 */
class EngineProbeActivity : ComponentActivity() {
    private lateinit var out: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        out = TextView(this).apply { setPadding(32, 96, 32, 32); textSize = 11f }
        setContentView(ScrollView(this).apply { addView(out) })
        lifecycleScope.launch {
            val engine = container.engine
            val fake = object : WebSearch {
                override suspend fun search(query: String): List<WebSource> {
                    log("  [fake search] query='$query'")
                    return listOf(
                        WebSource("Oslo weather now", "https://example.com/oslo", "Oslo: light rain, 7 degrees Celsius, wind 12 km/h from the west."),
                        WebSource("Oslo forecast", "https://example.com/forecast", "Rain easing tonight; tomorrow cloudy, 9 degrees."),
                    )
                }
            }
            val img = File(cacheDir, "probe.jpg").also { f ->
                val b = Bitmap.createBitmap(600, 400, Bitmap.Config.ARGB_8888)
                Canvas(b).apply {
                    drawColor(Color.WHITE)
                    drawText("RED 913", 60f, 220f, Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 120f; color = Color.RED })
                }
                FileOutputStream(f).use { b.compress(Bitmap.CompressFormat.JPEG, 90, it) }
            }
            try {
                for (mode in listOf(NanoMode.FAST, NanoMode.FULL)) {
                    for (thinking in listOf(false, true)) {
                        run("[$mode think=$thinking] web", engine, mode, thinking, listOf(Turn(Role.USER, "What's the weather in Oslo right now?")), fake)
                    }
                    run("[$mode] no-tool question with web on", engine, mode, false, listOf(Turn(Role.USER, "What is 12 times 12?")), fake)
                    run("[$mode] image", engine, mode, false, listOf(Turn(Role.USER, "What text is in this image?", listOf(img.absolutePath))), null)
                }
                log("ALL DONE")
            } finally {
                runCatching { img.delete() }
            }
        }
    }

    private suspend fun run(name: String, engine: dev.nanochat.ai.NanoEngine, mode: NanoMode, thinking: Boolean, turns: List<Turn>, search: WebSearch?) {
        val t0 = System.currentTimeMillis()
        var last: dev.nanochat.ai.ChatSnapshot? = null
        var activities = mutableListOf<String>()
        try {
            engine.stream(turns, GenerationOptions(mode, thinking, maxOutputTokens = 200), preferPreview = true, search = search).collect {
                last = it
                it.activity?.let { a -> if (activities.lastOrNull() != a) activities += a }
            }
            log("$name -> text='${last?.text?.replace("\n", " ")?.take(200)}' sources=${last?.sources?.size} query=${last?.searchQuery} activities=$activities " +
                "thoughts=${last?.thoughts?.length} (${System.currentTimeMillis() - t0} ms)")
        } catch (e: Throwable) {
            log("$name -> ERROR ${e::class.simpleName}: ${e.message?.take(200)} (${System.currentTimeMillis() - t0} ms)")
        }
    }

    private fun log(s: String) {
        Log.i("EngineProbe", s)
        runOnUiThread { out.append(s + "\n") }
    }
}
