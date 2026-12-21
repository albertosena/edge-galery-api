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

import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.options
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalSerializationApi::class)
class RemoteControlRoutesTest {

  private val json = Json {
    encodeDefaults = true
    ignoreUnknownKeys = true
    explicitNulls = false
  }

  private val validToken = "rc_secret_token_alpha_9876543210"

  private class FakeActiveModelProvider(var modelName: String? = "gemma-4-e2b-it") :
    ActiveModelProvider {
    override fun activeModelName(): String? = modelName
  }

  private class FakeLogger : LocalApiLogger {
    val messages = mutableListOf<String>()

    override fun add(message: String) {
      messages.add(message)
    }

    override fun recordInference(startedAtMs: Long, firstTokenAtMs: Long, generatedTokens: Int) =
      Unit

    override fun recordContextUsage(
      promptTokens: Int,
      reservedOutputTokens: Int,
      contextLimitTokens: Int,
    ) = Unit
  }

  private class FakeInferenceGateway : InferenceGateway {
    override suspend fun complete(
      request: OpenAiChatRequest,
      onDelta: ((InferenceDelta) -> Unit)?,
    ): OpenAiChatResponse = error("Not expected in RemoteControlRoutesTest")
  }

  private class FakeSecurityConfig(
    var remoteControlEnabled: Boolean = true,
    var lanRemoteControlAllowed: Boolean = false,
    var bearerToken: String? = "rc_secret_token_alpha_9876543210",
  ) : RemoteControlSecurityConfig {
    override fun isRemoteControlEnabled(): Boolean = remoteControlEnabled

    override fun isLanRemoteControlAllowed(): Boolean = lanRemoteControlAllowed

    override fun expectedBearerToken(): String? = bearerToken
  }

  private class FakeRemoteControlGateway : RemoteControlGateway {
    var lastLogsTail: Int? = null
    var lastListDownloadedOnly: Boolean? = null
    var lastListRuntime: String? = null
    var lastModelName: String? = null
    var lastPatchRequest: Pair<String, RemoteConfigPatchRequest>? = null
    var lastResetRequest: Pair<String, Boolean>? = null
    var lastLoadRequest: RemoteModelLoadRequest? = null
    var lastPromptPut: Pair<String, String>? = null
    var lastPromptClearTaskId: String? = null
    var lastSettingsPatch: RemoteSettingsPatchRequest? = null
    var lastHfTokenSet: String? = null

    var activeModel: String? = "gemma-4-e2b-it"
    var activeTaskId: String? = "llm_chat"
    var logs: MutableList<RemoteLogEntry> =
      mutableListOf(
        RemoteLogEntry("12:00:01", "Server started"),
        RemoteLogEntry("12:00:02", "GET /health"),
        RemoteLogEntry("12:00:03", "POST /v1/chat/completions"),
      )
    var maxTokensValue: Int = 4096
    var temperatureValue: Float = 0.8f
    var customPrompts: MutableMap<String, String> = mutableMapOf()
    var theme: String = "auto"
    var analyticsEnabled: Boolean = false
    var hfTokenRaw: String? = null
    var textHistory: MutableList<String> = mutableListOf("Hello", "Explain LiteRT-LM")

    var statusOverride: (suspend () -> RemoteStatusResponse)? = null
    var loadOverride: (suspend (RemoteModelLoadRequest) -> RemoteModelLoadResponse)? = null
    var patchConfigOverride: (suspend (String, RemoteConfigPatchRequest) -> RemoteConfigPatchResponse)? =
      null
    var getModelOverride: (suspend (String) -> RemoteModelDetailResponse)? = null

    private fun currentConfigs(): List<RemoteConfigEntry> =
      listOf(
        RemoteConfigEntry(
          key = "max_tokens",
          label = "Max tokens",
          editorType = "NUMBER_SLIDER",
          valueType = "INT",
          value = JsonPrimitive(maxTokensValue),
          defaultValue = JsonPrimitive(4096),
          min = JsonPrimitive(100),
          max = JsonPrimitive(32768),
          needReinitialization = true,
        ),
        RemoteConfigEntry(
          key = "temperature",
          label = "Temperature",
          editorType = "NUMBER_SLIDER",
          valueType = "FLOAT",
          value = JsonPrimitive(temperatureValue),
          defaultValue = JsonPrimitive(0.8f),
          min = JsonPrimitive(0.0f),
          max = JsonPrimitive(2.0f),
          needReinitialization = false,
        ),
      )

    override suspend fun getStatus(): RemoteStatusResponse {
      statusOverride?.let { return it() }
      return RemoteStatusResponse(
        running = true,
        host = "127.0.0.1",
        port = 8080,
        baseUrl = "http://127.0.0.1:8080/v1",
        remoteControlEnabled = true,
        allowLanRemoteControl = false,
        authRequired = true,
        modelLoaded = activeModel != null,
        activeModel = activeModel,
        activeTaskId = activeTaskId,
        loading = false,
      )
    }

    override suspend fun getDiagnostics(): RemoteDiagnosticsResponse =
      RemoteDiagnosticsResponse(
        device =
          RemoteDeviceDiagnostics(
            appMemoryMb = 512,
            availableRamMb = 4096,
            totalRamMb = 12288,
            lowMemory = false,
            batteryTempC = 33.4f,
            thermalStatus = "Normal",
            batteryLevelPercent = 87,
            isCharging = true,
            isIgnoringBatteryOptimizations = true,
            availableStorageMb = 18432,
          ),
        inference =
          RemoteInferenceDiagnostics(
            lastTtftMs = 240L,
            lastTokensPerSecond = 21.5,
            lastGeneratedTokens = 64,
            totalRequests = 3,
          ),
        contextBudget =
          RemoteContextBudgetDiagnostics(
            promptTokens = 128,
            reservedOutputTokens = 1024,
            remainingTokens = 2944,
            contextLimitTokens = 4096,
          ),
      )

