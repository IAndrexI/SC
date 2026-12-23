package com.snapstreak.android

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.zIndex
import androidx.core.content.ContextCompat
import org.json.JSONObject

private val SnapYellow = Color(0xFFFFFC00)
private val BgDark = Color(0xFF0A0E17)
private val SurfaceDark = Color(0xFF131A2A)
private val AccentGreen = Color(0xFF22C55E)
private val AccentRed = Color(0xFFEF4444)
private val AccentBlue = Color(0xFF38BDF8)
private val AccentWarn = Color(0xFFF59E0B)
private val TextMuted = Color(0xFF94A3B8)

private val SnapDarkColors = darkColorScheme(
  primary = SnapYellow,
  onPrimary = Color.Black,
  background = BgDark,
  onBackground = Color.White,
  surface = SurfaceDark,
  onSurface = Color.White,
  surfaceVariant = Color(0xFF1E293B),
  onSurfaceVariant = TextMuted,
)

class MainActivity : ComponentActivity() {
  private var webViewRef: WebView? = null
  private lateinit var prefs: SnapStreakPrefs

  private val notifPermissionLauncher = registerForActivityResult(
    ActivityResultContracts.RequestPermission(),
  ) { granted ->
    LogStore.log("INFO", if (granted) "Notifications enabled." else "Notifications denied (alarms still run).")
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    prefs = SnapStreakPrefs(this)
    enableEdgeToEdge()

    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
      ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
    ) {
      notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    StreakAlarmScheduler.scheduleNext(this)
    LogStore.log("INFO", "SnapStreak ${SnapStreakPrefs.APP_VERSION} ready.")

    setContent {
      MaterialTheme(colorScheme = SnapDarkColors) {
        Surface(
          modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding(),
          color = BgDark,
        ) {
          SnapStreakApp(
            prefs = prefs,
            onWebViewReady = { wv -> webViewRef = wv },
            onRunNow = { previewOnly -> triggerWebViewRun(previewOnly) },
            onStop = { stopWebViewRun() },
            onRefreshCam = { refreshWebcamInWebView() },
            onToggleRecordMacro = { enabled -> setMacroRecording(enabled) },
            onReloadWeb = { webViewRef?.reload() },
            onOpenLogin = { openLoginPage() },
            onRequestBatteryUnrestricted = { requestBatteryOptimizationExemption() },
            onRequestExactAlarms = { requestExactAlarmPermission() },
            onTestBackgroundRun = { startLockedScreenTestRun() },
            onScheduleChanged = { StreakAlarmScheduler.scheduleNext(this) },
          )
        }
      }
    }
  }

  override fun onPause() {
    super.onPause()
    SnapWebViewFactory.flushCookies()
  }

  override fun onDestroy() {
    SnapWebViewFactory.flushCookies()
    webViewRef?.apply {
      stopLoading()
      removeJavascriptInterface("AndroidBridge")
      destroy()
    }
    webViewRef = null
    super.onDestroy()
  }

  private fun triggerWebViewRun(previewOnly: Boolean) {
    val wv = webViewRef ?: run {
      LogStore.log("WARN", "WebView not ready yet.")
      return
    }
    val cfgJson = prefs.buildRunConfigJson(previewOnly = previewOnly)
    val quoted = JSONObject.quote(cfgJson)
    LogStore.updateStep(true, 1, 6, if (previewOnly) "Starting preview..." else "Starting auto-streak...")
    wv.evaluateJavascript(
      "if (window.SnapStreakAndroid) { window.SnapStreakAndroid.runAutoStreak($quoted); } else { window.AndroidBridge && window.AndroidBridge.onLog('ERROR','Engine not loaded yet — reload page.'); }",
      null,
    )
  }

  private fun stopWebViewRun() {
    webViewRef?.evaluateJavascript("window.SnapStreakAndroid && window.SnapStreakAndroid.stop();", null)
    LogStore.updateStep(false, 0, 6, "Idle")
    LogStore.log("WARN", "Stop requested.")
  }

  private fun refreshWebcamInWebView() {
    Thread {
      val dataUrl = WebcamFetcher.getWebcamDataUrl(this, forceRefresh = true)
      runOnUiThread {
        webViewRef?.let { wv ->
          SnapWebViewFactory.injectEngine(wv, this, dataUrl)
          wv.evaluateJavascript("window.SnapStreakAndroid && window.SnapStreakAndroid.refreshWebcam();", null)
        }
        LogStore.log("INFO", if (dataUrl.isNotBlank()) "SJSU webcam frame refreshed." else "Failed to fetch SJSU webcam frame.")
      }
    }.start()
  }

