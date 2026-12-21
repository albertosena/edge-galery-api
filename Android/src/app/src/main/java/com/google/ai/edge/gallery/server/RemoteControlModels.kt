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

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

class RemoteControlException(
  val httpStatus: Int,
  val code: String,
  override val message: String,
  val details: Map<String, String>? = null,
) : RuntimeException(message)

@Serializable
data class RemoteControlError(
  val code: String,
  val message: String,
  val type: String = "remote_control_error",
  val details: Map<String, String>? = null,
)

@Serializable
data class RemoteControlErrorBody(
  val error: RemoteControlError,
)

@Serializable
data class RemoteStatusResponse(
  val running: Boolean,
  val host: String,
  val port: Int,
  @SerialName("base_url") val baseUrl: String,
  @SerialName("remote_control_enabled") val remoteControlEnabled: Boolean,
  @SerialName("allow_lan_remote_control") val allowLanRemoteControl: Boolean,
  @SerialName("auth_required") val authRequired: Boolean,
  @SerialName("model_loaded") val modelLoaded: Boolean,
  @SerialName("active_model") val activeModel: String? = null,
  @SerialName("active_task_id") val activeTaskId: String? = null,
  val loading: Boolean = false,
)

@Serializable
data class RemoteDeviceDiagnostics(
  @SerialName("app_memory_mb") val appMemoryMb: Int,
  @SerialName("available_ram_mb") val availableRamMb: Long,
  @SerialName("total_ram_mb") val totalRamMb: Long,
  @SerialName("low_memory") val lowMemory: Boolean,
  @SerialName("battery_temp_c") val batteryTempC: Float? = null,
  @SerialName("thermal_status") val thermalStatus: String,
  @SerialName("battery_level_percent") val batteryLevelPercent: Int? = null,
  @SerialName("is_charging") val isCharging: Boolean? = null,
  @SerialName("is_ignoring_battery_optimizations")
  val isIgnoringBatteryOptimizations: Boolean = false,
  @SerialName("available_storage_mb") val availableStorageMb: Long? = null,
)

@Serializable
data class RemoteInferenceDiagnostics(
  @SerialName("last_ttft_ms") val lastTtftMs: Long? = null,
  @SerialName("last_tokens_per_second") val lastTokensPerSecond: Double? = null,
  @SerialName("last_generated_tokens") val lastGeneratedTokens: Int = 0,
  @SerialName("total_requests") val totalRequests: Int = 0,
)

@Serializable
data class RemoteContextBudgetDiagnostics(
  @SerialName("prompt_tokens") val promptTokens: Int = 0,
  @SerialName("reserved_output_tokens") val reservedOutputTokens: Int = 0,
  @SerialName("remaining_tokens") val remainingTokens: Int = 0,
  @SerialName("context_limit_tokens") val contextLimitTokens: Int = 0,
)

@Serializable
data class RemoteDiagnosticsResponse(
  val device: RemoteDeviceDiagnostics,
  val inference: RemoteInferenceDiagnostics,
  @SerialName("context_budget") val contextBudget: RemoteContextBudgetDiagnostics,
)

@Serializable
data class RemoteLogEntry(
  val timestamp: String,
  val message: String,
)

@Serializable
data class RemoteLogsResponse(
  val entries: List<RemoteLogEntry>,
  val total: Int,
)

@Serializable
data class RemoteLogsClearResponse(
  val cleared: Boolean = true,
)

@Serializable
data class RemoteModelSummary(
  val name: String,
  @SerialName("display_name") val displayName: String,
  val runtime: String,
  val downloaded: Boolean,
  val active: Boolean,
  val imported: Boolean,
  @SerialName("size_in_bytes") val sizeInBytes: Long,
  @SerialName("support_image") val supportImage: Boolean,
  @SerialName("support_audio") val supportAudio: Boolean,
  @SerialName("support_thinking") val supportThinking: Boolean,
  @SerialName("support_speculative_decoding") val supportSpeculativeDecoding: Boolean,
  val accelerators: List<String>,
  val tasks: List<String>,
)

@Serializable
data class RemoteModelListResponse(
  @SerialName("active_model") val activeModel: String? = null,
  val models: List<RemoteModelSummary>,
)

@Serializable
data class RemoteConfigEntry(
  val key: String,
  val label: String,
  @SerialName("editor_type") val editorType: String,
  @SerialName("value_type") val valueType: String,
  val value: JsonElement,
  @SerialName("default_value") val defaultValue: JsonElement,
  val min: JsonElement? = null,
  val max: JsonElement? = null,
  val options: List<String>? = null,
  @SerialName("read_only") val readOnly: Boolean = false,
  @SerialName("need_reinitialization") val needReinitialization: Boolean = false,
)

