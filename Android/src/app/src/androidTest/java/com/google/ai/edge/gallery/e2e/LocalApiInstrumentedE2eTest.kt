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

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import com.google.ai.edge.gallery.data.ConfigKeys
import com.google.ai.edge.gallery.data.DataStoreRepository
import com.google.ai.edge.gallery.data.NumberSliderConfig
import com.google.ai.edge.gallery.data.ValueType
import com.google.ai.edge.gallery.server.ActiveModelRegistry
import com.google.ai.edge.gallery.server.HealthResponse
import com.google.ai.edge.gallery.server.LocalApiConnectionControls
import com.google.ai.edge.gallery.server.LocalApiController
import com.google.ai.edge.gallery.server.LocalApiServer
import com.google.ai.edge.gallery.server.LocalApiState
import com.google.ai.edge.gallery.server.LocalApiTestTags
import com.google.ai.edge.gallery.server.OpenAiModelList
import com.google.ai.edge.gallery.server.RemoteControlControls
import com.google.ai.edge.gallery.server.RemoteControlErrorBody
import com.google.ai.edge.gallery.server.RemoteDiagnosticsResponse
import com.google.ai.edge.gallery.server.RemoteStatusResponse
import com.google.ai.edge.gallery.server.maskSecretToken
import com.google.ai.edge.gallery.ui.common.ConfigDialog
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import java.net.ServerSocket
import javax.inject.Inject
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Tier 2A Android instrumented `@HiltAndroidTest` end-to-end suite exercising real Android
 * Proto/AES-GCM encrypted [DataStoreRepository], real Hilt-injected [LocalApiServer],
 * [LocalApiController], [ActiveModelRegistry], live loopback Ktor CIO HTTP routes, and Jetpack
 * Compose [ConfigDialog] + [LocalApiConnectionControls] + [RemoteControlControls] UI on a real
 * Android device or KVM emulator.
 */
@HiltAndroidTest
@RunWith(AndroidJUnit4::class)
@OptIn(ExperimentalSerializationApi::class)
class LocalApiInstrumentedE2eTest {

  @get:Rule(order = 0) val hiltRule = HiltAndroidRule(this)

  @get:Rule(order = 1) val composeRule = createAndroidComposeRule<ComponentActivity>()

  @Inject lateinit var localApiServer: LocalApiServer
  @Inject lateinit var localApiController: LocalApiController
  @Inject lateinit var activeModelRegistry: ActiveModelRegistry
  @Inject lateinit var dataStoreRepository: DataStoreRepository

  private val json = Json {
    encodeDefaults = true
    ignoreUnknownKeys = true
    explicitNulls = false
  }

  private lateinit var client: HttpClient
  private var port: Int = 0
  private var originalRemoteControlEnabled: Boolean = false
  private var originalAllowLanRemoteControl: Boolean = false
  private var originalRemoteControlToken: String? = null

  private val baseUrl: String
    get() = "http://127.0.0.1:$port"

  @Before
  fun setUp() {
    hiltRule.inject()
    port = ServerSocket(0).use { it.localPort }
    client = HttpClient(CIO) { expectSuccess = false }

    originalRemoteControlEnabled = dataStoreRepository.readEnableRemoteControl()
    originalAllowLanRemoteControl = dataStoreRepository.readAllowLanRemoteControl()
    originalRemoteControlToken = dataStoreRepository.readRemoteControlToken()

    localApiServer.stop()
    activeModelRegistry.setActiveModel(null)
    dataStoreRepository.saveEnableRemoteControl(false)
    dataStoreRepository.saveAllowLanRemoteControl(false)
  }

