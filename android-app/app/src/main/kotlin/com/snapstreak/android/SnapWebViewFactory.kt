package com.snapstreak.android

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.UserAgentMetadata
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONObject

object SnapWebViewFactory {
  const val SNAPCHAT_WEB_URL = "https://www.snapchat.com/web/"
  const val SNAPCHAT_LOGIN_URL =
    "https://accounts.snapchat.com/v2/login?continue=%2Faccounts%2Fsso%3Fclient_id%3Dweb-calling-corp--prod%26referrer%3Dhttps%253A%252F%252Fwww.snapchat.com%252Fweb%252F"
  const val DESKTOP_USER_AGENT =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

  @Volatile
  private var cachedEngineScript: String? = null

  @SuppressLint("SetJavaScriptEnabled", "RequiresFeature")
  fun configure(
    webView: WebView,
    context: Context,
    jsBridge: SnapJsBridge,
    onProgressChanged: ((Int) -> Unit)? = null,
  ) {
    val cm = CookieManager.getInstance()
    cm.setAcceptCookie(true)
    cm.setAcceptThirdPartyCookies(webView, true)

    webView.settings.apply {
      javaScriptEnabled = true
      domStorageEnabled = true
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

    // Spoof desktop Windows Chrome HTTP Client Hints so Snapchat never flags this as mobile
    try {
      if (WebViewFeature.isFeatureSupported(WebViewFeature.USER_AGENT_METADATA)) {
        val brands = listOf(
          UserAgentMetadata.BrandVersion.Builder()
            .setBrand("Google Chrome")
            .setMajorVersion("131")
            .setFullVersion("131.0.6778.200")
            .build(),
          UserAgentMetadata.BrandVersion.Builder()
            .setBrand("Chromium")
            .setMajorVersion("131")
            .setFullVersion("131.0.6778.200")
            .build(),
          UserAgentMetadata.BrandVersion.Builder()
            .setBrand("Not_A Brand")
            .setMajorVersion("24")
            .setFullVersion("24.0.0.0")
            .build(),
        )
        val metadata = UserAgentMetadata.Builder()
          .setMobile(false)
          .setPlatform("Windows")
          .setPlatformVersion("15.0.0")
          .setArchitecture("x86")
          .setBitness(64)
          .setFullVersion("131.0.6778.200")
          .setBrandVersionList(brands)
          .build()
        WebSettingsCompat.setUserAgentMetadata(webView.settings, metadata)
      }
    } catch (e: Exception) {
      LogStore.log("WARN", "Client Hints override notice: ${e.message}")
    }

    // Strip X-Requested-With WebView header where supported
    try {
      if (WebViewFeature.isFeatureSupported(WebViewFeature.REQUESTED_WITH_HEADER_ALLOW_LIST)) {
        WebSettingsCompat.setRequestedWithHeaderOriginAllowList(webView.settings, emptySet())
      }
    } catch (_: Exception) {
    }

    // Run stealth, navigator.userAgentData, and SJSU webcam hook before Snapchat's first script
    try {
      if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
        WebViewCompat.addDocumentStartJavaScript(
          webView,
          loadEngineScript(context),
          setOf("https://web.snapchat.com", "https://www.snapchat.com", "https://accounts.snapchat.com"),
        )
      }
    } catch (e: Exception) {
      LogStore.log("WARN", "Document-start injection notice: ${e.message}")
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

  fun createSnapWebViewClient(
    context: Context,
    webcamDataUrl: String? = null,
    onPageReady: ((WebView, String?) -> Unit)? = null,
    onMainFrameError: ((String) -> Unit)? = null,
  ): WebViewClient = object : WebViewClient() {
    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
      val uri = request.url ?: return false
      val url = uri.toString()
      val scheme = (uri.scheme ?: "").lowercase()
      val host = (uri.host ?: "").lowercase()
      val path = (uri.path ?: "").lowercase()

      // Keep navigation inside WebView — block native app / Play Store redirects
      if (scheme == "intent" || scheme == "snapchat" || scheme == "market" || host.contains("play.google.com")) {
        LogStore.log("INFO", "Blocked external app/store redirect: $scheme://$host")
        return true
      }

      // If Snapchat redirects an unauthenticated user to its marketing/download landing page, go straight to Login
      val isMarketingRoot = host == "www.snapchat.com" && (path.isEmpty() || path == "/" || path.startsWith("/download"))
      if (isMarketingRoot && !hasSnapchatCookies()) {
        LogStore.log("INFO", "Redirecting download page to Snapchat Web Login...")
        view.loadUrl(SNAPCHAT_LOGIN_URL)
        return true
      }

      return false
    }

    override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
      super.onPageStarted(view, url, favicon)
      injectEngine(view, context, webcamDataUrl)
    }

    override fun onPageFinished(view: WebView, url: String?) {
      super.onPageFinished(view, url)
      flushCookies()
      injectEngine(view, context, webcamDataUrl)

      // Catch client-side JS redirects to the marketing/download page as well
      if (url != null && !hasSnapchatCookies()) {
        try {
          val uri = Uri.parse(url)
          val host = (uri.host ?: "").lowercase()
          val path = (uri.path ?: "").lowercase()
          if (host == "www.snapchat.com" && (path.isEmpty() || path == "/" || path.startsWith("/download"))) {
            LogStore.log("INFO", "Detected marketing page while signed out — opening Snapchat Login.")
            view.loadUrl(SNAPCHAT_LOGIN_URL)
            return
          }
        } catch (_: Exception) {
        }
      }

      onPageReady?.invoke(view, url)
    }

    override fun onReceivedError(
      view: WebView?,
      request: WebResourceRequest?,
      error: WebResourceError?,
    ) {
      if (request?.isForMainFrame == true) {
        onMainFrameError?.invoke(error?.description?.toString() ?: "Unknown load error")
      }
    }
  }

  fun getInitialUrl(): String = if (hasSnapchatCookies()) SNAPCHAT_WEB_URL else SNAPCHAT_LOGIN_URL

  fun isWebAppUrl(url: String?): Boolean {
    if (url.isNullOrBlank()) return false
    return try {
      val uri = Uri.parse(url)
      val host = (uri.host ?: "").lowercase()
      val path = (uri.path ?: "").lowercase()
      host == "web.snapchat.com" || (host == "www.snapchat.com" && path.startsWith("/web"))
    } catch (_: Exception) {
      false
    }
  }

  fun isLoginOrMarketingUrl(url: String?): Boolean {
    if (url.isNullOrBlank()) return false
    return try {
      val uri = Uri.parse(url)
      val host = (uri.host ?: "").lowercase()
      val path = (uri.path ?: "").lowercase()
      host == "accounts.snapchat.com" ||
        (host == "www.snapchat.com" && (path.isEmpty() || path == "/" || path.startsWith("/download")))
    } catch (_: Exception) {
      false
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
      val cm = CookieManager.getInstance()
      val urls = listOf(
        "https://www.snapchat.com/web/",
        "https://web.snapchat.com/",
        "https://accounts.snapchat.com/",
      )
      val authKeys = listOf(
        "sc_at=",
        "__Host-sc-a-auth-session=",
        "sc-a-session=",
        "sc-a-nonce=",
        "sc-a-csrf=",
      )
      urls.any { url ->
        val header = cm.getCookie(url) ?: ""
        authKeys.any { key -> header.contains(key) }
      }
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