@Serializable
data class RemoteModelDetailResponse(
  val name: String,
  @SerialName("model_id") val modelId: String = "",
  @SerialName("display_name") val displayName: String,
  val info: String = "",
  @SerialName("learn_more_url") val learnMoreUrl: String = "",
  @SerialName("min_device_memory_in_gb") val minDeviceMemoryInGb: Int? = null,
  val runtime: String,
  val downloaded: Boolean,
  @SerialName("download_status") val downloadStatus: String,
  val active: Boolean,
  val imported: Boolean,
  @SerialName("size_in_bytes") val sizeInBytes: Long,
  @SerialName("support_image") val supportImage: Boolean,
  @SerialName("support_audio") val supportAudio: Boolean,
  @SerialName("support_thinking") val supportThinking: Boolean,
  @SerialName("support_speculative_decoding") val supportSpeculativeDecoding: Boolean,
  val accelerators: List<String>,
  @SerialName("current_accelerator") val currentAccelerator: String? = null,
  @SerialName("current_vision_accelerator") val currentVisionAccelerator: String? = null,
  val tasks: List<String>,
  val configs: List<RemoteConfigEntry>,
)

@Serializable
data class RemoteModelConfigResponse(
  val model: String,
  val active: Boolean,
  val configs: List<RemoteConfigEntry>,
)

@Serializable
data class RemoteConfigPatchRequest(
  val values: Map<String, JsonElement> = emptyMap(),
  @SerialName("auto_reload") val autoReload: Boolean = false,
)

@Serializable
data class RemoteConfigPatchResponse(
  val model: String,
  @SerialName("updated_keys") val updatedKeys: List<String>,
  @SerialName("requires_reload") val requiresReload: Boolean,
  val reloaded: Boolean,
  val configs: List<RemoteConfigEntry>,
)

@Serializable
data class RemoteConfigResetRequest(
  @SerialName("auto_reload") val autoReload: Boolean = false,
)

@Serializable
data class RemoteConfigResetResponse(
  val model: String,
  @SerialName("requires_reload") val requiresReload: Boolean,
  val reloaded: Boolean,
  val configs: List<RemoteConfigEntry>,
)

@Serializable
data class RemoteModelLoadRequest(
  val model: String,
  @SerialName("task_id") val taskId: String? = null,
  val force: Boolean = false,
)

@Serializable
data class RemoteModelLoadResponse(
  val status: String = "loaded",
  val model: String,
  @SerialName("task_id") val taskId: String,
)

@Serializable
data class RemoteModelUnloadResponse(
  val status: String = "unloaded",
  @SerialName("previous_model") val previousModel: String? = null,
)

@Serializable
data class RemoteModelReloadResponse(
  val status: String = "reloaded",
  val model: String,
  @SerialName("task_id") val taskId: String? = null,
)

@Serializable
data class RemoteTaskSummary(
  val id: String,
  val label: String,
  val description: String = "",
  @SerialName("support_image") val supportImage: Boolean = false,
  @SerialName("support_audio") val supportAudio: Boolean = false,
  @SerialName("has_custom_system_prompt") val hasCustomSystemPrompt: Boolean = false,
  @SerialName("default_system_prompt") val defaultSystemPrompt: String = "",
  @SerialName("model_count") val modelCount: Int = 0,
)

@Serializable
data class RemoteTaskListResponse(
  val tasks: List<RemoteTaskSummary>,
)

@Serializable
data class RemoteSystemPromptResponse(
  @SerialName("task_id") val taskId: String,
  @SerialName("custom_system_prompt") val customSystemPrompt: String? = null,
  @SerialName("default_system_prompt") val defaultSystemPrompt: String = "",
  @SerialName("effective_system_prompt") val effectiveSystemPrompt: String = "",
)

@Serializable
data class RemoteSystemPromptPutRequest(
  @SerialName("system_prompt") val systemPrompt: String,
)

@Serializable
data class RemoteSystemPromptClearResponse(
  @SerialName("task_id") val taskId: String,
  val cleared: Boolean = true,
  @SerialName("effective_system_prompt") val effectiveSystemPrompt: String = "",
)

@Serializable
data class RemoteSettingsResponse(
  val theme: String,
  @SerialName("analytics_enabled") val analyticsEnabled: Boolean,
  @SerialName("tos_accepted") val tosAccepted: Boolean,
  @SerialName("gemma_terms_accepted") val gemmaTermsAccepted: Boolean,
  @SerialName("remote_control_enabled") val remoteControlEnabled: Boolean,
  @SerialName("allow_lan_remote_control") val allowLanRemoteControl: Boolean,
)

@Serializable
data class RemoteSettingsPatchRequest(
  val theme: String? = null,
  @SerialName("analytics_enabled") val analyticsEnabled: Boolean? = null,
)

@Serializable
data class RemoteHfTokenStatusResponse(
  val configured: Boolean,
  val status: String,
  val masked: String? = null,
  @SerialName("masked_prefix") val maskedPrefix: String? = null,
  @SerialName("expires_at_ms") val expiresAtMs: Long = 0L,
)

@Serializable
data class RemoteHfTokenPutRequest(
  val token: String,
)

@Serializable
data class RemoteTextInputHistoryResponse(
  val history: List<String>,
  val count: Int,
)

@Serializable
data class RemoteTextInputHistoryClearResponse(
  val cleared: Boolean = true,
  val count: Int = 0,
)