  private fun setMacroRecording(enabled: Boolean) {
    val flag = if (enabled) "true" else "false"
    webViewRef?.evaluateJavascript("window.SnapStreakAndroid && window.SnapStreakAndroid.setMacroRecording($flag);", null)
  }

  private fun openLoginPage() {
    val wv = webViewRef ?: return
    LogStore.log("INFO", "Opening Snapchat Web Login...")
    wv.loadUrl(SnapWebViewFactory.SNAPCHAT_LOGIN_URL)
  }

  @SuppressLint("BatteryLife")
  private fun requestBatteryOptimizationExemption() {
    try {
      val pm = getSystemService(POWER_SERVICE) as PowerManager
      if (!pm.isIgnoringBatteryOptimizations(packageName)) {
        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
          data = Uri.parse("package:$packageName")
        }
        startActivity(intent)
      } else {
        LogStore.log("INFO", "Battery optimization is already Unrestricted for SnapStreak.")
      }
    } catch (e: Exception) {
      LogStore.log("WARN", "Could not open battery settings: ${e.message}")
    }
  }

  private fun requestExactAlarmPermission() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
      try {
        startActivity(
          Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM).apply {
            data = Uri.parse("package:$packageName")
          },
        )
      } catch (e: Exception) {
        LogStore.log("WARN", "Could not open exact alarm settings: ${e.message}")
      }
    } else {
      LogStore.log("INFO", "Exact alarms are automatically allowed on this Android version.")
    }
  }

  private fun startLockedScreenTestRun() {
    val intent = Intent(this, StreakRunnerService::class.java).apply {
      putExtra(StreakRunnerService.EXTRA_TRIGGER, "manual_test")
    }
    try {
      ContextCompat.startForegroundService(this, intent)
      LogStore.log("INFO", "Launched StreakRunnerService (off-screen locked-mode test). Check notification & Logs!")
    } catch (e: Exception) {
      LogStore.log("ERROR", "Failed to start background runner: ${e.message}")
    }
  }
}

