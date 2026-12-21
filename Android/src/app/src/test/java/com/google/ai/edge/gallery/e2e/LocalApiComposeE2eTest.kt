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

import android.app.Application
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.core.app.ApplicationProvider
import com.google.ai.edge.gallery.data.ConfigKeys
import com.google.ai.edge.gallery.data.DataStoreRepository
import com.google.ai.edge.gallery.data.NumberSliderConfig
import com.google.ai.edge.gallery.data.ValueType
import com.google.ai.edge.gallery.proto.AccessTokenData
import com.google.ai.edge.gallery.proto.BenchmarkResult
import com.google.ai.edge.gallery.proto.Cutout
import com.google.ai.edge.gallery.proto.ImportedModel
import com.google.ai.edge.gallery.proto.Skill
import com.google.ai.edge.gallery.proto.Theme
import com.google.ai.edge.gallery.server.ActiveModelProvider
import com.google.ai.edge.gallery.server.HealthResponse
import com.google.ai.edge.gallery.server.InferenceDelta
import com.google.ai.edge.gallery.server.InferenceGateway
import com.google.ai.edge.gallery.server.LocalApiConnectionControls
import com.google.ai.edge.gallery.server.LocalApiServer
import com.google.ai.edge.gallery.server.LocalApiState
import com.google.ai.edge.gallery.server.LocalApiTelemetryStore
import com.google.ai.edge.gallery.server.LocalApiTestTags
import com.google.ai.edge.gallery.server.OpenAiAssistantMessage
import com.google.ai.edge.gallery.server.OpenAiChatRequest
import com.google.ai.edge.gallery.server.OpenAiChatResponse
import com.google.ai.edge.gallery.server.OpenAiChoice
import com.google.ai.edge.gallery.server.OpenAiUsage
import com.google.ai.edge.gallery.server.RemoteControlControls
import com.google.ai.edge.gallery.server.RemoteControlGateway
import com.google.ai.edge.gallery.server.RemoteControlSecurityConfig
import com.google.ai.edge.gallery.server.maskSecretToken
import com.google.ai.edge.gallery.ui.common.ConfigDialog
import com.google.ai.edge.gallery.ui.common.ConfigTab
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import java.net.ServerSocket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Tier 1B Robolectric + Jetpack Compose UI end-to-end tests covering [ConfigDialog]'s
 * [ConfigTab.LOCAL_API] tab, model-config locking, live Ktor CIO socket control from
 * [LocalApiConnectionControls], and [RemoteControlControls] token masking, clipboard copy,
 * rotation, and LAN warning flows without requiring an Android emulator or KVM.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h891dp")
@OptIn(ExperimentalSerializationApi::class)
class LocalApiComposeE2eTest {

  @get:Rule val composeRule = createComposeRule()

  private val json = Json {
    encodeDefaults = true
    ignoreUnknownKeys = true
    explicitNulls = false
  }

  private var activeServer: LocalApiServer? = null
  private var activeClient: HttpClient? = null

  @After
  fun tearDown() {
    runCatching { activeClient?.close() }
    activeClient = null
    runCatching { activeServer?.stop() }
    activeServer = null
  }

  private fun sampleModelConfigs() =
    listOf(
      NumberSliderConfig(
        key = ConfigKeys.TEMPERATURE,
        sliderMin = 0.0f,
        sliderMax = 2.0f,
        defaultValue = 1.0f,
        valueType = ValueType.FLOAT,
        needReinitialization = false,
      )
    )

  private fun sampleInitialValues(): Map<String, Any> =
    mapOf(ConfigKeys.TEMPERATURE.label to 1.0f)

  /** Thread-safe in-memory [DataStoreRepository] for Compose UI tests. */
  private class InMemoryDataStoreRepository : DataStoreRepository {
    private val tokenCounter = AtomicInteger(0)
    private val secrets = ConcurrentHashMap<String, String>()
    private val viewedPromos = ConcurrentHashMap.newKeySet<String>()
    private val autoCompactByTask = ConcurrentHashMap<String, Boolean>()
    private val showLiveMetricsByTask = ConcurrentHashMap<String, Boolean>()
    private val lastMainModels = ConcurrentHashMap<String, String>()

