package com.jjteo.phototodocs.ai

import android.app.ActivityManager
import android.content.*
import android.os.*
import android.os.Process
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import com.jjteo.phototodocs.MainActivity
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Exercises the actual process boundary without downloading weights or entering JNI. */
class QwenWorkerTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun workers() = (context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).runningAppProcesses.orEmpty()
        .filter { it.processName == "${context.packageName}:qwen_worker" }
    private suspend fun stopped() { withTimeout(5000) { while (workers().isNotEmpty()) delay(25) } }
    @Test fun workerIsPrivateAndUnbindingStopsOnlyItsOwnProcess() = runBlocking {
        val info = context.packageManager.getServiceInfo(ComponentName(context, QwenWorkerService::class.java), 0)
        assertFalse(info.exported); assertEquals("${context.packageName}:qwen_worker", info.processName)
        val parent = Process.myPid()
        val hello = CompletableDeferred<Int>()
        var bound = false
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, service: IBinder) {
                val replies = Messenger(Handler(Looper.getMainLooper()) { message -> hello.complete(message.arg1); true })
                Messenger(service).send(Message.obtain(null, QwenWire.HELLO).apply { replyTo = replies })
            }
            override fun onServiceDisconnected(name: ComponentName) { }
        }
        try {
            withContext(Dispatchers.Main) { bound = context.bindService(Intent(context, QwenWorkerService::class.java), connection, Context.BIND_AUTO_CREATE) }
            assertTrue(bound)
            val pid = withTimeout(10_000) { hello.await() }
            assertTrue(pid > 0); assertNotEquals(parent, pid)
        } finally { if (bound) withContext(Dispatchers.Main) { context.unbindService(connection) } }
        stopped(); assertEquals(parent, Process.myPid())
    }
    @Test fun failedRequestCanStartFreshAgainWithoutLeavingAWorkerOrClosingTheApp() = runBlocking {
        val parent = Process.myPid()
        repeat(2) {
            // A zero output budget is rejected before JNI even if the user has real model weights installed.
            val result = runCatching { QwenWorkerClient(context).request(ModelCatalog.qwenSmall, "small request", null, 0, false, {}, {}) }
            assertTrue(result.exceptionOrNull() is QwenWorkerFailure)
            stopped(); assertEquals(parent, Process.myPid())
        }
    }
    @Test fun cancelDuringStartupResetsTheWorkerAndAllowsAnotherRequest() = runBlocking {
        val connected = CompletableDeferred<Unit>()
        lateinit var task: Job
        task = launch(start = CoroutineStart.LAZY) {
            QwenWorkerClient(context).request(ModelCatalog.qwenSmall, "small request", null, 0, false,
                { if (it == "Starting Qwen") { connected.complete(Unit); task.cancel() } }, {})
        }
        task.start()
        withTimeout(10_000) { connected.await(); task.join() }
        assertTrue(task.isCancelled)
        stopped()
        val result = runCatching { QwenWorkerClient(context).request(ModelCatalog.qwenSmall, "another request", null, 0, false, {}, {}) }
        assertTrue(result.exceptionOrNull() is QwenWorkerFailure)
        stopped()
    }
}
