package dev.nanochat.debug

import android.net.Uri
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import dev.nanochat.ai.NanoMode
import dev.nanochat.container
import kotlinx.coroutines.launch
import java.io.File

/**
 * Debug-only: imports files from /sdcard/Download/probe/ via AttachmentStore and sends them through
 * ChatGenerator into a new conversation. Extras: mode (FAST|FULL), q (question).
 * Logs to tag "AttachProbe".
 */
class AttachProbeActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val mode = NanoMode.parse(intent.getStringExtra("mode") ?: "FULL")
        val q = intent.getStringExtra("q") ?: ""
        val dir = File(intent.getStringExtra("dir") ?: "/sdcard/Download/probe")
        val del = intent.getStringExtra("delete")
        if (del != null) {
            lifecycleScope.launch {
                del.split(",").mapNotNull { it.trim().toLongOrNull() }.forEach { container.repo.delete(it) }
                Log.i(TAG, "DELETED $del")
                finish()
            }
            return
        }
        lifecycleScope.launch {
            val c = container
            val budget = dev.nanochat.ai.PromptFormat.documentCharBudget(mode.historyCap)
            val files = dir.listFiles().orEmpty().sortedBy { it.name }
            if (files.isEmpty()) {
                Log.i(TAG, "No files found in ${dir.absolutePath}")
                finish()
                return@launch
            }
            val atts = mutableListOf<dev.nanochat.data.AttachmentEntity>()
            for (f in files) {
                try {
                    val r = c.attachments.import(Uri.fromFile(f), budget)
                    r.forEach { Log.i(TAG, "IMPORT ${f.name} -> kind=${it.kind} name=${it.name} textLen=${it.text?.length} truncated=${it.truncated} path=${it.path}") }
                    atts += r
                } catch (e: Exception) {
                    Log.i(TAG, "IMPORT ${f.name} FAILED ${e.message}")
                }
            }
            val id = c.repo.create(q.ifBlank { "attachment test" }, mode, false, false)
            c.generator.send(id, q, atts) {}
            val msgs = c.repo.messagesOnce(id)
            msgs.forEach { Log.i(TAG, "MSG ${it.message.role} atts=${it.attachments.size} status=${it.message.status} err=${it.message.error} text='${it.message.text.replace("\n", " ").take(400)}'") }
            Log.i(TAG, "DONE conv=$id")
            finish()
        }
    }

    private companion object { const val TAG = "AttachProbe" }
}