    @Volatile private var history: List<String> = emptyList()
    @Volatile private var theme: Theme = Theme.THEME_AUTO
    @Volatile private var analyticsEnabled: Boolean = true
    @Volatile private var accessTokenData: AccessTokenData? = null
    @Volatile private var importedModels: List<ImportedModel> = emptyList()
    @Volatile private var tosAccepted: Boolean = true
    @Volatile private var gemmaTermsAccepted: Boolean = true
    @Volatile private var hasRunTinyGarden: Boolean = false
    @Volatile private var cutouts: List<Cutout> = emptyList()
    @Volatile private var hasSeenBenchmarkHelp: Boolean = false
    @Volatile private var benchmarkResults: List<BenchmarkResult> = emptyList()
    @Volatile private var skills: List<Skill> = emptyList()
    @Volatile private var enableRemoteControl: Boolean = false
    @Volatile private var allowLanRemoteControl: Boolean = false

    override fun saveTextInputHistory(history: List<String>) {
      this.history = history.toList()
    }

    override fun readTextInputHistory(): List<String> = history

    override fun saveTheme(theme: Theme) {
      this.theme = theme
    }

    override fun readTheme(): Theme = theme

    override fun saveFirebaseAnalytics(enabled: Boolean) {
      analyticsEnabled = enabled
    }

    override fun readFirebaseAnalytics(): Boolean = analyticsEnabled

    override fun saveSecret(key: String, value: String) {
      secrets[key] = value
    }

    override fun readSecret(key: String): String? = secrets[key]

    override fun deleteSecret(key: String) {
      secrets.remove(key)
    }

    override fun saveAccessTokenData(accessToken: String, refreshToken: String, expiresAt: Long) {
      accessTokenData =
        AccessTokenData.newBuilder()
          .setAccessToken(accessToken)
          .setRefreshToken(refreshToken)
          .setExpiresAtMs(expiresAt)
          .build()
    }

    override fun clearAccessTokenData() {
      accessTokenData = null
    }

    override fun readAccessTokenData(): AccessTokenData? = accessTokenData

    override fun saveImportedModels(importedModels: List<ImportedModel>) {
      this.importedModels = importedModels.toList()
    }

    override fun readImportedModels(): List<ImportedModel> = importedModels

    override fun isTosAccepted(): Boolean = tosAccepted

    override fun acceptTos() {
      tosAccepted = true
    }

    override fun isGemmaTermsOfUseAccepted(): Boolean = gemmaTermsAccepted

    override fun acceptGemmaTermsOfUse() {
      gemmaTermsAccepted = true
    }

    override fun getHasRunTinyGarden(): Boolean = hasRunTinyGarden

    override fun setHasRunTinyGarden(hasRun: Boolean) {
      hasRunTinyGarden = hasRun
    }

    override fun addCutout(cutout: Cutout) {
      cutouts = cutouts + cutout
    }

    override fun getAllCutouts(): List<Cutout> = cutouts

    override fun setCutout(newCutout: Cutout) {
      cutouts = cutouts.map { if (it.id == newCutout.id) newCutout else it }
    }

    override fun setCutouts(cutouts: List<Cutout>) {
      this.cutouts = cutouts.toList()
    }

    override fun setHasSeenBenchmarkComparisonHelp(seen: Boolean) {
      hasSeenBenchmarkHelp = seen
    }

    override fun getHasSeenBenchmarkComparisonHelp(): Boolean = hasSeenBenchmarkHelp

    override fun addBenchmarkResult(result: BenchmarkResult) {
      benchmarkResults = listOf(result) + benchmarkResults
    }

    override fun getAllBenchmarkResults(): List<BenchmarkResult> = benchmarkResults

    override fun deleteBenchmarkResult(index: Int) {
      benchmarkResults = benchmarkResults.filterIndexed { i, _ -> i != index }
    }

    override fun addSkill(skill: Skill) {
      skills = listOf(skill) + skills
    }

    override fun setSkills(skills: List<Skill>) {
      this.skills = skills.toList()
    }

    override fun setSkillSelected(skill: Skill, selected: Boolean) {
      skills =
        skills.map {
          if (it.name == skill.name) it.toBuilder().setSelected(selected).build() else it
        }
    }

    override fun setAllSkillsSelected(selected: Boolean) {
      skills = skills.map { it.toBuilder().setSelected(selected).build() }
    }

    override fun getAllSkills(): List<Skill> = skills

    override fun deleteSkill(name: String) {
      skills = skills.filterNot { it.name == name }
    }

