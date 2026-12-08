package dev.nanochat.ai.sandbox

import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.util.Log
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Isolated-process Android Service (`:python_sandbox`) hosting Chaquopy Python 3.14.
 * Runs each snippet on a single worker thread guarded by a hard-kill watchdog timer.
 */
class PythonSandboxService : Service() {

    private val executeExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "PythonSandboxExec").apply { isDaemon = true }
    }

    private val watchdogExecutor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "PythonSandboxWatchdog").apply { isDaemon = true }
    }

    private val incomingHandler = object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(msg: Message) {
            if (msg.what != MSG_EXECUTE) {
                super.handleMessage(msg)
                return
            }
            val data = msg.data
            val requestId = data.getLong(EXTRA_REQUEST_ID, -1L)
            val requestJson = data.getString(EXTRA_REQUEST_JSON).orEmpty()
            val timeoutMs = data.getLong(EXTRA_TIMEOUT_MS, CodeExecutionRequest.DEFAULT_TIMEOUT_MS)
                .coerceAtLeast(100L)
            val replyTo = msg.replyTo

            executeExecutor.execute {
                val responseJson = executeWithWatchdog(requestJson, timeoutMs)
                if (replyTo != null) {
                    val reply = Message.obtain(null, MSG_RESULT).apply {
                        this.data = Bundle().apply {
                            putLong(EXTRA_REQUEST_ID, requestId)
                            putString(EXTRA_RESPONSE_JSON, responseJson)
                        }
                    }
                    runCatching { replyTo.send(reply) }
                        .onFailure { Log.w(TAG, "Failed to send sandbox reply", it) }
                }
            }
        }
    }

    private val messenger = Messenger(incomingHandler)

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    override fun onDestroy() {
        watchdogExecutor.shutdownNow()
        executeExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun executeWithWatchdog(requestJson: String, timeoutMs: Long): String {
        val watchdogTask = watchdogExecutor.schedule(
            {
                Log.w(TAG, "Watchdog triggered after ${timeoutMs + WATCHDOG_GRACE_MS} ms; killing :python_sandbox")
                Process.killProcess(Process.myPid())
            },
            timeoutMs + WATCHDOG_GRACE_MS,
            TimeUnit.MILLISECONDS,
        )
        return try {
            if (!Python.isStarted()) {
                Python.start(AndroidPlatform(applicationContext))
            }
            Python.getInstance()
                .getModule("sandbox_runner")
                .callAttr("run_code_json", requestJson)
                .toString()
        } catch (t: Throwable) {
            Log.e(TAG, "Sandbox execution failed", t)
            """{"ok":false,"stdout":"","stderr":"","result":null,"error":"Sandbox failure: ${escapeJson(t.message ?: t.javaClass.simpleName)}","timed_out":false,"truncated":false,"duration_ms":0}"""
        } finally {
            watchdogTask.cancel(false)
        }
    }

    private fun escapeJson(text: String): String =
        text.replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\n", "\\n")
            .replace("\r", "\\r")

    companion object {
        private const val TAG = "PythonSandboxService"
        private const val WATCHDOG_GRACE_MS = 1_500L

        const val MSG_EXECUTE = 1
        const val MSG_RESULT = 2

        const val EXTRA_REQUEST_ID = "request_id"
        const val EXTRA_REQUEST_JSON = "request_json"
        const val EXTRA_TIMEOUT_MS = "timeout_ms"
        const val EXTRA_RESPONSE_JSON = "response_json"
    }
}
