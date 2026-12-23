package com.snapstreak.android

import android.content.Context
import android.util.Base64
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

object WebcamFetcher {
  const val SJSU_WEBCAM_URL = "https://www.met.sjsu.edu/cam_directory/webcam1/latest.jpg"
  private const val CACHE_TTL_MS = 180_000L
  private const val CACHE_FILE = "webcam_latest.jpg"
  private const val USER_AGENT =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

  fun getWebcamDataUrl(context: Context, forceRefresh: Boolean = false): String {
    val cacheFile = File(context.applicationContext.filesDir, CACHE_FILE)
    val now = System.currentTimeMillis()

    if (!forceRefresh && cacheFile.exists() && cacheFile.length() > 1500 && (now - cacheFile.lastModified()) < CACHE_TTL_MS) {
      return toDataUrl(cacheFile.readBytes())
    }

    try {
      val url = URL("$SJSU_WEBCAM_URL?_t=$now")
      val conn = (url.openConnection() as HttpURLConnection).apply {
        connectTimeout = 8000
        readTimeout = 8000
        useCaches = false
        setRequestProperty("User-Agent", USER_AGENT)
        setRequestProperty("Accept", "image/avif,image/webp,image/apng,image/*,*/*;q=0.8")
        setRequestProperty("Referer", "https://www.met.sjsu.edu/")
        setRequestProperty("Cache-Control", "no-cache, no-store, must-revalidate")
      }
      try {
        if (conn.responseCode in 200..299) {
          val bytes = conn.inputStream.use { it.readBytes() }
          if (bytes.size > 1500) {
            cacheFile.writeBytes(bytes)
            return toDataUrl(bytes)
          }
        }
      } finally {
        conn.disconnect()
      }
    } catch (e: Exception) {
      LogStore.log("WARN", "SJSU webcam fetch fallback: ${e.message ?: "network error"}")
    }

    return if (cacheFile.exists() && cacheFile.length() > 1500) {
      toDataUrl(cacheFile.readBytes())
    } else {
      ""
    }
  }

  private fun toDataUrl(bytes: ByteArray): String {
    val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
    return "data:image/jpeg;base64,$b64"
  }
}