    override suspend fun deleteSkills(names: Set<String>) {
      skills = skills.filterNot { it.name in names }
    }

    override fun addViewedPromoId(promoId: String) {
      viewedPromos.add(promoId)
    }

    override fun removeViewedPromoId(promoId: String) {
      viewedPromos.remove(promoId)
    }

    override fun hasViewedPromo(promoId: String): Boolean = promoId in viewedPromos

    override fun saveAutoContextCompact(taskId: String, enabled: Boolean) {
      autoCompactByTask[taskId] = enabled
    }

    override fun readAutoContextCompact(taskId: String): Boolean =
      autoCompactByTask[taskId] ?: false

    override fun saveShowLiveMetrics(taskId: String, visible: Boolean) {
      showLiveMetricsByTask[taskId] = visible
    }

    override fun readShowLiveMetrics(taskId: String): Boolean =
      showLiveMetricsByTask[taskId] ?: false

    override suspend fun saveLastMainModel(taskId: String, modelName: String) {
      lastMainModels[taskId] = modelName
    }

    override suspend fun readLastMainModels(): Map<String, String> = lastMainModels.toMap()

    override fun saveEnableRemoteControl(enabled: Boolean) {
      enableRemoteControl = enabled
    }

    override fun readEnableRemoteControl(): Boolean = enableRemoteControl

    override fun saveAllowLanRemoteControl(allowed: Boolean) {
      allowLanRemoteControl = allowed
    }

    override fun readAllowLanRemoteControl(): Boolean = allowLanRemoteControl

    override fun readRemoteControlToken(): String? =
      secrets[DataStoreRepository.REMOTE_CONTROL_TOKEN_SECRET_KEY]?.takeIf { it.isNotBlank() }

    override fun getOrCreateRemoteControlToken(): String =
      secrets.computeIfAbsent(DataStoreRepository.REMOTE_CONTROL_TOKEN_SECRET_KEY) {
        nextSecretToken()
      }

    override fun regenerateRemoteControlToken(): String {
      val fresh = nextSecretToken()
      secrets[DataStoreRepository.REMOTE_CONTROL_TOKEN_SECRET_KEY] = fresh
      return fresh
    }

    private fun nextSecretToken(): String {
      val seq = tokenCounter.incrementAndGet().toString().padStart(4, '0')
      return "aeg_compose_e2e_secret_token_$seq"
    }
  }

