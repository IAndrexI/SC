package com.snapstreak.android

import android.content.Context
import android.webkit.JavascriptInterface

class SnapJsBridge(
  private val context: Context,
  private val onRunFinished: ((Boolean, String) -> Unit)? = null,
) {
  private val prefs = SnapStreakPrefs(context)

  @JavascriptInterface
  fun getWebcamDataUrl(forceRefresh: Boolean): String {
    return WebcamFetcher.getWebcamDataUrl(context, forceRefresh)
  }

  @JavascriptInterface
  fun onLog(level: String, message: String) {
    LogStore.log(level, message)
  }

  @JavascriptInterface
  fun onStepUpdate(step: Int, total: Int, label: String) {
    val running = step > 0
    LogStore.updateStep(running, step, total, label)
  }

  @JavascriptInterface
  fun onMacroStepRecorded(stepJson: String) {
    prefs.appendMacroStep(stepJson)
    LogStore.log("INFO", "Recorded macro tap: $stepJson")
  }

  @JavascriptInterface
  fun onRunComplete(success: Boolean, resultJson: String) {
    SnapWebViewFactory.flushCookies()
    val summary = if (success) "Sent OK" else "Failed"
    prefs.lastRunSummary = summary
    prefs.lastRunEpochMs = System.currentTimeMillis()
    LogStore.markCompleted(success, summary)
    onRunFinished?.invoke(success, resultJson)
  }
}
