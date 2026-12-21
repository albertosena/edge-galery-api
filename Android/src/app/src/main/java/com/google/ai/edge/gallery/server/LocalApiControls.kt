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

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.google.ai.edge.gallery.data.DataStoreRepository
import com.google.ai.edge.gallery.ui.common.SMALL_BUTTON_CONTENT_PADDING
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Stable Compose test tags shared across the Local API screen, Home card, and ConfigDialog tab. */
object LocalApiTestTags {
  const val HOME_LOCAL_API_CARD = "home_local_api_card"
  const val STATUS_BADGE = "local_api_status_badge"
  const val BASE_URL_TEXT = "local_api_base_url"
  const val COPY_URL_BUTTON = "local_api_copy_url_button"
  const val PORT_INPUT = "local_api_port_input"
  const val ALLOW_LAN_SWITCH = "local_api_allow_lan_switch"
  const val START_STOP_BUTTON = "local_api_start_stop_button"
  const val ERROR_BANNER = "local_api_error_banner"
  const val MODELS_LIST = "local_api_models_list"
  const val LOGS_BOX = "local_api_logs_box"
  const val CLEAR_LOGS_BUTTON = "local_api_clear_logs_button"
  const val REMOTE_CONTROL_SWITCH = "local_api_remote_control_switch"
  const val REMOTE_CONTROL_LAN_SWITCH = "local_api_remote_control_lan_switch"
  const val REMOTE_CONTROL_TOKEN_TEXT = "local_api_remote_control_token"
  const val REMOTE_CONTROL_COPY_TOKEN_BUTTON = "local_api_remote_control_copy_token"
  const val REMOTE_CONTROL_REGENERATE_TOKEN_BUTTON = "local_api_remote_control_regenerate_token"
  const val CONFIG_DIALOG_LOCAL_API_PANEL = "config_dialog_local_api_panel"
  const val CONFIG_DIALOG_OPEN_FULL_DASHBOARD = "config_dialog_open_full_dashboard"
  const val CONFIG_DIALOG_MODEL_CONFIGS_LOCKED_BANNER = "config_dialog_model_configs_locked_banner"
}

/** Optional navigation hook provided by [GalleryNavHost] to open the full Local API dashboard. */
val LocalOpenLocalApiScreen = staticCompositionLocalOf<(() -> Unit)?> { null }

/** Returns whether Android 17+ `ACCESS_LOCAL_NETWORK` permission must be requested before LAN bind. */
fun requiresLocalNetworkPermission(context: Context): Boolean {
  val isDefinedOnDevice =
    runCatching {
        context.packageManager.getPermissionInfo(Manifest.permission.ACCESS_LOCAL_NETWORK, 0)
      }
      .isSuccess
  if (!isDefinedOnDevice) return false
  return ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_LOCAL_NETWORK) !=
    PackageManager.PERMISSION_GRANTED
}

/** Copies [text] to the Android system clipboard under [label]. */
fun copyToClipboard(context: Context, label: String, text: String) {
  val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
  clipboard?.setPrimaryClip(ClipData.newPlainText(label, text))
}

/** Opens the Android battery optimization settings screen for this app. */
fun openBatteryOptimizationSettings(context: Context) {
  val requestIntent =
    Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
      data = Uri.parse("package:${context.packageName}")
      addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
  try {
    context.startActivity(requestIntent)
  } catch (_: Exception) {
    val fallbackIntent =
      Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      }
    try {
      context.startActivity(fallbackIntent)
    } catch (_: Exception) {
      // No battery optimization settings activity available on this device.
    }
  }
}

/** Masks a secret token for on-screen display while keeping its prefix and suffix recognizable. */
fun maskSecretToken(token: String): String {
  if (token.isBlank()) return ""
  if (token.length <= 12) {
    return if (token.length <= 4) "••••" else "${token.take(4)}••••"
  }
  return "${token.take(8)}••••${token.takeLast(4)}"
}