    override suspend fun getLogs(tail: Int?): RemoteLogsResponse {
      lastLogsTail = tail
      val entries = if (tail != null) logs.takeLast(tail) else logs.toList()
      return RemoteLogsResponse(entries = entries, total = logs.size)
    }

    override suspend fun clearLogs(): RemoteLogsClearResponse {
      logs.clear()
      return RemoteLogsClearResponse(cleared = true)
    }

    override suspend fun listModels(
      downloadedOnly: Boolean?,
      runtime: String?,
    ): RemoteModelListResponse {
      lastListDownloadedOnly = downloadedOnly
      lastListRuntime = runtime
      val all =
        listOf(
          RemoteModelSummary(
            name = "gemma-4-e2b-it",
            displayName = "Gemma 4 E2B IT",
            runtime = "litert_lm",
            downloaded = true,
            active = activeModel == "gemma-4-e2b-it",
            imported = false,
            sizeInBytes = 2_000_000_000L,
            supportImage = true,
            supportAudio = false,
            supportThinking = true,
            supportSpeculativeDecoding = true,
            accelerators = listOf("GPU", "CPU"),
            tasks = listOf("llm_chat", "llm_ask_image"),
          ),
          RemoteModelSummary(
            name = "gemini-nano-aicore",
            displayName = "Gemini Nano",
            runtime = "aicore",
            downloaded = false,
            active = false,
            imported = false,
            sizeInBytes = 0L,
            supportImage = false,
            supportAudio = false,
            supportThinking = false,
            supportSpeculativeDecoding = false,
            accelerators = listOf("NPU"),
            tasks = listOf("llm_chat"),
          ),
        )
      val filtered =
        all.filter { model ->
          val dOk = downloadedOnly == null || model.downloaded == downloadedOnly
          val rOk = runtime == null || model.runtime.equals(runtime, ignoreCase = true)
          dOk && rOk
        }
      return RemoteModelListResponse(activeModel = activeModel, models = filtered)
    }

    override suspend fun getModel(name: String): RemoteModelDetailResponse {
      lastModelName = name
      getModelOverride?.let { return it(name) }
      return RemoteModelDetailResponse(
        name = name,
        modelId = "google/$name",
        displayName = "Gemma 4 E2B IT",
        info = "Compact multimodal model",
        learnMoreUrl = "https://ai.google.dev/gemma",
        minDeviceMemoryInGb = 6,
        runtime = "litert_lm",
        downloaded = true,
        downloadStatus = "succeeded",
        active = activeModel == name,
        imported = false,
        sizeInBytes = 2_000_000_000L,
        supportImage = true,
        supportAudio = false,
        supportThinking = true,
        supportSpeculativeDecoding = true,
        accelerators = listOf("GPU", "CPU"),
        currentAccelerator = "GPU",
        currentVisionAccelerator = "GPU",
        tasks = listOf("llm_chat"),
        configs = currentConfigs(),
      )
    }

    override suspend fun getModelConfig(name: String): RemoteModelConfigResponse {
      lastModelName = name
      return RemoteModelConfigResponse(
        model = name,
        active = activeModel == name,
        configs = currentConfigs(),
      )
    }

    override suspend fun patchModelConfig(
      name: String,
      request: RemoteConfigPatchRequest,
    ): RemoteConfigPatchResponse {
      lastPatchRequest = name to request
      patchConfigOverride?.let { return it(name, request) }
      request.values["max_tokens"]?.jsonPrimitive?.int?.let { maxTokensValue = it }
      request.values["temperature"]?.jsonPrimitive?.content?.toFloatOrNull()?.let {
        temperatureValue = it
      }
      val requiresReload = request.values.containsKey("max_tokens")
      return RemoteConfigPatchResponse(
        model = name,
        updatedKeys = request.values.keys.toList(),
        requiresReload = requiresReload,
        reloaded = requiresReload && request.autoReload,
        configs = currentConfigs(),
      )
    }

    override suspend fun resetModelConfig(
      name: String,
      autoReload: Boolean,
    ): RemoteConfigResetResponse {
      lastResetRequest = name to autoReload
      val changedReloadKey = maxTokensValue != 4096
      maxTokensValue = 4096
      temperatureValue = 0.8f
      return RemoteConfigResetResponse(
        model = name,
        requiresReload = changedReloadKey,
        reloaded = changedReloadKey && autoReload,
        configs = currentConfigs(),
      )
    }

    override suspend fun loadModel(request: RemoteModelLoadRequest): RemoteModelLoadResponse {
      lastLoadRequest = request
      loadOverride?.let { return it(request) }
      activeModel = request.model
      activeTaskId = request.taskId ?: "llm_chat"
      return RemoteModelLoadResponse(
        status = "loaded",
        model = request.model,
        taskId = activeTaskId!!,
      )
    }

    override suspend fun unloadModel(): RemoteModelUnloadResponse {
      val prev = activeModel
      activeModel = null
      activeTaskId = null
      return RemoteModelUnloadResponse(status = "unloaded", previousModel = prev)
    }

    override suspend fun reloadModel(): RemoteModelReloadResponse {
      val current =
        activeModel
          ?: throw RemoteControlException(400, "model_not_loaded", "No model loaded.")
      return RemoteModelReloadResponse(status = "reloaded", model = current, taskId = activeTaskId)
    }

    override suspend fun listTasks(): RemoteTaskListResponse =
      RemoteTaskListResponse(
        tasks =
          listOf(
            RemoteTaskSummary(
              id = "llm_chat",
              label = "AI Chat",
              description = "Multi-turn chat",
              supportImage = false,
              supportAudio = false,
              hasCustomSystemPrompt = customPrompts.containsKey("llm_chat"),
              defaultSystemPrompt = "You are a helpful assistant.",
              modelCount = 2,
            ),
            RemoteTaskSummary(
              id = "llm_ask_image",
              label = "Ask Image",
              description = "Vision Q&A",
              supportImage = true,
              supportAudio = false,
              hasCustomSystemPrompt = customPrompts.containsKey("llm_ask_image"),
              defaultSystemPrompt = "Describe images accurately.",
              modelCount = 1,
            ),
          )
      )

