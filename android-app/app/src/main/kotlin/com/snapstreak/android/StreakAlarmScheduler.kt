package com.snapstreak.android

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

object StreakAlarmScheduler {
  private const val REQUEST_CODE = 4201

  fun computeNextTriggerMillis(
    scheduleTimes: List<String>,
    nowMillis: Long,
    zone: TimeZone = TimeZone.getDefault(),
  ): Long? {
    val parsed = scheduleTimes.mapNotNull { raw ->
      val parts = raw.trim().split(":")
      if (parts.size != 2) return@mapNotNull null
      val hour = parts[0].toIntOrNull() ?: return@mapNotNull null
      val minute = parts[1].toIntOrNull() ?: return@mapNotNull null
      if (hour !in 0..23 || minute !in 0..59) return@mapNotNull null
      hour to minute
    }
    if (parsed.isEmpty()) return null

    var best: Long? = null
    for ((hour, minute) in parsed) {
      val cal = Calendar.getInstance(zone).apply {
        timeInMillis = nowMillis
        set(Calendar.HOUR_OF_DAY, hour)
        set(Calendar.MINUTE, minute)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
        if (timeInMillis <= nowMillis + 5_000L) {
          add(Calendar.DAY_OF_YEAR, 1)
        }
      }
      val candidate = cal.timeInMillis
      if (best == null || candidate < best) {
        best = candidate
      }
    }
    return best
  }

  fun formatNextRun(context: Context): String {
    val prefs = SnapStreakPrefs(context)
    if (!prefs.scheduleEnabled) return "Disabled"
    val next = computeNextTriggerMillis(prefs.scheduleTimes, System.currentTimeMillis())
      ?: return "No valid times"
    val fmt = SimpleDateFormat("EEE MMM d, HH:mm", Locale.US)
    return fmt.format(Date(next))
  }

  fun canScheduleExact(context: Context): Boolean {
    val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
      am.canScheduleExactAlarms()
    } else {
      true
    }
  }

  fun scheduleNext(context: Context) {
    val appCtx = context.applicationContext
    val am = appCtx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
    val pending = buildPendingIntent(appCtx)
    val prefs = SnapStreakPrefs(appCtx)

    if (!prefs.scheduleEnabled) {
      am.cancel(pending)
      return
    }

    val nextMillis = computeNextTriggerMillis(prefs.scheduleTimes, System.currentTimeMillis())
    if (nextMillis == null) {
      am.cancel(pending)
      return
    }

    try {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !am.canScheduleExactAlarms()) {
        am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, nextMillis, pending)
        LogStore.log("WARN", "Scheduled inexact alarm (grant Exact Alarms for precise locked-screen timing).")
      } else {
        am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, nextMillis, pending)
      }
      val fmt = SimpleDateFormat("EEE HH:mm", Locale.US)
      LogStore.log("INFO", "Next scheduled streak run: ${fmt.format(Date(nextMillis))}")
    } catch (e: SecurityException) {
      am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, nextMillis, pending)
      LogStore.log("WARN", "Exact alarm permission missing; fell back to allow-while-idle alarm.")
    }
  }

  private fun buildPendingIntent(context: Context): PendingIntent {
    val intent = Intent(context, StreakAlarmReceiver::class.java)
    return PendingIntent.getBroadcast(
      context,
      REQUEST_CODE,
      intent,
      PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
  }
}
