/*
 * Copyright 2026 Google LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.google.ai.edge.gallery.server

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Debug
import android.os.PowerManager

data class DevicePerformanceSnapshot(
  val appMemoryMb: Int,
  val availableRamMb: Long,
  val totalRamMb: Long,
  val lowMemory: Boolean,
  val batteryTempC: Float?,
  val thermalStatusLabel: String,
)

/** Collects point-in-time memory, battery temperature, and thermal status metrics. */
object DeviceDiagnostics {
  fun collect(context: Context): DevicePerformanceSnapshot {
    val appMemoryMb = readAppMemoryMb()

    val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
    val memInfo = ActivityManager.MemoryInfo()
    activityManager?.getMemoryInfo(memInfo)
    val availableRamMb = memInfo.availMem / (1024L * 1024L)
    val totalRamMb = memInfo.totalMem / (1024L * 1024L)

    val batteryIntent =
      runCatching { context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) }
        .getOrNull()
    val rawTemp = batteryIntent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
    val batteryTempC =
      if (rawTemp != null && rawTemp != Int.MIN_VALUE) {
        rawTemp / 10.0f
      } else {
        null
      }

    val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
    val thermalStatusLabel =
      when (powerManager?.currentThermalStatus) {
        PowerManager.THERMAL_STATUS_NONE -> "Normal"
        PowerManager.THERMAL_STATUS_LIGHT -> "Light"
        PowerManager.THERMAL_STATUS_MODERATE -> "Moderate"
        PowerManager.THERMAL_STATUS_SEVERE -> "Severe"
        PowerManager.THERMAL_STATUS_CRITICAL -> "Critical"
        PowerManager.THERMAL_STATUS_EMERGENCY -> "Emergency"
        PowerManager.THERMAL_STATUS_SHUTDOWN -> "Shutdown"
        else -> "Unknown"
      }

    return DevicePerformanceSnapshot(
      appMemoryMb = appMemoryMb,
      availableRamMb = availableRamMb,
      totalRamMb = totalRamMb,
      lowMemory = memInfo.lowMemory,
      batteryTempC = batteryTempC,
      thermalStatusLabel = thermalStatusLabel,
    )
  }

  private fun readAppMemoryMb(): Int {
    val debugMemInfo = Debug.MemoryInfo()
    Debug.getMemoryInfo(debugMemInfo)
    val pssMb = debugMemInfo.totalPss / 1024
    if (pssMb > 0) {
      return pssMb
    }
    val runtime = Runtime.getRuntime()
    return ((runtime.totalMemory() - runtime.freeMemory()) / (1024L * 1024L)).toInt()
  }
}