    override suspend fun getTaskSystemPrompt(taskId: String): RemoteSystemPromptResponse {
      val defaultPrompt = "Default prompt for $taskId"
      val custom = customPrompts[taskId]
      return RemoteSystemPromptResponse(
        taskId = taskId,
        customSystemPrompt = custom,
        defaultSystemPrompt = defaultPrompt,
        effectiveSystemPrompt = custom ?: defaultPrompt,
      )
    }

    override suspend fun setTaskSystemPrompt(
      taskId: String,
      prompt: String,
    ): RemoteSystemPromptResponse {
      lastPromptPut = taskId to prompt
      customPrompts[taskId] = prompt
      return RemoteSystemPromptResponse(
        taskId = taskId,
        customSystemPrompt = prompt,
        defaultSystemPrompt = "Default prompt for $taskId",
        effectiveSystemPrompt = prompt,
      )
    }

    override suspend fun clearTaskSystemPrompt(taskId: String): RemoteSystemPromptClearResponse {
      lastPromptClearTaskId = taskId
      customPrompts.remove(taskId)
      return RemoteSystemPromptClearResponse(
        taskId = taskId,
        cleared = true,
        effectiveSystemPrompt = "Default prompt for $taskId",
      )
    }

    override suspend fun getSettings(): RemoteSettingsResponse =
      RemoteSettingsResponse(
        theme = theme,
        analyticsEnabled = analyticsEnabled,
        tosAccepted = true,
        gemmaTermsAccepted = true,
        remoteControlEnabled = true,
        allowLanRemoteControl = false,
      )

    override suspend fun patchSettings(
      request: RemoteSettingsPatchRequest
    ): RemoteSettingsResponse {
      lastSettingsPatch = request
      request.theme?.let { theme = it }
      request.analyticsEnabled?.let { analyticsEnabled = it }
      return getSettings()
    }

    override suspend fun getHfTokenStatus(): RemoteHfTokenStatusResponse {
      val raw = hfTokenRaw
      return if (raw.isNullOrBlank()) {
        RemoteHfTokenStatusResponse(
          configured = false,
          status = "not_stored",
          masked = null,
          maskedPrefix = null,
          expiresAtMs = 0L,
        )
      } else {
        RemoteHfTokenStatusResponse(
          configured = true,
          status = "not_expired",
          masked = maskHfToken(raw),
          maskedPrefix = maskHfTokenPrefix(raw),
          expiresAtMs = 1_900_000_000_000L,
        )
      }
    }

    override suspend fun setHfToken(token: String): RemoteHfTokenStatusResponse {
      lastHfTokenSet = token
      hfTokenRaw = token
      return getHfTokenStatus()
    }

    override suspend fun clearHfToken(): RemoteHfTokenStatusResponse {
      hfTokenRaw = null
      return getHfTokenStatus()
    }

    override suspend fun getTextInputHistory(): RemoteTextInputHistoryResponse =
      RemoteTextInputHistoryResponse(history = textHistory.toList(), count = textHistory.size)

    override suspend fun clearTextInputHistory(): RemoteTextInputHistoryClearResponse {
      textHistory.clear()
      return RemoteTextInputHistoryClearResponse(cleared = true, count = 0)
    }
  }

  @Test
  fun remoteControlDisabled_returns403RemoteControlDisabled() = testApplication {
    val security = FakeSecurityConfig(remoteControlEnabled = false, bearerToken = validToken)
    val logger = FakeLogger()
    application {
      localApiModule(
        activeModelProvider = FakeActiveModelProvider(),
        inferenceGateway = FakeInferenceGateway(),
        logger = logger,
        remoteControlGateway = FakeRemoteControlGateway(),
        remoteControlSecurity = security,
        remoteAddressProvider = { "127.0.0.1" },
      )
    }

    val response =
      client.get("/api/v1/status") { header(HttpHeaders.Authorization, "Bearer $validToken") }

    assertEquals(HttpStatusCode.Forbidden, response.status)
    val body = json.decodeFromString(RemoteControlErrorBody.serializer(), response.bodyAsText())
    assertEquals("remote_control_disabled", body.error.code)
    assertEquals("permission_error", body.error.type)
    assertTrue(logger.messages.none { it.contains(validToken) })
  }

  @Test
  fun lanRemoteControlDisabled_blocksNonLoopbackAndAllowsWhenEnabled() = testApplication {
    val security =
      FakeSecurityConfig(
        remoteControlEnabled = true,
        lanRemoteControlAllowed = false,
        bearerToken = validToken,
      )
    application {
      localApiModule(
        activeModelProvider = FakeActiveModelProvider(),
        inferenceGateway = FakeInferenceGateway(),
        logger = FakeLogger(),
        remoteControlGateway = FakeRemoteControlGateway(),
        remoteControlSecurity = security,
        remoteAddressProvider = { "192.168.1.50" },
      )
    }

    val blocked =
      client.get("/api/v1/status") { header(HttpHeaders.Authorization, "Bearer $validToken") }
    assertEquals(HttpStatusCode.Forbidden, blocked.status)
    val err = json.decodeFromString(RemoteControlErrorBody.serializer(), blocked.bodyAsText())
    assertEquals("lan_remote_control_disabled", err.error.code)
    assertEquals("permission_error", err.error.type)

    security.lanRemoteControlAllowed = true
    val allowed =
      client.get("/api/v1/status") { header(HttpHeaders.Authorization, "Bearer $validToken") }
    assertEquals(HttpStatusCode.OK, allowed.status)
  }

