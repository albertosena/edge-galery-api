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
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.BatteryChargingFull
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Explore
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import com.google.ai.edge.gallery.R
import com.google.ai.edge.gallery.data.BuiltInTaskId
import com.google.ai.edge.gallery.data.Config
import com.google.ai.edge.gallery.data.ConfigKeys
import com.google.ai.edge.gallery.data.DEFAULT_ACCELERATORS
import com.google.ai.edge.gallery.data.Model
import com.google.ai.edge.gallery.data.ModelCapability
import com.google.ai.edge.gallery.data.ModelUtils
import com.google.ai.edge.gallery.data.Task
import com.google.ai.edge.gallery.data.convertValueToTargetType
import com.google.ai.edge.gallery.ui.common.ConfigEditorsPanel
import com.google.ai.edge.gallery.ui.common.SMALL_BUTTON_CONTENT_PADDING
import com.google.ai.edge.gallery.ui.modelmanager.ModelManagerViewModel
import com.google.ai.edge.litertlm.ModelInfo
import dagger.hilt.android.lifecycle.HiltViewModel
import java.util.Locale
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@HiltViewModel
class LocalApiViewModel @Inject constructor(val controller: LocalApiController) : ViewModel()

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LocalApiServerScreen(
  modelManagerViewModel: ModelManagerViewModel,
  onNavigateUp: () -> Unit,
  onBrowseAllModels: () -> Unit,
  viewModel: LocalApiViewModel = hiltViewModel(),
) {
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  val snackbarHostState = remember { SnackbarHostState() }

  val controller = viewModel.controller
  val serverState by controller.state.collectAsState()
  val activeModelName by controller.activeModelRegistry.activeModelNameFlow.collectAsState()
  val logs by controller.telemetry.logs.collectAsState()
  val metrics by controller.telemetry.metrics.collectAsState()
  val contextBudget by controller.telemetry.contextBudget.collectAsState()
  val modelManagerUiState by modelManagerViewModel.uiState.collectAsState()

  val downloadedModels =
    remember(
      modelManagerUiState.modelDownloadStatus,
      modelManagerUiState.tasks,
      modelManagerUiState.modelImportingUpdateTrigger,
    ) {
      modelManagerViewModel.getAllDownloadedModels().filter { it.isLiteRtLm }
    }

  var portInput by rememberSaveable { mutableStateOf(serverState.port.toString()) }
  var allowLan by rememberSaveable { mutableStateOf(true) }
  var selectedModelName by rememberSaveable { mutableStateOf<String?>(null) }
  var isStarting by remember { mutableStateOf(false) }
  var localError by remember { mutableStateOf<String?>(null) }
  var configDirty by remember { mutableStateOf(false) }

  // Keep selected model synchronized with downloaded/active models.
  LaunchedEffect(downloadedModels, activeModelName) {
    val active = activeModelName?.let { name -> downloadedModels.find { it.name == name } }
    if (active != null) {
      selectedModelName = active.name
    } else if (
      selectedModelName == null || downloadedModels.none { it.name == selectedModelName }
    ) {
      selectedModelName = downloadedModels.firstOrNull()?.name
    }
  }

  val selectedModel =
    remember(downloadedModels, selectedModelName) {
      downloadedModels.find { it.name == selectedModelName }
    }

  val selectedTask =
    remember(selectedModel, modelManagerUiState.tasks) {
      selectedModel?.let { model ->
        modelManagerViewModel.getTasksForModel(model.name).firstOrNull()
          ?: modelManagerViewModel.getTaskById(BuiltInTaskId.LLM_CHAT)
      }
    }

  // Periodically refresh device diagnostics every 2 seconds.
  var diagnostics by remember { mutableStateOf(DeviceDiagnostics.collect(context)) }
  LaunchedEffect(Unit) {
    while (true) {
      diagnostics = DeviceDiagnostics.collect(context)
      delay(2000L)
    }
  }

  val controlsEnabled = !serverState.running && !isStarting
  val parsedPort = portInput.toIntOrNull()?.takeIf { it in 1024..65535 }

  fun applyModelConfigs(
    model: Model,
    configs: List<Config>,
    newValues: Map<String, Any>,
  ) {
    var changed = false
    var needReinitialization = false
    for (config in configs) {
      val key = config.key.label
      val oldValue =
        convertValueToTargetType(
          value = model.configValues[key] ?: config.defaultValue,
          valueType = config.valueType,
        )
      val newValue =
        convertValueToTargetType(
          value = newValues[key] ?: config.defaultValue,
          valueType = config.valueType,
        )
      if (oldValue != newValue) {
        changed = true
        if (config.needReinitialization) {
          needReinitialization = true
        }
      }
    }
    if (!changed) return

    model.prevConfigValues = model.configValues
    model.configValues = model.configValues.toMutableMap().apply { putAll(newValues) }
    if (needReinitialization) {
      configDirty = true
    }
    modelManagerViewModel.updateConfigValuesUpdateTrigger()
  }

  fun startServerAfterPermissionCheck() {
    val model = selectedModel
    val port = parsedPort
    if (model == null) {
      localError = "Select a downloaded LiteRT-LM model before starting the server."
      return
    }
    if (port == null) {
      localError = "Enter a valid port between 1024 and 65535."
      return
    }
    val task =
      modelManagerViewModel.getTasksForModel(model.name).firstOrNull()
        ?: modelManagerViewModel.getTaskById(BuiltInTaskId.LLM_CHAT)
    if (task == null) {
      localError = "Unable to find a compatible task to initialize ${model.displayName.ifEmpty { model.name }}."
      return
    }

    localError = null
    isStarting = true
    controller.log("Initializing model ${model.displayName.ifEmpty { model.name }}...")
    modelManagerViewModel.selectModel(model)
    modelManagerViewModel.initializeModel(
      context = context,
      task = task,
      model = model,
      force = configDirty || model.instance == null,
      onDone = {
        controller.activeModelRegistry.setActiveModel(model)
        configDirty = false
        isStarting = false
        controller.start(port = port, allowLan = allowLan)
      },
      onError = { error ->
        isStarting = false
        localError = error
        controller.log("Model initialization failed: $error")
      },
    )
  }

  val localNetworkPermissionLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
      if (granted) {
        controller.log("Local network permission granted")
        startServerAfterPermissionCheck()
      } else {
        val message =
          "Local network permission denied. Allow 'Local network' in Android App Settings so other PCs on Wi-Fi can connect."
        localError = message
        controller.log(message)
      }
    }

  fun startServerWithModel() {
    if (allowLan && requiresLocalNetworkPermission(context)) {
      controller.log("Requesting Android local network permission for LAN access...")
      localNetworkPermissionLauncher.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
      return
    }
    startServerAfterPermissionCheck()
  }

  Scaffold(
    topBar = {
      TopAppBar(
        title = { Text(stringResource(R.string.local_api_title)) },
        navigationIcon = {
          IconButton(onClick = onNavigateUp) {
            Icon(
              imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
              contentDescription = "Back",
            )
          }
        },
      )
    },
    snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
  ) { innerPadding ->
    Column(
      modifier =
        Modifier.fillMaxSize()
          .padding(innerPadding)
          .verticalScroll(rememberScrollState())
          .padding(horizontal = 16.dp, vertical = 12.dp),
      verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
      // 1. Status & Connection Card
      StatusAndConnectionCard(
        serverState = serverState,
        activeModelName = activeModelName,
        portInput = portInput,
        onPortInputChange = { input ->
          portInput = input.filter { it.isDigit() }.take(5)
        },
        portError = portInput.isNotEmpty() && parsedPort == null,
        allowLan = allowLan,
        onAllowLanChange = { allowLan = it },
        controlsEnabled = controlsEnabled,
        canStart = selectedModel != null && parsedPort != null && !isStarting,
        isStarting = isStarting,
        errorMessage = localError ?: serverState.error,
        onCopyBaseUrl = {
          copyToClipboard(context = context, text = serverState.baseUrl)
          scope.launch { snackbarHostState.showSnackbar("Copied ${serverState.baseUrl}") }
        },
        onStartClick = { startServerWithModel() },
        onStopClick = {
          localError = null
          controller.stop()
          controller.activeModelRegistry.setActiveModel(null)
        },
      )

      // 2. Downloaded Models Card
      DownloadedModelsCard(
        models = downloadedModels,
        selectedModelName = selectedModelName,
        enabled = controlsEnabled,
        onSelectModel = { model ->
          if (selectedModelName != model.name) {
            selectedModelName = model.name
            configDirty = false
          }
        },
        onBrowseAllModels = onBrowseAllModels,
      )

      // 3. Model Configs & Hardware Card
      ModelConfigsCard(
        selectedModel = selectedModel,
        selectedTask = selectedTask,
        enabled = controlsEnabled && selectedModel != null,
        onConfigValuesChanged = { model, configs, newValues ->
          applyModelConfigs(model = model, configs = configs, newValues = newValues)
        },
        onAllowUnrestrictedBattery = { openBatteryOptimizationSettings(context) },
      )

      // 4. Live Diagnostics Card
      LiveDiagnosticsCard(
        diagnostics = diagnostics,
        metrics = metrics,
        contextBudget = contextBudget,
      )

      // 5. Server Logs Card
      ServerLogsCard(
        logs = logs,
        onClearLogs = { controller.telemetry.clear() },
      )

      Spacer(modifier = Modifier.height(16.dp))
    }
  }
}