@Composable
private fun SnapStreakApp(
  prefs: SnapStreakPrefs,
  onWebViewReady: (WebView) -> Unit,
  onRunNow: (Boolean) -> Unit,
  onStop: () -> Unit,
  onRefreshCam: () -> Unit,
  onToggleRecordMacro: (Boolean) -> Unit,
  onReloadWeb: () -> Unit,
  onOpenLogin: () -> Unit,
  onRequestBatteryUnrestricted: () -> Unit,
  onRequestExactAlarms: () -> Unit,
  onTestBackgroundRun: () -> Unit,
  onScheduleChanged: () -> Unit,
) {
  val runState by LogStore.runState.collectAsState()
  val logs by LogStore.logs.collectAsState()
  var selectedTab by remember { mutableIntStateOf(0) }
  var hasCookies by remember { mutableStateOf(SnapWebViewFactory.hasSnapchatCookies()) }
  var isRecordingMacro by remember { mutableStateOf(false) }

  LaunchedEffect(runState.running, runState.lastRunTime) {
    hasCookies = SnapWebViewFactory.hasSnapchatCookies()
  }

  Column(modifier = Modifier.fillMaxSize().background(BgDark)) {
    // ── Top Bar ──────────────────────────────────────────────────────────────
    Row(
      modifier = Modifier
        .fillMaxWidth()
        .background(SurfaceDark)
        .padding(horizontal = 12.dp, vertical = 10.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.SpaceBetween,
    ) {
      Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
          text = "SnapStreak",
          color = SnapYellow,
          fontSize = 18.sp,
          fontWeight = FontWeight.Bold,
        )
        Spacer(Modifier.width(8.dp))
        PillBadge(text = SnapStreakPrefs.APP_VERSION, color = Color(0xFF334155), textColor = Color.White)
      }
      Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        val statusText = if (runState.running) "Step ${runState.currentStep}/${runState.totalSteps}" else "Idle"
        PillBadge(
          text = statusText,
          color = if (runState.running) AccentWarn else Color(0xFF1E293B),
          textColor = if (runState.running) Color.Black else AccentGreen,
        )
        PillBadge(
          text = if (hasCookies) "Logged In" else "Sign In",
          color = if (hasCookies) Color(0xFF14532D) else Color(0xFF7F1D1D),
          textColor = Color.White,
          modifier = Modifier.clickable {
            selectedTab = 0
            onOpenLogin()
          },
        )
      }
    }

    // ── Tabs ─────────────────────────────────────────────────────────────────
    val tabs = listOf("Snapchat", "Control", "Logs")
    PrimaryTabRow(
      selectedTabIndex = selectedTab,
      containerColor = SurfaceDark,
      contentColor = SnapYellow,
    ) {
      tabs.forEachIndexed { idx, title ->
        Tab(
          selected = selectedTab == idx,
          onClick = { selectedTab = idx },
          text = { Text(title, fontWeight = if (selectedTab == idx) FontWeight.Bold else FontWeight.Normal) },
        )
      }
    }

    // ── Content Area (keep WebView alive across tab switches!) ───────────────
    Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
      // Tab 0: Snapchat WebView
      Column(
        modifier = Modifier
          .fillMaxSize()
          .zIndex(if (selectedTab == 0) 1f else 0f)
          .alpha(if (selectedTab == 0) 1f else 0f),
      ) {
        // Compact Action Bar
        Row(
          modifier = Modifier
            .fillMaxWidth()
            .background(Color(0xFF0F172A))
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 8.dp, vertical = 6.dp),
          horizontalArrangement = Arrangement.spacedBy(6.dp),
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Button(
            onClick = { onRunNow(false) },
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
            modifier = Modifier.height(34.dp),
          ) {
            Text("Send", fontSize = 12.sp, fontWeight = FontWeight.Bold)
          }
          OutlinedButton(
            onClick = onOpenLogin,
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
            modifier = Modifier.height(34.dp),
          ) {
            Text("Login", fontSize = 12.sp)
          }
          OutlinedButton(
            onClick = { onRunNow(true) },
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
            modifier = Modifier.height(34.dp),
          ) {
            Text("Preview", fontSize = 12.sp)
          }
          Button(
            onClick = onStop,
            colors = ButtonDefaults.buttonColors(containerColor = AccentRed, contentColor = Color.White),
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
            modifier = Modifier.height(34.dp),
          ) {
            Text("Stop", fontSize = 12.sp)
          }
          OutlinedButton(
            onClick = onRefreshCam,
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
            modifier = Modifier.height(34.dp),
          ) {
            Text("Cam", fontSize = 12.sp)
          }
          Button(
            onClick = {
              isRecordingMacro = !isRecordingMacro
              onToggleRecordMacro(isRecordingMacro)
            },
            colors = ButtonDefaults.buttonColors(
              containerColor = if (isRecordingMacro) AccentRed else Color(0xFF334155),
              contentColor = Color.White,
            ),
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
            modifier = Modifier.height(34.dp),
          ) {
            Text(if (isRecordingMacro) "Stop Rec" else "Rec Macro", fontSize = 12.sp)
          }
          OutlinedButton(
            onClick = onReloadWeb,
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
            modifier = Modifier.height(34.dp),
          ) {
            Text("Reload", fontSize = 12.sp)
          }
        }

        AndroidView(
          modifier = Modifier.weight(1f).fillMaxWidth(),
          factory = { ctx ->
            WebView(ctx).apply {
              val bridge = SnapJsBridge(ctx) { _, _ ->
                hasCookies = SnapWebViewFactory.hasSnapchatCookies()
              }
              SnapWebViewFactory.configure(this, ctx, bridge)
              webViewClient = SnapWebViewFactory.createSnapWebViewClient(
                context = ctx,
                onPageReady = { _, _ ->
                  hasCookies = SnapWebViewFactory.hasSnapchatCookies()
                },
                onMainFrameError = { msg ->
                  LogStore.log("ERROR", "WebView load error: $msg")
                },
              )
              loadUrl(SnapWebViewFactory.getInitialUrl())
              onWebViewReady(this)
            }
          },
        )
      }

      // Tab 1: Control & Schedule
      if (selectedTab == 1) {
        ControlPanel(
          prefs = prefs,
          runState = runState,
          onRequestBatteryUnrestricted = onRequestBatteryUnrestricted,
          onRequestExactAlarms = onRequestExactAlarms,
          onTestBackgroundRun = onTestBackgroundRun,
          onScheduleChanged = onScheduleChanged,
        )
      }

      // Tab 2: Logs
      if (selectedTab == 2) {
        LogsPanel(logs = logs, onClear = { LogStore.clear() })
      }
    }
  }
}

