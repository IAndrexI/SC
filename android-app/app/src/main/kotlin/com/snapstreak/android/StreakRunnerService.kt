package com.snapstreak.android

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.view.View
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class StreakRunnerService : Service() {
  private val mainHandler = Handler(Looper.getMainLooper())
  private val bgExecutor = Executors.newSingleThreadExecutor()
  private val finished = AtomicBoolean(false)
  private val runTriggered = AtomicBoolean(false)

  private var wakeLock: PowerManager.WakeLock? = null
  private var webView: WebView? = null
  private var watchdogRunnable: Runnable? = null

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    val trigger = intent?.getStringExtra(EXTRA_TRIGGER) ?: "manual_bg"
    ensureChannel()

    val notif = buildNotification("SnapStreak Running", "Sending streaks off-screen ($trigger)...")
    try {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        ServiceCompat.startForeground(
          this,
          NOTIF_ID_RUNNING,
          notif,
          ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE,
        )
      } else {
        startForeground(NOTIF_ID_RUNNING, notif)
      }
    } catch (e: Exception) {
      LogStore.log("ERROR", "Could not start foreground service: ${e.message}")
      stopSelf()
      return START_NOT_STICKY
    }

    if (finished.get()) return START_NOT_STICKY

    acquireWakeLock()
    scheduleWatchdog()
    LogStore.updateStep(true, 1, 6, "Background runner starting...")
    LogStore.log("INFO", "Locked-screen runner started (trigger=$trigger)")

    bgExecutor.execute {
      val webcamDataUrl = WebcamFetcher.getWebcamDataUrl(applicationContext, forceRefresh = true)
      mainHandler.post {
        if (!finished.get()) {
          startOffscreenWebView(webcamDataUrl)
        }
      }
    }

    return START_NOT_STICKY
  }

  private fun acquireWakeLock() {
    try {
      val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
      wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SnapStreak::RunnerWakeLock").apply {
        setReferenceCounted(false)
        acquire(90_000L)
      }
    } catch (e: Exception) {
      LogStore.log("WARN", "WakeLock notice: ${e.message}")
    }
  }

  private fun scheduleWatchdog() {
    watchdogRunnable = Runnable {
      LogStore.log("WARN", "Background runner hit 75s watchdog timeout — shutting down cleanly.")
      finishRun(false, "Timed out (75s)")
    }
    mainHandler.postDelayed(watchdogRunnable!!, 75_000L)
  }

  private fun startOffscreenWebView(webcamDataUrl: String) {
    try {
      val prefs = SnapStreakPrefs(applicationContext)
      val bridge = SnapJsBridge(applicationContext) { success, resultJson ->
        mainHandler.post {
          val summary = if (success) {
            "Streaks sent in background!"
          } else if (resultJson.contains("loginRequired\":true")) {
            "Sign-in needed — open SnapStreak app"
          } else {
            "Background streak run failed"
          }
          finishRun(success, summary)
        }
      }

      val wv = WebView(applicationContext)
      SnapWebViewFactory.configure(wv, bridge)

      // Give WebView a real desktop layout size off-screen so Snapchat Web renders cleanly while locked
      val wSpec = View.MeasureSpec.makeMeasureSpec(1280, View.MeasureSpec.EXACTLY)
      val hSpec = View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY)
      wv.measure(wSpec, hSpec)
      wv.layout(0, 0, 1280, 800)

      wv.webViewClient = object : WebViewClient() {
        override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
          super.onPageStarted(view, url, favicon)
          SnapWebViewFactory.injectEngine(view, applicationContext, webcamDataUrl)
        }

        override fun onPageFinished(view: WebView, url: String?) {
          super.onPageFinished(view, url)
          SnapWebViewFactory.flushCookies()
          SnapWebViewFactory.injectEngine(view, applicationContext, webcamDataUrl)

          if (url != null && url.contains("snapchat.com") && runTriggered.compareAndSet(false, true)) {
            mainHandler.postDelayed({
              if (finished.get()) return@postDelayed
              val cfgJson = prefs.buildRunConfigJson(previewOnly = false)
              val quoted = org.json.JSONObject.quote(cfgJson)
              view.evaluateJavascript(
                "window.SnapStreakAndroid && window.SnapStreakAndroid.runAutoStreak($quoted);",
                null,
              )
            }, 3500L)
          }
        }

        override fun onReceivedError(
          view: WebView?,
          request: WebResourceRequest?,
          error: WebResourceError?,
        ) {
          if (request?.isForMainFrame == true) {
            LogStore.log("ERROR", "Off-screen WebView load error: ${error?.description}")
          }
        }
      }

      webView = wv
      wv.loadUrl(SnapWebViewFactory.SNAPCHAT_WEB_URL)
    } catch (e: Exception) {
      LogStore.log("ERROR", "Off-screen WebView init failed: ${e.message}")
      finishRun(false, "WebView init failed")
    }
  }

  private fun finishRun(success: Boolean, summary: String) {
    if (!finished.compareAndSet(false, true)) return

    watchdogRunnable?.let { mainHandler.removeCallbacks(it) }
    watchdogRunnable = null

    SnapWebViewFactory.flushCookies()
    LogStore.markCompleted(success, summary)
    postResultNotification(
      title = if (success) "SnapStreak: Sent" else "SnapStreak: Needs Attention",
      body = summary,
    )

    try {
      webView?.apply {
        stopLoading()
        removeJavascriptInterface("AndroidBridge")
        destroy()
      }
    } catch (_: Exception) {
    }
    webView = null

    try {
      wakeLock?.let { if (it.isHeld) it.release() }
    } catch (_: Exception) {
    }
    wakeLock = null

    stopForeground(STOP_FOREGROUND_REMOVE)
    stopSelf()
  }

  override fun onTimeout(startId: Int, fgsType: Int) {
    LogStore.log("WARN", "shortService timeout reached — cleaning up.")
    finishRun(false, "OS shortService timeout")
  }

  override fun onDestroy() {
    bgExecutor.shutdownNow()
    try {
      webView?.destroy()
    } catch (_: Exception) {
    }
    try {
      wakeLock?.let { if (it.isHeld) it.release() }
    } catch (_: Exception) {
    }
    super.onDestroy()
  }

  private fun ensureChannel() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
      val ch = NotificationChannel(
        CHANNEL_ID,
        "SnapStreak Runner",
        NotificationManager.IMPORTANCE_LOW,
      ).apply {
        description = "Short-lived notification while sending scheduled Snapchat streaks"
      }
      nm.createNotificationChannel(ch)
    }
  }

  private fun buildNotification(title: String, body: String) =
    NotificationCompat.Builder(this, CHANNEL_ID)
      .setSmallIcon(android.R.drawable.ic_menu_camera)
      .setContentTitle(title)
      .setContentText(body)
      .setPriority(NotificationCompat.PRIORITY_LOW)
      .setOngoing(true)
      .build()

  private fun postResultNotification(title: String, body: String) {
    try {
      val tapIntent = Intent(this, MainActivity::class.java)
      val pi = PendingIntent.getActivity(
        this,
        0,
        tapIntent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
      )
      val notif = NotificationCompat.Builder(this, CHANNEL_ID)
        .setSmallIcon(android.R.drawable.ic_menu_camera)
        .setContentTitle(title)
        .setContentText(body)
        .setContentIntent(pi)
        .setAutoCancel(true)
        .setPriority(NotificationCompat.PRIORITY_DEFAULT)
        .build()
      NotificationManagerCompat.from(this).notify(NOTIF_ID_RESULT, notif)
    } catch (_: SecurityException) {
    } catch (_: Exception) {
    }
  }

  companion object {
    const val CHANNEL_ID = "snapstreak_runner"
    const val NOTIF_ID_RUNNING = 1001
    const val NOTIF_ID_RESULT = 1002
    const val EXTRA_TRIGGER = "trigger"
  }
}