@Composable
private fun StatusAndConnectionCard(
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
  onCopyBaseUrl: () -> Unit,
  onStartClick: () -> Unit,
  onStopClick: () -> Unit,
) {
  Card(
    modifier = Modifier.fillMaxWidth(),
    shape = RoundedCornerShape(20.dp),
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
  ) {
    Column(
      modifier = Modifier.fillMaxWidth().padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Text(
          text = "Status & Connection",
          style = MaterialTheme.typography.titleMedium,
          fontWeight = FontWeight.SemiBold,
        )
        StatusBadge(running = serverState.running, starting = isStarting)
      }

      if (!activeModelName.isNullOrBlank()) {
        Text(
          text = "Active model: $activeModelName",
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }

      // OpenAI Base URL row with copy button.
      Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth(),
      ) {
        Row(
          modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.SpaceBetween,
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
            )
          }
          IconButton(onClick = onCopyBaseUrl) {
            Icon(
              imageVector = Icons.Rounded.ContentCopy,
              contentDescription = "Copy OpenAI Base URL",
            )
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
            { Text("Port must be between 1024 and 65535") }
          } else {
            null
          },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        modifier = Modifier.fillMaxWidth(),
      )

      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Column(modifier = Modifier.weight(1f)) {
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
        )
      }

      if (!errorMessage.isNullOrBlank()) {
        Surface(
          shape = RoundedCornerShape(12.dp),
          color = MaterialTheme.colorScheme.errorContainer,
          modifier = Modifier.fillMaxWidth(),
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
          modifier = Modifier.fillMaxWidth(),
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
          onClick = onStartClick,
          enabled = canStart,
          modifier = Modifier.fillMaxWidth(),
        ) {
          if (isStarting) {
            CircularProgressIndicator(
              strokeWidth = 2.dp,
              modifier = Modifier.size(18.dp),
              color = MaterialTheme.colorScheme.onPrimary,
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text("Loading Model...")
          } else {
            Icon(
              imageVector = Icons.Rounded.PlayArrow,
              contentDescription = null,
              modifier = Modifier.size(18.dp),
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text("Start Server")
          }
        }
      }
    }
  }
}