  @Test
  fun configDialog_localApiTabControlsFooterAndStartStopTransitions() {
    var serverState by
      mutableStateOf(
        LocalApiState(
          running = false,
          host = "127.0.0.1",
          port = 8080,
          allowLan = false,
          configuredPort = 8080,
          configuredAllowLan = false,
        )
      )
    var portInput by mutableStateOf("8080")
    var allowLan by mutableStateOf(false)
    var startCallbackCount = 0
    var stopCallbackCount = 0

    composeRule.setContent {
      MaterialTheme {
        ConfigDialog(
          configs = sampleModelConfigs(),
          initialValues = sampleInitialValues(),
          onDismissed = {},
          onOk = { _, _, _ -> },
          showLocalApiTab = true,
          lockModelConfigs = false,
          localApiContent = {
            LocalApiConnectionControls(
              serverState = serverState,
              activeModelName = "gemma-4-e2b-it",
              portInput = portInput,
              onPortInputChange = { portInput = it },
              portError = false,
              allowLan = allowLan,
              onAllowLanChange = { allowLan = it },
              controlsEnabled = !serverState.running,
              canStart = true,
              isStarting = false,
              errorMessage = null,
              onStartConfirmed = {
                startCallbackCount++
                serverState =
                  serverState.copy(
                    running = true,
                    host = if (allowLan) "0.0.0.0" else "127.0.0.1",
                    allowLan = allowLan,
                  )
              },
              onStopClick = {
                stopCallbackCount++
                serverState = serverState.copy(running = false)
              },
            )
          },
        )
      }
    }

    composeRule.waitForIdle()

    // Starts on Model configs tab with Restore default enabled and no locked banner.
    composeRule.onNodeWithText("Restore default").assertIsDisplayed().assertIsEnabled()
    composeRule
      .onNodeWithTag(LocalApiTestTags.CONFIG_DIALOG_MODEL_CONFIGS_LOCKED_BANNER)
      .assertDoesNotExist()

    // Switch to the Local API tab.
    // Robolectric does not route synthetic MotionEvents to secondary Compose Dialog windows, so
    // dialog interactions invoke Compose's SemanticsActions.OnClick directly.
    composeRule
      .onNodeWithText("Local\nAPI")
      .assertIsDisplayed()
      .performSemanticsAction(SemanticsActions.OnClick)
    composeRule.waitForIdle()

    composeRule.onNodeWithTag(LocalApiTestTags.CONFIG_DIALOG_LOCAL_API_PANEL).assertIsDisplayed()
    composeRule
      .onNode(hasTestTag(LocalApiTestTags.STATUS_BADGE) and hasAnyDescendant(hasText("Stopped")))
      .assertIsDisplayed()
    composeRule.onNodeWithTag(LocalApiTestTags.PORT_INPUT).performScrollTo().assertIsDisplayed()
    composeRule
      .onNodeWithTag(LocalApiTestTags.ALLOW_LAN_SWITCH)
      .performScrollTo()
      .assertIsDisplayed()
    composeRule
      .onNodeWithTag(LocalApiTestTags.START_STOP_BUTTON)
      .performScrollTo()
      .assertIsDisplayed()
      .assertTextContains("Start Server")

    // Footer shows Done and omits Restore default on Local API tab.
    composeRule.onNodeWithText("Done").assertIsDisplayed()
    composeRule.onNodeWithText("Restore default").assertDoesNotExist()

    // Tap Start Server -> callback fires, badge flips to Running, button flips to Stop Server.
    composeRule
      .onNodeWithTag(LocalApiTestTags.START_STOP_BUTTON)
      .performScrollTo()
      .performSemanticsAction(SemanticsActions.OnClick)
    composeRule.waitForIdle()

    assertEquals(1, startCallbackCount)
    composeRule
      .onNode(hasTestTag(LocalApiTestTags.STATUS_BADGE) and hasAnyDescendant(hasText("Running")))
      .performScrollTo()
      .assertIsDisplayed()
    composeRule
      .onNodeWithTag(LocalApiTestTags.START_STOP_BUTTON)
      .performScrollTo()
      .assertTextContains("Stop Server")

    // Tap Stop Server -> callback fires and UI returns to Stopped / Start Server.
    composeRule
      .onNodeWithTag(LocalApiTestTags.START_STOP_BUTTON)
      .performScrollTo()
      .performSemanticsAction(SemanticsActions.OnClick)
    composeRule.waitForIdle()

    assertEquals(1, stopCallbackCount)
    composeRule
      .onNode(hasTestTag(LocalApiTestTags.STATUS_BADGE) and hasAnyDescendant(hasText("Stopped")))
      .performScrollTo()
      .assertIsDisplayed()
    composeRule
      .onNodeWithTag(LocalApiTestTags.START_STOP_BUTTON)
      .performScrollTo()
      .assertTextContains("Start Server")
  }

  @Test
  fun configDialog_lockModelConfigsShowsLockedBannerAndDisablesRestoreDefault() {
    val lockedMessage = "Stop the Local API Server to edit model configs."

    composeRule.setContent {
      MaterialTheme {
        ConfigDialog(
          configs = sampleModelConfigs(),
          initialValues = sampleInitialValues(),
          onDismissed = {},
          onOk = { _, _, _ -> },
          showLocalApiTab = true,
          lockModelConfigs = true,
          modelConfigsLockedMessage = lockedMessage,
          localApiContent = {
            LocalApiConnectionControls(
              serverState = LocalApiState(running = true, host = "127.0.0.1", port = 8080),
              activeModelName = "gemma-4-e2b-it",
              portInput = "8080",
              onPortInputChange = {},
              portError = false,
              allowLan = false,
              onAllowLanChange = {},
              controlsEnabled = false,
              canStart = false,
              isStarting = false,
              errorMessage = null,
              onStartConfirmed = {},
              onStopClick = {},
            )
          },
        )
      }
    }

    composeRule.waitForIdle()

    composeRule
      .onNode(
        hasTestTag(LocalApiTestTags.CONFIG_DIALOG_MODEL_CONFIGS_LOCKED_BANNER) and
          hasAnyDescendant(hasText(lockedMessage))
      )
      .assertIsDisplayed()
    composeRule.onNodeWithText("Restore default").assertIsDisplayed().assertIsNotEnabled()
  }

