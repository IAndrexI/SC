package com.snapstreak.android

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat

class StreakAlarmReceiver : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent) {
    LogStore.log("INFO", "Alarm fired — launching locked-screen SnapStreak runner...")
    val serviceIntent = Intent(context, StreakRunnerService::class.java).apply {
      putExtra(StreakRunnerService.EXTRA_TRIGGER, "scheduled_alarm")
    }
    try {
      ContextCompat.startForegroundService(context, serviceIntent)
    } catch (e: Exception) {
      LogStore.log("ERROR", "Failed to start StreakRunnerService: ${e.message}")
    }
    StreakAlarmScheduler.scheduleNext(context)
  }
}
