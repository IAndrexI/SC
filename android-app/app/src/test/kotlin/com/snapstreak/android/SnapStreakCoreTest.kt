package com.snapstreak.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

class SnapStreakCoreTest {

  private val utc = TimeZone.getTimeZone("UTC")

  private fun utcMillis(year: Int, monthZeroBased: Int, day: Int, hour: Int, minute: Int): Long {
    return Calendar.getInstance(utc).apply {
      set(year, monthZeroBased, day, hour, minute, 0)
      set(Calendar.MILLISECOND, 0)
    }.timeInMillis
  }

  @Test
  fun nextTrigger_picksSameDayUpcomingTime() {
    val now = utcMillis(2026, Calendar.DECEMBER, 23, 8, 30)
    val next = StreakAlarmScheduler.computeNextTriggerMillis(listOf("09:00", "21:00"), now, utc)
    assertNotNull(next)
    assertEquals(utcMillis(2026, Calendar.DECEMBER, 23, 9, 0), next)
  }

  @Test
  fun nextTrigger_rollsOverToNextDayWhenAllPassed() {
    val now = utcMillis(2026, Calendar.DECEMBER, 23, 22, 0)
    val next = StreakAlarmScheduler.computeNextTriggerMillis(listOf("09:00", "21:00"), now, utc)
    assertNotNull(next)
    assertEquals(utcMillis(2026, Calendar.DECEMBER, 24, 9, 0), next)
  }

  @Test
  fun nextTrigger_ignoresInvalidTimesAndReturnsNullWhenEmpty() {
    val now = utcMillis(2026, Calendar.DECEMBER, 23, 10, 0)
    assertNull(StreakAlarmScheduler.computeNextTriggerMillis(emptyList(), now, utc))
    assertNull(StreakAlarmScheduler.computeNextTriggerMillis(listOf("25:99", "bad"), now, utc))
    val next = StreakAlarmScheduler.computeNextTriggerMillis(listOf("bad", "21:15", "99:00"), now, utc)
    assertEquals(utcMillis(2026, Calendar.DECEMBER, 23, 21, 15), next)
  }

  @Test
  fun parseFriends_handlesCommasNewlinesAndWhitespace() {
    val parsed = SnapStreakPrefs.parseFriends("  *//Eric\\* , Dylan \n  Alice  , , ")
    assertEquals(listOf("*//Eric\\*", "Dylan", "Alice"), parsed)
  }

  @Test
  fun parseScheduleTimes_filtersValid24hTimes() {
    val parsed = SnapStreakPrefs.parseScheduleTimes("09:00, 21:30\n7:05, 24:00, nope")
    assertEquals(listOf("09:00", "21:30", "7:05"), parsed)
  }

  @Test
  fun buildConfigJson_includesRequiredKeysAndDefaults() {
    val json = SnapStreakPrefs.buildConfigJson(
      friends = emptyList(),
      streakMode = "ai_steps",
      selectionMethod = "direct",
      shortcutName = "Streaks",
      stepDelaySeconds = 1.5f,
      macroStepsJson = SnapStreakPrefs.DEFAULT_MACRO_JSON,
      previewOnly = false,
      maxFullRetries = 1,
    )
    assertTrue(json.contains("\"streakMode\":\"ai_steps\""))
    assertTrue(json.contains("\"maxStepRetries\":3"))
    assertTrue(json.contains("\"maxFullRetries\":1"))
    assertTrue(json.contains("Dylan"))
  }
}
