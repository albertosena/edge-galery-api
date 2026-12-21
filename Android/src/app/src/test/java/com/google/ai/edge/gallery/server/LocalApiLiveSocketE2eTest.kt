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

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.options
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.preparePost
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.utils.io.readUTF8Line
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Tier 1A live-socket end-to-end tests that boot a real Ktor CIO [LocalApiServer] bound to
 * `127.0.0.1` on an ephemeral TCP port and exercise real loopback HTTP/SSE sockets with
 * `HttpClient(CIO)`.
 */
@OptIn(ExperimentalSerializationApi::class)
class LocalApiLiveSocketE2eTest {

  private val json = Json {
    encodeDefaults = true
    ignoreUnknownKeys = true
    explicitNulls = false
  }

  private val bearerToken = "live_socket_secret_token_42"

  private lateinit var telemetry: LocalApiTelemetryStore
  private lateinit var activeModelProvider: MutableActiveModelProvider
  private lateinit var inferenceGateway: ConfigurableInferenceGateway
  private lateinit var remoteControlGateway: InMemoryRemoteControlGateway
  private lateinit var securityConfig: MutableSecurityConfig
  private lateinit var server: LocalApiServer
  private lateinit var client: HttpClient
  private var port: Int = 0

  private val baseUrl: String
    get() = "http://127.0.0.1:$port"

  private class MutableActiveModelProvider(@Volatile var modelName: String? = "gemma-4-e2b-it") :
    ActiveModelProvider {
    override fun activeModelName(): String? = modelName
  }

  private class MutableSecurityConfig(
    @Volatile var enabled: Boolean = true,
    @Volatile var allowLan: Boolean = false,
    @Volatile var token: String? = "live_socket_secret_token_42",
  ) : RemoteControlSecurityConfig {
    override fun isRemoteControlEnabled(): Boolean = enabled

    override fun isLanRemoteControlAllowed(): Boolean = allowLan

    override fun expectedBearerToken(): String? = token
  }

  private class ConfigurableInferenceGateway(
    @Volatile
    var handler: suspend (OpenAiChatRequest, ((InferenceDelta) -> Unit)?) -> OpenAiChatResponse
  ) : InferenceGateway {
    override suspend fun complete(
      request: OpenAiChatRequest,
      onDelta: ((InferenceDelta) -> Unit)?,
    ): OpenAiChatResponse = handler(request, onDelta)
  }

