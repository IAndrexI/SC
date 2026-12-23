package com.snapstreak.android

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import org.json.JSONObject

object SnapWebViewFactory {
  const val SNAPCHAT_WEB_URL = "https://web.snapchat.com/"
  const val DESKTOP_USER_AGENT =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

  @Volatile
  private var cachedEngineScript: String? = null

  @SuppressLint("SetJavaScriptEnabled")
  fun configure(
    webView: WebView,
    jsBridge: SnapJsBridge,
    onProgressChanged: ((Int) -> Unit)? = null,
  ) {
    val cm = CookieManager.getInstance()
    cm.setAcceptCookie(true)
    cm.setAcceptThirdPartyCookies(webView, true)

    webView.settings.apply {
      javaScriptEnabled = true
      domStorageEnabled = true
      databaseEnabled = true
      mediaPlaybackRequiresUserGesture = false
      useWideViewPort = true
      loadWithOverviewMode = true
      setSupportZoom(true)
      builtInZoomControls = true
      displayZoomControls = false
      userAgentString = DESKTOP_USER_AGENT
      cacheMode = WebSettings.LOAD_DEFAULT
      mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
      javaScriptCanOpenWindowsAutomatically = false
    }

    webView.addJavascriptInterface(jsBridge, "AndroidBridge")

    webView.webChromeClient = object : WebChromeClient() {
      override fun onPermissionRequest(request: PermissionRequest) {
        val allowed = request.resources.filter {
          it == PermissionRequest.RESOURCE_VIDEO_CAPTURE ||
            it == PermissionRequest.RESOURCE_AUDIO_CAPTURE
        }.toTypedArray()
        if (allowed.isNotEmpty()) {
          request.grant(allowed)
        } else {
          request.deny()
        }
      }

      override fun onProgressChanged(view: WebView?, newProgress: Int) {
        onProgressChanged?.invoke(newProgress)
      }
    }
  }

  fun loadEngineScript(context: Context): String {
    cachedEngineScript?.let { return it }
    val script = context.applicationContext.assets.open("snapstreak_engine.js")
      .bufferedReader(Charsets.UTF_8)
      .use { it.readText() }
    cachedEngineScript = script
    return script
  }

  fun injectEngine(webView: WebView, context: Context, webcamDataUrl: String? = null) {
    if (!webcamDataUrl.isNullOrBlank()) {
      val quoted = JSONObject.quote(webcamDataUrl)
      webView.evaluateJavascript(
        "window.__SNAPSTREAK_SJSU_DATA_URL__ = $quoted;" +
          "window.dispatchEvent(new CustomEvent('SNAPSTREAK_WEBCAM_FRAME',{detail:{dataUrl:$quoted,timestamp:Date.now()}}));",
        null,
      )
    }
    webView.evaluateJavascript(loadEngineScript(context), null)
  }

  fun hasSnapchatCookies(): Boolean {
    return try {
      val cookieHeader = CookieManager.getInstance().getCookie(SNAPCHAT_WEB_URL) ?: ""
      cookieHeader.contains("sc_at=") ||
        cookieHeader.contains("__Host-sc-a-auth-session=") ||
        cookieHeader.contains("sc-a-nonce=") ||
        cookieHeader.contains("EssentialSession=")
    } catch (_: Exception) {
      false
    }
  }

  fun flushCookies() {
    try {
      CookieManager.getInstance().flush()
    } catch (_: Exception) {
    }
  }
}