@Composable
private fun StatusBadge(running: Boolean, starting: Boolean) {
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
      Modifier.clip(RoundedCornerShape(999.dp))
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

@Composable
private fun DownloadedModelsCard(
  models: List<Model>,
  selectedModelName: String?,
  enabled: Boolean,
  onSelectModel: (Model) -> Unit,
  onBrowseAllModels: () -> Unit,
) {
  Card(
    modifier = Modifier.fillMaxWidth(),
    shape = RoundedCornerShape(20.dp),
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
  ) {
    Column(
      modifier = Modifier.fillMaxWidth().padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Text(
        text = "Downloaded Models",
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold,
      )

      if (models.isEmpty()) {
        Text(
          text = "No downloaded LiteRT-LM models found. Download or import a model first to start the Local API Server.",
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      } else {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
          models.forEach { model ->
            val selected = model.name == selectedModelName
            Surface(
              shape = RoundedCornerShape(14.dp),
              color =
                if (selected) MaterialTheme.colorScheme.secondaryContainer
                else MaterialTheme.colorScheme.surfaceContainerHigh,
              modifier =
                Modifier.fillMaxWidth()
                  .clip(RoundedCornerShape(14.dp))
                  .clickable(enabled = enabled) { onSelectModel(model) },
            ) {
              Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
              ) {
                RadioButton(
                  selected = selected,
                  onClick = if (enabled) ({ onSelectModel(model) }) else null,
                  enabled = enabled,
                )
                Column(modifier = Modifier.weight(1f)) {
                  Text(
                    text = model.displayName.ifEmpty { model.name },
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                  )
                  val acceleratorsText =
                    model.backendSpec.accelerators
                      .ifEmpty { DEFAULT_ACCELERATORS }
                      .joinToString(" / ") { it.label }
                  Text(
                    text = acceleratorsText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                  )
                }
                if (model.supportImage) {
                  Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = MaterialTheme.colorScheme.primaryContainer,
                  ) {
                    Row(
                      modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                      verticalAlignment = Alignment.CenterVertically,
                      horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                      Icon(
                        imageVector = Icons.Rounded.Image,
                        contentDescription = null,
                        modifier = Modifier.size(14.dp),
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                      )
                      Text(
                        text = "Vision",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                      )
                    }
                  }
                }
              }
            }
          }
        }
      }

      OutlinedButton(
        onClick = onBrowseAllModels,
        modifier = Modifier.fillMaxWidth(),
      ) {
        Icon(
          imageVector = Icons.Rounded.Explore,
          contentDescription = null,
          modifier = Modifier.size(18.dp),
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text("Browse all models")
      }
    }
  }
}