  @Test
  fun authEnforcement_rejectsMissingNonBearerAndWrongTokensWithoutLeakingSecretToAuditLog() =
    testApplication {
      val logger = FakeLogger()
      val wrongToken = "wrong_secret_token_never_log_me"
      val security = FakeSecurityConfig(remoteControlEnabled = true, bearerToken = validToken)
      application {
        localApiModule(
          activeModelProvider = FakeActiveModelProvider(),
          inferenceGateway = FakeInferenceGateway(),
          logger = logger,
          remoteControlGateway = FakeRemoteControlGateway(),
          remoteControlSecurity = security,
          remoteAddressProvider = { "127.0.0.1" },
        )
      }

      // 1. Missing Authorization header
      val missing = client.get("/api/v1/status")
      assertEquals(HttpStatusCode.Unauthorized, missing.status)
      assertEquals(
        "unauthorized",
        json.decodeFromString(RemoteControlErrorBody.serializer(), missing.bodyAsText()).error.code,
      )

      // 2. Non-Bearer scheme
      val basic =
        client.get("/api/v1/status") { header(HttpHeaders.Authorization, "Basic $wrongToken") }
      assertEquals(HttpStatusCode.Unauthorized, basic.status)
      assertEquals(
        "authentication_error",
        json.decodeFromString(RemoteControlErrorBody.serializer(), basic.bodyAsText()).error.type,
      )

      // 3. Empty Bearer value
      val emptyBearer =
        client.get("/api/v1/status") { header(HttpHeaders.Authorization, "Bearer   ") }
      assertEquals(HttpStatusCode.Unauthorized, emptyBearer.status)

      // 4. Wrong Bearer token
      val wrong =
        client.get("/api/v1/status") { header(HttpHeaders.Authorization, "Bearer $wrongToken") }
      assertEquals(HttpStatusCode.Unauthorized, wrong.status)

      // 5. Valid Bearer token from loopback
      val ok =
        client.get("/api/v1/status") { header(HttpHeaders.Authorization, "Bearer $validToken") }
      assertEquals(HttpStatusCode.OK, ok.status)

      // Audit logs must record method, path, and peer IP, and NEVER record any secret token.
      assertTrue(logger.messages.any { it.contains("API GET /api/v1/status from 127.0.0.1") })
      assertTrue(logger.messages.none { it.contains(validToken) })
      assertTrue(logger.messages.none { it.contains(wrongToken) })
      assertTrue(logger.messages.none { it.contains("Authorization", ignoreCase = true) })
    }

  @Test
  fun corsIsolation_openAiRoutesEmitWildcardCorsWhileRemoteControlRoutesNeverDo() =
    testApplication {
      val security = FakeSecurityConfig(remoteControlEnabled = true, bearerToken = validToken)
      application {
        localApiModule(
          activeModelProvider = FakeActiveModelProvider("gemma-4-e2b-it"),
          inferenceGateway = FakeInferenceGateway(),
          logger = FakeLogger(),
          remoteControlGateway = FakeRemoteControlGateway(),
          remoteControlSecurity = security,
          remoteAddressProvider = { "127.0.0.1" },
        )
      }

      // OpenAI & health routes MUST have Access-Control-Allow-Origin: *
      val health = client.get("/health")
      assertEquals(HttpStatusCode.OK, health.status)
      assertEquals("*", health.headers[HttpHeaders.AccessControlAllowOrigin])

      val v1Models = client.get("/v1/models")
      assertEquals(HttpStatusCode.OK, v1Models.status)
      assertEquals("*", v1Models.headers[HttpHeaders.AccessControlAllowOrigin])

      val chatOptions = client.options("/v1/chat/completions")
      assertEquals(HttpStatusCode.NoContent, chatOptions.status)
      assertEquals("*", chatOptions.headers[HttpHeaders.AccessControlAllowOrigin])

      // Remote Control routes MUST NOT emit Access-Control-Allow-Origin: *
      val status =
        client.get("/api/v1/status") { header(HttpHeaders.Authorization, "Bearer $validToken") }
      assertEquals(HttpStatusCode.OK, status.status)
      assertNull(status.headers[HttpHeaders.AccessControlAllowOrigin])

      val statusOptions = client.options("/api/v1/status")
      assertEquals(HttpStatusCode.Forbidden, statusOptions.status)
      assertNull(statusOptions.headers[HttpHeaders.AccessControlAllowOrigin])
      val corsError =
        json.decodeFromString(RemoteControlErrorBody.serializer(), statusOptions.bodyAsText())
      assertEquals("cors_not_allowed", corsError.error.code)
    }

