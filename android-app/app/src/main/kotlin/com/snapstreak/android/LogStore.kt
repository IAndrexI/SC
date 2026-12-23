package com.snapstreak.android

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class LogEntry(
  val timestamp: String,
  val level: String,
  val message: String,
)

data class RunState(
  val running: Boolean = false,
  val currentStep: Int = 0,
  val totalSteps: Int = 6,
  val stepLabel: String = "Idle",
  val lastResult: String = "Ready",
  val lastRunTime: String = "Never",
)

object LogStore {
  private const val MAX_LOGS = 250
  private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

  private val _logs = MutableStateFlow<List<LogEntry>>(emptyList())
  val logs: StateFlow<List<LogEntry>> = _logs.asStateFlow()

  private val _runState = MutableStateFlow(RunState())
  val runState: StateFlow<RunState> = _runState.asStateFlow()

  fun log(level: String, message: String) {
    val ts = synchronized(timeFmt) { timeFmt.format(Date()) }
    val entry = LogEntry(ts, level.uppercase(Locale.US), message)
    val current = _logs.value
    _logs.value = (listOf(entry) + current).take(MAX_LOGS)
  }

  fun clear() {
    _logs.value = emptyList()
  }

  fun updateStep(running: Boolean, step: Int, total: Int, label: String) {
    _runState.value = _runState.value.copy(
      running = running,
      currentStep = step,
      totalSteps = total.coerceAtLeast(1),
      stepLabel = label.ifBlank { if (running) "Running..." else "Idle" },
    )
  }

  fun markCompleted(success: Boolean, summary: String) {
    val ts = synchronized(timeFmt) { timeFmt.format(Date()) }
    _runState.value = _runState.value.copy(
      running = false,
      currentStep = 0,
      stepLabel = "Idle",
      lastResult = summary.ifBlank { if (success) "Sent" else "Failed" },
      lastRunTime = ts,
    )
  }
}
