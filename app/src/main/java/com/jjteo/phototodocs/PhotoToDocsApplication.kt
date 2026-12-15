package com.jjteo.phototodocs

import android.app.Activity
import android.app.Application
import android.os.Bundle
import com.jjteo.phototodocs.ai.OcrQueue

/**
 * Holds what outlives one screen (plan.md Phase 3b): the offline OCR queue with its engine and sessions, shared by the
 * screen, [com.jjteo.phototodocs.ai.OcrService] and [com.jjteo.phototodocs.ai.OcrResumeWorker]. Nothing heavy is created
 * here, because the local-AI worker process (`:qwen_worker`) starts this class too.
 */
class PhotoToDocsApplication : Application() {
    val ocr: OcrQueue by lazy { OcrQueue(this) { visible } }

    /** True while one of the app's activities is started (on screen). */
    @Volatile var visible = false
        private set
    private var started = 0

    override fun onCreate() {
        super.onCreate()
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) { started++; visible = true }
            override fun onActivityStopped(activity: Activity) { started = (started - 1).coerceAtLeast(0); visible = started > 0 }
            override fun onActivityResumed(activity: Activity) {
                // In front now, so the queue may start its foreground service (pages left by a kill or a time limit).
                ocr.onForeground()
            }
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
    }
}