  @Test
  fun statusDiagnosticsAndLogsRoutes_wireParametersAndResponses() = testApplication {
    val gateway = FakeRemoteControlGateway()
    val security = FakeSecurityConfig(remoteControlEnabled = true, bearerToken = validToken)
    application {
      localApiModule(
        activeModelProvider = FakeActiveModelProvider(),
        inferenceGateway = FakeInferenceGateway(),
        logger = FakeLogger(),
        remoteControlGateway = gateway,
        remoteControlSecurity = security,
        remoteAddressProvider = { "127.0.0.1" },
      )
    }

    // GET /api/v1/status
    val statusResp =
      client.get("/api/v1/status") { header(HttpHeaders.Authorization, "Bearer $validToken") }
    assertEquals(HttpStatusCode.OK, statusResp.status)
    val statusBody =
      json.decodeFromString(RemoteStatusResponse.serializer(), statusResp.bodyAsText())
    assertTrue(statusBody.running)
    assertEquals(8080, statusBody.port)
    assertEquals("gemma-4-e2b-it", statusBody.activeModel)
    assertEquals("llm_chat", statusBody.activeTaskId)
    assertTrue(statusBody.remoteControlEnabled)

    // GET /api/v1/diagnostics
    val diagResp =
      client.get("/api/v1/diagnostics") { header(HttpHeaders.Authorization, "Bearer $validToken") }
    assertEquals(HttpStatusCode.OK, diagResp.status)
    val diagBody =
      json.decodeFromString(RemoteDiagnosticsResponse.serializer(), diagResp.bodyAsText())
    assertEquals(512, diagBody.device.appMemoryMb)
    assertEquals("Normal", diagBody.device.thermalStatus)
    assertEquals(87, diagBody.device.batteryLevelPercent)
    assertEquals(240L, diagBody.inference.lastTtftMs)
    assertEquals(3, diagBody.inference.totalRequests)
    assertEquals(2944, diagBody.contextBudget.remainingTokens)

    // GET /api/v1/logs (full)
    val logsAllResp =
      client.get("/api/v1/logs") { header(HttpHeaders.Authorization, "Bearer $validToken") }
    assertEquals(HttpStatusCode.OK, logsAllResp.status)
    val logsAll = json.decodeFromString(RemoteLogsResponse.serializer(), logsAllResp.bodyAsText())
    assertNull(gateway.lastLogsTail)
    assertEquals(3, logsAll.entries.size)
    assertEquals(3, logsAll.total)

    // GET /api/v1/logs?tail=2
    val logsTailResp =
      client.get("/api/v1/logs?tail=2") { header(HttpHeaders.Authorization, "Bearer $validToken") }
    assertEquals(HttpStatusCode.OK, logsTailResp.status)
    val logsTail = json.decodeFromString(RemoteLogsResponse.serializer(), logsTailResp.bodyAsText())
    assertEquals(2, gateway.lastLogsTail)
    assertEquals(2, logsTail.entries.size)
    assertEquals(3, logsTail.total)

    // GET /api/v1/logs?tail=notanint -> 400
    val badTailResp =
      client.get("/api/v1/logs?tail=notanint") {
        header(HttpHeaders.Authorization, "Bearer $validToken")
      }
    assertEquals(HttpStatusCode.BadRequest, badTailResp.status)
    assertEquals(
      "invalid_request",
      json.decodeFromString(RemoteControlErrorBody.serializer(), badTailResp.bodyAsText())
        .error
        .code,
    )

    // DELETE /api/v1/logs
    val clearLogsResp =
      client.delete("/api/v1/logs") { header(HttpHeaders.Authorization, "Bearer $validToken") }
    assertEquals(HttpStatusCode.OK, clearLogsResp.status)
    val clearBody =
      json.decodeFromString(RemoteLogsClearResponse.serializer(), clearLogsResp.bodyAsText())
    assertTrue(clearBody.cleared)
    assertTrue(gateway.logs.isEmpty())
  }