@Composable
private fun PillBadge(
  text: String,
  color: Color,
  textColor: Color,
  modifier: Modifier = Modifier,
) {
  Box(
    modifier = modifier
      .background(color, RoundedCornerShape(999.dp))
      .padding(horizontal = 8.dp, vertical = 3.dp),
  ) {
    Text(
      text = text,
      color = textColor,
      fontSize = 11.sp,
      fontWeight = FontWeight.SemiBold,
      maxLines = 1,
      overflow = TextOverflow.Ellipsis,
    )
  }
}

@Composable
private fun ControlPanel(
  prefs: SnapStreakPrefs,
  runState: RunState,
  onRequestBatteryUnrestricted: () -> Unit,
  onRequestExactAlarms: () -> Unit,
  onTestBackgroundRun: () -> Unit,
  onScheduleChanged: () -> Unit,
) {
  var streakMode by remember { mutableStateOf(prefs.streakMode) }
  var selectionMethod by remember { mutableStateOf(prefs.selectionMethod) }
  var shortcutName by remember { mutableStateOf(prefs.shortcutName) }
  var stepDelay by remember { mutableFloatStateOf(prefs.stepDelaySeconds) }
  var friendsRaw by remember { mutableStateOf(prefs.friendsRaw) }
  var macroJson by remember { mutableStateOf(prefs.macroStepsJson) }
  var scheduleEnabled by remember { mutableStateOf(prefs.scheduleEnabled) }
  var scheduleTimesRaw by remember { mutableStateOf(prefs.scheduleTimesRaw) }
  var nextRunLabel by remember { mutableStateOf("") }

  val ctx = androidx.compose.ui.platform.LocalContext.current
  LaunchedEffect(scheduleEnabled, scheduleTimesRaw) {
    nextRunLabel = StreakAlarmScheduler.formatNextRun(ctx)
  }

  Column(
    modifier = Modifier
      .fillMaxSize()
      .background(BgDark)
      .verticalScroll(rememberScrollState())
      .padding(12.dp),
    verticalArrangement = Arrangement.spacedBy(12.dp),
  ) {
    // Status summary card
    Card(colors = CardDefaults.cardColors(containerColor = SurfaceDark), modifier = Modifier.fillMaxWidth()) {
      Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("Status", color = SnapYellow, fontWeight = FontWeight.Bold, fontSize = 14.sp)
        Text("State: ${runState.stepLabel}", fontSize = 13.sp)
        Text("Last run: ${runState.lastResult} (${runState.lastRunTime})", color = TextMuted, fontSize = 12.sp)
        Text("SJSU Webcam: ${WebcamFetcher.SJSU_WEBCAM_URL}", color = AccentBlue, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
      }
    }

    // Streak Mode & Selection
    Card(colors = CardDefaults.cardColors(containerColor = SurfaceDark), modifier = Modifier.fillMaxWidth()) {
      Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Streak Engine", color = SnapYellow, fontWeight = FontWeight.Bold, fontSize = 14.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          FilterChip(
            selected = streakMode == "ai_steps",
            onClick = { streakMode = "ai_steps"; prefs.streakMode = "ai_steps" },
            label = { Text("AI Expected Steps") },
          )
          FilterChip(
            selected = streakMode == "macro",
            onClick = { streakMode = "macro"; prefs.streakMode = "macro" },
            label = { Text("Custom Macro") },
          )
        }
        Text("Selection Method", color = TextMuted, fontSize = 12.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          listOf("direct", "search", "shortcut").forEach { m ->
            FilterChip(
              selected = selectionMethod == m,
              onClick = { selectionMethod = m; prefs.selectionMethod = m },
              label = { Text(m.replaceFirstChar { it.uppercase() }) },
            )
          }
        }
        if (selectionMethod == "shortcut") {
          OutlinedTextField(
            value = shortcutName,
            onValueChange = { shortcutName = it; prefs.shortcutName = it },
            label = { Text("Shortcut Name") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
          )
        }
        Text("Step Delay: ${"%.1f".format(stepDelay)}s  (Per-step 3x retry + 1x full from-scratch retry)", color = TextMuted, fontSize = 12.sp)
        Slider(
          value = stepDelay,
          onValueChange = { stepDelay = it },
          onValueChangeFinished = { prefs.stepDelaySeconds = stepDelay },
          valueRange = 0.5f..5.0f,
        )
      }
    }

    // Target Friends
    Card(colors = CardDefaults.cardColors(containerColor = SurfaceDark), modifier = Modifier.fillMaxWidth()) {
      Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
          Text("Target Friends", color = SnapYellow, fontWeight = FontWeight.Bold, fontSize = 14.sp)
          PillBadge("My AI Guard ON", color = Color(0xFF14532D), textColor = Color.White)
        }
        OutlinedTextField(
          value = friendsRaw,
          onValueChange = { friendsRaw = it; prefs.friendsRaw = it },
          label = { Text("Comma or newline separated") },
          modifier = Modifier.fillMaxWidth(),
          minLines = 2,
        )
      }
    }

    // Schedule & Locked-Screen Permissions
    Card(colors = CardDefaults.cardColors(containerColor = SurfaceDark), modifier = Modifier.fillMaxWidth()) {
      Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
          Text("Daily Locked-Screen Schedule", color = SnapYellow, fontWeight = FontWeight.Bold, fontSize = 14.sp)
          Switch(
            checked = scheduleEnabled,
            onCheckedChange = {
              scheduleEnabled = it
              prefs.scheduleEnabled = it
              onScheduleChanged()
              nextRunLabel = StreakAlarmScheduler.formatNextRun(ctx)
            },
          )
        }
        OutlinedTextField(
          value = scheduleTimesRaw,
          onValueChange = {
            scheduleTimesRaw = it
            prefs.scheduleTimesRaw = it
            onScheduleChanged()
            nextRunLabel = StreakAlarmScheduler.formatNextRun(ctx)
          },
          label = { Text("24h times (e.g. 09:00, 21:00)") },
          singleLine = true,
          modifier = Modifier.fillMaxWidth(),
        )
        Text("Next run: $nextRunLabel", color = AccentGreen, fontSize = 12.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
          OutlinedButton(onClick = onRequestBatteryUnrestricted, modifier = Modifier.weight(1f)) {
            Text("Battery Unrest.", fontSize = 11.sp, maxLines = 1)
          }
          OutlinedButton(onClick = onRequestExactAlarms, modifier = Modifier.weight(1f)) {
            Text("Exact Alarms", fontSize = 11.sp, maxLines = 1)
          }
        }
        Button(onClick = onTestBackgroundRun, modifier = Modifier.fillMaxWidth()) {
          Text("Test Locked-Screen Background Run", fontWeight = FontWeight.Bold)
        }
      }
    }

    // Macro Steps JSON
    Card(colors = CardDefaults.cardColors(containerColor = SurfaceDark), modifier = Modifier.fillMaxWidth()) {
      Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
          Text("Macro Steps (JSON)", color = SnapYellow, fontWeight = FontWeight.Bold, fontSize = 14.sp)
          OutlinedButton(
            onClick = {
              prefs.resetMacroToDefault()
              macroJson = prefs.macroStepsJson
              LogStore.log("INFO", "Reset macro steps to default.")
            },
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
            modifier = Modifier.height(30.dp),
          ) {
            Text("Reset Default", fontSize = 11.sp)
          }
        }
        OutlinedTextField(
          value = macroJson,
          onValueChange = { macroJson = it; prefs.macroStepsJson = it },
          modifier = Modifier.fillMaxWidth(),
          textStyle = androidx.compose.ui.text.TextStyle(fontFamily = FontFamily.Monospace, fontSize = 11.sp),
          minLines = 5,
          maxLines = 12,
        )
      }
    }
  }
}