@Composable
private fun ModelConfigsCard(
  selectedModel: Model?,
  selectedTask: Task?,
  enabled: Boolean,
  onConfigValuesChanged: (model: Model, configs: List<Config>, newValues: Map<String, Any>) -> Unit,
  onAllowUnrestrictedBattery: () -> Unit,
) {
  val context = LocalContext.current
  var supportsSpeculativeDecoding by
    remember(selectedModel?.name, selectedTask?.id) {
      mutableStateOf(
        selectedModel?.configs?.any { it.key == ConfigKeys.ENABLE_SPECULATIVE_DECODING } == true
      )
    }
  var currentConfigs by
    remember(selectedModel?.name, selectedTask?.id) {
      mutableStateOf(selectedModel?.configs.orEmpty())
    }

  val configValues =
    remember(selectedModel?.name) {
      mutableStateMapOf<String, Any>().apply {
        selectedModel?.let { model ->
          putAll(model.configValues)
          for (config in model.configs) {
            putIfAbsent(config.key.label, config.defaultValue)
          }
        }
      }
    }

  LaunchedEffect(selectedModel?.name, selectedTask?.id) {
    val model = selectedModel ?: return@LaunchedEffect
    try {
      val (specSupport, visionOptions, visionCeiling) =
        withContext(Dispatchers.IO) {
          ModelInfo.from(model.getPath(context)).use { modelInfo ->
            Triple(
              (modelInfo as? ModelInfo.Llm)?.hasSpeculativeDecodingSupport(),
              modelInfo.visionSignatureSelection(),
              modelInfo.maxVisionTokenBudget(),
            )
          }
        }
      if (specSupport != null) {
        supportsSpeculativeDecoding = specSupport
      }
      val shouldEnableImage = selectedTask?.isVisionEnabled(model) ?: model.supportImage
      ModelUtils.configureVisualTokenBudgetForModel(
        model = model,
        shouldEnableImage = shouldEnableImage,
        rawOptions = visionOptions,
        ceiling = visionCeiling,
      )
      currentConfigs = model.configs
      for (config in model.configs) {
        if (!configValues.containsKey(config.key.label)) {
          configValues[config.key.label] = model.configValues[config.key.label] ?: config.defaultValue
        }
      }
    } catch (e: CancellationException) {
      throw e
    } catch (_: Exception) {
      // Ignore exceptions and assume unsupported.
    }
  }

  val modelConfigs =
    remember(currentConfigs, supportsSpeculativeDecoding, selectedTask, selectedModel) {
      val model = selectedModel ?: return@remember emptyList()
      val allowThinking =
        selectedTask?.allowCapability(ModelCapability.LLM_THINKING, model)
          ?: model.capabilities.contains(ModelCapability.LLM_THINKING)
      val allowVision = selectedTask?.isVisionEnabled(model) ?: model.supportImage
      val allowSpeculative =
        supportsSpeculativeDecoding &&
          (selectedTask?.allowCapability(ModelCapability.SPECULATIVE_DECODING, model)
            ?: model.capabilities.contains(ModelCapability.SPECULATIVE_DECODING))
      currentConfigs.toMutableList().apply {
        removeIf { it.key == ConfigKeys.RESET_CONVERSATION_TURN_COUNT }
        removeIf { it.key == ConfigKeys.ENABLE_AUTO_CONTEXT_COMPACT }
        if (!allowThinking) {
          removeIf { it.key == ConfigKeys.ENABLE_THINKING }
        }
        if (!allowVision) {
          removeIf { it.key == ConfigKeys.VISUAL_TOKEN_BUDGET }
        }
        if (!allowSpeculative) {
          removeIf { it.key == ConfigKeys.ENABLE_SPECULATIVE_DECODING }
        }
      }
    }

  val latestOnConfigValuesChanged by rememberUpdatedState(onConfigValuesChanged)

  LaunchedEffect(selectedModel, modelConfigs, configValues) {
    val model = selectedModel ?: return@LaunchedEffect
    if (modelConfigs.isEmpty()) return@LaunchedEffect
    for (config in modelConfigs) {
      configValues.putIfAbsent(config.key.label, model.configValues[config.key.label] ?: config.defaultValue)
    }
    snapshotFlow { configValues.toMap() }
      .collect { latestValues ->
        latestOnConfigValuesChanged(model, modelConfigs, latestValues)
      }
  }

  Card(
    modifier = Modifier.fillMaxWidth(),
    shape = RoundedCornerShape(20.dp),
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
  ) {
    Column(
      modifier = Modifier.fillMaxWidth().padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Text(
          text = stringResource(R.string.config_dialog_tab_model_configs).replace("\n", " "),
          style = MaterialTheme.typography.titleMedium,
          fontWeight = FontWeight.SemiBold,
        )
        if (selectedModel != null && modelConfigs.isNotEmpty()) {
          OutlinedButton(
            onClick = {
              for (config in modelConfigs) {
                configValues[config.key.label] = config.defaultValue
              }
            },
            enabled = enabled,
            contentPadding = SMALL_BUTTON_CONTENT_PADDING,
          ) {
            Text(stringResource(R.string.restore_default))
          }
        }
      }

      if (selectedModel == null) {
        Text(
          text = "Select a downloaded model to configure its settings.",
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      } else if (modelConfigs.isEmpty()) {
        Text(
          text = "No configurable settings available for this model.",
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      } else {
        key(selectedModel.name) {
          ConfigEditorsPanel(
            configs = modelConfigs,
            values = configValues,
            enabled = enabled,
          )
        }
      }

      HorizontalDivider()

      OutlinedButton(
        onClick = onAllowUnrestrictedBattery,
        modifier = Modifier.fillMaxWidth(),
      ) {
        Icon(
          imageVector = Icons.Rounded.BatteryChargingFull,
          contentDescription = null,
          modifier = Modifier.size(18.dp),
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text("Allow unrestricted battery use")
      }
    }
  }
}

@Composable
private fun LiveDiagnosticsCard(
  diagnostics: DevicePerformanceSnapshot,
  metrics: InferenceMetrics,
  contextBudget: ContextBudgetSnapshot,
) {
  Card(
    modifier = Modifier.fillMaxWidth(),
    shape = RoundedCornerShape(20.dp),
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
  ) {
    Column(
      modifier = Modifier.fillMaxWidth().padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      Text(
        text = "Live Diagnostics",
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold,
      )

      DiagnosticRow(label = "App RAM", value = "${diagnostics.appMemoryMb} MB")
      DiagnosticRow(
        label = "Device RAM (Avail / Total)",
        value =
          "${diagnostics.availableRamMb} / ${diagnostics.totalRamMb} MB" +
            if (diagnostics.lowMemory) " (Low)" else "",
      )
      DiagnosticRow(label = "Thermal Status", value = diagnostics.thermalStatusLabel)
      DiagnosticRow(
        label = "Battery Temperature",
        value =
          diagnostics.batteryTempC?.let { String.format(Locale.US, "%.1f °C", it) } ?: "N/A",
      )

      HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

      DiagnosticRow(
        label = "Last TTFT",
        value = metrics.lastTtftMs?.let { "$it ms" } ?: "—",
      )
      DiagnosticRow(
        label = "Decode Speed",
        value =
          metrics.lastTokensPerSecond?.let { String.format(Locale.US, "%.1f tok/s", it) } ?: "—",
      )
      DiagnosticRow(
        label = "Requests / Last Tokens",
        value = "${metrics.totalRequests} / ${metrics.lastGeneratedTokens}",
      )

      HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

      DiagnosticRow(
        label = "Context Budget (Used / Reserved)",
        value = "${contextBudget.promptTokens} / ${contextBudget.reservedOutputTokens}",
      )
      DiagnosticRow(
        label = "Context Remaining / Limit",
        value = "${contextBudget.remainingTokens} / ${contextBudget.contextLimitTokens}",
      )
    }
  }
}

@Composable
private fun DiagnosticRow(label: String, value: String) {
  Row(
    modifier = Modifier.fillMaxWidth(),
    horizontalArrangement = Arrangement.SpaceBetween,
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Text(
      text = label,
      style = MaterialTheme.typography.bodySmall,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Text(
      text = value,
      style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
      fontWeight = FontWeight.Medium,
    )
  }
}

@Composable
private fun ServerLogsCard(
  logs: List<LocalApiLogEntry>,
  onClearLogs: () -> Unit,
) {
  Card(
    modifier = Modifier.fillMaxWidth(),
    shape = RoundedCornerShape(20.dp),
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
  ) {
    Column(
      modifier = Modifier.fillMaxWidth().padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Text(
          text = "Server Logs",
          style = MaterialTheme.typography.titleMedium,
          fontWeight = FontWeight.SemiBold,
        )
        TextButton(onClick = onClearLogs, enabled = logs.isNotEmpty()) {
          Icon(
            imageVector = Icons.Rounded.DeleteOutline,
            contentDescription = null,
            modifier = Modifier.size(16.dp),
          )
          Spacer(modifier = Modifier.width(4.dp))
          Text("Clear")
        }
      }

      Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLowest,
        modifier = Modifier.fillMaxWidth().heightIn(min = 120.dp, max = 240.dp),
      ) {
        if (logs.isEmpty()) {
          Box(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            contentAlignment = Alignment.CenterStart,
          ) {
            Text(
              text = "No server logs yet.",
              style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
        } else {
          Column(
            modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
          ) {
            logs.forEach { entry ->
              Text(
                text = "[${entry.timestamp}] ${entry.message}",
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
              )
            }
          }
        }
      }
    }
  }
}

private fun requiresLocalNetworkPermission(context: Context): Boolean {
  val isDefinedOnDevice =
    runCatching {
        context.packageManager.getPermissionInfo(Manifest.permission.ACCESS_LOCAL_NETWORK, 0)
      }
      .isSuccess
  if (!isDefinedOnDevice) return false
  return ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_LOCAL_NETWORK) !=
    PackageManager.PERMISSION_GRANTED
}

private fun copyToClipboard(context: Context, text: String) {
  val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
  clipboard?.setPrimaryClip(ClipData.newPlainText("OpenAI Base URL", text))
}

private fun openBatteryOptimizationSettings(context: Context) {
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