  @Test
  fun modelsConfigAndLifecycleRoutes_wireAllEndpointsEndToEnd() = testApplication {
    val gateway = FakeRemoteControlGateway()
    val security = FakeSecurityConfig(remoteControlEnabled = true, bearerToken = validToken)
    application {
      localApiModule(
        activeModelProvider = FakeActiveModelProvider(),
        inferenceGateway = FakeInferenceGateway(),
        logger = FakeLogger(),
        remoteControlGateway = gateway,
        remoteControlSecurity = security,
        remoteAddressProvider = { "127.0.0.1" },
      )
    }

    // GET /api/v1/models?downloaded=true&runtime=litert_lm
    val modelsResp =
      client.get("/api/v1/models?downloaded=true&runtime=litert_lm") {
        header(HttpHeaders.Authorization, "Bearer $validToken")
      }
    assertEquals(HttpStatusCode.OK, modelsResp.status)
    val modelsBody =
      json.decodeFromString(RemoteModelListResponse.serializer(), modelsResp.bodyAsText())
    assertEquals(true, gateway.lastListDownloadedOnly)
    assertEquals("litert_lm", gateway.lastListRuntime)
    assertEquals(1, modelsBody.models.size)
    assertEquals("gemma-4-e2b-it", modelsBody.models.single().name)

    // GET /api/v1/models?downloaded=maybe -> 400
    val badDownloadedResp =
      client.get("/api/v1/models?downloaded=maybe") {
        header(HttpHeaders.Authorization, "Bearer $validToken")
      }
    assertEquals(HttpStatusCode.BadRequest, badDownloadedResp.status)

    // GET /api/v1/models/{name}
    val detailResp =
      client.get("/api/v1/models/gemma-4-e2b-it") {
        header(HttpHeaders.Authorization, "Bearer $validToken")
      }
    assertEquals(HttpStatusCode.OK, detailResp.status)
    val detailBody =
      json.decodeFromString(RemoteModelDetailResponse.serializer(), detailResp.bodyAsText())
    assertEquals("gemma-4-e2b-it", detailBody.name)
    assertEquals("GPU", detailBody.currentAccelerator)
    assertEquals(2, detailBody.configs.size)

    // GET /api/v1/models/{name}/config
    val cfgResp =
      client.get("/api/v1/models/gemma-4-e2b-it/config") {
        header(HttpHeaders.Authorization, "Bearer $validToken")
      }
    assertEquals(HttpStatusCode.OK, cfgResp.status)
    val cfgBody =
      json.decodeFromString(RemoteModelConfigResponse.serializer(), cfgResp.bodyAsText())
    assertEquals("gemma-4-e2b-it", cfgBody.model)
    assertTrue(cfgBody.active)
    assertEquals(4096, cfgBody.configs.first { it.key == "max_tokens" }.value.jsonPrimitive.int)

    // PATCH /api/v1/models/{name}/config
    val patchResp =
      client.patch("/api/v1/models/gemma-4-e2b-it/config") {
        header(HttpHeaders.Authorization, "Bearer $validToken")
        contentType(ContentType.Application.Json)
        setBody("""{"values":{"max_tokens":8192,"temperature":0.4},"auto_reload":true}""")
      }
    assertEquals(HttpStatusCode.OK, patchResp.status)
    val patchBody =
      json.decodeFromString(RemoteConfigPatchResponse.serializer(), patchResp.bodyAsText())
    assertEquals(listOf("max_tokens", "temperature"), patchBody.updatedKeys)
    assertTrue(patchBody.requiresReload)
    assertTrue(patchBody.reloaded)
    assertEquals(8192, patchBody.configs.first { it.key == "max_tokens" }.value.jsonPrimitive.int)

    // POST /api/v1/models/{name}/config/reset (with empty body -> autoReload defaults to false)
    val resetDefaultResp =
      client.post("/api/v1/models/gemma-4-e2b-it/config/reset") {
        header(HttpHeaders.Authorization, "Bearer $validToken")
      }
    assertEquals(HttpStatusCode.OK, resetDefaultResp.status)
    val resetDefaultBody =
      json.decodeFromString(RemoteConfigResetResponse.serializer(), resetDefaultResp.bodyAsText())
    assertEquals("gemma-4-e2b-it" to false, gateway.lastResetRequest)
    assertTrue(resetDefaultBody.requiresReload)
    assertFalse(resetDefaultBody.reloaded)

    // POST /api/v1/models/{name}/config/reset with {"auto_reload": true}
    gateway.maxTokensValue = 2048
    val resetAutoResp =
      client.post("/api/v1/models/gemma-4-e2b-it/config/reset") {
        header(HttpHeaders.Authorization, "Bearer $validToken")
        contentType(ContentType.Application.Json)
        setBody("""{"auto_reload":true}""")
      }
    assertEquals(HttpStatusCode.OK, resetAutoResp.status)
    val resetAutoBody =
      json.decodeFromString(RemoteConfigResetResponse.serializer(), resetAutoResp.bodyAsText())
    assertEquals("gemma-4-e2b-it" to true, gateway.lastResetRequest)
    assertTrue(resetAutoBody.reloaded)

    // POST /api/v1/models/load
    val loadResp =
      client.post("/api/v1/models/load") {
        header(HttpHeaders.Authorization, "Bearer $validToken")
        contentType(ContentType.Application.Json)
        setBody("""{"model":"gemma-4-e2b-it","task_id":"llm_ask_image","force":true}""")
      }
    assertEquals(HttpStatusCode.OK, loadResp.status)
    val loadBody =
      json.decodeFromString(RemoteModelLoadResponse.serializer(), loadResp.bodyAsText())
    assertEquals("loaded", loadBody.status)
    assertEquals("gemma-4-e2b-it", loadBody.model)
    assertEquals("llm_ask_image", loadBody.taskId)
    assertEquals(true, gateway.lastLoadRequest?.force)

    // POST /api/v1/models/reload
    val reloadResp =
      client.post("/api/v1/models/reload") {
        header(HttpHeaders.Authorization, "Bearer $validToken")
      }
    assertEquals(HttpStatusCode.OK, reloadResp.status)
    val reloadBody =
      json.decodeFromString(RemoteModelReloadResponse.serializer(), reloadResp.bodyAsText())
    assertEquals("reloaded", reloadBody.status)
    assertEquals("gemma-4-e2b-it", reloadBody.model)

    // POST /api/v1/models/unload
    val unloadResp =
      client.post("/api/v1/models/unload") {
        header(HttpHeaders.Authorization, "Bearer $validToken")
      }
    assertEquals(HttpStatusCode.OK, unloadResp.status)
    val unloadBody =
      json.decodeFromString(RemoteModelUnloadResponse.serializer(), unloadResp.bodyAsText())
    assertEquals("unloaded", unloadBody.status)
    assertEquals("gemma-4-e2b-it", unloadBody.previousModel)
    assertNull(gateway.activeModel)
  }

