package dev.nanochat.ai.sandbox

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Client-side manager for [PythonSandboxService] running in `:python_sandbox`.
 * Lazily binds on demand, serializes execution, and transparently respawns if killed on timeout.
 */
class AndroidPythonSandbox(private val context: Context) : CodeSandbox {

    private val appContext = context.applicationContext
    private val execMutex = Mutex()
    private val connLock = Any()
    private val requestCounter = AtomicLong(1L)
    private val pending = ConcurrentHashMap<Long, CompletableDeferred<String>>()

    private val replyThread = HandlerThread("PythonSandboxReplies").apply { start() }
    private val replyHandler = object : Handler(replyThread.looper) {
        override fun handleMessage(msg: Message) {
            if (msg.what != PythonSandboxService.MSG_RESULT) return
            val id = msg.data.getLong(PythonSandboxService.EXTRA_REQUEST_ID, -1L)
            val json = msg.data.getString(PythonSandboxService.EXTRA_RESPONSE_JSON).orEmpty()
            pending.remove(id)?.complete(json)
        }
    }
    private val replyMessenger = Messenger(replyHandler)

    private var boundConnection: ActiveConnection? = null

    override suspend fun execute(request: CodeExecutionRequest): CodeExecutionResult = execMutex.withLock {
        val startedAt = System.currentTimeMillis()
        val conn = try {
            ensureConnected()
        } catch (e: Exception) {
            return@withLock CodeExecutionResult(
                ok = false,
                error = e.message ?: "Unable to start Python sandbox service.",
                durationMs = System.currentTimeMillis() - startedAt,
            )
        }

        val requestId = requestCounter.getAndIncrement()
        val deferred = CompletableDeferred<String>()
        pending[requestId] = deferred

        val msg = Message.obtain(null, PythonSandboxService.MSG_EXECUTE).apply {
            replyTo = replyMessenger
            data = Bundle().apply {
                putLong(PythonSandboxService.EXTRA_REQUEST_ID, requestId)
                putString(PythonSandboxService.EXTRA_REQUEST_JSON, SandboxJsonCodec.encodeRequestJson(request))
                putLong(PythonSandboxService.EXTRA_TIMEOUT_MS, request.timeoutMs)
            }
        }

        try {
            conn.sendMessenger.send(msg)
        } catch (_: RemoteException) {
            pending.remove(requestId)
            resetConnection(conn)
            val elapsed = System.currentTimeMillis() - startedAt
            return@withLock CodeExecutionResult(
                ok = false,
                timedOut = true,
                error = "Python sandbox process disconnected and was reset.",
                durationMs = elapsed,
            )
        }

        val responseJson = try {
            withTimeoutOrNull(request.timeoutMs + CLIENT_TIMEOUT_GRACE_MS) {
                deferred.await()
            }
        } finally {
            pending.remove(requestId)
        }

        val elapsed = System.currentTimeMillis() - startedAt
        if (responseJson == null) {
            resetConnection(conn)
            return@withLock CodeExecutionResult(
                ok = false,
                timedOut = true,
                error = "Python execution timed out and the sandbox process was reset.",
                durationMs = elapsed,
            )
        }
        if (responseJson == DISCONNECTED_SENTINEL) {
            resetConnection(conn)
            return@withLock CodeExecutionResult(
                ok = false,
                timedOut = true,
                error = "Python sandbox process terminated and was reset.",
                durationMs = elapsed,
            )
        }

        return@withLock SandboxJsonCodec.decodeResultJson(responseJson)
    }

    override fun release() {
        val current = synchronized(connLock) {
            boundConnection.also { boundConnection = null }
        }
        if (current != null) {
            runCatching { appContext.unbindService(current.serviceConnection) }
        }
    }

    private suspend fun ensureConnected(): ActiveConnection {
        synchronized(connLock) {
            boundConnection?.takeIf { it.isAlive }?.let { return it }
        }

        return withContext(Dispatchers.Main.immediate) {
            synchronized(connLock) {
                boundConnection?.takeIf { it.isAlive }?.let { return@withContext it }
            }

            val connected = CompletableDeferred<Messenger>()
            lateinit var holder: ActiveConnection
            val sc = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                    if (service == null) {
                        connected.completeExceptionally(IllegalStateException("Null binder from PythonSandboxService"))
                        return
                    }
                    connected.complete(Messenger(service))
                }

                override fun onServiceDisconnected(name: ComponentName?) {
                    holder.isAlive = false
                    failPendingAndClear(holder)
                }

                override fun onBindingDied(name: ComponentName?) {
                    holder.isAlive = false
                    failPendingAndClear(holder)
                }
            }
            holder = ActiveConnection(sc)

            val intent = Intent(appContext, PythonSandboxService::class.java)
            val bound = appContext.bindService(intent, sc, Context.BIND_AUTO_CREATE)
            if (!bound) {
                runCatching { appContext.unbindService(sc) }
                throw IllegalStateException("bindService(PythonSandboxService) returned false")
            }

            val messenger = withTimeoutOrNull(BIND_TIMEOUT_MS) { connected.await() }
            if (messenger == null) {
                runCatching { appContext.unbindService(sc) }
                throw IllegalStateException("Timed out binding to PythonSandboxService")
            }

            holder.sendMessenger = messenger
            holder.isAlive = true
            synchronized(connLock) {
                boundConnection = holder
            }
            holder
        }
    }

    private fun failPendingAndClear(conn: ActiveConnection) {
        synchronized(connLock) {
            if (boundConnection === conn) {
                boundConnection = null
            }
        }
        for ((_, deferred) in pending) {
            deferred.complete(DISCONNECTED_SENTINEL)
        }
    }

    private fun resetConnection(conn: ActiveConnection) {
        conn.isAlive = false
        synchronized(connLock) {
            if (boundConnection === conn) {
                boundConnection = null
            }
        }
        runCatching { appContext.unbindService(conn.serviceConnection) }
    }

    private class ActiveConnection(val serviceConnection: ServiceConnection) {
        @Volatile
        var isAlive: Boolean = false
        lateinit var sendMessenger: Messenger
    }

    companion object {
        private const val BIND_TIMEOUT_MS = 5_000L
        private const val CLIENT_TIMEOUT_GRACE_MS = 3_000L
        private const val DISCONNECTED_SENTINEL = "__SANDBOX_DISCONNECTED__"
    }
}