  private class InMemoryRemoteControlGateway(
    private val activeModelProvider: MutableActiveModelProvider,
    private val telemetry: LocalApiTelemetryStore,
    private val portProvider: () -> Int,
  ) : RemoteControlGateway {
    @Volatile var maxTokens: Int = 4096
    @Volatile var temperature: Float = 0.7f
    @Volatile var theme: String = "auto"
    @Volatile var analyticsEnabled: Boolean = false
    @Volatile var hfToken: String? = null
    @Volatile var activeTaskId: String? = "llm_chat"

    private fun configs(): List<RemoteConfigEntry> =
      listOf(
        RemoteConfigEntry(
          key = "max_tokens",
          label = "Max tokens",
          editorType = "NUMBER_SLIDER",
          valueType = "INT",
          value = JsonPrimitive(maxTokens),
          defaultValue = JsonPrimitive(4096),
          min = JsonPrimitive(256),
          max = JsonPrimitive(32768),
          needReinitialization = true,
        ),
        RemoteConfigEntry(
          key = "temperature",
          label = "Temperature",
          editorType = "NUMBER_SLIDER",
          valueType = "FLOAT",
          value = JsonPrimitive(temperature),
          defaultValue = JsonPrimitive(0.7f),
          min = JsonPrimitive(0.0f),
          max = JsonPrimitive(2.0f),
          needReinitialization = false,
        ),
      )

    override suspend fun getStatus(): RemoteStatusResponse =
      RemoteStatusResponse(
        running = true,
        host = "127.0.0.1",
        port = portProvider(),
        baseUrl = "http://127.0.0.1:${portProvider()}/v1",
        remoteControlEnabled = true,
        allowLanRemoteControl = false,
        authRequired = true,
        modelLoaded = activeModelProvider.modelName != null,
        activeModel = activeModelProvider.modelName,
        activeTaskId = activeTaskId,
        loading = false,
      )

    override suspend fun getDiagnostics(): RemoteDiagnosticsResponse {
      val metrics = telemetry.metrics.value
      val budget = telemetry.contextBudget.value
      return RemoteDiagnosticsResponse(
        device =
          RemoteDeviceDiagnostics(
            appMemoryMb = 256,
            availableRamMb = 4096,
            totalRamMb = 8192,
            lowMemory = false,
            batteryTempC = 31.0f,
            thermalStatus = "Normal",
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
      val all = telemetry.logs.value
      val entries = if (tail != null) all.takeLast(tail) else all
      return RemoteLogsResponse(
        entries = entries.map { RemoteLogEntry(it.timestamp, it.message) },
        total = all.size,
      )
    }

    override suspend fun clearLogs(): RemoteLogsClearResponse {
      telemetry.clear()
      return RemoteLogsClearResponse(cleared = true)
    }

    override suspend fun listModels(
      downloadedOnly: Boolean?,
      runtime: String?,
    ): RemoteModelListResponse =
      RemoteModelListResponse(
        activeModel = activeModelProvider.modelName,
        models =
          listOf(
            RemoteModelSummary(
              name = "gemma-4-e2b-it",
              displayName = "Gemma 4 E2B IT",
              runtime = "litert_lm",
              downloaded = true,
              active = activeModelProvider.modelName == "gemma-4-e2b-it",
              imported = false,
              sizeInBytes = 2_100_000_000L,
              supportImage = true,
              supportAudio = false,
              supportThinking = true,
              supportSpeculativeDecoding = true,
              accelerators = listOf("GPU", "CPU"),
              tasks = listOf("llm_chat"),
            )
          ),
      )

    override suspend fun getModel(name: String): RemoteModelDetailResponse =
      RemoteModelDetailResponse(
        name = name,
        displayName = name,
        runtime = "litert_lm",
        downloaded = true,
        downloadStatus = "succeeded",
        active = activeModelProvider.modelName == name,
        imported = false,
        sizeInBytes = 2_100_000_000L,
        supportImage = true,
        supportAudio = false,
        supportThinking = true,
        supportSpeculativeDecoding = true,
        accelerators = listOf("GPU", "CPU"),
        tasks = listOf("llm_chat"),
        configs = configs(),
      )

    override suspend fun getModelConfig(name: String): RemoteModelConfigResponse =
      RemoteModelConfigResponse(
        model = name,
        active = activeModelProvider.modelName == name,
        configs = configs(),
      )

    override suspend fun patchModelConfig(
      name: String,
      request: RemoteConfigPatchRequest,
    ): RemoteConfigPatchResponse {
      request.values["max_tokens"]?.jsonPrimitive?.int?.let { maxTokens = it }
      request.values["temperature"]?.jsonPrimitive?.content?.toFloatOrNull()?.let {
        temperature = it
      }
      val requiresReload = request.values.containsKey("max_tokens")
      return RemoteConfigPatchResponse(
        model = name,
        updatedKeys = request.values.keys.toList(),
        requiresReload = requiresReload,
        reloaded = requiresReload && request.autoReload,
        configs = configs(),
      )
    }

    override suspend fun resetModelConfig(
      name: String,
      autoReload: Boolean,
    ): RemoteConfigResetResponse {
      val needsReload = maxTokens != 4096
      maxTokens = 4096
      temperature = 0.7f
      return RemoteConfigResetResponse(
        model = name,
        requiresReload = needsReload,
        reloaded = needsReload && autoReload,
        configs = configs(),
      )
    }

    override suspend fun loadModel(request: RemoteModelLoadRequest): RemoteModelLoadResponse {
      activeModelProvider.modelName = request.model
      activeTaskId = request.taskId ?: "llm_chat"
      return RemoteModelLoadResponse(
        status = "loaded",
        model = request.model,
        taskId = activeTaskId!!,
      )
    }

    override suspend fun unloadModel(): RemoteModelUnloadResponse {
      val prev = activeModelProvider.modelName
      activeModelProvider.modelName = null
      activeTaskId = null
      return RemoteModelUnloadResponse(status = "unloaded", previousModel = prev)
    }

    override suspend fun reloadModel(): RemoteModelReloadResponse {
      val current =
        activeModelProvider.modelName
          ?: throw RemoteControlException(400, "model_not_loaded", "No model loaded.")
      return RemoteModelReloadResponse(status = "reloaded", model = current, taskId = activeTaskId)
    }

    override suspend fun listTasks(): RemoteTaskListResponse =
      RemoteTaskListResponse(
        tasks = listOf(RemoteTaskSummary(id = "llm_chat", label = "AI Chat", modelCount = 1))
      )

    override suspend fun getTaskSystemPrompt(taskId: String): RemoteSystemPromptResponse =
      RemoteSystemPromptResponse(taskId = taskId)

    override suspend fun setTaskSystemPrompt(
      taskId: String,
      prompt: String,
    ): RemoteSystemPromptResponse =
      RemoteSystemPromptResponse(
        taskId = taskId,
        customSystemPrompt = prompt,
        effectiveSystemPrompt = prompt,
      )

    override suspend fun clearTaskSystemPrompt(taskId: String): RemoteSystemPromptClearResponse =
      RemoteSystemPromptClearResponse(taskId = taskId, cleared = true)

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
      request.theme?.let { theme = it }
      request.analyticsEnabled?.let { analyticsEnabled = it }
      return getSettings()
    }

    override suspend fun getHfTokenStatus(): RemoteHfTokenStatusResponse {
      val raw = hfToken
      return if (raw.isNullOrBlank()) {
        RemoteHfTokenStatusResponse(configured = false, status = "not_stored")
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
      hfToken = token
      return getHfTokenStatus()
    }

    override suspend fun clearHfToken(): RemoteHfTokenStatusResponse {
      hfToken = null
      return getHfTokenStatus()
    }

    override suspend fun getTextInputHistory(): RemoteTextInputHistoryResponse =
      RemoteTextInputHistoryResponse(history = emptyList(), count = 0)

    override suspend fun clearTextInputHistory(): RemoteTextInputHistoryClearResponse =
      RemoteTextInputHistoryClearResponse(cleared = true, count = 0)
  }

  @Before
  fun setUp() {
    port = ServerSocket(0).use { it.localPort }
    telemetry = LocalApiTelemetryStore()
    activeModelProvider = MutableActiveModelProvider("gemma-4-e2b-it")
    inferenceGateway =
      ConfigurableInferenceGateway { req, onDelta ->
        onDelta?.invoke(InferenceDelta(reasoningContent = "pondering..."))
        delay(20)
        onDelta?.invoke(InferenceDelta(content = "Hello "))
        delay(20)
        onDelta?.invoke(InferenceDelta(content = "over TCP!"))
        OpenAiChatResponse(
          id = "chatcmpl-live-1",
          created = 1700000000L,
          model = req.model,
          choices =
            listOf(
              OpenAiChoice(
                message =
                  OpenAiAssistantMessage(
                    content = "Hello over TCP!",
                    reasoningContent = "pondering...",
                  )
              )
            ),
          usage = OpenAiUsage(promptTokens = 8, completionTokens = 12, totalTokens = 20),
        )
      }
    remoteControlGateway = InMemoryRemoteControlGateway(activeModelProvider, telemetry) { port }
    securityConfig = MutableSecurityConfig(enabled = true, allowLan = false, token = bearerToken)
    server =
      LocalApiServer(
        activeModelProvider = activeModelProvider,
        inferenceGateway = inferenceGateway,
        logger = telemetry,
        remoteControlGateway = remoteControlGateway,
        remoteControlSecurity = securityConfig,
      )
    client = HttpClient(CIO) { expectSuccess = false }
    server.start(host = "127.0.0.1", port = port)
    awaitServerReady()
  }

  @After
  fun tearDown() {
    runCatching { client.close() }
    runCatching { server.stop() }
  }

  private fun awaitServerReady() = runBlocking {
    withTimeout(10_000L) {
      var lastError: Throwable? = null
      repeat(50) {
        try {
          val resp = client.get("$baseUrl/health")
          if (resp.status == HttpStatusCode.OK) return@withTimeout
        } catch (t: Throwable) {
          lastError = t
        }
        delay(50)
      }
      throw AssertionError("LocalApiServer failed to become ready on $baseUrl", lastError)
    }
  }

  @Test
  fun liveTcp_healthModelsAndCorsPreflightWorkOverRealLoopbackSocket() = runBlocking {
    withTimeout(15_000L) {
      val healthResp = client.get("$baseUrl/health")
      assertEquals(HttpStatusCode.OK, healthResp.status)
      assertEquals("*", healthResp.headers[HttpHeaders.AccessControlAllowOrigin])
      val health = json.decodeFromString(HealthResponse.serializer(), healthResp.bodyAsText())
      assertEquals("ok", health.status)
      assertTrue(health.modelLoaded)
      assertEquals("gemma-4-e2b-it", health.model)

      val v1ModelsResp = client.get("$baseUrl/v1/models")
      assertEquals(HttpStatusCode.OK, v1ModelsResp.status)
      assertEquals("*", v1ModelsResp.headers[HttpHeaders.AccessControlAllowOrigin])
      val v1Models = json.decodeFromString(OpenAiModelList.serializer(), v1ModelsResp.bodyAsText())
      assertEquals(listOf("gemma-4-e2b-it"), v1Models.data.map { it.id })

      val rootModelsResp = client.get("$baseUrl/models")
      assertEquals(HttpStatusCode.OK, rootModelsResp.status)
      assertEquals("*", rootModelsResp.headers[HttpHeaders.AccessControlAllowOrigin])
      val rootModels =
        json.decodeFromString(OpenAiModelList.serializer(), rootModelsResp.bodyAsText())
      assertEquals(listOf("gemma-4-e2b-it"), rootModels.data.map { it.id })

      val optionsResp = client.options("$baseUrl/v1/chat/completions")
      assertEquals(HttpStatusCode.NoContent, optionsResp.status)
      assertEquals("*", optionsResp.headers[HttpHeaders.AccessControlAllowOrigin])
    }
  }

  @Test
  fun liveTcp_nonStreamingAndChunkedSseStreamingDeliverIncrementalDeltasAndDone() = runBlocking {
    withTimeout(15_000L) {
      // 1. Non-streaming completion over real TCP socket
      val nonStreamResp =
        client.post("$baseUrl/v1/chat/completions") {
          contentType(ContentType.Application.Json)
          setBody(
            """
            {
              "model": "gemma-4-e2b-it",
              "messages": [{"role": "user", "content": "Say hello"}],
              "stream": false,
              "expose_thinking": true
            }
            """.trimIndent()
          )
        }
      assertEquals(HttpStatusCode.OK, nonStreamResp.status)
      val nonStreamBody =
        json.decodeFromString(OpenAiChatResponse.serializer(), nonStreamResp.bodyAsText())
      assertEquals("Hello over TCP!", nonStreamBody.choices.single().message.content)
      assertEquals("pondering...", nonStreamBody.choices.single().message.reasoningContent)

      // 2. Real chunked SSE streaming over TCP socket (read incrementally line-by-line)
      val sseDataPayloads = mutableListOf<String>()
      client
        .preparePost("$baseUrl/v1/chat/completions") {
          contentType(ContentType.Application.Json)
          setBody(
            """
            {
              "model": "gemma-4-e2b-it",
              "messages": [{"role": "user", "content": "Stream hello"}],
              "stream": true,
              "expose_thinking": true
            }
            """.trimIndent()
          )
        }
        .execute { response ->
          assertEquals(HttpStatusCode.OK, response.status)
          assertTrue(response.contentType()?.match(ContentType.Text.EventStream) == true)
          assertEquals("no-cache", response.headers[HttpHeaders.CacheControl])
          val channel = response.bodyAsChannel()
          while (!channel.isClosedForRead) {
            val line = channel.readUTF8Line() ?: break
            if (line.startsWith("data: ")) {
              val payload = line.removePrefix("data: ")
              sseDataPayloads.add(payload)
              if (payload == "[DONE]") break
            }
          }
        }

      assertTrue("Expected SSE chunks plus [DONE]", sseDataPayloads.size >= 4)
      assertEquals("[DONE]", sseDataPayloads.last())
      val chunks =
        sseDataPayloads.dropLast(1).map {
          json.decodeFromString(OpenAiChatChunk.serializer(), it)
        }
      assertEquals("assistant", chunks[0].choices.single().delta.role)
      assertEquals("pondering...", chunks[0].choices.single().delta.reasoningContent)
      assertEquals("Hello ", chunks[1].choices.single().delta.content)
      assertEquals("over TCP!", chunks[2].choices.single().delta.content)
      assertEquals("stop", chunks.last().choices.single().finishReason)
      assertEquals(2, telemetry.metrics.value.totalRequests)
    }
  }

  @Test
  fun liveTcp_preFirstTokenOpenAiRequestExceptionReturnsHttp400JsonEvenWhenStreaming() =
    runBlocking {
      withTimeout(15_000L) {
        inferenceGateway.handler = { _, _ ->
          throw OpenAiRequestException(
            message = "Prompt token estimate (5000) exceeds context limit (4096).",
            code = "context_length_exceeded",
          )
        }

        val response =
          client.post("$baseUrl/v1/chat/completions") {
            contentType(ContentType.Application.Json)
            setBody(
              """
              {
                "model": "gemma-4-e2b-it",
                "messages": [{"role": "user", "content": "Too long"}],
                "stream": true
              }
              """.trimIndent()
            )
          }

        assertEquals(HttpStatusCode.BadRequest, response.status)
        assertTrue(response.contentType()?.match(ContentType.Application.Json) == true)
        val errBody = json.decodeFromString(OpenAiErrorBody.serializer(), response.bodyAsText())
        assertEquals("invalid_request_error", errBody.error.type)
        assertEquals("context_length_exceeded", errBody.error.code)
        assertTrue(errBody.error.message.contains("exceeds context limit"))
      }
    }

  @Test
  fun liveTcp_concurrentHttpRequestsAreSerializedThroughConversationExecutionGate() = runBlocking {
    withTimeout(15_000L) {
      val currentInFlight = AtomicInteger(0)
      val maxInFlight = AtomicInteger(0)
      val completedCount = AtomicInteger(0)

      inferenceGateway.handler = { req, _ ->
        ConversationExecutionGate.withExclusiveConversation {
          val active = currentInFlight.incrementAndGet()
          maxInFlight.accumulateAndGet(active, ::maxOf)
          try {
            delay(80)
            val index = completedCount.incrementAndGet()
            OpenAiChatResponse(
              id = "chatcmpl-serial-$index",
              created = 1700000000L,
              model = req.model,
              choices =
                listOf(
                  OpenAiChoice(
                    message =
                      OpenAiAssistantMessage(
                        content = "reply-${req.messages.last().extractTextContent()}"
                      )
                  )
                ),
              usage = OpenAiUsage(promptTokens = 4, completionTokens = 4, totalTokens = 8),
            )
          } finally {
            currentInFlight.decrementAndGet()
          }
        }
      }

      val responses =
        (1..4)
          .map { idx ->
            async(Dispatchers.IO) {
              val resp =
                client.post("$baseUrl/v1/chat/completions") {
                  contentType(ContentType.Application.Json)
                  setBody(
                    """
                    {
                      "model": "gemma-4-e2b-it",
                      "messages": [{"role": "user", "content": "req-$idx"}],
                      "stream": false
                    }
                    """.trimIndent()
                  )
                }
              idx to resp
            }
          }
          .awaitAll()

      assertEquals(4, responses.size)
      for ((idx, resp) in responses) {
        assertEquals(HttpStatusCode.OK, resp.status)
        val parsed = json.decodeFromString(OpenAiChatResponse.serializer(), resp.bodyAsText())
        assertEquals("reply-req-$idx", parsed.choices.single().message.content)
      }
      assertEquals(
        "ConversationExecutionGate must serialize concurrent HTTP requests",
        1,
        maxInFlight.get(),
      )
      assertEquals(4, completedCount.get())
    }
  }

  @Test
  fun liveTcp_remoteControlEndToEndFlowEnforcesAuthNoCorsAndFullLifecycle() = runBlocking {
    withTimeout(15_000L) {
      // 1. Unauthorized without token
      val unauth = client.get("$baseUrl/api/v1/status")
      assertEquals(HttpStatusCode.Unauthorized, unauth.status)
      assertNull(unauth.headers[HttpHeaders.AccessControlAllowOrigin])

      // 2. OPTIONS preflight forbidden with no wildcard CORS
      val options = client.options("$baseUrl/api/v1/status")
      assertEquals(HttpStatusCode.Forbidden, options.status)
      assertNull(options.headers[HttpHeaders.AccessControlAllowOrigin])

      // 3. Status with Bearer token
      val statusResp =
        client.get("$baseUrl/api/v1/status") {
          header(HttpHeaders.Authorization, "Bearer $bearerToken")
        }
      assertEquals(HttpStatusCode.OK, statusResp.status)
      assertNull(statusResp.headers[HttpHeaders.AccessControlAllowOrigin])
      val status = json.decodeFromString(RemoteStatusResponse.serializer(), statusResp.bodyAsText())
      assertTrue(status.running)
      assertEquals(port, status.port)
      assertEquals("gemma-4-e2b-it", status.activeModel)

      // 4. Models list
      val modelsResp =
        client.get("$baseUrl/api/v1/models") {
          header(HttpHeaders.Authorization, "Bearer $bearerToken")
        }
      assertEquals(HttpStatusCode.OK, modelsResp.status)
      val models =
        json.decodeFromString(RemoteModelListResponse.serializer(), modelsResp.bodyAsText())
      assertEquals(1, models.models.size)

      // 5. Model config GET -> PATCH -> RESET
      val getCfgResp =
        client.get("$baseUrl/api/v1/models/gemma-4-e2b-it/config") {
          header(HttpHeaders.Authorization, "Bearer $bearerToken")
        }
      assertEquals(HttpStatusCode.OK, getCfgResp.status)
      val cfgBefore =
        json.decodeFromString(RemoteModelConfigResponse.serializer(), getCfgResp.bodyAsText())
      assertEquals(4096, cfgBefore.configs.first { it.key == "max_tokens" }.value.jsonPrimitive.int)

      val patchCfgResp =
        client.patch("$baseUrl/api/v1/models/gemma-4-e2b-it/config") {
          header(HttpHeaders.Authorization, "Bearer $bearerToken")
          contentType(ContentType.Application.Json)
          setBody("""{"values":{"max_tokens":8192,"temperature":0.5},"auto_reload":true}""")
        }
      assertEquals(HttpStatusCode.OK, patchCfgResp.status)
      val patched =
        json.decodeFromString(RemoteConfigPatchResponse.serializer(), patchCfgResp.bodyAsText())
      assertTrue(patched.requiresReload)
      assertTrue(patched.reloaded)
      assertEquals(8192, patched.configs.first { it.key == "max_tokens" }.value.jsonPrimitive.int)

      val resetCfgResp =
        client.post("$baseUrl/api/v1/models/gemma-4-e2b-it/config/reset") {
          header(HttpHeaders.Authorization, "Bearer $bearerToken")
          contentType(ContentType.Application.Json)
          setBody("""{"auto_reload":true}""")
        }
      assertEquals(HttpStatusCode.OK, resetCfgResp.status)
      val reset =
        json.decodeFromString(RemoteConfigResetResponse.serializer(), resetCfgResp.bodyAsText())
      assertTrue(reset.reloaded)
      assertEquals(4096, reset.configs.first { it.key == "max_tokens" }.value.jsonPrimitive.int)

      // 6. Unload -> verify /health reflects unloaded -> Load -> verify /health reflects loaded
      val unloadResp =
        client.post("$baseUrl/api/v1/models/unload") {
          header(HttpHeaders.Authorization, "Bearer $bearerToken")
        }
      assertEquals(HttpStatusCode.OK, unloadResp.status)
      val unloaded =
        json.decodeFromString(RemoteModelUnloadResponse.serializer(), unloadResp.bodyAsText())
      assertEquals("gemma-4-e2b-it", unloaded.previousModel)

      val healthUnloaded =
        json.decodeFromString(HealthResponse.serializer(), client.get("$baseUrl/health").bodyAsText())
      assertFalse(healthUnloaded.modelLoaded)
      assertNull(healthUnloaded.model)

      val loadResp =
        client.post("$baseUrl/api/v1/models/load") {
          header(HttpHeaders.Authorization, "Bearer $bearerToken")
          contentType(ContentType.Application.Json)
          setBody("""{"model":"gemma-4-e2b-it","task_id":"llm_chat"}""")
        }
      assertEquals(HttpStatusCode.OK, loadResp.status)
      val loaded =
        json.decodeFromString(RemoteModelLoadResponse.serializer(), loadResp.bodyAsText())
      assertEquals("loaded", loaded.status)
      assertEquals("gemma-4-e2b-it", loaded.model)

      val healthLoaded =
        json.decodeFromString(HealthResponse.serializer(), client.get("$baseUrl/health").bodyAsText())
      assertTrue(healthLoaded.modelLoaded)
      assertEquals("gemma-4-e2b-it", healthLoaded.model)

      // 7. Logs read & clear (and verify Bearer token was never logged)
      val logsResp =
        client.get("$baseUrl/api/v1/logs?tail=10") {
          header(HttpHeaders.Authorization, "Bearer $bearerToken")
        }
      assertEquals(HttpStatusCode.OK, logsResp.status)
      val logsText = logsResp.bodyAsText()
      assertFalse("Audit logs must never leak Bearer token", logsText.contains(bearerToken))
      val logs = json.decodeFromString(RemoteLogsResponse.serializer(), logsText)
      assertTrue(logs.entries.isNotEmpty())

      val clearLogsResp =
        client.delete("$baseUrl/api/v1/logs") {
          header(HttpHeaders.Authorization, "Bearer $bearerToken")
        }
      assertEquals(HttpStatusCode.OK, clearLogsResp.status)

      // 8. Settings GET & PATCH
      val patchSettingsResp =
        client.patch("$baseUrl/api/v1/settings") {
          header(HttpHeaders.Authorization, "Bearer $bearerToken")
          contentType(ContentType.Application.Json)
          setBody("""{"theme":"dark","analytics_enabled":true}""")
        }
      assertEquals(HttpStatusCode.OK, patchSettingsResp.status)
      val settings =
        json.decodeFromString(RemoteSettingsResponse.serializer(), patchSettingsResp.bodyAsText())
      assertEquals("dark", settings.theme)
      assertTrue(settings.analyticsEnabled)

      // 9. HF token PUT -> GET (masked only!) -> DELETE
      val rawHf = "hf_LiveSocketSecretToken12345678"
      val putHfResp =
        client.put("$baseUrl/api/v1/settings/hf-token") {
          header(HttpHeaders.Authorization, "Bearer $bearerToken")
          contentType(ContentType.Application.Json)
          setBody("""{"token":"$rawHf"}""")
        }
      assertEquals(HttpStatusCode.OK, putHfResp.status)
      assertFalse(putHfResp.bodyAsText().contains(rawHf))

      val getHfResp =
        client.get("$baseUrl/api/v1/settings/hf-token") {
          header(HttpHeaders.Authorization, "Bearer $bearerToken")
        }
      assertEquals(HttpStatusCode.OK, getHfResp.status)
      val getHfText = getHfResp.bodyAsText()
      assertFalse(getHfText.contains(rawHf))
      val hfStatus = json.decodeFromString(RemoteHfTokenStatusResponse.serializer(), getHfText)
      assertTrue(hfStatus.configured)
      assertNotNull(hfStatus.masked)
      assertTrue(hfStatus.masked!!.contains("****"))

      val delHfResp =
        client.delete("$baseUrl/api/v1/settings/hf-token") {
          header(HttpHeaders.Authorization, "Bearer $bearerToken")
        }
      assertEquals(HttpStatusCode.OK, delHfResp.status)
      val hfCleared =
        json.decodeFromString(RemoteHfTokenStatusResponse.serializer(), delHfResp.bodyAsText())
      assertFalse(hfCleared.configured)
    }
  }
}
