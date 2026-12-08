package com.jjteo.phototodocs.ai

import android.app.Service
import android.content.Intent
import android.os.*
import android.os.Message
import android.os.Process
import com.google.ai.edge.litertlm.*
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** This process owns JNI for one request. It can be killed without closing a live native session. */
class QwenWorkerService : Service() {
    private val executor = Executors.newSingleThreadExecutor()
    private var started = false
    private val messenger = Messenger(Handler(Looper.getMainLooper()) { message ->
        when (message.what) {
            QwenWire.HELLO -> message.replyTo?.send(Message.obtain(null, QwenWire.HELLO).apply {
                arg1 = Process.myPid()
            })
            QwenWire.STOP -> terminate()
            QwenWire.RUN -> if (!started) {
                started = true
                val callback = message.replyTo
                val data = message.data
                if (callback != null) executor.execute { infer(data, callback) }
            }
        }
        true
    })
    override fun onBind(intent: Intent): IBinder = messenger.binder
    override fun onUnbind(intent: Intent): Boolean { terminate(); return false }
    private fun terminate() {
        // Never terminate the note/UI process if a manifest configuration is accidentally changed.
        val name = if (Build.VERSION.SDK_INT >= 28) android.app.Application.getProcessName()
            else (getSystemService(ACTIVITY_SERVICE) as android.app.ActivityManager).runningAppProcesses?.firstOrNull { it.pid == Process.myPid() }?.processName
        if (name == "$packageName:qwen_worker") Process.killProcess(Process.myPid())
        else stopSelf()
    }
    private fun infer(data: Bundle, callback: Messenger) {
        val terminal = AtomicBoolean(false)
        val output = StringBuilder()
        val lock = Any()
        var stage = "Loading Qwen"
        fun send(what: Int, text: String = "", count: Int = 0) {
            try { callback.send(Message.obtain(null, what).apply { arg1 = count; this.data = Bundle().apply { putString("text", text); putString("stage", stage) } }) }
            catch (_: RemoteException) { terminate() }
        }
        fun phase(label: String) { stage = label; send(QwenWire.PHASE, label) }
        fun finish(what: Int, text: String) { if (terminal.compareAndSet(false, true)) send(what, text) }
        try {
            val model = requireNotNull(ModelCatalog.find(data.getString("model"))) { "Unknown local model." }
            require(model.qwen)
            val file = File(filesDir, "models/${model.fileName}")
            require(file.length() == model.size) { "Download or import ${model.label} in Settings first." }
            val prompt = requireNotNull(data.getString("prompt"))
            require(prompt.toByteArray(Charsets.UTF_8).size <= 16_000)
            val image = data.getString("image")?.let { path ->
                val input = File(path).canonicalFile
                require(input.path.startsWith(cacheDir.canonicalPath + File.separator) && input.isFile) { "The prepared Qwen image is unavailable." }
                input
            }
            val limit = QwenBudget.outputTokens(prompt, image != null).coerceAtMost(data.getInt("limit", 1024))
            require(limit in 1..2048)
            val gpu = image != null && data.getBoolean("gpu")
            phase(if (gpu) "Loading Qwen and image accelerator" else "Loading Qwen")
            val cpu = Backend.CPU(threadCount = minOf(4, Runtime.getRuntime().availableProcessors()).coerceAtLeast(1))
            val engine = Engine(EngineConfig(file.path, cpu,
                visionBackend = if (image == null) null else if (gpu) Backend.GPU() else cpu,
                maxNumTokens = 4096, maxNumImages = 1,
                cacheDir = File(cacheDir, "qwen-worker/${model.id}/${if (gpu) "gpu-vision" else "cpu"}").apply { mkdirs() }.path))
            engine.initialize()
            phase(if (image == null) "Reading text" else "Reading image")
            val conversation = engine.createConversation(ConversationConfig(
                systemInstruction = Contents.of(LOCAL_SYSTEM_PROMPT),
                thinkingConfig = ThinkingConfig(enableThinking = false),
                samplerConfig = SamplerConfig(topK = 20, topP = .9, temperature = .2), maxOutputToken = limit))
            val contents = if (image == null) Contents.of(prompt) else Contents.of(Content.ImageFile(image.path), Content.Text(prompt))
            var lastReport = 0L
            conversation.sendMessageAsync(contents, object : MessageCallback {
                override fun onMessage(message: com.google.ai.edge.litertlm.Message) {
                    synchronized(lock) {
                        if (terminal.get()) return
                        val chunk = message.toString()
                        if (chunk.isEmpty()) return
                        output.append(chunk)
                        if (output.length > 100_000) { finish(QwenWire.ERROR, "Qwen produced too much output. Use a smaller crop or selection."); return }
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastReport >= 300) {
                            stage = "Writing draft"; send(QwenWire.PROGRESS, "", output.length)
                            lastReport = now
                        }
                        // A complete structured reply is sufficient; a small model may never emit a custom sentinel.
                        if (QwenReply.isComplete(output.toString(), photo = image != null)) finish(QwenWire.RESULT, output.toString())
                    }
                }
                override fun onDone() { synchronized(lock) { finish(QwenWire.RESULT, output.toString()) } }
                override fun onError(throwable: Throwable) { finish(QwenWire.ERROR, "Qwen failed while $stage. ${throwable.message.orEmpty().take(500)}") }
            })
            // No native close here: callbacks can precede native quiescence. The client stops this one-request process.
        } catch (failure: Throwable) {
            finish(QwenWire.ERROR, "Qwen failed while $stage. ${failure.message.orEmpty().take(500)}")
        }
    }
}
