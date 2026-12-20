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

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import java.net.Inet4Address
import java.net.NetworkInterface
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class LocalApiState(
  val running: Boolean = false,
  val host: String = "0.0.0.0",
  val port: Int = 8080,
  val lanIp: String? = null,
  val error: String? = null,
) {
  val baseUrl: String
    get() {
      val displayHost =
        if (host == "0.0.0.0") {
          lanIp ?: resolveLocalLanIpv4() ?: "127.0.0.1"
        } else {
          host
        }
      return "http://$displayHost:$port/v1"
    }
}

internal fun resolveLocalLanIpv4(): String? {
  return runCatching {
      val interfaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
      val candidates =
        interfaces
          .filter { iface ->
            runCatching { iface.isUp && !iface.isLoopback && !iface.isVirtual }.getOrDefault(false)
          }
          .flatMap { iface ->
            val name = iface.name.orEmpty().lowercase()
            val priority =
              when {
                name.startsWith("wlan") || name.startsWith("wifi") -> 0
                name.startsWith("eth") || name.startsWith("en") -> 1
                else -> 2
              }
            iface.inetAddresses.toList().filterIsInstance<Inet4Address>().mapNotNull { addr ->
              if (!addr.isLoopbackAddress && addr.isSiteLocalAddress) {
                priority to addr.hostAddress
              } else {
                null
              }
            }
          }
          .sortedBy { it.first }
      candidates.firstOrNull()?.second
    }
    .getOrNull()
}

/** Coordinates lifecycle and state of [LocalApiForegroundService] for UI and telemetry callers. */
@Singleton
class LocalApiController
@Inject
constructor(
  @ApplicationContext private val context: Context,
  val telemetry: LocalApiTelemetryStore,
  val activeModelRegistry: ActiveModelRegistry,
) {
  private val _state = MutableStateFlow(LocalApiState())
  val state: StateFlow<LocalApiState> = _state.asStateFlow()

  fun start(port: Int, allowLan: Boolean) {
    if (port !in 1..65535) {
      val message = "Invalid port: $port. Port must be between 1 and 65535."
      _state.update { it.copy(running = false, error = message) }
      telemetry.add(message)
      return
    }

    val host = if (allowLan) "0.0.0.0" else "127.0.0.1"
    val intent =
      Intent(context, LocalApiForegroundService::class.java).apply {
        action = LocalApiForegroundService.ACTION_START
        putExtra(LocalApiForegroundService.EXTRA_HOST, host)
        putExtra(LocalApiForegroundService.EXTRA_PORT, port)
      }

    try {
      ContextCompat.startForegroundService(context, intent)
    } catch (e: Exception) {
      val message = e.message ?: "Failed to start local API service."
      _state.update { it.copy(running = false, host = host, port = port, error = message) }
      telemetry.add("Failed to start Local API service: $message")
    }
  }

  fun stop() {
    val intent =
      Intent(context, LocalApiForegroundService::class.java).apply {
        action = LocalApiForegroundService.ACTION_STOP
      }
    try {
      context.startService(intent)
    } catch (_: Exception) {
      runCatching { context.stopService(Intent(context, LocalApiForegroundService::class.java)) }
      onStopped(null)
    }
  }

  fun log(message: String) {
    telemetry.add(message)
  }

  internal fun onStarted(host: String, port: Int) {
    val lanIp = if (host == "0.0.0.0") resolveLocalLanIpv4() else null
    val newState = LocalApiState(running = true, host = host, port = port, lanIp = lanIp, error = null)
    _state.value = newState
    telemetry.add("Local API server ready at ${newState.baseUrl} (bound $host:$port)")
  }

  internal fun onStopped(error: String? = null) {
    _state.update { it.copy(running = false, error = error) }
    if (error != null) {
      telemetry.add("Local API server stopped with error: $error")
    } else {
      telemetry.add("Local API server stopped")
    }
  }
}