  @Test
  fun configDialog_localApiTabDrivesRealKtorCioSocketAndTelemetryEndToEnd() {
    val port = ServerSocket(0).use { it.localPort }
    val baseUrl = "http://127.0.0.1:$port"
    val telemetry = LocalApiTelemetryStore()
    val activeModelProvider =
      object : ActiveModelProvider {
        override fun activeModelName(): String = "gemma-4-e2b-it"
      }
    val inferenceGateway =
      object : InferenceGateway {
        override suspend fun complete(
          request: OpenAiChatRequest,
          onDelta: ((InferenceDelta) -> Unit)?,
        ): OpenAiChatResponse {
          telemetry.recordContextUsage(
            promptTokens = 24,
            reservedOutputTokens = 256,
            contextLimitTokens = 4096,
          )
          delay(15)
          onDelta?.invoke(InferenceDelta(content = "Compose Ktor E2E OK"))
          return OpenAiChatResponse(
            id = "chatcmpl-compose-e2e",
            created = 1700000001L,
            model = request.model,
            choices =
              listOf(
                OpenAiChoice(message = OpenAiAssistantMessage(content = "Compose Ktor E2E OK"))
              ),
            usage = OpenAiUsage(promptTokens = 24, completionTokens = 8, totalTokens = 32),
          )
        }
      }

    // Minimal unused remote gateway/security since this test drives OpenAI routes over CIO.
    val unusedRemoteGateway =
      java.lang.reflect.Proxy.newProxyInstance(
        RemoteControlGateway::class.java.classLoader,
        arrayOf(RemoteControlGateway::class.java),
      ) { _, _, _ ->
        throw UnsupportedOperationException("Not used in OpenAI CIO UI E2E test")
      } as RemoteControlGateway
    val disabledSecurity =
      object : RemoteControlSecurityConfig {
        override fun isRemoteControlEnabled(): Boolean = false

        override fun isLanRemoteControlAllowed(): Boolean = false

        override fun expectedBearerToken(): String? = null
      }

    val server =
      LocalApiServer(
        activeModelProvider = activeModelProvider,
        inferenceGateway = inferenceGateway,
        logger = telemetry,
        remoteControlGateway = unusedRemoteGateway,
        remoteControlSecurity = disabledSecurity,
      )
    val client = HttpClient(CIO) { expectSuccess = false }
    activeServer = server
    activeClient = client

    var serverState by
      mutableStateOf(
        LocalApiState(
          running = false,
          host = "127.0.0.1",
          port = port,
          allowLan = false,
          configuredPort = port,
          configuredAllowLan = false,
        )
      )

    composeRule.setContent {
      MaterialTheme {
        ConfigDialog(
          configs = sampleModelConfigs(),
          initialValues = sampleInitialValues(),
          onDismissed = {},
          onOk = { _, _, _ -> },
          initialTab = ConfigTab.LOCAL_API,
          showLocalApiTab = true,
          localApiContent = {
            LocalApiConnectionControls(
              serverState = serverState,
              activeModelName = activeModelProvider.activeModelName(),
              portInput = port.toString(),
              onPortInputChange = {},
              portError = false,
              allowLan = false,
              onAllowLanChange = {},
              controlsEnabled = !serverState.running,
              canStart = true,
              isStarting = false,
              errorMessage = null,
              onStartConfirmed = {
                server.start(host = "127.0.0.1", port = port)
                serverState =
                  serverState.copy(running = true, host = "127.0.0.1", port = port, allowLan = false)
              },
              onStopClick = {
                server.stop()
                serverState = serverState.copy(running = false)
              },
            )
          },
        )
      }
    }

    composeRule.waitForIdle()
    composeRule.onNodeWithTag(LocalApiTestTags.CONFIG_DIALOG_LOCAL_API_PANEL).assertIsDisplayed()

    // Start real Ktor CIO socket via the UI Start button.
    composeRule
      .onNodeWithTag(LocalApiTestTags.START_STOP_BUTTON)
      .performScrollTo()
      .performSemanticsAction(SemanticsActions.OnClick)
    composeRule.waitForIdle()

    composeRule
      .onNode(hasTestTag(LocalApiTestTags.STATUS_BADGE) and hasAnyDescendant(hasText("Running")))
      .performScrollTo()
      .assertIsDisplayed()
    composeRule
      .onNodeWithTag(LocalApiTestTags.BASE_URL_TEXT)
      .performScrollTo()
      .assertTextEquals("$baseUrl/v1")

    // Execute real loopback HTTP GET /health + POST /v1/chat/completions over Ktor CIO client.
    runBlocking {
      withTimeout(15_000L) {
        var healthBody: String? = null
        repeat(50) {
          val attempt = runCatching { client.get("$baseUrl/health") }.getOrNull()
          if (attempt != null && attempt.status == HttpStatusCode.OK) {
            healthBody = attempt.bodyAsText()
            return@repeat
          }
          delay(50)
        }
        assertNotNull("Expected GET /health to respond 200 OK", healthBody)
        val health = json.decodeFromString(HealthResponse.serializer(), healthBody!!)
        assertTrue(health.modelLoaded)
        assertEquals("gemma-4-e2b-it", health.model)

        val chatResp =
          client.post("$baseUrl/v1/chat/completions") {
            contentType(ContentType.Application.Json)
            setBody(
              """
              {
                "model": "gemma-4-e2b-it",
                "messages": [{"role": "user", "content": "Hello from Compose UI E2E"}],
                "stream": false
              }
              """.trimIndent()
            )
          }
        assertEquals(HttpStatusCode.OK, chatResp.status)
        val chat = json.decodeFromString(OpenAiChatResponse.serializer(), chatResp.bodyAsText())
        assertEquals("Compose Ktor E2E OK", chat.choices.single().message.content)
      }
    }

    // Verify live telemetry store updated from real Ktor requests.
    val metrics = telemetry.metrics.value
    assertEquals(1, metrics.totalRequests)
    assertEquals(8, metrics.lastGeneratedTokens)
    assertNotNull(metrics.lastTtftMs)
    assertNotNull(metrics.lastTokensPerSecond)
    assertEquals(24, telemetry.contextBudget.value.promptTokens)
    assertTrue(telemetry.logs.value.any { it.message.contains("GET /health") })
    assertTrue(telemetry.logs.value.any { it.message.contains("POST chat/completions") })

    // Stop real Ktor CIO socket via the UI Stop button and verify server shuts down cleanly.
    composeRule
      .onNodeWithTag(LocalApiTestTags.START_STOP_BUTTON)
      .performScrollTo()
      .assertTextContains("Stop Server")
      .performSemanticsAction(SemanticsActions.OnClick)
    composeRule.waitForIdle()

    composeRule
      .onNode(hasTestTag(LocalApiTestTags.STATUS_BADGE) and hasAnyDescendant(hasText("Stopped")))
      .performScrollTo()
      .assertIsDisplayed()

    runBlocking {
      withTimeout(5_000L) {
        var refused = false
        repeat(20) {
          val ok = runCatching { client.get("$baseUrl/health").status == HttpStatusCode.OK }.getOrDefault(false)
          if (!ok) {
            refused = true
            return@repeat
          }
          delay(50)
        }
        assertTrue("Expected stopped server to refuse loopback HTTP connections", refused)
      }
    }
  }

