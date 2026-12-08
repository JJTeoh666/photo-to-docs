package com.jjteo.phototodocs.ai

import android.app.ActivityManager
import android.content.*
import android.os.*
import android.os.Process
import java.io.File
import java.io.IOException
import kotlinx.coroutines.*
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal class QwenWorkerFailure(val stage: String, message: String) : IOException(message)

/** Binder/control and watchdog stay responsive even when JNI blocks the worker thread. */
internal class QwenWorkerClient(private val app: Context) {
    suspend fun complete(model: LocalModelSpec, prompt: String, image: File?, limit: Int,
        status: (String) -> Unit, partial: (String) -> Unit): String {
        val manufacturer = if (Build.VERSION.SDK_INT >= 31) Build.SOC_MANUFACTURER else ""
        val gpu = image != null && QwenBackendPolicy.gpuVision(manufacturer, Build.HARDWARE)
        return withTimeoutOrNull(180_000) { try { request(model, prompt, image, limit, gpu, status, partial) }
        catch (failure: QwenWorkerFailure) {
            // A fresh CPU worker is safe only after an explicit accelerator-load failure, before generation began.
            if (gpu && failure.stage.startsWith("Loading")) request(model, prompt, image, limit, false, status, partial)
            else throw failure
        } } ?: throw QwenWorkerFailure("Timeout", "Qwen took too long. Its worker was reset. Try a tighter crop or smaller text selection. Your note is unchanged.")
    }

    internal suspend fun request(model: LocalModelSpec, prompt: String, image: File?, limit: Int, gpu: Boolean,
        status: (String) -> Unit, partial: (String) -> Unit): String = withContext(Dispatchers.Main.immediate) {
        val handler = Handler(Looper.getMainLooper())
        val watch = QwenWatchdog(SystemClock.elapsedRealtime())
        var worker: Messenger? = null
        var pid = -1
        var bound = false
        var connection: ServiceConnection? = null
        var tick: Runnable? = null
        try {
            suspendCancellableCoroutine { continuation ->
                fun failure(stage: String, message: String) {
                    if (continuation.isActive) continuation.resumeWithException(QwenWorkerFailure(stage, message))
                }
                lateinit var replies: Messenger
                replies = Messenger(Handler(Looper.getMainLooper()) { message ->
                    if (continuation.isActive) when (message.what) {
                        QwenWire.HELLO -> {
                            pid = message.arg1
                            if (pid <= 0 || pid == Process.myPid()) failure(watch.stage, "Could not start a separate Qwen worker.")
                            else {
                                status("Starting Qwen")
                                if (continuation.isActive) try { worker?.send(Message.obtain(null, QwenWire.RUN).apply {
                                    replyTo = replies
                                    data = Bundle().apply {
                                        putString("model", model.id); putString("prompt", prompt); putString("image", image?.path)
                                        putInt("limit", limit); putBoolean("gpu", gpu)
                                    }
                                }) } catch (_: RemoteException) { failure(watch.stage, "The Qwen worker stopped before reading the request. Try again.") }
                            }
                        }
                        QwenWire.PHASE -> watch.phase(message.data.getString("text").orEmpty(), SystemClock.elapsedRealtime())
                        QwenWire.PROGRESS -> {
                            watch.progress(message.arg1, SystemClock.elapsedRealtime())
                            message.data.getString("text")?.takeIf { it.isNotEmpty() }?.let(partial)
                        }
                        QwenWire.RESULT -> continuation.resume(message.data.getString("text").orEmpty())
                        QwenWire.ERROR -> failure(message.data.getString("stage").orEmpty(), message.data.getString("text").orEmpty())
                    }
                    true
                })
                connection = object : ServiceConnection {
                    override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                        if (!continuation.isActive) return
                        worker = Messenger(binder)
                        try { worker?.send(Message.obtain(null, QwenWire.HELLO).apply { replyTo = replies }) }
                        catch (_: RemoteException) { failure(watch.stage, "The Qwen worker could not connect. Try again.") }
                    }
                    override fun onServiceDisconnected(name: ComponentName) { failure(watch.stage, "Qwen stopped while ${watch.stage.lowercase()}. Try a smaller crop or choose the 0.8B model. Your note is unchanged.") }
                    override fun onNullBinding(name: ComponentName) { failure(watch.stage, "The Qwen worker could not start.") }
                    override fun onBindingDied(name: ComponentName) { onServiceDisconnected(name) }
                }
                tick = object : Runnable {
                    override fun run() {
                        if (!continuation.isActive) return
                        val now = SystemClock.elapsedRealtime()
                        status(watch.label(now))
                        if (watch.expired(now)) failure("Timeout", "Qwen timed out while ${watch.stage.lowercase()}. The local AI worker was reset. Try a tighter photo crop or smaller text selection. Your note is unchanged.")
                        else handler.postDelayed(this, 1000)
                    }
                }
                tick!!.run()
                try {
                    bound = app.bindService(Intent(app, QwenWorkerService::class.java), connection!!, Context.BIND_AUTO_CREATE)
                    if (!bound) failure(watch.stage, "The Qwen worker could not start. Reopen the app and try again.")
                } catch (error: Exception) { failure(watch.stage, "Could not start Qwen: ${error.message.orEmpty()}") }
            }
        } finally {
            withContext(NonCancellable) {
                tick?.let(handler::removeCallbacks)
                try { worker?.send(Message.obtain(null, QwenWire.STOP)) } catch (_: RemoteException) { }
                if (bound) connection?.let { runCatching { app.unbindService(it) } }
                val manager = app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
                fun owned(): Boolean = manager.runningAppProcesses?.any {
                    it.pid == pid && it.uid == Process.myUid() && it.processName == "${app.packageName}:qwen_worker"
                } == true
                if (pid > 0 && pid != Process.myPid() && owned()) {
                    Process.killProcess(pid)
                    val until = SystemClock.elapsedRealtime() + 3000
                    while (owned() && SystemClock.elapsedRealtime() < until) delay(25)
                    if (owned()) throw IOException("Qwen could not reset its worker. Reopen the app before trying again.")
                }
            }
        }
    }
}
