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

import android.app.UiModeManager
import android.content.Context
import com.google.ai.edge.gallery.common.SystemPromptHelper
import com.google.ai.edge.gallery.data.BooleanSwitchConfig
import com.google.ai.edge.gallery.data.BottomSheetSelectorConfig
import com.google.ai.edge.gallery.data.BuiltInTaskId
import com.google.ai.edge.gallery.data.Config
import com.google.ai.edge.gallery.data.ConfigEditorType
import com.google.ai.edge.gallery.data.ConfigKeys
import com.google.ai.edge.gallery.data.DataStoreRepository
import com.google.ai.edge.gallery.data.DropdownConfig
import com.google.ai.edge.gallery.data.LabelConfig
import com.google.ai.edge.gallery.data.Model
import com.google.ai.edge.gallery.data.ModelCapability
import com.google.ai.edge.gallery.data.ModelDownloadStatusType
import com.google.ai.edge.gallery.data.ModelUtils
import com.google.ai.edge.gallery.data.NumberSliderConfig
import com.google.ai.edge.gallery.data.SegmentedButtonConfig
import com.google.ai.edge.gallery.data.SystemPromptRepository
import com.google.ai.edge.gallery.data.Task
import com.google.ai.edge.gallery.data.ValueType
import com.google.ai.edge.gallery.data.convertValueToTargetType
import com.google.ai.edge.gallery.di.IoDispatcher
import com.google.ai.edge.gallery.firebaseAnalytics
import com.google.ai.edge.gallery.proto.Theme
import com.google.ai.edge.gallery.ui.theme.ThemeSettings
import com.google.ai.edge.litertlm.ModelInfo
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

private const val HF_TOKEN_EXPIRY_BUFFER_MS = 5L * 60L * 1000L
private const val MANUAL_HF_TOKEN_TTL_MS = 1000L * 60L * 60L * 24L * 365L * 10L
private const val FLOAT_BOUNDS_EPSILON = 1e-5f

/** Keys baked into LiteRT-LM `EngineConfig` that require reinitializing the active engine. */
internal val ENGINE_RELOAD_CONFIG_KEYS: Set<String> =
  setOf(
    ConfigKeys.MAX_TOKENS.id,
    ConfigKeys.ACCELERATOR.id,
    ConfigKeys.VISION_ACCELERATOR.id,
    ConfigKeys.ENABLE_SPECULATIVE_DECODING.id,
    ConfigKeys.VISUAL_TOKEN_BUDGET.id,
  )

/** Security configuration governing access to `/api/v1` Remote Control routes. */
interface RemoteControlSecurityConfig {
  fun isRemoteControlEnabled(): Boolean

  fun isLanRemoteControlAllowed(): Boolean

  fun expectedBearerToken(): String?
}

@Singleton
class DefaultRemoteControlSecurityConfig
@Inject
constructor(
  private val dataStoreRepository: DataStoreRepository,
) : RemoteControlSecurityConfig {
  override fun isRemoteControlEnabled(): Boolean = dataStoreRepository.readEnableRemoteControl()

  override fun isLanRemoteControlAllowed(): Boolean =
    dataStoreRepository.readAllowLanRemoteControl()

  override fun expectedBearerToken(): String? = dataStoreRepository.readRemoteControlToken()
}

/** Contract implemented by the Remote Control API gateway backing `/api/v1` routes. */
interface RemoteControlGateway {
  suspend fun getStatus(): RemoteStatusResponse

  suspend fun getDiagnostics(): RemoteDiagnosticsResponse

  suspend fun getLogs(tail: Int? = null): RemoteLogsResponse

  suspend fun clearLogs(): RemoteLogsClearResponse

  suspend fun listModels(
    downloadedOnly: Boolean? = null,
    runtime: String? = null,
  ): RemoteModelListResponse

  suspend fun getModel(name: String): RemoteModelDetailResponse

  suspend fun getModelConfig(name: String): RemoteModelConfigResponse

  suspend fun patchModelConfig(
    name: String,
    request: RemoteConfigPatchRequest,
  ): RemoteConfigPatchResponse

  suspend fun resetModelConfig(
    name: String,
    autoReload: Boolean = false,
  ): RemoteConfigResetResponse

  suspend fun loadModel(request: RemoteModelLoadRequest): RemoteModelLoadResponse

  suspend fun unloadModel(): RemoteModelUnloadResponse

  suspend fun reloadModel(): RemoteModelReloadResponse

  suspend fun listTasks(): RemoteTaskListResponse

  suspend fun getTaskSystemPrompt(taskId: String): RemoteSystemPromptResponse

  suspend fun setTaskSystemPrompt(taskId: String, prompt: String): RemoteSystemPromptResponse

  suspend fun clearTaskSystemPrompt(taskId: String): RemoteSystemPromptClearResponse

  suspend fun getSettings(): RemoteSettingsResponse

  suspend fun patchSettings(request: RemoteSettingsPatchRequest): RemoteSettingsResponse

  suspend fun getHfTokenStatus(): RemoteHfTokenStatusResponse

  suspend fun setHfToken(token: String): RemoteHfTokenStatusResponse

  suspend fun clearHfToken(): RemoteHfTokenStatusResponse

  suspend fun getTextInputHistory(): RemoteTextInputHistoryResponse

  suspend fun clearTextInputHistory(): RemoteTextInputHistoryClearResponse
}

internal data class InspectedModelCapabilities(
  val supportsSpeculativeDecoding: Boolean? = null,
  val visionOptions: IntArray? = null,
  val visionCeiling: Int = -1,
)