  @Test
  fun remoteControlControls_enableMasksCopiesRegeneratesTokenAndShowsLanWarning() {
    val repo = InMemoryDataStoreRepository()
    val context = ApplicationProvider.getApplicationContext<Context>()
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager

    composeRule.setContent {
      MaterialTheme {
        Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
          RemoteControlControls(dataStoreRepository = repo)
        }
      }
    }

    // Wait for initial Dispatchers.IO DataStore load to enable the switch.
    composeRule.waitUntil(timeoutMillis = 5_000L) {
      composeRule
        .onAllNodes(hasTestTag(LocalApiTestTags.REMOTE_CONTROL_SWITCH) and isEnabled())
        .fetchSemanticsNodes()
        .isNotEmpty()
    }

    // Remote Control starts OFF, and LAN switch / token UI are hidden.
    composeRule.onNodeWithTag(LocalApiTestTags.REMOTE_CONTROL_SWITCH).assertIsDisplayed().assertIsOff()
    composeRule.onNodeWithTag(LocalApiTestTags.REMOTE_CONTROL_LAN_SWITCH).assertDoesNotExist()
    composeRule.onNodeWithTag(LocalApiTestTags.REMOTE_CONTROL_TOKEN_TEXT).assertDoesNotExist()

    // Toggle Remote Control ON.
    composeRule.onNodeWithTag(LocalApiTestTags.REMOTE_CONTROL_SWITCH).performClick()
    composeRule.waitUntil(timeoutMillis = 5_000L) {
      val token = repo.readRemoteControlToken()
      repo.readEnableRemoteControl() &&
        !token.isNullOrBlank() &&
        composeRule
          .onAllNodesWithText(maskSecretToken(token))
          .fetchSemanticsNodes()
          .isNotEmpty()
    }

