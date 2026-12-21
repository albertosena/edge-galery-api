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
import com.google.ai.edge.gallery.data.Model
import dagger.hilt.android.qualifiers.ApplicationContext
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.CopyOnWriteArrayList
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

const val MIN_LOCAL_API_PORT = 1024
const val MAX_LOCAL_API_PORT = 65535
const val DEFAULT_LOCAL_API_PORT = 8080

data class LocalApiState(
  val running: Boolean = false,
  val host: String = "0.0.0.0",
  val port: Int = DEFAULT_LOCAL_API_PORT,
  val allowLan: Boolean = true,
  val configuredPort: Int = port,
  val configuredAllowLan: Boolean = allowLan,
  val lanIp: String? = null,
  val error: String? = null,
  val locksHeld: Boolean = false,
) {
  val baseUrl: String
    get() {
      val displayHost =
        if (host == "0.0.0.0") {
          lanIp ?: "127.0.0.1"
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
  internal var ioDispatcher: CoroutineDispatcher = Dispatchers.IO
  internal var lanIpResolver: () -> String? = ::resolveLocalLanIpv4

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val _state = MutableStateFlow(LocalApiState())
  val state: StateFlow<LocalApiState> = _state.asStateFlow()

  @Volatile private var onServerStoppedListener: ((previouslyActiveModel: Model?) -> Unit)? = null
  private val stopListeners = CopyOnWriteArrayList<(previouslyActiveModel: Model?) -> Unit>()

  fun updatePort(port: Int) {
    if (port !in MIN_LOCAL_API_PORT..MAX_LOCAL_API_PORT) return
    _state.update { current ->
      current.copy(
        configuredPort = port,
        port = if (current.running) current.port else port,
      )
    }
  }

  fun updateAllowLan(allowLan: Boolean) {
    _state.update { current ->
      val nextHost =
        if (current.running) {
          current.host
        } else {
          if (allowLan) "0.0.0.0" else "127.0.0.1"
        }
      current.copy(
        configuredAllowLan = allowLan,
        allowLan = if (current.running) current.allowLan else allowLan,
        host = nextHost,
      )
    }
  }

  suspend fun refreshLanIp(): String? {
    val resolved = withContext(ioDispatcher) { lanIpResolver() }
    _state.update { current -> current.copy(lanIp = resolved) }
    return resolved
  }

  fun isServingModel(model: Model): Boolean = isServingModelName(model.name)

  fun isServingModelName(modelName: String): Boolean =
    state.value.running && activeModelRegistry.activeModelName() == modelName

  fun setOnServerStoppedListener(listener: ((previouslyActiveModel: Model?) -> Unit)?) {
    onServerStoppedListener = listener
  }

  fun addOnServerStoppedListener(listener: (previouslyActiveModel: Model?) -> Unit) {
    stopListeners.addIfAbsent(listener)
  }

  fun removeOnServerStoppedListener(listener: (previouslyActiveModel: Model?) -> Unit) {
    stopListeners.remove(listener)
  }

  fun start(
    port: Int = _state.value.configuredPort,
    allowLan: Boolean = _state.value.configuredAllowLan,
  ) {
    if (port !in MIN_LOCAL_API_PORT..MAX_LOCAL_API_PORT) {
      val message =
        "Invalid port: $port. Port must be between $MIN_LOCAL_API_PORT and $MAX_LOCAL_API_PORT."
      _state.update { it.copy(running = false, error = message) }
      telemetry.add(message)
      return
    }

    val host = if (allowLan) "0.0.0.0" else "127.0.0.1"
    _state.update {
      it.copy(
        host = host,
        port = port,
        allowLan = allowLan,
        configuredPort = port,
        configuredAllowLan = allowLan,
        error = null,
      )
    }
    if (allowLan) {
      scope.launch(ioDispatcher) { refreshLanIp() }
    }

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
      _state.update {
        it.copy(running = false, host = host, port = port, locksHeld = false, error = message)
      }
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

  internal fun onStarted(host: String, port: Int, locksHeld: Boolean = false) {
    val allowLan = host == "0.0.0.0"
    val newState =
      _state.updateAndGet { current ->
        current.copy(
          running = true,
          host = host,
          port = port,
          allowLan = allowLan,
          configuredPort = port,
          configuredAllowLan = allowLan,
          error = null,
          locksHeld = locksHeld,
        )
      }
    telemetry.add("Local API server ready at ${newState.baseUrl} (bound $host:$port)")
  }

  internal fun onStopped(error: String? = null) {
    val previousModel = activeModelRegistry.activeLiteRtModel()
    activeModelRegistry.setActiveModel(null)
    var wasRunning = false
    _state.update { current ->
      wasRunning = current.running
      val stoppedHost = if (current.configuredAllowLan) "0.0.0.0" else "127.0.0.1"
      current.copy(
        running = false,
        host = stoppedHost,
        port = current.configuredPort,
        allowLan = current.configuredAllowLan,
        locksHeld = false,
        error = error,
      )
    }
    if (error != null) {
      telemetry.add("Local API server stopped with error: $error")
    } else if (wasRunning || previousModel != null) {
      telemetry.add("Local API server stopped")
    }
    if (wasRunning || previousModel != null || error != null) {
      onServerStoppedListener?.let { listener -> runCatching { listener(previousModel) } }
      for (listener in stopListeners) {
        runCatching { listener(previousModel) }
      }
    }
  }
}
