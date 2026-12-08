package com.jjteo.phototodocs.ai

import org.junit.Assert.*
import org.junit.Test

class QwenWorkerPolicyTest {
    @Test fun noCallbackCannotLeaveLoadingOrImageProcessingRunningForever() {
        val watch = QwenWatchdog(0)
        assertFalse(watch.expired(14_999)); assertTrue(watch.expired(15_000))
        watch.phase("Loading Qwen", 1000)
        assertFalse(watch.expired(90_999)); assertTrue(watch.expired(91_000))
        watch.phase("Reading image", 20_000)
        assertFalse(watch.expired(109_999)); assertTrue(watch.expired(110_000))
    }
    @Test fun onlyNewOutputExtendsIdleDeadlineAndTotalRequestRemainsBounded() {
        val watch = QwenWatchdog(0)
        watch.progress(10, 5000)
        watch.progress(10, 49_000)
        assertTrue(watch.expired(50_000))
        watch.progress(20, 50_000)
        assertFalse(watch.expired(50_001))
        watch.progress(30, 179_000)
        assertTrue(watch.expired(180_000))
        assertTrue(watch.label(180_000).contains("30 characters"))
    }
    @Test fun qualcommUsesAcceleratedVisionWithoutEnablingItOnMaliOrUnknownDevices() {
        assertTrue(QwenBackendPolicy.gpuVision("Qualcomm", ""))
        assertTrue(QwenBackendPolicy.gpuVision("QTI", ""))
        assertTrue(QwenBackendPolicy.gpuVision("", "qcom"))
        assertFalse(QwenBackendPolicy.gpuVision("MediaTek", "mt6989"))
        assertFalse(QwenBackendPolicy.gpuVision("", "ranchu"))
    }
}