    val firstToken = repo.readRemoteControlToken()!!
    assertTrue("Expected token to use aeg_ prefix", firstToken.startsWith("aeg_"))
    val firstMasked = maskSecretToken(firstToken)
    assertTrue(firstMasked.startsWith("aeg_"))
    assertTrue(firstMasked.contains("••••"))
    assertNotEquals(firstToken, firstMasked)

    // LAN switch appears OFF by default with loopback hint, and no plaintext LAN warning yet.
    composeRule
      .onNodeWithTag(LocalApiTestTags.REMOTE_CONTROL_LAN_SWITCH)
      .performScrollTo()
      .assertIsDisplayed()
      .assertIsOff()
    composeRule
      .onNodeWithText("Loopback / adb forward only (127.0.0.1)")
      .performScrollTo()
      .assertIsDisplayed()
    composeRule
      .onNodeWithText("plaintext HTTP", substring = true)
      .assertDoesNotExist()

    // Token is masked on screen and the raw full token is never rendered.
    composeRule
      .onNodeWithTag(LocalApiTestTags.REMOTE_CONTROL_TOKEN_TEXT)
      .performScrollTo()
      .assertIsDisplayed()
      .assertTextEquals(firstMasked)
    composeRule.onNodeWithText(firstToken).assertDoesNotExist()

    // Copy token button copies the full raw token to Android ClipboardManager.
    composeRule
      .onNodeWithTag(LocalApiTestTags.REMOTE_CONTROL_COPY_TOKEN_BUTTON)
      .performScrollTo()
      .assertIsEnabled()
      .performClick()
    composeRule.waitForIdle()

    val copiedClip = clipboard.primaryClip?.getItemAt(0)?.text?.toString()
    assertEquals(firstToken, copiedClip)

    // Regenerate token rotates to a fresh token and updates the masked UI display.
    composeRule
      .onNodeWithTag(LocalApiTestTags.REMOTE_CONTROL_REGENERATE_TOKEN_BUTTON)
      .performScrollTo()
      .assertIsEnabled()
      .performClick()
    composeRule.waitUntil(timeoutMillis = 5_000L) {
      val current = repo.readRemoteControlToken()
      !current.isNullOrBlank() &&
        current != firstToken &&
        composeRule
          .onAllNodesWithText(maskSecretToken(current))
          .fetchSemanticsNodes()
          .isNotEmpty()
    }

    val secondToken = repo.readRemoteControlToken()!!
    assertNotEquals(firstToken, secondToken)
    assertTrue(secondToken.startsWith("aeg_"))
    composeRule
      .onNodeWithTag(LocalApiTestTags.REMOTE_CONTROL_TOKEN_TEXT)
      .performScrollTo()
      .assertTextEquals(maskSecretToken(secondToken))
    composeRule.onNodeWithText(secondToken).assertDoesNotExist()

    // Toggle Allow Remote Control over LAN ON -> plaintext HTTP LAN warning appears.
    composeRule
      .onNodeWithTag(LocalApiTestTags.REMOTE_CONTROL_LAN_SWITCH)
      .performScrollTo()
      .performClick()
    composeRule.waitUntil(timeoutMillis = 5_000L) {
      repo.readAllowLanRemoteControl() &&
        composeRule
          .onAllNodesWithTag(LocalApiTestTags.REMOTE_CONTROL_LAN_SWITCH)
          .fetchSemanticsNodes()
          .isNotEmpty() &&
        composeRule
          .onAllNodesWithText("plaintext HTTP", substring = true)
          .fetchSemanticsNodes()
          .isNotEmpty()
    }

    assertTrue(repo.readAllowLanRemoteControl())
    composeRule
      .onNodeWithTag(LocalApiTestTags.REMOTE_CONTROL_LAN_SWITCH)
      .performScrollTo()
      .assertIsOn()
    composeRule
      .onNodeWithText(
        "Warning: Remote Control uses plaintext HTTP on your local network.",
        substring = true,
      )
      .performScrollTo()
      .assertIsDisplayed()
  }
}