  @Test
  fun tasksSettingsHfTokenAndHistoryRoutes_wireAllEndpointsAndNeverLeakRawHfToken() =
    testApplication {
      val gateway = FakeRemoteControlGateway()
      val logger = FakeLogger()
      val security = FakeSecurityConfig(remoteControlEnabled = true, bearerToken = validToken)
      val rawHfSecret = "hf_SuperSecretTokenValue99887766"
      application {
        localApiModule(
          activeModelProvider = FakeActiveModelProvider(),
          inferenceGateway = FakeInferenceGateway(),
          logger = logger,
          remoteControlGateway = gateway,
          remoteControlSecurity = security,
          remoteAddressProvider = { "127.0.0.1" },
        )
      }

      // GET /api/v1/tasks
      val tasksResp =
        client.get("/api/v1/tasks") { header(HttpHeaders.Authorization, "Bearer $validToken") }
      assertEquals(HttpStatusCode.OK, tasksResp.status)
      val tasksBody =
        json.decodeFromString(RemoteTaskListResponse.serializer(), tasksResp.bodyAsText())
      assertEquals(2, tasksBody.tasks.size)
      assertEquals("llm_chat", tasksBody.tasks[0].id)

      // GET / PUT / DELETE /api/v1/tasks/{taskId}/system-prompt
      val getPromptBefore =
        client.get("/api/v1/tasks/llm_chat/system-prompt") {
          header(HttpHeaders.Authorization, "Bearer $validToken")
        }
      assertEquals(HttpStatusCode.OK, getPromptBefore.status)
      val promptBefore =
        json.decodeFromString(RemoteSystemPromptResponse.serializer(), getPromptBefore.bodyAsText())
      assertNull(promptBefore.customSystemPrompt)

      val putPromptResp =
        client.put("/api/v1/tasks/llm_chat/system-prompt") {
          header(HttpHeaders.Authorization, "Bearer $validToken")
          contentType(ContentType.Application.Json)
          setBody("""{"system_prompt":"Respond concisely in JSON."}""")
        }
      assertEquals(HttpStatusCode.OK, putPromptResp.status)
      val promptPutBody =
        json.decodeFromString(RemoteSystemPromptResponse.serializer(), putPromptResp.bodyAsText())
      assertEquals("Respond concisely in JSON.", promptPutBody.customSystemPrompt)
      assertEquals("Respond concisely in JSON.", promptPutBody.effectiveSystemPrompt)
      assertEquals("llm_chat" to "Respond concisely in JSON.", gateway.lastPromptPut)

      val deletePromptResp =
        client.delete("/api/v1/tasks/llm_chat/system-prompt") {
          header(HttpHeaders.Authorization, "Bearer $validToken")
        }
      assertEquals(HttpStatusCode.OK, deletePromptResp.status)
      val promptDeleteBody =
        json.decodeFromString(
          RemoteSystemPromptClearResponse.serializer(),
          deletePromptResp.bodyAsText(),
        )
      assertTrue(promptDeleteBody.cleared)
      assertEquals("llm_chat", gateway.lastPromptClearTaskId)

      // GET / PATCH /api/v1/settings
      val getSettingsResp =
        client.get("/api/v1/settings") { header(HttpHeaders.Authorization, "Bearer $validToken") }
      assertEquals(HttpStatusCode.OK, getSettingsResp.status)
      val initialSettings =
        json.decodeFromString(RemoteSettingsResponse.serializer(), getSettingsResp.bodyAsText())
      assertEquals("auto", initialSettings.theme)
      assertFalse(initialSettings.analyticsEnabled)

      val patchSettingsResp =
        client.patch("/api/v1/settings") {
          header(HttpHeaders.Authorization, "Bearer $validToken")
          contentType(ContentType.Application.Json)
          setBody("""{"theme":"dark","analytics_enabled":true}""")
        }
      assertEquals(HttpStatusCode.OK, patchSettingsResp.status)
      val updatedSettings =
        json.decodeFromString(RemoteSettingsResponse.serializer(), patchSettingsResp.bodyAsText())
      assertEquals("dark", updatedSettings.theme)
      assertTrue(updatedSettings.analyticsEnabled)

      // GET / PUT / DELETE /api/v1/settings/hf-token
      val putHfResp =
        client.put("/api/v1/settings/hf-token") {
          header(HttpHeaders.Authorization, "Bearer $validToken")
          contentType(ContentType.Application.Json)
          setBody("""{"token":"$rawHfSecret"}""")
        }
      assertEquals(HttpStatusCode.OK, putHfResp.status)
      val putHfRawText = putHfResp.bodyAsText()
      assertFalse("PUT response must not leak raw HF token", putHfRawText.contains(rawHfSecret))

      val getHfResp =
        client.get("/api/v1/settings/hf-token") {
          header(HttpHeaders.Authorization, "Bearer $validToken")
        }
      assertEquals(HttpStatusCode.OK, getHfResp.status)
      val getHfRawText = getHfResp.bodyAsText()
      assertFalse("GET response must not leak raw HF token", getHfRawText.contains(rawHfSecret))
      val hfStatus = json.decodeFromString(RemoteHfTokenStatusResponse.serializer(), getHfRawText)
      assertTrue(hfStatus.configured)
      assertEquals("not_expired", hfStatus.status)
      assertNotNull(hfStatus.masked)
      assertTrue(hfStatus.masked!!.contains("****"))

      val deleteHfResp =
        client.delete("/api/v1/settings/hf-token") {
          header(HttpHeaders.Authorization, "Bearer $validToken")
        }
      assertEquals(HttpStatusCode.OK, deleteHfResp.status)
      val clearedHf =
        json.decodeFromString(RemoteHfTokenStatusResponse.serializer(), deleteHfResp.bodyAsText())
      assertFalse(clearedHf.configured)
      assertEquals("not_stored", clearedHf.status)
      assertNull(clearedHf.masked)

      // Audit logs must never contain raw HF token or Bearer token.
      assertTrue(logger.messages.none { it.contains(rawHfSecret) })
      assertTrue(logger.messages.none { it.contains(validToken) })

      // GET / DELETE /api/v1/settings/text-input-history
      val getHistoryResp =
        client.get("/api/v1/settings/text-input-history") {
          header(HttpHeaders.Authorization, "Bearer $validToken")
        }
      assertEquals(HttpStatusCode.OK, getHistoryResp.status)
      val historyBody =
        json.decodeFromString(
          RemoteTextInputHistoryResponse.serializer(),
          getHistoryResp.bodyAsText(),
        )
      assertEquals(2, historyBody.count)
      assertEquals(listOf("Hello", "Explain LiteRT-LM"), historyBody.history)

      val deleteHistoryResp =
        client.delete("/api/v1/settings/text-input-history") {
          header(HttpHeaders.Authorization, "Bearer $validToken")
        }
      assertEquals(HttpStatusCode.OK, deleteHistoryResp.status)
      val clearHistoryBody =
        json.decodeFromString(
          RemoteTextInputHistoryClearResponse.serializer(),
          deleteHistoryResp.bodyAsText(),
        )
      assertTrue(clearHistoryBody.cleared)
      assertEquals(0, clearHistoryBody.count)
    }