/** Pill badge displaying Running / Starting / Stopped state for the Local API Server. */
@Composable
fun StatusBadge(running: Boolean, starting: Boolean, modifier: Modifier = Modifier) {
  val containerColor =
    when {
      running -> MaterialTheme.colorScheme.primaryContainer
      starting -> MaterialTheme.colorScheme.tertiaryContainer
      else -> MaterialTheme.colorScheme.surfaceContainerHighest
    }
  val contentColor =
    when {
      running -> MaterialTheme.colorScheme.onPrimaryContainer
      starting -> MaterialTheme.colorScheme.onTertiaryContainer
      else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
  val label =
    when {
      running -> "Running"
      starting -> "Starting"
      else -> "Stopped"
    }
  Box(
    modifier =
      modifier
        .testTag(LocalApiTestTags.STATUS_BADGE)
        .clip(RoundedCornerShape(999.dp))
        .background(containerColor)
        .padding(horizontal = 12.dp, vertical = 4.dp)
  ) {
    Text(
      text = label,
      style = MaterialTheme.typography.labelMedium,
      fontWeight = FontWeight.Medium,
      color = contentColor,
    )
  }
}

/**
 * Shared Local API Server status, base URL, port, LAN toggle, model-switch banner, error display,
 * and Start/Stop controls reused by both [LocalApiServerScreen] and `ConfigDialog`.
 */
@Composable
fun LocalApiConnectionControls(
  serverState: LocalApiState,
  activeModelName: String?,
  portInput: String,
  onPortInputChange: (String) -> Unit,
  portError: Boolean,
  allowLan: Boolean,
  onAllowLanChange: (Boolean) -> Unit,
  controlsEnabled: Boolean,
  canStart: Boolean,
  isStarting: Boolean,
  errorMessage: String?,
  onStartConfirmed: () -> Unit,
  onStopClick: () -> Unit,
  modifier: Modifier = Modifier,
  title: String = "Status & Connection",
  startButtonLabel: String = "Start Server",
  startingButtonLabel: String = "Loading Model...",
  differentModelBannerText: String? = null,
  switchModelButtonLabel: String = "Switch to this model",
  onSwitchToThisModel: (() -> Unit)? = null,
  switchingModel: Boolean = false,
  standbyHint: String? = null,
  onPermissionRequested: () -> Unit = {},
  onPermissionGranted: () -> Unit = {},
  onPermissionDenied: (String) -> Unit = {},
  onCopiedBaseUrl: ((String) -> Unit)? = null,
) {
  val context = LocalContext.current
  var urlCopied by remember { mutableStateOf(false) }

  LaunchedEffect(urlCopied) {
    if (urlCopied) {
      delay(2000L)
      urlCopied = false
    }
  }

  val latestOnStartConfirmed by rememberUpdatedState(onStartConfirmed)
  val latestOnPermissionRequested by rememberUpdatedState(onPermissionRequested)
  val latestOnPermissionGranted by rememberUpdatedState(onPermissionGranted)
  val latestOnPermissionDenied by rememberUpdatedState(onPermissionDenied)

  val hasActivityResultRegistry = LocalActivityResultRegistryOwner.current != null
  val localNetworkPermissionLauncher =
    if (hasActivityResultRegistry) {
      rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
          latestOnPermissionGranted()
          latestOnStartConfirmed()
        } else {
          latestOnPermissionDenied(
            "Local network permission denied. Allow 'Local network' in Android App Settings so other PCs on Wi-Fi can connect."
          )
        }
      }
    } else {
      null
    }

  fun requestStartWithPermissionCheck() {
    if (localNetworkPermissionLauncher != null && allowLan && requiresLocalNetworkPermission(context)) {
      latestOnPermissionRequested()
      localNetworkPermissionLauncher.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
      return
    }
    latestOnStartConfirmed()
  }

  Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(12.dp)) {
    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Text(
        text = title,
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold,
      )
      StatusBadge(running = serverState.running, starting = isStarting)
    }

    val modelStatusLine =
      when {
        !activeModelName.isNullOrBlank() -> "Active model: $activeModelName"
        serverState.running -> "Mode: Standby (no model loaded)"
        else -> null
      }
    if (modelStatusLine != null) {
      Text(
        text = modelStatusLine,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
    }

    if (!differentModelBannerText.isNullOrBlank()) {
      Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.tertiaryContainer,
        modifier = Modifier.fillMaxWidth(),
      ) {
        Column(
          modifier = Modifier.fillMaxWidth().padding(12.dp),
          verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          Text(
            text = differentModelBannerText,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onTertiaryContainer,
            fontWeight = FontWeight.Medium,
          )
          if (onSwitchToThisModel != null) {
            FilledTonalButton(
              onClick = onSwitchToThisModel,
              enabled = !switchingModel,
              contentPadding = SMALL_BUTTON_CONTENT_PADDING,
            ) {
              if (switchingModel) {
                CircularProgressIndicator(
                  strokeWidth = 2.dp,
                  modifier = Modifier.size(16.dp),
                )
              } else {
                Icon(
                  imageVector = Icons.Rounded.SwapHoriz,
                  contentDescription = null,
                  modifier = Modifier.size(16.dp),
                )
              }
              Spacer(modifier = Modifier.width(6.dp))
              Text(if (switchingModel) "Switching..." else switchModelButtonLabel)
            }
          }
        }
      }
    }

    // OpenAI Base URL row with inline temporary "Copied" confirmation.
    Surface(
      shape = RoundedCornerShape(12.dp),
      color = MaterialTheme.colorScheme.surfaceContainerHigh,
      modifier = Modifier.fillMaxWidth(),
    ) {
      Row(
        modifier =
          Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        Column(modifier = Modifier.weight(1f)) {
          Text(
            text = "OpenAI Base URL",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
          Text(
            text = serverState.baseUrl,
            style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.testTag(LocalApiTestTags.BASE_URL_TEXT),
          )
        }
        TextButton(
          onClick = {
            copyToClipboard(
              context = context,
              label = "OpenAI Base URL",
              text = serverState.baseUrl,
            )
            urlCopied = true
            onCopiedBaseUrl?.invoke(serverState.baseUrl)
          },
          contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
          modifier = Modifier.testTag(LocalApiTestTags.COPY_URL_BUTTON),
        ) {
          Icon(
            imageVector = if (urlCopied) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
            contentDescription = if (urlCopied) "Copied" else "Copy OpenAI Base URL",
            modifier = Modifier.size(18.dp),
          )
          if (urlCopied) {
            Spacer(modifier = Modifier.width(4.dp))
            Text(text = "Copied", style = MaterialTheme.typography.labelMedium)
          }
        }
      }
    }

    OutlinedTextField(
      value = portInput,
      onValueChange = onPortInputChange,
      label = { Text("Port") },
      singleLine = true,
      enabled = controlsEnabled,
      isError = portError,
      supportingText =
        if (portError) {
          { Text("Port must be between $MIN_LOCAL_API_PORT and $MAX_LOCAL_API_PORT") }
        } else {
          null
        },
      keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
      modifier = Modifier.fillMaxWidth().testTag(LocalApiTestTags.PORT_INPUT),
    )

    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
        Text(text = "Allow LAN access", style = MaterialTheme.typography.bodyMedium)
        Text(
          text =
            if (allowLan) "Bind to 0.0.0.0 so devices on Wi-Fi can connect"
            else "Bind to 127.0.0.1 (this device only)",
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
      Switch(
        checked = allowLan,
        onCheckedChange = onAllowLanChange,
        enabled = controlsEnabled,
        modifier = Modifier.testTag(LocalApiTestTags.ALLOW_LAN_SWITCH),
      )
    }

    if (!standbyHint.isNullOrBlank()) {
      Text(
        text = standbyHint,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
    }

    if (!errorMessage.isNullOrBlank()) {
      Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.errorContainer,
        modifier = Modifier.fillMaxWidth().testTag(LocalApiTestTags.ERROR_BANNER),
      ) {
        Text(
          text = errorMessage,
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onErrorContainer,
          modifier = Modifier.padding(12.dp),
        )
      }
    }

    if (serverState.running) {
      Button(
        onClick = onStopClick,
        colors =
          ButtonDefaults.buttonColors(
            containerColor = MaterialTheme.colorScheme.error,
            contentColor = MaterialTheme.colorScheme.onError,
          ),
        modifier = Modifier.fillMaxWidth().testTag(LocalApiTestTags.START_STOP_BUTTON),
      ) {
        Icon(
          imageVector = Icons.Rounded.Stop,
          contentDescription = null,
          modifier = Modifier.size(18.dp),
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text("Stop Server")
      }
    } else {
      Button(
        onClick = { requestStartWithPermissionCheck() },
        enabled = canStart,
        modifier = Modifier.fillMaxWidth().testTag(LocalApiTestTags.START_STOP_BUTTON),
      ) {
        if (isStarting) {
          CircularProgressIndicator(
            strokeWidth = 2.dp,
            modifier = Modifier.size(18.dp),
            color = MaterialTheme.colorScheme.onPrimary,
          )
          Spacer(modifier = Modifier.width(8.dp))
          Text(startingButtonLabel)
        } else {
          Icon(
            imageVector = Icons.Rounded.PlayArrow,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
          )
          Spacer(modifier = Modifier.width(8.dp))
          Text(startButtonLabel)
        }
      }
    }
  }
}