@Singleton
class DefaultRemoteControlGateway
@Inject
constructor(
  @ApplicationContext private val context: Context,
  private val localApiController: LocalApiController,
  private val activeModelRegistry: ActiveModelRegistry,
  private val telemetry: LocalApiTelemetryStore,
  private val catalogState: ModelCatalogState,
  private val customTaskRegistry: CustomTaskRegistry,
  private val modelRuntimeController: ModelRuntimeController,
  private val dataStoreRepository: DataStoreRepository,
  private val systemPromptRepository: SystemPromptRepository,
  private val securityConfig: RemoteControlSecurityConfig,
  @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) : RemoteControlGateway {

  internal var mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate
  internal var clockMs: () -> Long = System::currentTimeMillis
  internal var diagnosticsCollector: () -> DevicePerformanceSnapshot = {
    DeviceDiagnostics.collect(context)
  }
  internal var modelInfoInspector: suspend (Model) -> InspectedModelCapabilities? =
    ::inspectModelFileOnIo

  override suspend fun getStatus(): RemoteStatusResponse {
    val state = localApiController.state.value
    val activeModel = activeModelRegistry.activeLiteRtModel()
    val activeTaskId =
      modelRuntimeController.activeTaskId.value
        ?: activeModel?.let { catalogState.getTasksForModel(it.name).firstOrNull()?.id }
    val remoteControlEnabled = securityConfig.isRemoteControlEnabled()
    return RemoteStatusResponse(
      running = state.running,
      host = state.host,
      port = state.port,
      baseUrl = state.baseUrl,
      remoteControlEnabled = remoteControlEnabled,
      allowLanRemoteControl = securityConfig.isLanRemoteControlAllowed(),
      authRequired = remoteControlEnabled || !securityConfig.expectedBearerToken().isNullOrBlank(),
      modelLoaded = activeModel != null,
      activeModel = activeModel?.name,
      activeTaskId = activeTaskId,
      loading = modelRuntimeController.loading.value,
    )
  }

  override suspend fun getDiagnostics(): RemoteDiagnosticsResponse {
    val snapshot = withContext(ioDispatcher) { diagnosticsCollector() }
    val metrics = telemetry.metrics.value
    val budget = telemetry.contextBudget.value
    return RemoteDiagnosticsResponse(
      device =
        RemoteDeviceDiagnostics(
          appMemoryMb = snapshot.appMemoryMb,
          availableRamMb = snapshot.availableRamMb,
          totalRamMb = snapshot.totalRamMb,
          lowMemory = snapshot.lowMemory,
          batteryTempC = snapshot.batteryTempC,
          thermalStatus = snapshot.thermalStatusLabel,
          batteryLevelPercent = snapshot.batteryLevelPercent,
          isCharging = snapshot.isCharging,
          isIgnoringBatteryOptimizations = snapshot.isIgnoringBatteryOptimizations,
          availableStorageMb = snapshot.availableStorageMb,
        ),
      inference =
        RemoteInferenceDiagnostics(
          lastTtftMs = metrics.lastTtftMs,
          lastTokensPerSecond = metrics.lastTokensPerSecond,
          lastGeneratedTokens = metrics.lastGeneratedTokens,
          totalRequests = metrics.totalRequests,
        ),
      contextBudget =
        RemoteContextBudgetDiagnostics(
          promptTokens = budget.promptTokens,
          reservedOutputTokens = budget.reservedOutputTokens,
          remainingTokens = budget.remainingTokens,
          contextLimitTokens = budget.contextLimitTokens,
        ),
    )
  }

  override suspend fun getLogs(tail: Int?): RemoteLogsResponse {
    if (tail != null && tail < 0) {
      throw RemoteControlException(
        httpStatus = 400,
        code = "invalid_request",
        message = "Query parameter 'tail' must be non-negative.",
      )
    }
    val allEntries = telemetry.logs.value
    val sliced =
      when {
        tail == null -> allEntries
        tail == 0 -> emptyList()
        else -> allEntries.takeLast(tail)
      }
    return RemoteLogsResponse(
      entries = sliced.map { RemoteLogEntry(timestamp = it.timestamp, message = it.message) },
      total = allEntries.size,
    )
  }

  override suspend fun clearLogs(): RemoteLogsClearResponse {
    telemetry.clear()
    return RemoteLogsClearResponse(cleared = true)
  }

  override suspend fun listModels(
    downloadedOnly: Boolean?,
    runtime: String?,
  ): RemoteModelListResponse {
    ensureCatalogLoadedIfEmpty()
    val activeName = activeModelRegistry.activeModelName()
    val runtimeFilter = runtime?.trim()?.takeIf { it.isNotEmpty() }?.lowercase(Locale.ROOT)
    val models =
      catalogState
        .getAllModels()
        .map { model -> toModelSummary(model, activeName) }
        .filter { summary ->
          val matchesDownloaded =
            when (downloadedOnly) {
              true -> summary.downloaded
              false -> !summary.downloaded
              null -> true
            }
          val matchesRuntime =
            runtimeFilter == null || summary.runtime.equals(runtimeFilter, ignoreCase = true)
          matchesDownloaded && matchesRuntime
        }
    return RemoteModelListResponse(activeModel = activeName, models = models)
  }

  override suspend fun getModel(name: String): RemoteModelDetailResponse {
    val model = requireModel(name)
    val activeName = activeModelRegistry.activeModelName()
    val effectiveConfigs = resolveEffectiveConfigs(model)
    val downloadStatus =
      catalogState.modelDownloadStatus.value[model.name]?.status
        ?: ModelDownloadStatusType.NOT_DOWNLOADED
    return RemoteModelDetailResponse(
      name = model.name,
      modelId = model.modelId,
      displayName = model.displayName.ifEmpty { model.name },
      info = model.info,
      learnMoreUrl = model.learnMoreUrl,
      minDeviceMemoryInGb = model.minDeviceMemoryInGb,
      runtime = model.backendSpec.runtimeType.name.lowercase(Locale.ROOT),
      downloaded = downloadStatus == ModelDownloadStatusType.SUCCEEDED,
      downloadStatus = downloadStatus.name.lowercase(Locale.ROOT),
      active = activeName == model.name,
      imported = model.downloadInfo.imported,
      sizeInBytes = model.downloadInfo.effectiveSizeInBytes,
      supportImage = model.supportImage,
      supportAudio = model.supportAudio,
      supportThinking = supportsThinking(model),
      supportSpeculativeDecoding = supportsSpeculativeDecoding(model),
      accelerators = model.backendSpec.accelerators.map { it.label },
      currentAccelerator = model.currentAccelerator?.label,
      currentVisionAccelerator = model.currentVisionAccelerator.label,
      tasks = catalogState.getTasksForModel(model.name).map { it.id },
      configs = effectiveConfigs.map { toRemoteConfigEntry(model, it) },
    )
  }

  override suspend fun getModelConfig(name: String): RemoteModelConfigResponse {
    val model = requireModel(name)
    val effectiveConfigs = resolveEffectiveConfigs(model)
    val active = activeModelRegistry.activeModelName() == model.name
    return RemoteModelConfigResponse(
      model = model.name,
      active = active,
      configs = effectiveConfigs.map { toRemoteConfigEntry(model, it) },
    )
  }

  override suspend fun patchModelConfig(
    name: String,
    request: RemoteConfigPatchRequest,
  ): RemoteConfigPatchResponse {
    if (request.values.isEmpty()) {
      throw RemoteControlException(
        httpStatus = 400,
        code = "invalid_request",
        message = "At least one config key must be provided in 'values'.",
      )
    }

    val model = requireModel(name)
    val effectiveConfigs = resolveEffectiveConfigs(model)
    val configsById = effectiveConfigs.associateBy { it.key.id }

    // Validate all requested keys atomically before mutating model.configValues.
    val parsedUpdates = LinkedHashMap<Config, Any>()
    for ((keyId, rawElement) in request.values) {
      val config =
        configsById[keyId]
          ?: throw RemoteControlException(
            httpStatus = 422,
            code = "config_validation_error",
            message = "Unknown or unsupported config key '$keyId' for model '${model.name}'.",
            details = mapOf("key" to keyId),
          )
      if (config is LabelConfig || config.type == ConfigEditorType.LABEL) {
        throw RemoteControlException(
          httpStatus = 422,
          code = "config_validation_error",
          message = "Config key '$keyId' is read-only for model '${model.name}'.",
          details = mapOf("key" to keyId),
        )
      }
      parsedUpdates[config] = parseAndValidateConfigValue(model.name, config, rawElement)
    }

    var changedEngineReloadKey = false
    val updatedValues = model.configValues.toMutableMap()
    val updatedKeys = mutableListOf<String>()
    for ((config, validatedValue) in parsedUpdates) {
      val existingTyped =
        convertValueToTargetType(
          value = model.configValues[config.key.label] ?: config.defaultValue,
          valueType = config.valueType,
        )
      val newTyped = convertValueToTargetType(value = validatedValue, valueType = config.valueType)
      if (existingTyped != newTyped && config.key.id in ENGINE_RELOAD_CONFIG_KEYS) {
        changedEngineReloadKey = true
      }
      updatedValues[config.key.label] = validatedValue
      updatedKeys.add(config.key.id)
    }

    model.prevConfigValues = model.configValues
    model.configValues = updatedValues
    catalogState.bumpConfigValuesUpdateTrigger()

    val isActiveModel = activeModelRegistry.activeModelName() == model.name
    val requiresReload = isActiveModel && changedEngineReloadKey
    var reloaded = false
    if (requiresReload && request.autoReload) {
      val reloadResult = modelRuntimeController.reloadActiveModel(failIfBusy = true)
      reloadResult.onFailure { throwable -> mapRuntimeFailure(throwable) }
      reloaded = true
    }

    return RemoteConfigPatchResponse(
      model = model.name,
      updatedKeys = updatedKeys,
      requiresReload = requiresReload,
      reloaded = reloaded,
      configs = effectiveConfigs.map { toRemoteConfigEntry(model, it) },
    )
  }

  override suspend fun resetModelConfig(
    name: String,
    autoReload: Boolean,
  ): RemoteConfigResetResponse {
    val model = requireModel(name)
    val effectiveConfigs = resolveEffectiveConfigs(model)

    var changedEngineReloadKey = false
    val resetValues = model.configValues.toMutableMap()
    for (config in effectiveConfigs) {
      val oldTyped =
        convertValueToTargetType(
          value = model.configValues[config.key.label] ?: config.defaultValue,
          valueType = config.valueType,
        )
      val defaultTyped =
        convertValueToTargetType(value = config.defaultValue, valueType = config.valueType)
      if (oldTyped != defaultTyped && config.key.id in ENGINE_RELOAD_CONFIG_KEYS) {
        changedEngineReloadKey = true
      }
      resetValues[config.key.label] = config.defaultValue
    }

    model.prevConfigValues = model.configValues
    model.configValues = resetValues
    catalogState.bumpConfigValuesUpdateTrigger()

    val isActiveModel = activeModelRegistry.activeModelName() == model.name
    val requiresReload = isActiveModel && changedEngineReloadKey
    var reloaded = false
    if (requiresReload && autoReload) {
      val reloadResult = modelRuntimeController.reloadActiveModel(failIfBusy = true)
      reloadResult.onFailure { throwable -> mapRuntimeFailure(throwable) }
      reloaded = true
    }

    return RemoteConfigResetResponse(
      model = model.name,
      requiresReload = requiresReload,
      reloaded = reloaded,
      configs = effectiveConfigs.map { toRemoteConfigEntry(model, it) },
    )
  }

  override suspend fun loadModel(request: RemoteModelLoadRequest): RemoteModelLoadResponse {
    val modelName = request.model.trim()
    if (modelName.isEmpty()) {
      throw RemoteControlException(
        httpStatus = 400,
        code = "invalid_request",
        message = "Field 'model' must not be empty.",
      )
    }

    val model = requireModel(modelName)
    if (!catalogState.isModelDownloaded(model.name)) {
      throw RemoteControlException(
        httpStatus = 400,
        code = "model_not_downloaded",
        message = "Model '${model.name}' is not downloaded on this device.",
      )
    }
    if (!model.isLiteRtLm) {
      throw RemoteControlException(
        httpStatus = 400,
        code = "unsupported_runtime",
        message =
          "Model '${model.name}' uses runtime '${model.backendSpec.runtimeType.name.lowercase(Locale.ROOT)}' and cannot be served by the LiteRT-LM Local API.",
      )
    }

    val requestedTaskId = request.taskId?.trim()?.takeIf { it.isNotEmpty() }
    val resolvedTask: Task? =
      if (requestedTaskId != null) {
        catalogState.getTaskById(requestedTaskId)
          ?: customTaskRegistry.getCustomTaskByTaskId(requestedTaskId)?.task
          ?: throw RemoteControlException(
            httpStatus = 404,
            code = "task_not_found",
            message = "Task '$requestedTaskId' not found.",
          )
      } else {
        catalogState.getTasksForModel(model.name).firstOrNull()
          ?: catalogState.getTaskById(BuiltInTaskId.LLM_CHAT)
          ?: customTaskRegistry.getCustomTaskByTaskId(BuiltInTaskId.LLM_CHAT)?.task
      }

    val loadResult =
      modelRuntimeController.loadModel(
        model = model,
        task = resolvedTask,
        force = request.force,
        failIfBusy = true,
      )
    loadResult.onFailure { throwable -> mapRuntimeFailure(throwable) }

    val effectiveTaskId =
      modelRuntimeController.activeTaskId.value ?: resolvedTask?.id ?: BuiltInTaskId.LLM_CHAT
    return RemoteModelLoadResponse(
      status = "loaded",
      model = model.name,
      taskId = effectiveTaskId,
    )
  }

  override suspend fun unloadModel(): RemoteModelUnloadResponse {
    val unloadResult = modelRuntimeController.unloadActiveModel(failIfBusy = true)
    val previousModel = unloadResult.getOrElse { throwable -> mapRuntimeFailure(throwable) }
    return RemoteModelUnloadResponse(status = "unloaded", previousModel = previousModel)
  }

  override suspend fun reloadModel(): RemoteModelReloadResponse {
    if (activeModelRegistry.activeLiteRtModel() == null) {
      throw RemoteControlException(
        httpStatus = 400,
        code = "model_not_loaded",
        message = "No LiteRT-LM model is currently loaded.",
      )
    }
    val reloadResult = modelRuntimeController.reloadActiveModel(failIfBusy = true)
    val reloadedModel = reloadResult.getOrElse { throwable -> mapRuntimeFailure(throwable) }
    return RemoteModelReloadResponse(
      status = "reloaded",
      model = reloadedModel.name,
      taskId = modelRuntimeController.activeTaskId.value,
    )
  }

  override suspend fun listTasks(): RemoteTaskListResponse {
    ensureCatalogLoadedIfEmpty()
    val tasks =
      catalogState.tasks.value.ifEmpty {
        customTaskRegistry.getActiveCustomTasks().map { it.task }
      }
    val summaries =
      tasks.map { task ->
        val customPrompt =
          withContext(ioDispatcher) {
            systemPromptRepository.getCustomSystemPrompt(task.id).firstOrNull()
          }
        RemoteTaskSummary(
          id = task.id,
          label = task.label,
          description = task.description,
          supportImage = task.supportImage,
          supportAudio = task.supportAudio,
          hasCustomSystemPrompt = !customPrompt.isNullOrEmpty(),
          defaultSystemPrompt = task.defaultSystemPrompt,
          modelCount = task.models.size,
        )
      }
    return RemoteTaskListResponse(tasks = summaries)
  }

  override suspend fun getTaskSystemPrompt(taskId: String): RemoteSystemPromptResponse {
    val task = requireTask(taskId)
    val customPrompt =
      withContext(ioDispatcher) {
        systemPromptRepository.getCustomSystemPrompt(task.id).firstOrNull()
      }
    val effectivePrompt =
      withContext(ioDispatcher) {
        SystemPromptHelper.getEffectiveSystemPrompt(systemPromptRepository, task)
      }
    return RemoteSystemPromptResponse(
      taskId = task.id,
      customSystemPrompt = customPrompt,
      defaultSystemPrompt = task.defaultSystemPrompt,
      effectiveSystemPrompt = effectivePrompt,
    )
  }

  override suspend fun setTaskSystemPrompt(
    taskId: String,
    prompt: String,
  ): RemoteSystemPromptResponse {
    val task = requireTask(taskId)
    withContext(ioDispatcher) { systemPromptRepository.updateSystemPrompt(task.id, prompt) }
    return RemoteSystemPromptResponse(
      taskId = task.id,
      customSystemPrompt = prompt,
      defaultSystemPrompt = task.defaultSystemPrompt,
      effectiveSystemPrompt = prompt,
    )
  }

  override suspend fun clearTaskSystemPrompt(taskId: String): RemoteSystemPromptClearResponse {
    val task = requireTask(taskId)
    withContext(ioDispatcher) { systemPromptRepository.clearCustomSystemPrompt(task.id) }
    return RemoteSystemPromptClearResponse(
      taskId = task.id,
      cleared = true,
      effectiveSystemPrompt = task.defaultSystemPrompt,
    )
  }

  override suspend fun getSettings(): RemoteSettingsResponse {
    return withContext(ioDispatcher) {
      RemoteSettingsResponse(
        theme = themeToApiString(dataStoreRepository.readTheme()),
        analyticsEnabled = dataStoreRepository.readFirebaseAnalytics(),
        tosAccepted = dataStoreRepository.isTosAccepted(),
        gemmaTermsAccepted = dataStoreRepository.isGemmaTermsOfUseAccepted(),
        remoteControlEnabled = securityConfig.isRemoteControlEnabled(),
        allowLanRemoteControl = securityConfig.isLanRemoteControlAllowed(),
      )
    }
  }

  override suspend fun patchSettings(
    request: RemoteSettingsPatchRequest
  ): RemoteSettingsResponse {
    if (request.theme == null && request.analyticsEnabled == null) {
      throw RemoteControlException(
        httpStatus = 400,
        code = "invalid_request",
        message = "Provide at least one setting to update ('theme' or 'analytics_enabled').",
      )
    }

    val targetTheme: Theme? =
      request.theme?.let { rawTheme ->
        when (rawTheme.trim().lowercase(Locale.ROOT)) {
          "auto" -> Theme.THEME_AUTO
          "light" -> Theme.THEME_LIGHT
          "dark" -> Theme.THEME_DARK
          else ->
            throw RemoteControlException(
              httpStatus = 422,
              code = "config_validation_error",
              message = "Invalid theme '$rawTheme'. Allowed values: auto, light, dark.",
              details = mapOf("field" to "theme"),
            )
        }
      }

    if (targetTheme != null) {
      withContext(ioDispatcher) { dataStoreRepository.saveTheme(targetTheme) }
      withContext(mainDispatcher) { ThemeSettings.themeOverride.value = targetTheme }
      applyApplicationNightMode(targetTheme)
    }

    val analyticsEnabled = request.analyticsEnabled
    if (analyticsEnabled != null) {
      withContext(ioDispatcher) { dataStoreRepository.saveFirebaseAnalytics(analyticsEnabled) }
      firebaseAnalytics?.setAnalyticsCollectionEnabled(analyticsEnabled)
    }

    return getSettings()
  }

  override suspend fun getHfTokenStatus(): RemoteHfTokenStatusResponse {
    val tokenData = withContext(ioDispatcher) { dataStoreRepository.readAccessTokenData() }
    val rawAccessToken = tokenData?.accessToken.orEmpty()
    if (rawAccessToken.isEmpty()) {
      return RemoteHfTokenStatusResponse(
        configured = false,
        status = "not_stored",
        masked = null,
        maskedPrefix = null,
        expiresAtMs = 0L,
      )
    }

    val expiresAtMs = tokenData?.expiresAtMs ?: 0L
    val isExpired =
      expiresAtMs > 0L && clockMs() >= expiresAtMs - HF_TOKEN_EXPIRY_BUFFER_MS
    return RemoteHfTokenStatusResponse(
      configured = true,
      status = if (isExpired) "expired" else "not_expired",
      masked = maskHfToken(rawAccessToken),
      maskedPrefix = maskHfTokenPrefix(rawAccessToken),
      expiresAtMs = expiresAtMs,
    )
  }

  override suspend fun setHfToken(token: String): RemoteHfTokenStatusResponse {
    val trimmed = token.trim()
    if (trimmed.isEmpty()) {
      throw RemoteControlException(
        httpStatus = 400,
        code = "invalid_request",
        message = "Hugging Face token must not be empty.",
      )
    }
    val expiresAt = clockMs() + MANUAL_HF_TOKEN_TTL_MS
    withContext(ioDispatcher) {
      dataStoreRepository.saveAccessTokenData(
        accessToken = trimmed,
        refreshToken = "",
        expiresAt = expiresAt,
      )
    }
    return getHfTokenStatus()
  }

  override suspend fun clearHfToken(): RemoteHfTokenStatusResponse {
    withContext(ioDispatcher) { dataStoreRepository.clearAccessTokenData() }
    return RemoteHfTokenStatusResponse(
      configured = false,
      status = "not_stored",
      masked = null,
      maskedPrefix = null,
      expiresAtMs = 0L,
    )
  }

  override suspend fun getTextInputHistory(): RemoteTextInputHistoryResponse {
    val history = withContext(ioDispatcher) { dataStoreRepository.readTextInputHistory() }
    return RemoteTextInputHistoryResponse(history = history, count = history.size)
  }

  override suspend fun clearTextInputHistory(): RemoteTextInputHistoryClearResponse {
    withContext(ioDispatcher) { dataStoreRepository.saveTextInputHistory(emptyList()) }
    catalogState.updateTextInputHistory(emptyList())
    return RemoteTextInputHistoryClearResponse(cleared = true, count = 0)
  }

  private suspend fun ensureCatalogLoadedIfEmpty() {
    if (catalogState.tasks.value.isEmpty()) {
      catalogState.onEnsureAllowlistLoaded?.invoke()
    }
  }

  private suspend fun requireModel(name: String): Model {
    ensureCatalogLoadedIfEmpty()
    return catalogState.getModelByName(name)
      ?: throw RemoteControlException(
        httpStatus = 404,
        code = "model_not_found",
        message = "Model '$name' not found.",
      )
  }

  private suspend fun requireTask(taskId: String): Task {
    ensureCatalogLoadedIfEmpty()
    return catalogState.getTaskById(taskId)
      ?: customTaskRegistry.getCustomTaskByTaskId(taskId)?.task
      ?: throw RemoteControlException(
        httpStatus = 404,
        code = "task_not_found",
        message = "Task '$taskId' not found.",
      )
  }

  private suspend fun inspectModelFileOnIo(model: Model): InspectedModelCapabilities? {
    if (!model.isLiteRtLm || !catalogState.isModelDownloaded(model.name)) return null
    return withContext(ioDispatcher) {
      runCatching {
          val path = model.getPath(context)
          if (!File(path).exists()) return@runCatching null
          ModelInfo.from(path).use { modelInfo ->
            InspectedModelCapabilities(
              supportsSpeculativeDecoding =
                (modelInfo as? ModelInfo.Llm)?.hasSpeculativeDecodingSupport(),
              visionOptions = modelInfo.visionSignatureSelection(),
              visionCeiling = modelInfo.maxVisionTokenBudget(),
            )
          }
        }
        .getOrNull()
    }
  }

  private suspend fun resolveEffectiveConfigs(model: Model): List<Config> {
    val inspected = modelInfoInspector(model)
    if (inspected != null) {
      ModelUtils.configureVisualTokenBudgetForModel(
        model = model,
        shouldEnableImage = model.supportImage,
        rawOptions = inspected.visionOptions,
        ceiling = inspected.visionCeiling,
      )
    }

    val allowThinking =
      if (model.capabilityToTaskTypes.isNotEmpty() || model.capabilities.isNotEmpty()) {
        model.capabilities.contains(ModelCapability.LLM_THINKING)
      } else {
        true
      }
    val allowSpeculative =
      (inspected?.supportsSpeculativeDecoding ?: true) &&
        if (model.capabilityToTaskTypes.isNotEmpty() || model.capabilities.isNotEmpty()) {
          model.capabilities.contains(ModelCapability.SPECULATIVE_DECODING)
        } else {
          true
        }

    return model.configs.filter { config ->
      when (config.key) {
        ConfigKeys.RESET_CONVERSATION_TURN_COUNT -> false
        ConfigKeys.ENABLE_AUTO_CONTEXT_COMPACT -> Config.isContextCompactEnabled()
        ConfigKeys.ENABLE_THINKING -> allowThinking
        ConfigKeys.VISUAL_TOKEN_BUDGET -> model.supportImage
        ConfigKeys.ENABLE_SPECULATIVE_DECODING -> allowSpeculative
        else -> true
      }
    }
  }

  private fun toModelSummary(model: Model, activeModelName: String?): RemoteModelSummary {
    return RemoteModelSummary(
      name = model.name,
      displayName = model.displayName.ifEmpty { model.name },
      runtime = model.backendSpec.runtimeType.name.lowercase(Locale.ROOT),
      downloaded = catalogState.isModelDownloaded(model.name),
      active = activeModelName == model.name,
      imported = model.downloadInfo.imported,
      sizeInBytes = model.downloadInfo.effectiveSizeInBytes,
      supportImage = model.supportImage,
      supportAudio = model.supportAudio,
      supportThinking = supportsThinking(model),
      supportSpeculativeDecoding = supportsSpeculativeDecoding(model),
      accelerators = model.backendSpec.accelerators.map { it.label },
      tasks = catalogState.getTasksForModel(model.name).map { it.id },
    )
  }

  private fun supportsThinking(model: Model): Boolean =
    model.capabilities.contains(ModelCapability.LLM_THINKING) ||
      model.configs.any { it.key == ConfigKeys.ENABLE_THINKING }

  private fun supportsSpeculativeDecoding(model: Model): Boolean =
    model.capabilities.contains(ModelCapability.SPECULATIVE_DECODING) ||
      model.configs.any { it.key == ConfigKeys.ENABLE_SPECULATIVE_DECODING }

  private fun toRemoteConfigEntry(model: Model, config: Config): RemoteConfigEntry {
    val rawValue = model.configValues[config.key.label] ?: config.defaultValue
    val minJson: JsonElement? =
      if (config is NumberSliderConfig) {
        if (config.valueType == ValueType.INT) {
          JsonPrimitive(config.sliderMin.toInt())
        } else {
          JsonPrimitive(config.sliderMin)
        }
      } else {
        null
      }
    val maxJson: JsonElement? =
      if (config is NumberSliderConfig) {
        if (config.valueType == ValueType.INT) {
          JsonPrimitive(config.sliderMax.toInt())
        } else {
          JsonPrimitive(config.sliderMax)
        }
      } else {
        null
      }
    val options: List<String>? =
      when (config) {
        is SegmentedButtonConfig -> config.options
        is DropdownConfig -> config.options
        is BottomSheetSelectorConfig -> config.options.map { it.label }
        else -> null
      }
    return RemoteConfigEntry(
      key = config.key.id,
      label = config.key.label,
      editorType = config.type.name,
      valueType = config.valueType.name,
      value = toJsonPrimitive(rawValue, config.valueType),
      defaultValue = toJsonPrimitive(config.defaultValue, config.valueType),
      min = minJson,
      max = maxJson,
      options = options,
      readOnly = config is LabelConfig || config.type == ConfigEditorType.LABEL,
      needReinitialization = config.key.id in ENGINE_RELOAD_CONFIG_KEYS,
    )
  }

  private fun toJsonPrimitive(value: Any, valueType: ValueType): JsonPrimitive {
    val typed = convertValueToTargetType(value = value, valueType = valueType)
    return when (valueType) {
      ValueType.INT -> (typed as? Int)?.let(::JsonPrimitive) ?: JsonPrimitive(value.toString())
      ValueType.FLOAT -> (typed as? Float)?.let(::JsonPrimitive) ?: JsonPrimitive(value.toString())
      ValueType.DOUBLE ->
        (typed as? Double)?.let(::JsonPrimitive) ?: JsonPrimitive(value.toString())
      ValueType.BOOLEAN ->
        (typed as? Boolean)?.let(::JsonPrimitive) ?: JsonPrimitive(value.toString())
      ValueType.STRING -> JsonPrimitive(typed.toString())
    }
  }

  private fun parseAndValidateConfigValue(
    modelName: String,
    config: Config,
    rawElement: JsonElement,
  ): Any {
    val keyId = config.key.id
    val primitive =
      rawElement as? JsonPrimitive
        ?: throw RemoteControlException(
          httpStatus = 422,
          code = "config_validation_error",
          message = "Config key '$keyId' expects a scalar value.",
          details = mapOf("key" to keyId),
        )
    if (primitive is JsonNull) {
      throw RemoteControlException(
        httpStatus = 422,
        code = "config_validation_error",
        message = "Config key '$keyId' cannot be null.",
        details = mapOf("key" to keyId),
      )
    }

    return when (config) {
      is NumberSliderConfig -> validateNumberSliderValue(modelName, config, primitive)
      is BooleanSwitchConfig -> validateBooleanValue(config, primitive)
      is SegmentedButtonConfig -> validateSegmentedOption(modelName, config, primitive)
      is DropdownConfig -> validateDropdownOption(modelName, config, primitive)
      is BottomSheetSelectorConfig -> validateBottomSheetOption(modelName, config, primitive)
      else -> {
        when (config.valueType) {
          ValueType.BOOLEAN -> validateBooleanValue(config, primitive)
          ValueType.STRING -> {
            if (!primitive.isString) {
              throw RemoteControlException(
                httpStatus = 422,
                code = "config_validation_error",
                message = "Config key '$keyId' expects a string.",
                details = mapOf("key" to keyId),
              )
            }
            primitive.content
          }
          ValueType.INT -> parseStrictInt(keyId, primitive)
          ValueType.FLOAT -> parseStrictFloat(keyId, primitive)
          ValueType.DOUBLE -> parseStrictDouble(keyId, primitive)
        }
      }
    }
  }

  private fun validateNumberSliderValue(
    modelName: String,
    config: NumberSliderConfig,
    primitive: JsonPrimitive,
  ): Any {
    val keyId = config.key.id
    return when (config.valueType) {
      ValueType.INT -> {
        val intVal = parseStrictInt(keyId, primitive)
        val minInt = config.sliderMin.toInt()
        val maxInt = config.sliderMax.toInt()
        if (intVal < minInt || intVal > maxInt) {
          throw RemoteControlException(
            httpStatus = 422,
            code = "config_validation_error",
            message =
              "Config key '$keyId' value $intVal is out of range [$minInt, $maxInt] for model '$modelName'.",
            details = mapOf("key" to keyId, "min" to "$minInt", "max" to "$maxInt"),
          )
        }
        // Match NumberSliderRow/Config.defaultValue storage representation (Float).
        intVal.toFloat()
      }
      ValueType.FLOAT,
      ValueType.DOUBLE -> {
        val floatVal = parseStrictFloat(keyId, primitive)
        if (
          floatVal < config.sliderMin - FLOAT_BOUNDS_EPSILON ||
            floatVal > config.sliderMax + FLOAT_BOUNDS_EPSILON
        ) {
          throw RemoteControlException(
            httpStatus = 422,
            code = "config_validation_error",
            message =
              "Config key '$keyId' value $floatVal is out of range [${config.sliderMin}, ${config.sliderMax}] for model '$modelName'.",
            details =
              mapOf("key" to keyId, "min" to "${config.sliderMin}", "max" to "${config.sliderMax}"),
          )
        }
        floatVal.coerceIn(config.sliderMin, config.sliderMax)
      }
      else ->
        throw RemoteControlException(
          httpStatus = 422,
          code = "config_validation_error",
          message = "Unsupported slider value type '${config.valueType}' for '$keyId'.",
          details = mapOf("key" to keyId),
        )
    }
  }

  private fun validateBooleanValue(config: Config, primitive: JsonPrimitive): Boolean {
    val keyId = config.key.id
    val boolVal =
      if (!primitive.isString) {
        primitive.booleanOrNull
      } else {
        null
      }
    return boolVal
      ?: throw RemoteControlException(
        httpStatus = 422,
        code = "config_validation_error",
        message = "Config key '$keyId' expects a boolean value (true or false).",
        details = mapOf("key" to keyId),
      )
  }

  private fun validateSegmentedOption(
    modelName: String,
    config: SegmentedButtonConfig,
    primitive: JsonPrimitive,
  ): String {
    val keyId = config.key.id
    if (!primitive.isString) {
      throw RemoteControlException(
        httpStatus = 422,
        code = "config_validation_error",
        message = "Config key '$keyId' expects one of ${config.options}.",
        details = mapOf("key" to keyId, "options" to config.options.joinToString(",")),
      )
    }
    val raw = primitive.content.trim()
    val matched = config.options.firstOrNull { it.equals(raw, ignoreCase = true) }
    return matched
      ?: throw RemoteControlException(
        httpStatus = 422,
        code = "config_validation_error",
        message =
          "Config key '$keyId' value '$raw' is not supported for model '$modelName'. Allowed options: ${config.options}.",
        details = mapOf("key" to keyId, "options" to config.options.joinToString(",")),
      )
  }

  private fun validateDropdownOption(
    modelName: String,
    config: DropdownConfig,
    primitive: JsonPrimitive,
  ): String {
    val keyId = config.key.id
    val candidate =
      when (config.valueType) {
        ValueType.INT -> {
          if (primitive.isString) {
            primitive.content.trim().toIntOrNull()?.toString()
          } else {
            parseStrictInt(keyId, primitive).toString()
          }
        }
        else -> {
          if (primitive.isString) primitive.content.trim() else null
        }
      }
        ?: throw RemoteControlException(
          httpStatus = 422,
          code = "config_validation_error",
          message = "Config key '$keyId' expects one of ${config.options}.",
          details = mapOf("key" to keyId, "options" to config.options.joinToString(",")),
        )

    val matched = config.options.firstOrNull { it.equals(candidate, ignoreCase = true) }
    return matched
      ?: throw RemoteControlException(
        httpStatus = 422,
        code = "config_validation_error",
        message =
          "Config key '$keyId' value '$candidate' is not supported for model '$modelName'. Allowed options: ${config.options}.",
        details = mapOf("key" to keyId, "options" to config.options.joinToString(",")),
      )
  }

  private fun validateBottomSheetOption(
    modelName: String,
    config: BottomSheetSelectorConfig,
    primitive: JsonPrimitive,
  ): String {
    val keyId = config.key.id
    val allowed = config.options.map { it.label }
    if (!primitive.isString) {
      throw RemoteControlException(
        httpStatus = 422,
        code = "config_validation_error",
        message = "Config key '$keyId' expects one of $allowed.",
        details = mapOf("key" to keyId, "options" to allowed.joinToString(",")),
      )
    }
    val raw = primitive.content.trim()
    return allowed.firstOrNull { it.equals(raw, ignoreCase = true) }
      ?: throw RemoteControlException(
        httpStatus = 422,
        code = "config_validation_error",
        message =
          "Config key '$keyId' value '$raw' is not supported for model '$modelName'. Allowed options: $allowed.",
        details = mapOf("key" to keyId, "options" to allowed.joinToString(",")),
      )
  }

  private fun parseStrictInt(keyId: String, primitive: JsonPrimitive): Int {
    if (primitive.isString || primitive.booleanOrNull != null) {
      throw RemoteControlException(
        httpStatus = 422,
        code = "config_validation_error",
        message = "Config key '$keyId' expects an integer value.",
        details = mapOf("key" to keyId),
      )
    }
    val raw = primitive.content
    raw.toIntOrNull()?.let { return it }
    val doubleVal = raw.toDoubleOrNull()
    if (
      doubleVal != null &&
        doubleVal.isFinite() &&
        doubleVal >= Int.MIN_VALUE &&
        doubleVal <= Int.MAX_VALUE &&
        abs(doubleVal - doubleVal.toInt().toDouble()) < 1e-9
    ) {
      return doubleVal.toInt()
    }
    throw RemoteControlException(
      httpStatus = 422,
      code = "config_validation_error",
      message = "Config key '$keyId' expects an integer value, got '$raw'.",
      details = mapOf("key" to keyId),
    )
  }

  private fun parseStrictFloat(keyId: String, primitive: JsonPrimitive): Float {
    if (primitive.isString || primitive.booleanOrNull != null) {
      throw RemoteControlException(
        httpStatus = 422,
        code = "config_validation_error",
        message = "Config key '$keyId' expects a numeric value.",
        details = mapOf("key" to keyId),
      )
    }
    val parsed = primitive.content.toFloatOrNull()
    if (parsed == null || !parsed.isFinite()) {
      throw RemoteControlException(
        httpStatus = 422,
        code = "config_validation_error",
        message = "Config key '$keyId' expects a finite numeric value, got '${primitive.content}'.",
        details = mapOf("key" to keyId),
      )
    }
    return parsed
  }

  private fun parseStrictDouble(keyId: String, primitive: JsonPrimitive): Double {
    if (primitive.isString || primitive.booleanOrNull != null) {
      throw RemoteControlException(
        httpStatus = 422,
        code = "config_validation_error",
        message = "Config key '$keyId' expects a numeric value.",
        details = mapOf("key" to keyId),
      )
    }
    val parsed = primitive.content.toDoubleOrNull()
    if (parsed == null || !parsed.isFinite()) {
      throw RemoteControlException(
        httpStatus = 422,
        code = "config_validation_error",
        message = "Config key '$keyId' expects a finite numeric value, got '${primitive.content}'.",
        details = mapOf("key" to keyId),
      )
    }
    return parsed
  }

  private fun applyApplicationNightMode(theme: Theme) {
    runCatching {
      val uiModeManager =
        (context.applicationContext?.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager)
          ?: (context.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager)
      uiModeManager?.setApplicationNightMode(
        when (theme) {
          Theme.THEME_LIGHT -> UiModeManager.MODE_NIGHT_NO
          Theme.THEME_DARK -> UiModeManager.MODE_NIGHT_YES
          Theme.THEME_AUTO,
          Theme.THEME_UNSPECIFIED,
          Theme.UNRECOGNIZED -> UiModeManager.MODE_NIGHT_AUTO
        }
      )
    }
  }

  private fun mapRuntimeFailure(throwable: Throwable): Nothing {
    when (throwable) {
      is RemoteControlException -> throw throwable
      is ModelRuntimeBusyException ->
        throw RemoteControlException(
          httpStatus = 409,
          code = "busy",
          message = throwable.message ?: "Another model lifecycle operation is already running.",
        )
      else ->
        throw RemoteControlException(
          httpStatus = 500,
          code = "internal_error",
          message = throwable.message ?: "Model lifecycle operation failed.",
        )
    }
  }
}

internal fun themeToApiString(theme: Theme): String =
  when (theme) {
    Theme.THEME_LIGHT -> "light"
    Theme.THEME_DARK -> "dark"
    Theme.THEME_AUTO,
    Theme.THEME_UNSPECIFIED,
    Theme.UNRECOGNIZED -> "auto"
  }

internal fun maskHfToken(token: String): String {
  val trimmed = token.trim()
  if (trimmed.length <= 8) return "****"
  val prefix = if (trimmed.startsWith("hf_")) "hf_" else trimmed.take(3)
  val suffix = trimmed.takeLast(4)
  return "$prefix****$suffix"
}

internal fun maskHfTokenPrefix(token: String): String {
  val trimmed = token.trim()
  if (trimmed.length <= 8) return "****"
  val prefix = if (trimmed.startsWith("hf_")) trimmed.take(4) else trimmed.take(3)
  return "$prefix****"
}
