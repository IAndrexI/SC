package com.snapstreak.android

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

class SnapStreakPrefs(context: Context) {
  private val prefs: SharedPreferences =
    context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

  var friendsRaw: String
    get() = prefs.getString(KEY_FRIENDS, DEFAULT_FRIENDS) ?: DEFAULT_FRIENDS
    set(value) = prefs.edit().putString(KEY_FRIENDS, value).apply()

  val friends: List<String>
    get() = parseFriends(friendsRaw)

  var streakMode: String
    get() = prefs.getString(KEY_STREAK_MODE, "ai_steps") ?: "ai_steps"
    set(value) = prefs.edit().putString(KEY_STREAK_MODE, value).apply()

  var selectionMethod: String
    get() = prefs.getString(KEY_SELECTION_METHOD, "direct") ?: "direct"
    set(value) = prefs.edit().putString(KEY_SELECTION_METHOD, value).apply()

  var shortcutName: String
    get() = prefs.getString(KEY_SHORTCUT_NAME, "Streaks") ?: "Streaks"
    set(value) = prefs.edit().putString(KEY_SHORTCUT_NAME, value).apply()

  var stepDelaySeconds: Float
    get() = prefs.getFloat(KEY_STEP_DELAY, 1.5f)
    set(value) = prefs.edit().putFloat(KEY_STEP_DELAY, value.coerceIn(0.4f, 6.0f)).apply()

  var scheduleEnabled: Boolean
    get() = prefs.getBoolean(KEY_SCHEDULE_ENABLED, true)
    set(value) = prefs.edit().putBoolean(KEY_SCHEDULE_ENABLED, value).apply()

  var scheduleTimesRaw: String
    get() = prefs.getString(KEY_SCHEDULE_TIMES, DEFAULT_SCHEDULE_TIMES) ?: DEFAULT_SCHEDULE_TIMES
    set(value) = prefs.edit().putString(KEY_SCHEDULE_TIMES, value).apply()

  val scheduleTimes: List<String>
    get() = parseScheduleTimes(scheduleTimesRaw)

  var macroStepsJson: String
    get() = prefs.getString(KEY_MACRO_STEPS, DEFAULT_MACRO_JSON) ?: DEFAULT_MACRO_JSON
    set(value) = prefs.edit().putString(KEY_MACRO_STEPS, value).apply()

  var lastRunSummary: String
    get() = prefs.getString(KEY_LAST_RUN_SUMMARY, "Ready") ?: "Ready"
    set(value) = prefs.edit().putString(KEY_LAST_RUN_SUMMARY, value).apply()

  var lastRunEpochMs: Long
    get() = prefs.getLong(KEY_LAST_RUN_EPOCH, 0L)
    set(value) = prefs.edit().putLong(KEY_LAST_RUN_EPOCH, value).apply()

  fun appendMacroStep(stepJson: String) {
    try {
      val arr = try {
        JSONArray(macroStepsJson)
      } catch (_: Exception) {
        JSONArray()
      }
      arr.put(JSONObject(stepJson))
      macroStepsJson = arr.toString(2)
    } catch (_: Exception) {
    }
  }

  fun resetMacroToDefault() {
    macroStepsJson = DEFAULT_MACRO_JSON
  }

  fun buildRunConfigJson(previewOnly: Boolean): String = buildConfigJson(
    friends = friends,
    streakMode = streakMode,
    selectionMethod = selectionMethod,
    shortcutName = shortcutName,
    stepDelaySeconds = stepDelaySeconds,
    macroStepsJson = macroStepsJson,
    previewOnly = previewOnly,
  )

  companion object {
    const val PREFS_NAME = "snapstreak_prefs"
    const val DEFAULT_FRIENDS = "*//Eric\\*, Dylan"
    const val DEFAULT_SCHEDULE_TIMES = "09:00, 21:00"
    const val APP_VERSION = "v1.0.0-android"

    const val DEFAULT_MACRO_JSON = """[
  {"type": "expected_action", "action": "open_camera", "label": "Starter Camera Click"},
  {"type": "expected_action", "action": "capture_snap", "label": "Capture SJSU Snap"},
  {"type": "expected_action", "action": "click_send_to", "label": "Open Send To Drawer"},
  {"type": "expected_action", "action": "select_recipients", "label": "Select Target Friends"},
  {"type": "expected_action", "action": "final_send", "label": "Click Final Send"}
]"""

    private const val KEY_FRIENDS = "friends"
    private const val KEY_STREAK_MODE = "streak_mode"
    private const val KEY_SELECTION_METHOD = "selection_method"
    private const val KEY_SHORTCUT_NAME = "shortcut_name"
    private const val KEY_STEP_DELAY = "step_delay"
    private const val KEY_SCHEDULE_ENABLED = "schedule_enabled"
    private const val KEY_SCHEDULE_TIMES = "schedule_times"
    private const val KEY_MACRO_STEPS = "macro_steps"
    private const val KEY_LAST_RUN_SUMMARY = "last_run_summary"
    private const val KEY_LAST_RUN_EPOCH = "last_run_epoch"

    fun parseFriends(raw: String): List<String> = raw
      .split(',', '\n')
      .map { it.trim() }
      .filter { it.isNotEmpty() }

    fun parseScheduleTimes(raw: String): List<String> = raw
      .split(',', '\n')
      .map { it.trim() }
      .filter { Regex("^([01]?\\d|2[0-3]):[0-5]\\d$").matches(it) }

    fun buildConfigJson(
      friends: List<String>,
      streakMode: String,
      selectionMethod: String,
      shortcutName: String,
      stepDelaySeconds: Float,
      macroStepsJson: String,
      previewOnly: Boolean,
      maxFullRetries: Int = 1,
    ): String {
      val root = JSONObject()
      val friendsArr = JSONArray()
      val effectiveFriends = if (friends.isNotEmpty()) friends else parseFriends(DEFAULT_FRIENDS)
      effectiveFriends.forEach { friendsArr.put(it) }
      root.put("friends", friendsArr)
      root.put("streakMode", streakMode)
      root.put("selectionMethod", selectionMethod)
      root.put("shortcutName", shortcutName)
      root.put("stepDelaySeconds", stepDelaySeconds.toDouble())
      root.put("previewOnly", previewOnly)
      root.put("maxStepRetries", 3)
      root.put("maxFullRetries", if (previewOnly) 0 else maxFullRetries)
      val stepsArr = try {
        JSONArray(macroStepsJson)
      } catch (_: Exception) {
        JSONArray(DEFAULT_MACRO_JSON)
      }
      root.put("macroSteps", stepsArr)
      return root.toString()
    }
  }
}