  @Test
  fun remoteControlExceptionMapping_producesStructuredErrorEnvelopesFor400_404_409_422_500() =
    testApplication {
      val gateway = FakeRemoteControlGateway()
      val security = FakeSecurityConfig(remoteControlEnabled = true, bearerToken = validToken)
      application {
        localApiModule(
          activeModelProvider = FakeActiveModelProvider(),
          inferenceGateway = FakeInferenceGateway(),
          logger = FakeLogger(),
          remoteControlGateway = gateway,
          remoteControlSecurity = security,
          remoteAddressProvider = { "127.0.0.1" },
        )
      }

      // 400 Bad Request via RemoteControlException
      gateway.loadOverride = {
        throw RemoteControlException(
          httpStatus = 400,
          code = "model_not_downloaded",
          message = "Model is not downloaded.",
        )
      }
      val resp400 =
        client.post("/api/v1/models/load") {
          header(HttpHeaders.Authorization, "Bearer $validToken")
          contentType(ContentType.Application.Json)
          setBody("""{"model":"missing-local"}""")
        }
      assertEquals(HttpStatusCode.BadRequest, resp400.status)
      val err400 = json.decodeFromString(RemoteControlErrorBody.serializer(), resp400.bodyAsText())
      assertEquals("model_not_downloaded", err400.error.code)
      assertEquals("invalid_request_error", err400.error.type)
      assertEquals("Model is not downloaded.", err400.error.message)

      // 404 Not Found
      gateway.getModelOverride = { name ->
        throw RemoteControlException(
          httpStatus = 404,
          code = "model_not_found",
          message = "Model '$name' not found.",
        )
      }
      val resp404 =
        client.get("/api/v1/models/unknown-model") {
          header(HttpHeaders.Authorization, "Bearer $validToken")
        }
      assertEquals(HttpStatusCode.NotFound, resp404.status)
      val err404 = json.decodeFromString(RemoteControlErrorBody.serializer(), resp404.bodyAsText())
      assertEquals("model_not_found", err404.error.code)
      assertEquals("not_found_error", err404.error.type)

      // 409 Conflict (busy lifecycle)
      gateway.loadOverride = {
        throw RemoteControlException(
          httpStatus = 409,
          code = "busy",
          message = "Another model operation is in progress.",
        )
      }
      val resp409 =
        client.post("/api/v1/models/load") {
          header(HttpHeaders.Authorization, "Bearer $validToken")
          contentType(ContentType.Application.Json)
          setBody("""{"model":"gemma-4-e2b-it"}""")
        }
      assertEquals(HttpStatusCode.Conflict, resp409.status)
      val err409 = json.decodeFromString(RemoteControlErrorBody.serializer(), resp409.bodyAsText())
      assertEquals("busy", err409.error.code)
      assertEquals("conflict_error", err409.error.type)

      // 422 Unprocessable Entity (validation error with details)
      gateway.patchConfigOverride = { _, _ ->
        throw RemoteControlException(
          httpStatus = 422,
          code = "config_validation_error",
          message = "Value out of range.",
          details = mapOf("key" to "max_tokens", "min" to "100", "max" to "32768"),
        )
      }
      val resp422 =
        client.patch("/api/v1/models/gemma-4-e2b-it/config") {
          header(HttpHeaders.Authorization, "Bearer $validToken")
          contentType(ContentType.Application.Json)
          setBody("""{"values":{"max_tokens":999999}}""")
        }
      assertEquals(HttpStatusCode.UnprocessableEntity, resp422.status)
      val err422 = json.decodeFromString(RemoteControlErrorBody.serializer(), resp422.bodyAsText())
      assertEquals("config_validation_error", err422.error.code)
      assertEquals("validation_error", err422.error.type)
      assertEquals("max_tokens", err422.error.details?.get("key"))
      assertEquals("32768", err422.error.details?.get("max"))

      // 500 Internal Server Error via RemoteControlException
      gateway.statusOverride = {
        throw RemoteControlException(
          httpStatus = 500,
          code = "internal_error",
          message = "Engine init failed.",
        )
      }
      val resp500 =
        client.get("/api/v1/status") { header(HttpHeaders.Authorization, "Bearer $validToken") }
      assertEquals(HttpStatusCode.InternalServerError, resp500.status)
      val err500 = json.decodeFromString(RemoteControlErrorBody.serializer(), resp500.bodyAsText())
      assertEquals("internal_error", err500.error.code)
      assertEquals("server_error", err500.error.type)
      assertEquals("Engine init failed.", err500.error.message)

      // Unhandled exception also maps to 500 structured envelope
      gateway.statusOverride = { throw IllegalStateException("Unexpected crash") }
      val resp500Unhandled =
        client.get("/api/v1/status") { header(HttpHeaders.Authorization, "Bearer $validToken") }
      assertEquals(HttpStatusCode.InternalServerError, resp500Unhandled.status)
      val err500Unhandled =
        json.decodeFromString(RemoteControlErrorBody.serializer(), resp500Unhandled.bodyAsText())
      assertEquals("internal_error", err500Unhandled.error.code)
      assertEquals("server_error", err500Unhandled.error.type)

      // Empty / malformed JSON on required-body endpoint -> 400 invalid_request
      val respEmptyBody =
        client.patch("/api/v1/settings") {
          header(HttpHeaders.Authorization, "Bearer $validToken")
          contentType(ContentType.Application.Json)
          setBody("")
        }
      assertEquals(HttpStatusCode.BadRequest, respEmptyBody.status)
      assertEquals(
        "invalid_request",
        json.decodeFromString(RemoteControlErrorBody.serializer(), respEmptyBody.bodyAsText())
          .error
          .code,
      )
    }

  @Test
  fun securityHelpers_handleLoopbackVariantsAndBearerExtraction() {
    assertTrue(isLoopbackAddress("127.0.0.1"))
    assertTrue(isLoopbackAddress("::1"))
    assertTrue(isLoopbackAddress("[::1]"))
    assertTrue(isLoopbackAddress("0:0:0:0:0:0:0:1"))
    assertTrue(isLoopbackAddress("::ffff:127.0.0.1"))
    assertTrue(isLoopbackAddress("localhost"))
    assertFalse(isLoopbackAddress("192.168.1.20"))
    assertFalse(isLoopbackAddress("10.0.0.5"))

    assertEquals("abc123", extractBearerToken("Bearer abc123"))
    assertEquals("abc123", extractBearerToken("bearer   abc123  "))
    assertNull(extractBearerToken(null))
    assertNull(extractBearerToken("Basic abc123"))
    assertNull(extractBearerToken("Bearer "))

    assertTrue(constantTimeEquals("secret-token", "secret-token"))
    assertFalse(constantTimeEquals("secret-token", "secret-tokeN"))
    assertFalse(constantTimeEquals("secret-token", "short"))
  }
}
