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

package com.google.ai.edge.gallery.e2e

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.BatteryManager
import android.os.PowerManager
import androidx.test.core.app.ApplicationProvider
import com.google.ai.edge.gallery.data.Model
import com.google.ai.edge.gallery.server.ActiveModelRegistry
import com.google.ai.edge.gallery.server.DeviceDiagnostics
import com.google.ai.edge.gallery.server.HealthResponse
import com.google.ai.edge.gallery.server.InferenceDelta
import com.google.ai.edge.gallery.server.InferenceGateway
import com.google.ai.edge.gallery.server.LocalApiController
import com.google.ai.edge.gallery.server.LocalApiForegroundService
import com.google.ai.edge.gallery.server.LocalApiServer
import com.google.ai.edge.gallery.server.LocalApiTelemetryStore
import com.google.ai.edge.gallery.server.OpenAiAssistantMessage
import com.google.ai.edge.gallery.server.OpenAiChatRequest
import com.google.ai.edge.gallery.server.OpenAiChatResponse
import com.google.ai.edge.gallery.server.OpenAiChoice
import com.google.ai.edge.gallery.server.OpenAiModelList
import com.google.ai.edge.gallery.server.OpenAiUsage
import com.google.ai.edge.gallery.server.RemoteConfigPatchRequest
import com.google.ai.edge.gallery.server.RemoteConfigPatchResponse
import com.google.ai.edge.gallery.server.RemoteConfigResetResponse
import com.google.ai.edge.gallery.server.RemoteContextBudgetDiagnostics
import com.google.ai.edge.gallery.server.RemoteControlGateway
import com.google.ai.edge.gallery.server.RemoteControlSecurityConfig
import com.google.ai.edge.gallery.server.RemoteDeviceDiagnostics
import com.google.ai.edge.gallery.server.RemoteDiagnosticsResponse
import com.google.ai.edge.gallery.server.RemoteHfTokenStatusResponse
import com.google.ai.edge.gallery.server.RemoteInferenceDiagnostics
import com.google.ai.edge.gallery.server.RemoteLogEntry
import com.google.ai.edge.gallery.server.RemoteLogsClearResponse
import com.google.ai.edge.gallery.server.RemoteLogsResponse
import com.google.ai.edge.gallery.server.RemoteModelConfigResponse
import com.google.ai.edge.gallery.server.RemoteModelDetailResponse
import com.google.ai.edge.gallery.server.RemoteModelListResponse
import com.google.ai.edge.gallery.server.RemoteModelLoadRequest
import com.google.ai.edge.gallery.server.RemoteModelLoadResponse
import com.google.ai.edge.gallery.server.RemoteModelReloadResponse
import com.google.ai.edge.gallery.server.RemoteModelUnloadResponse
import com.google.ai.edge.gallery.server.RemoteSettingsPatchRequest
import com.google.ai.edge.gallery.server.RemoteSettingsResponse
import com.google.ai.edge.gallery.server.RemoteStatusResponse
import com.google.ai.edge.gallery.server.RemoteSystemPromptClearResponse
import com.google.ai.edge.gallery.server.RemoteSystemPromptResponse
import com.google.ai.edge.gallery.server.RemoteTaskListResponse
import com.google.ai.edge.gallery.server.RemoteTextInputHistoryClearResponse
import com.google.ai.edge.gallery.server.RemoteTextInputHistoryResponse
import com.google.ai.edge.gallery.ui.llmchat.LlmModelInstance
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import java.net.ServerSocket
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/**
 * Tier 1B Robolectric integration E2E tests exercising real Android [Application] context,
 * [DeviceDiagnostics.collect], [LocalApiTelemetryStore], [ActiveModelRegistry],
 * [LocalApiController], foreground service intent handoff to [LocalApiForegroundService], and a
 * real Ktor CIO [LocalApiServer] over loopback TCP sockets.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@OptIn(ExperimentalSerializationApi::class)
class LocalApiServiceRobolectricE2eTest {

  private val json = Json {
    encodeDefaults = true
    ignoreUnknownKeys = true
    explicitNulls = false
  }

  private val bearerToken = "robolectric_e2e_token_99"

  private lateinit var application: Application
  private lateinit var telemetry: LocalApiTelemetryStore
  private lateinit var activeModelRegistry: ActiveModelRegistry
  private lateinit var controller: LocalApiController
  private lateinit var server: LocalApiServer
  private lateinit var client: HttpClient
  private var port: Int = 0

  private val baseUrl: String
    get() = "http://127.0.0.1:$port"

  /**
   * Minimal [RemoteControlGateway] wiring live [LocalApiController], [ActiveModelRegistry],
   * [LocalApiTelemetryStore], and real Android [DeviceDiagnostics.collect].
   */
  private class LiveDiagnosticsRemoteGateway(
    private val context: Context,
    private val controller: LocalApiController,
    private val registry: ActiveModelRegistry,
    private val telemetry: LocalApiTelemetryStore,
  ) : RemoteControlGateway {
    override suspend fun getStatus(): RemoteStatusResponse {
      val state = controller.state.value
      val activeName = registry.activeModelName()
      return RemoteStatusResponse(
        running = state.running,
        host = state.host,
        port = state.port,
        baseUrl = state.baseUrl,
        remoteControlEnabled = true,
        allowLanRemoteControl = false,
        authRequired = true,
        modelLoaded = activeName != null,
        activeModel = activeName,
        activeTaskId = if (activeName != null) "llm_chat" else null,
        loading = false,
      )
    }

    override suspend fun getDiagnostics(): RemoteDiagnosticsResponse {
      val snapshot = DeviceDiagnostics.collect(context)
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
      val all = telemetry.logs.value
      val sliced = if (tail != null) all.takeLast(tail) else all
      return RemoteLogsResponse(
        entries = sliced.map { RemoteLogEntry(it.timestamp, it.message) },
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
    ): RemoteModelListResponse = RemoteModelListResponse(activeModel = registry.activeModelName(), models = emptyList())

    override suspend fun getModel(name: String): RemoteModelDetailResponse = error("unused")

    override suspend fun getModelConfig(name: String): RemoteModelConfigResponse = error("unused")

    override suspend fun patchModelConfig(
      name: String,
      request: RemoteConfigPatchRequest,
    ): RemoteConfigPatchResponse = error("unused")

    override suspend fun resetModelConfig(
      name: String,
      autoReload: Boolean,
    ): RemoteConfigResetResponse = error("unused")

    override suspend fun loadModel(request: RemoteModelLoadRequest): RemoteModelLoadResponse =
      error("unused")

    override suspend fun unloadModel(): RemoteModelUnloadResponse = error("unused")

    override suspend fun reloadModel(): RemoteModelReloadResponse = error("unused")

    override suspend fun listTasks(): RemoteTaskListResponse = RemoteTaskListResponse(emptyList())

    override suspend fun getTaskSystemPrompt(taskId: String): RemoteSystemPromptResponse =
      error("unused")

    override suspend fun setTaskSystemPrompt(
      taskId: String,
      prompt: String,
    ): RemoteSystemPromptResponse = error("unused")

    override suspend fun clearTaskSystemPrompt(taskId: String): RemoteSystemPromptClearResponse =
      error("unused")

    override suspend fun getSettings(): RemoteSettingsResponse = error("unused")

    override suspend fun patchSettings(
      request: RemoteSettingsPatchRequest
    ): RemoteSettingsResponse = error("unused")

    override suspend fun getHfTokenStatus(): RemoteHfTokenStatusResponse = error("unused")

    override suspend fun setHfToken(token: String): RemoteHfTokenStatusResponse = error("unused")

    override suspend fun clearHfToken(): RemoteHfTokenStatusResponse = error("unused")

    override suspend fun getTextInputHistory(): RemoteTextInputHistoryResponse = error("unused")

    override suspend fun clearTextInputHistory(): RemoteTextInputHistoryClearResponse =
      error("unused")
  }

  @Before
  fun setUp() {
    application = ApplicationProvider.getApplicationContext()
    port = ServerSocket(0).use { it.localPort }
    telemetry = LocalApiTelemetryStore()
    activeModelRegistry = ActiveModelRegistry()
    controller = LocalApiController(application, telemetry, activeModelRegistry)

    // Seed Robolectric Android system services so DeviceDiagnostics.collect(application) reads
    // realistic device memory, battery, and thermal telemetry.
    val activityManager = application.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
    val memInfo =
      ActivityManager.MemoryInfo().apply {
        availMem = 4096L * 1024L * 1024L
        totalMem = 8192L * 1024L * 1024L
        lowMemory = false
      }
    Shadows.shadowOf(activityManager).setMemoryInfo(memInfo)

    val powerManager = application.getSystemService(Context.POWER_SERVICE) as PowerManager
    Shadows.shadowOf(powerManager).setCurrentThermalStatus(PowerManager.THERMAL_STATUS_LIGHT)
    Shadows.shadowOf(powerManager).setIgnoringBatteryOptimizations(application.packageName, true)

    @Suppress("DEPRECATION")
    application.sendStickyBroadcast(
      Intent(Intent.ACTION_BATTERY_CHANGED).apply {
        putExtra(BatteryManager.EXTRA_TEMPERATURE, 345) // 34.5 C
        putExtra(BatteryManager.EXTRA_LEVEL, 82)
        putExtra(BatteryManager.EXTRA_SCALE, 100)
        putExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_CHARGING)
      }
    )

    val inferenceGateway =
      object : InferenceGateway {
        override suspend fun complete(
          request: OpenAiChatRequest,
          onDelta: ((InferenceDelta) -> Unit)?,
        ): OpenAiChatResponse {
          telemetry.recordContextUsage(
            promptTokens = 64,
            reservedOutputTokens = 512,
            contextLimitTokens = 4096,
          )
          delay(25)
          onDelta?.invoke(InferenceDelta(content = "Robolectric "))
          delay(25)
          onDelta?.invoke(InferenceDelta(content = "E2E OK"))
          return OpenAiChatResponse(
            id = "chatcmpl-robo-1",
            created = 1700000000L,
            model = request.model,
            choices =
              listOf(
                OpenAiChoice(
                  message = OpenAiAssistantMessage(content = "Robolectric E2E OK")
                )
              ),
            usage = OpenAiUsage(promptTokens = 64, completionTokens = 16, totalTokens = 80),
          )
        }
      }

    val securityConfig =
      object : RemoteControlSecurityConfig {
        override fun isRemoteControlEnabled(): Boolean = true

        override fun isLanRemoteControlAllowed(): Boolean = false

        override fun expectedBearerToken(): String = bearerToken
      }

    val remoteGateway =
      LiveDiagnosticsRemoteGateway(application, controller, activeModelRegistry, telemetry)

    server =
      LocalApiServer(
        activeModelProvider = activeModelRegistry,
        inferenceGateway = inferenceGateway,
        logger = telemetry,
        remoteControlGateway = remoteGateway,
        remoteControlSecurity = securityConfig,
      )
    client = HttpClient(CIO) { expectSuccess = false }
  }

  @After
  fun tearDown() {
    runCatching { client.close() }
    runCatching { server.stop() }
  }

  private fun createFakeInitializedModel(name: String): Model {
    // Allocate a shell LlmModelInstance without loading litertlm's classfile-v69 Engine class
    // (litertlm-android 0.21.0 targets JVM 25 for D8/ART dexing, which exceeds JDK 21 / ASM).
    val unsafeClass = Class.forName("sun.misc.Unsafe")
    val theUnsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
    val allocateInstance = unsafeClass.getMethod("allocateInstance", Class::class.java)
    val fakeInstance = allocateInstance.invoke(theUnsafe, LlmModelInstance::class.java)
    return Model(name = name, displayName = name).apply {
      instance = fakeInstance
    }
  }

  private suspend fun awaitServerReady() {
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
      throw AssertionError("LocalApiServer failed to start on $baseUrl", lastError)
    }
  }

  @Test
  fun deviceDiagnostics_collectReadsRealRobolectricAndroidServices() {
    val snapshot = DeviceDiagnostics.collect(application)

    assertEquals(4096L, snapshot.availableRamMb)
    assertEquals(8192L, snapshot.totalRamMb)
    assertFalse(snapshot.lowMemory)
    assertEquals(34.5f, snapshot.batteryTempC!!, 0.01f)
    assertEquals(82, snapshot.batteryLevelPercent)
    assertEquals(true, snapshot.isCharging)
    assertEquals("Light", snapshot.thermalStatusLabel)
    assertTrue(snapshot.isIgnoringBatteryOptimizations)
    assertTrue(snapshot.appMemoryMb >= 0)
  }

  @Test
  fun fullLifecycle_controllerServiceIntentsLiveCioSocketAndTelemetryDiagnosticsReadback() =
    runBlocking {
      withTimeout(20_000L) {
        // Initial Stopped state
        assertFalse(controller.state.value.running)
        assertNull(activeModelRegistry.activeModelName())

        // Register an active LiteRT-LM model and a deferred cleanup listener
        val activeModel = createFakeInitializedModel("gemma-4-e2b-it")
        activeModelRegistry.setActiveModel(activeModel)
        assertEquals("gemma-4-e2b-it", activeModelRegistry.activeModelName())
        assertEquals("gemma-4-e2b-it", activeModelRegistry.activeModelNameFlow.value)

        val primaryStoppedModels = mutableListOf<Model?>()
        val deferredCleanupModels = mutableListOf<Model?>()
        controller.setOnServerStoppedListener { prev -> primaryStoppedModels.add(prev) }
        controller.addOnServerStoppedListener { prev -> deferredCleanupModels.add(prev) }

        // 1. Trigger controller.start() and verify real foreground service start intent
        controller.start(port = port, allowLan = false)
        val startIntent = Shadows.shadowOf(application).nextStartedService
        assertNotNull("Expected foreground service start Intent", startIntent)
        assertEquals(LocalApiForegroundService::class.java.name, startIntent.component?.className)
        assertEquals(LocalApiForegroundService.ACTION_START, startIntent.action)
        assertEquals("127.0.0.1", startIntent.getStringExtra(LocalApiForegroundService.EXTRA_HOST))
        assertEquals(port, startIntent.getIntExtra(LocalApiForegroundService.EXTRA_PORT, -1))

        // 2. Start real Ktor CIO LocalApiServer and transition controller Stopped -> Running
        server.start(host = "127.0.0.1", port = port)
        awaitServerReady()
        controller.onStarted(host = "127.0.0.1", port = port, locksHeld = true)

        assertTrue(controller.state.value.running)
        assertTrue(controller.state.value.locksHeld)
        assertEquals("http://127.0.0.1:$port/v1", controller.state.value.baseUrl)
        assertTrue(controller.isServingModel(activeModel))

        // 3. Execute real HTTP OpenAI requests over loopback TCP
        val healthResp = client.get("$baseUrl/health")
        assertEquals(HttpStatusCode.OK, healthResp.status)
        val health = json.decodeFromString(HealthResponse.serializer(), healthResp.bodyAsText())
        assertTrue(health.modelLoaded)
        assertEquals("gemma-4-e2b-it", health.model)

        val modelsResp = client.get("$baseUrl/v1/models")
        assertEquals(HttpStatusCode.OK, modelsResp.status)
        val models = json.decodeFromString(OpenAiModelList.serializer(), modelsResp.bodyAsText())
        assertEquals(listOf("gemma-4-e2b-it"), models.data.map { it.id })

        val chatResp =
          client.post("$baseUrl/v1/chat/completions") {
            contentType(ContentType.Application.Json)
            setBody(
              """
              {
                "model": "gemma-4-e2b-it",
                "messages": [{"role": "user", "content": "Run diagnostics check"}],
                "stream": false
              }
              """.trimIndent()
            )
          }
        assertEquals(HttpStatusCode.OK, chatResp.status)
        val chatBody =
          json.decodeFromString(OpenAiChatResponse.serializer(), chatResp.bodyAsText())
        assertEquals("Robolectric E2E OK", chatBody.choices.single().message.content)

        // 4. Read back live status, Android device diagnostics, inference metrics, and logs via /api/v1/*
        val statusResp =
          client.get("$baseUrl/api/v1/status") {
            header(HttpHeaders.Authorization, "Bearer $bearerToken")
          }
        assertEquals(HttpStatusCode.OK, statusResp.status)
        val status =
          json.decodeFromString(RemoteStatusResponse.serializer(), statusResp.bodyAsText())
        assertTrue(status.running)
        assertEquals(port, status.port)
        assertEquals("http://127.0.0.1:$port/v1", status.baseUrl)
        assertTrue(status.modelLoaded)
        assertEquals("gemma-4-e2b-it", status.activeModel)

        val diagResp =
          client.get("$baseUrl/api/v1/diagnostics") {
            header(HttpHeaders.Authorization, "Bearer $bearerToken")
          }
        assertEquals(HttpStatusCode.OK, diagResp.status)
        val diag =
          json.decodeFromString(RemoteDiagnosticsResponse.serializer(), diagResp.bodyAsText())
        assertEquals(4096L, diag.device.availableRamMb)
        assertEquals(8192L, diag.device.totalRamMb)
        assertEquals("Light", diag.device.thermalStatus)
        assertEquals(34.5f, diag.device.batteryTempC!!, 0.01f)
        assertEquals(82, diag.device.batteryLevelPercent)
        assertEquals(true, diag.device.isCharging)
        assertTrue(diag.device.isIgnoringBatteryOptimizations)
        assertEquals(1, diag.inference.totalRequests)
        assertEquals(16, diag.inference.lastGeneratedTokens)
        assertNotNull(diag.inference.lastTtftMs)
        assertNotNull(diag.inference.lastTokensPerSecond)
        assertTrue(diag.inference.lastTokensPerSecond!! > 0.0)
        assertEquals(64, diag.contextBudget.promptTokens)
        assertEquals(512, diag.contextBudget.reservedOutputTokens)
        assertEquals(4096, diag.contextBudget.contextLimitTokens)
        assertEquals(3520, diag.contextBudget.remainingTokens)

        val logsResp =
          client.get("$baseUrl/api/v1/logs") {
            header(HttpHeaders.Authorization, "Bearer $bearerToken")
          }
        assertEquals(HttpStatusCode.OK, logsResp.status)
        val logsText = logsResp.bodyAsText()
        assertFalse("Logs must never leak Bearer token", logsText.contains(bearerToken))
        val logs = json.decodeFromString(RemoteLogsResponse.serializer(), logsText)
        assertTrue(logs.entries.any { it.message.contains("Local API server ready") })
        assertTrue(logs.entries.any { it.message.contains("POST chat/completions") })
        assertTrue(logs.entries.any { it.message.contains("API GET /api/v1/diagnostics") })

        // 5. Trigger controller.stop(), verify ACTION_STOP intent, stop server, and verify Running -> Stopped
        controller.stop()
        val stopIntent = Shadows.shadowOf(application).nextStartedService
        assertNotNull("Expected service stop Intent", stopIntent)
        assertEquals(LocalApiForegroundService::class.java.name, stopIntent.component?.className)
        assertEquals(LocalApiForegroundService.ACTION_STOP, stopIntent.action)

        server.stop()
        controller.onStopped(error = null)

        assertFalse(controller.state.value.running)
        assertFalse(controller.state.value.locksHeld)
        assertNull(controller.state.value.error)
        assertFalse(controller.isServingModel(activeModel))

        // onStopped() must clear ActiveModelRegistry and invoke both stop/deferred-cleanup listeners once
        assertNull(activeModelRegistry.activeLiteRtModel())
        assertNull(activeModelRegistry.activeModelName())
        assertNull(activeModelRegistry.activeModelNameFlow.value)
        assertEquals(1, primaryStoppedModels.size)
        assertSame(activeModel, primaryStoppedModels.single())
        assertEquals(1, deferredCleanupModels.size)
        assertSame(activeModel, deferredCleanupModels.single())

        // Redundant onStopped() call after clean stop must not re-fire listeners
        controller.onStopped(error = null)
        assertEquals(1, primaryStoppedModels.size)
        assertEquals(1, deferredCleanupModels.size)
      }
    }
}
