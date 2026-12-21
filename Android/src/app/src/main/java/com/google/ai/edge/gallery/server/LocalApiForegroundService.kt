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

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import com.google.ai.edge.gallery.MainActivity
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

private const val TAG = "LocalApiFgService"
private const val CHANNEL_ID = "local_api_server_channel"
private const val CHANNEL_NAME = "Local OpenAI API Server"
private const val NOTIFICATION_ID = 41080

/** Foreground service keeping [LocalApiServer] alive while serving local OpenAI API requests. */
@AndroidEntryPoint
class LocalApiForegroundService : Service() {
  @Inject lateinit var server: LocalApiServer
  @Inject lateinit var controller: LocalApiController

  private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private var lanIpRefreshJob: Job? = null
  private var wakeLock: PowerManager.WakeLock? = null
  private var wifiLock: WifiManager.WifiLock? = null
  private var locksHeld: Boolean = false
  private var isForeground: Boolean = false
  private var stoppedNotified: Boolean = false

  companion object {
    const val ACTION_START = "com.google.ai.edge.gallery.server.action.START"
    const val ACTION_STOP = "com.google.ai.edge.gallery.server.action.STOP"
    const val EXTRA_HOST = "extra_host"
    const val EXTRA_PORT = "extra_port"
  }

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onCreate() {
    super.onCreate()
    createNotificationChannel()
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    when (intent?.action) {
      ACTION_STOP -> {
        stopServerAndService(error = null)
        return START_NOT_STICKY
      }
      ACTION_START,
      null -> {
        stoppedNotified = false
        lanIpRefreshJob?.cancel()
        lanIpRefreshJob = null

        val currentState = controller.state.value
        val defaultHost = if (currentState.configuredAllowLan) "0.0.0.0" else "127.0.0.1"
        val host = intent?.getStringExtra(EXTRA_HOST) ?: defaultHost
        val port =
          intent?.getIntExtra(EXTRA_PORT, currentState.configuredPort)
            ?: currentState.configuredPort

        promoteToForeground(buildNotification("Starting on http://$host:$port"))
        if (port !in MIN_LOCAL_API_PORT..MAX_LOCAL_API_PORT) {
          stopServerAndService(
            error =
              "Invalid port: $port. Port must be between $MIN_LOCAL_API_PORT and $MAX_LOCAL_API_PORT."
          )
          return START_NOT_STICKY
        }

        try {
          val acquiredLocks = acquireLocks()
          server.start(host = host, port = port)
          controller.onStarted(host = host, port = port, locksHeld = acquiredLocks)
          updateNotification("Listening on ${controller.state.value.baseUrl}")
          if (host == "0.0.0.0") {
            lanIpRefreshJob =
              serviceScope.launch {
                controller.refreshLanIp()
                if (isForeground && controller.state.value.running) {
                  updateNotification("Listening on ${controller.state.value.baseUrl}")
                }
              }
          }
        } catch (e: Exception) {
          Log.e(TAG, "Failed to start local API server", e)
          stopServerAndService(error = e.message ?: "Failed to start local API server.")
          return START_NOT_STICKY
        }
        return START_STICKY
      }
      else -> return START_NOT_STICKY
    }
  }

  override fun onDestroy() {
    lanIpRefreshJob?.cancel()
    lanIpRefreshJob = null
    serviceScope.cancel()
    releaseLocks()
    runCatching { server.stop() }
    isForeground = false
    if (
      !stoppedNotified &&
        (controller.state.value.running || controller.activeModelRegistry.activeLiteRtModel() != null)
    ) {
      stoppedNotified = true
      controller.onStopped(error = null)
    }
    super.onDestroy()
  }

  private fun stopServerAndService(error: String?) {
    lanIpRefreshJob?.cancel()
    lanIpRefreshJob = null
    releaseLocks()
    runCatching { server.stop() }
    if (!stoppedNotified) {
      stoppedNotified = true
      controller.onStopped(error = error)
    }
    if (isForeground) {
      runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
      isForeground = false
    }
    stopSelf()
  }

  private fun acquireLocks(): Boolean {
    runCatching {
        if (wakeLock?.isHeld != true) {
          val powerManager = getSystemService(PowerManager::class.java)
          wakeLock =
            powerManager
              ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:LocalApiServerWakeLock")
              ?.apply {
                setReferenceCounted(false)
                acquire()
              }
        }
      }
      .onFailure { Log.w(TAG, "Failed to acquire wake lock", it) }
    runCatching {
        if (wifiLock?.isHeld != true) {
          val wifiManager = applicationContext.getSystemService(WifiManager::class.java)
          val lockMode =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
              WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
              @Suppress("DEPRECATION") WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
          wifiLock =
            wifiManager?.createWifiLock(lockMode, "$packageName:LocalApiServerWifiLock")?.apply {
              setReferenceCounted(false)
              acquire()
            }
        }
      }
      .onFailure { Log.w(TAG, "Failed to acquire wifi lock", it) }
    locksHeld = (wakeLock?.isHeld == true) || (wifiLock?.isHeld == true)
    return locksHeld
  }

  private fun releaseLocks() {
    runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
      .onFailure { Log.w(TAG, "Failed to release wake lock", it) }
    wakeLock = null
    runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
      .onFailure { Log.w(TAG, "Failed to release wifi lock", it) }
    wifiLock = null
    locksHeld = false
  }

  private fun promoteToForeground(notification: Notification) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
      startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
    } else {
      startForeground(NOTIFICATION_ID, notification)
    }
    isForeground = true
  }

  private fun updateNotification(contentText: String) {
    val notificationManager = getSystemService(NotificationManager::class.java)
    notificationManager?.notify(NOTIFICATION_ID, buildNotification(contentText))
  }

  private fun createNotificationChannel() {
    val notificationManager = getSystemService(NotificationManager::class.java) ?: return
    val channel =
      NotificationChannel(CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_LOW).apply {
        description = "Runs the on-device OpenAI-compatible HTTP server."
      }
    notificationManager.createNotificationChannel(channel)
  }

  private fun buildNotification(contentText: String): Notification {
    val openAppIntent =
      Intent(this, MainActivity::class.java).apply {
        flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
      }
    val openAppPendingIntent =
      PendingIntent.getActivity(
        this,
        0,
        openAppIntent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
      )

    val stopIntent =
      Intent(this, LocalApiForegroundService::class.java).apply { action = ACTION_STOP }
    val stopPendingIntent =
      PendingIntent.getService(
        this,
        1,
        stopIntent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
      )

    return NotificationCompat.Builder(this, CHANNEL_ID)
      .setContentTitle("Local OpenAI API")
      .setContentText(contentText)
      .setSmallIcon(android.R.drawable.ic_dialog_info)
      .setOngoing(true)
      .setContentIntent(openAppPendingIntent)
      .addAction(0, "Stop", stopPendingIntent)
      .build()
  }
}