  @After
  fun tearDown() {
    runCatching { client.close() }
    runCatching { localApiServer.stop() }
    runCatching { activeModelRegistry.setActiveModel(null) }
    runCatching {
      dataStoreRepository.saveEnableRemoteControl(originalRemoteControlEnabled)
      dataStoreRepository.saveAllowLanRemoteControl(originalAllowLanRemoteControl)
      val savedToken = originalRemoteControlToken
      if (savedToken != null) {
        dataStoreRepository.saveSecret(DataStoreRepository.REMOTE_CONTROL_TOKEN_SECRET_KEY, savedToken)
      } else {
        dataStoreRepository.deleteSecret(DataStoreRepository.REMOTE_CONTROL_TOKEN_SECRET_KEY)
      }
    }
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
      throw AssertionError("LocalApiServer failed to bind on $baseUrl", lastError)
    }
  }

  @Test
  fun hiltInjectedServer_realEncryptedDataStoreTokenAndLoopbackHttpE2e() = runBlocking {
    withTimeout(25_000L) {
      assertSame(activeModelRegistry, localApiController.activeModelRegistry)
      assertNull(activeModelRegistry.activeModelName())

      localApiServer.start(host = "127.0.0.1", port = port)
      awaitServerReady()

      // 1. OpenAI health & models endpoints in standby mode (no model loaded).
      val healthResp = client.get("$baseUrl/health")
      assertEquals(HttpStatusCode.OK, healthResp.status)
      val health = json.decodeFromString(HealthResponse.serializer(), healthResp.bodyAsText())
      assertFalse(health.modelLoaded)
      assertNull(health.model)

      val modelsResp = client.get("$baseUrl/v1/models")
      assertEquals(HttpStatusCode.OK, modelsResp.status)
      val models = json.decodeFromString(OpenAiModelList.serializer(), modelsResp.bodyAsText())
      assertTrue(models.data.isEmpty())

      // 2. Remote Control disabled by default -> 403 remote_control_disabled.
      val disabledResp = client.get("$baseUrl/api/v1/status")
      assertEquals(HttpStatusCode.Forbidden, disabledResp.status)
      val disabledErr =
        json.decodeFromString(RemoteControlErrorBody.serializer(), disabledResp.bodyAsText())
      assertEquals("remote_control_disabled", disabledErr.error.code)

      // 3. Enable Remote Control & persist real AES-GCM encrypted Bearer token in UserData DataStore.
      dataStoreRepository.saveEnableRemoteControl(true)
      val realToken = dataStoreRepository.getOrCreateRemoteControlToken()
      assertTrue("Expected real token to start with aeg_", realToken.startsWith("aeg_"))
      assertEquals(realToken, dataStoreRepository.readRemoteControlToken())

      // Missing Bearer token -> 401 Unauthorized.
      val missingAuthResp = client.get("$baseUrl/api/v1/status")
      assertEquals(HttpStatusCode.Unauthorized, missingAuthResp.status)
      val missingAuthErr =
        json.decodeFromString(RemoteControlErrorBody.serializer(), missingAuthResp.bodyAsText())
      assertEquals("unauthorized", missingAuthErr.error.code)

      // Wrong Bearer token -> 401 Unauthorized.
      val wrongAuthResp =
        client.get("$baseUrl/api/v1/status") {
          header(HttpHeaders.Authorization, "Bearer aeg_invalid_token")
        }
      assertEquals(HttpStatusCode.Unauthorized, wrongAuthResp.status)

      // Valid encrypted Bearer token -> 200 OK on /api/v1/status & /api/v1/diagnostics.
      val statusResp =
        client.get("$baseUrl/api/v1/status") {
          header(HttpHeaders.Authorization, "Bearer $realToken")
        }
      assertEquals(HttpStatusCode.OK, statusResp.status)
      val status = json.decodeFromString(RemoteStatusResponse.serializer(), statusResp.bodyAsText())
      assertTrue(status.remoteControlEnabled)
      assertFalse(status.allowLanRemoteControl)
      assertTrue(status.authRequired)
      assertFalse(status.modelLoaded)

      val diagResp =
        client.get("$baseUrl/api/v1/diagnostics") {
          header(HttpHeaders.Authorization, "Bearer $realToken")
        }
      assertEquals(HttpStatusCode.OK, diagResp.status)
      val diag =
        json.decodeFromString(RemoteDiagnosticsResponse.serializer(), diagResp.bodyAsText())
      assertTrue(diag.device.totalRamMb > 0L)
      assertTrue(diag.device.availableRamMb > 0L)
      assertTrue(diag.device.thermalStatus.isNotBlank())

      // 4. Token rotation invalidates old token immediately and accepts the rotated token.
      val rotatedToken = dataStoreRepository.regenerateRemoteControlToken()
      assertNotEquals(realToken, rotatedToken)
      assertTrue(rotatedToken.startsWith("aeg_"))

      val staleResp =
        client.get("$baseUrl/api/v1/status") {
          header(HttpHeaders.Authorization, "Bearer $realToken")
        }
      assertEquals(HttpStatusCode.Unauthorized, staleResp.status)

      val rotatedResp =
        client.get("$baseUrl/api/v1/status") {
          header(HttpHeaders.Authorization, "Bearer $rotatedToken")
        }
      assertEquals(HttpStatusCode.OK, rotatedResp.status)

      localApiServer.stop()
    }
  }

  @Test
  fun composeUi_configDialogLocalApiTabAndRemoteControlControlsEndToEndOnDevice() {
    val uiDevice = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
    assertNotNull(uiDevice.currentPackageName)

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
          showLocalApiTab = true,
          lockModelConfigs = false,
          localApiContent = {
            Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
              LocalApiConnectionControls(
                serverState = serverState,
                activeModelName = activeModelRegistry.activeModelName(),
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
                  localApiServer.start(host = "127.0.0.1", port = port)
                  serverState =
                    serverState.copy(
                      running = true,
                      host = "127.0.0.1",
                      port = port,
                      allowLan = false,
                    )
                },
                onStopClick = {
                  localApiServer.stop()
                  serverState = serverState.copy(running = false)
                },
              )
              HorizontalDivider()
              RemoteControlControls(dataStoreRepository = dataStoreRepository, compact = true)
            }
          },
        )
      }
    }

    composeRule.waitForIdle()

    // Switch to the Local API tab.
    composeRule.onNodeWithText("Local\nAPI").assertIsDisplayed().performClick()
    composeRule.waitForIdle()

    composeRule.onNodeWithTag(LocalApiTestTags.CONFIG_DIALOG_LOCAL_API_PANEL).assertIsDisplayed()
    composeRule
      .onNode(hasTestTag(LocalApiTestTags.STATUS_BADGE) and hasAnyDescendant(hasText("Stopped")))
      .assertIsDisplayed()
    composeRule.onNodeWithText("Done").assertIsDisplayed()
    composeRule.onNodeWithText("Restore default").assertDoesNotExist()

    // Start real Ktor CIO server via the Compose Start button.
    composeRule.onNodeWithTag(LocalApiTestTags.START_STOP_BUTTON).performScrollTo().performClick()
    composeRule.waitForIdle()

    composeRule
      .onNode(hasTestTag(LocalApiTestTags.STATUS_BADGE) and hasAnyDescendant(hasText("Running")))
      .performScrollTo()
      .assertIsDisplayed()
    composeRule
      .onNodeWithTag(LocalApiTestTags.START_STOP_BUTTON)
      .performScrollTo()
      .assertTextContains("Stop Server")

    // Enable Remote Control via Compose UI backed by real encrypted Android DataStore.
    composeRule.waitUntil(timeoutMillis = 5_000L) {
      composeRule
        .onAllNodes(hasTestTag(LocalApiTestTags.REMOTE_CONTROL_SWITCH) and isEnabled())
        .fetchSemanticsNodes()
        .isNotEmpty()
    }
    composeRule
      .onNodeWithTag(LocalApiTestTags.REMOTE_CONTROL_SWITCH)
      .performScrollTo()
      .assertIsOff()
      .performClick()

    composeRule.waitUntil(timeoutMillis = 5_000L) {
      val token = dataStoreRepository.readRemoteControlToken()
      dataStoreRepository.readEnableRemoteControl() &&
        !token.isNullOrBlank() &&
        composeRule
          .onAllNodesWithText(maskSecretToken(token))
          .fetchSemanticsNodes()
          .isNotEmpty()
    }

    val liveToken = dataStoreRepository.readRemoteControlToken()!!
    assertTrue(liveToken.startsWith("aeg_"))
    composeRule
      .onNodeWithTag(LocalApiTestTags.REMOTE_CONTROL_TOKEN_TEXT)
      .performScrollTo()
      .assertTextEquals(maskSecretToken(liveToken))
    composeRule.onNodeWithText(liveToken).assertDoesNotExist()

    // Verify live loopback HTTP calls against the UI-started server & real DataStore token.
    runBlocking {
      withTimeout(15_000L) {
        awaitServerReady()

        val unauthResp = client.get("$baseUrl/api/v1/status")
        assertEquals(HttpStatusCode.Unauthorized, unauthResp.status)

        val authResp =
          client.get("$baseUrl/api/v1/status") {
            header(HttpHeaders.Authorization, "Bearer $liveToken")
          }
        assertEquals(HttpStatusCode.OK, authResp.status)
      }
    }

    // Enable LAN Remote Control -> plaintext HTTP warning displays & persists in DataStore.
    composeRule
      .onNodeWithTag(LocalApiTestTags.REMOTE_CONTROL_LAN_SWITCH)
      .performScrollTo()
      .assertIsOff()
      .performClick()
    composeRule.waitUntil(timeoutMillis = 5_000L) {
      dataStoreRepository.readAllowLanRemoteControl() &&
        composeRule
          .onAllNodesWithText("plaintext HTTP", substring = true)
          .fetchSemanticsNodes()
          .isNotEmpty()
    }
    composeRule
      .onNodeWithTag(LocalApiTestTags.REMOTE_CONTROL_LAN_SWITCH)
      .performScrollTo()
      .assertIsOn()

    // Stop server via UI button and confirm Stopped state.
    composeRule.onNodeWithTag(LocalApiTestTags.START_STOP_BUTTON).performScrollTo().performClick()
    composeRule.waitForIdle()
    composeRule
      .onNode(hasTestTag(LocalApiTestTags.STATUS_BADGE) and hasAnyDescendant(hasText("Stopped")))
      .performScrollTo()
      .assertIsDisplayed()
  }

  @Test
  fun configDialog_lockModelConfigsDisplaysBannerAndDisablesRestoreDefault() {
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
              serverState = LocalApiState(running = true, host = "127.0.0.1", port = port),
              activeModelName = null,
              portInput = port.toString(),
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
}