@Composable
private fun LogsPanel(logs: List<LogEntry>, onClear: () -> Unit) {
  Column(modifier = Modifier.fillMaxSize().background(BgDark).padding(12.dp)) {
    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Text("Activity Logs (${logs.size})", color = SnapYellow, fontWeight = FontWeight.Bold, fontSize = 14.sp)
      OutlinedButton(
        onClick = onClear,
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 2.dp),
        modifier = Modifier.height(32.dp),
      ) {
        Text("Clear", fontSize = 12.sp)
      }
    }
    Spacer(Modifier.height(8.dp))
    if (logs.isEmpty()) {
      Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Text("No logs yet.", color = TextMuted)
      }
    } else {
      LazyColumn(verticalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.fillMaxSize()) {
        items(logs) { entry ->
          val levelColor = when (entry.level) {
            "ERROR", "ERR" -> AccentRed
            "WARN" -> AccentWarn
            else -> AccentGreen
          }
          Row(
            modifier = Modifier
              .fillMaxWidth()
              .background(SurfaceDark, RoundedCornerShape(6.dp))
              .border(0.5.dp, Color(0xFF1E293B), RoundedCornerShape(6.dp))
              .padding(8.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
          ) {
            Text(entry.timestamp, color = TextMuted, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
            Text(entry.level, color = levelColor, fontSize = 10.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
            Text(entry.message, color = Color.White, fontSize = 11.sp, modifier = Modifier.weight(1f))
          }
        }
      }
    }
  }
}