/**
 * Shared opt-in Remote Control API controls persisted in [DataStoreRepository], with Bearer token
 * masking, inline copy feedback, regeneration, and LAN plaintext HTTP security warning.
 */
@Composable
fun RemoteControlControls(
  dataStoreRepository: DataStoreRepository,
  modifier: Modifier = Modifier,
  compact: Boolean = false,
  onRemoteControlChanged: ((Boolean) -> Unit)? = null,
  onAllowLanRemoteControlChanged: ((Boolean) -> Unit)? = null,
  onCopiedToken: (() -> Unit)? = null,
  onTokenRegenerated: (() -> Unit)? = null,
) {
  val context = LocalContext.current
  val scope = rememberCoroutineScope()

  var loaded by remember(dataStoreRepository) { mutableStateOf(false) }
  var remoteControlEnabled by remember(dataStoreRepository) { mutableStateOf(false) }
  var allowLanRemoteControl by remember(dataStoreRepository) { mutableStateOf(false) }
  var remoteToken by remember(dataStoreRepository) { mutableStateOf<String?>(null) }
  var tokenCopied by remember { mutableStateOf(false) }
  var isRegenerating by remember { mutableStateOf(false) }

  LaunchedEffect(dataStoreRepository) {
    val (enabled, allowLan, token) =
      withContext(Dispatchers.IO) {
        val isEnabled = dataStoreRepository.readEnableRemoteControl()
        val isLanAllowed = dataStoreRepository.readAllowLanRemoteControl()
        val resolvedToken =
          if (isEnabled) {
            dataStoreRepository.getOrCreateRemoteControlToken()
          } else {
            dataStoreRepository.readRemoteControlToken()
          }
        Triple(isEnabled, isLanAllowed, resolvedToken)
      }
    remoteControlEnabled = enabled
    allowLanRemoteControl = allowLan
    remoteToken = token
    loaded = true
  }

  LaunchedEffect(tokenCopied) {
    if (tokenCopied) {
      delay(2000L)
      tokenCopied = false
    }
  }

  Column(
    modifier = modifier,
    verticalArrangement = Arrangement.spacedBy(if (compact) 8.dp else 12.dp),
  ) {
    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
        Text(
          text = "Enable Remote Control API",
          style = MaterialTheme.typography.bodyMedium,
          fontWeight = FontWeight.Medium,
        )
        Text(
          text =
            if (remoteControlEnabled) "Authenticated /api/v1 management endpoints active"
            else "Off by default. Allow agents/scripts to load models & tune settings.",
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
      Switch(
        checked = remoteControlEnabled,
        enabled = loaded,
        onCheckedChange = { newEnabled ->
          remoteControlEnabled = newEnabled
          scope.launch {
            val token =
              withContext(Dispatchers.IO) {
                dataStoreRepository.saveEnableRemoteControl(newEnabled)
                if (newEnabled) {
                  dataStoreRepository.getOrCreateRemoteControlToken()
                } else {
                  dataStoreRepository.readRemoteControlToken()
                }
              }
            remoteToken = token
            onRemoteControlChanged?.invoke(newEnabled)
          }
        },
        modifier = Modifier.testTag(LocalApiTestTags.REMOTE_CONTROL_SWITCH),
      )
    }

    if (remoteControlEnabled) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
          Text(
            text = "Allow Remote Control over LAN",
            style = MaterialTheme.typography.bodyMedium,
          )
          Text(
            text =
              if (allowLanRemoteControl) "LAN clients with the Bearer token can call /api/v1"
              else "Loopback / adb forward only (127.0.0.1)",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
        Switch(
          checked = allowLanRemoteControl,
          enabled = loaded,
          onCheckedChange = { newAllowed ->
            allowLanRemoteControl = newAllowed
            scope.launch {
              withContext(Dispatchers.IO) {
                dataStoreRepository.saveAllowLanRemoteControl(newAllowed)
              }
              onAllowLanRemoteControlChanged?.invoke(newAllowed)
            }
          },
          modifier = Modifier.testTag(LocalApiTestTags.REMOTE_CONTROL_LAN_SWITCH),
        )
      }

      if (allowLanRemoteControl) {
        Surface(
          shape = RoundedCornerShape(12.dp),
          color = MaterialTheme.colorScheme.errorContainer,
          modifier = Modifier.fillMaxWidth(),
        ) {
          Row(
            modifier = Modifier.fillMaxWidth().padding(10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.Top,
          ) {
            Icon(
              imageVector = Icons.Rounded.Warning,
              contentDescription = null,
              tint = MaterialTheme.colorScheme.onErrorContainer,
              modifier = Modifier.size(18.dp),
            )
            Text(
              text =
                "Warning: Remote Control uses plaintext HTTP on your local network. Only enable LAN remote control on a trusted Wi-Fi network.",
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onErrorContainer,
            )
          }
        }
      }

      val token = remoteToken.orEmpty()
      Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth(),
      ) {
        Column(
          modifier = Modifier.fillMaxWidth().padding(12.dp),
          verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          Text(
            text = "Bearer Token",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
          Text(
            text = if (token.isNotBlank()) maskSecretToken(token) else "Generating...",
            style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.testTag(LocalApiTestTags.REMOTE_CONTROL_TOKEN_TEXT),
          )
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            OutlinedButton(
              onClick = {
                if (token.isNotBlank()) {
                  copyToClipboard(
                    context = context,
                    label = "Remote Control Bearer Token",
                    text = token,
                  )
                  tokenCopied = true
                  onCopiedToken?.invoke()
                }
              },
              enabled = token.isNotBlank(),
              contentPadding = SMALL_BUTTON_CONTENT_PADDING,
              modifier = Modifier.testTag(LocalApiTestTags.REMOTE_CONTROL_COPY_TOKEN_BUTTON),
            ) {
              Icon(
                imageVector = if (tokenCopied) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
              )
              Spacer(modifier = Modifier.width(4.dp))
              Text(if (tokenCopied) "Copied" else "Copy token")
            }

            OutlinedButton(
              onClick = {
                if (!isRegenerating) {
                  isRegenerating = true
                  scope.launch {
                    val freshToken =
                      withContext(Dispatchers.IO) {
                        dataStoreRepository.regenerateRemoteControlToken()
                      }
                    remoteToken = freshToken
                    tokenCopied = false
                    isRegenerating = false
                    onTokenRegenerated?.invoke()
                  }
                }
              },
              enabled = !isRegenerating && loaded,
              contentPadding = SMALL_BUTTON_CONTENT_PADDING,
              modifier = Modifier.testTag(LocalApiTestTags.REMOTE_CONTROL_REGENERATE_TOKEN_BUTTON),
            ) {
              Icon(
                imageVector = Icons.Rounded.Refresh,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
              )
              Spacer(modifier = Modifier.width(4.dp))
              Text("Regenerate")
            }
          }
        }
      }
    }
  }
}
