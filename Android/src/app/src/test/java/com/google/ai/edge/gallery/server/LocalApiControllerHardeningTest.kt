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

import android.content.ContextWrapper
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class LocalApiControllerHardeningTest {

  private lateinit var telemetry: LocalApiTelemetryStore
  private lateinit var registry: ActiveModelRegistry
  private lateinit var controller: LocalApiController

  @Before
  fun setUp() {
    telemetry = LocalApiTelemetryStore().apply { timestampProvider = { "12:00:00" } }
    registry = ActiveModelRegistry()
    controller = LocalApiController(ContextWrapper(null), telemetry, registry)
  }

  @Test
  fun localApiStateBaseUrl_usesNonBlockingFallbackWithoutLanIp() {
    val lanWithoutIp = LocalApiState(host = "0.0.0.0", port = 8080, lanIp = null)
    assertEquals("http://127.0.0.1:8080/v1", lanWithoutIp.baseUrl)

    val lanWithIp = LocalApiState(host = "0.0.0.0", port = 8081, lanIp = "192.168.1.42")
    assertEquals("http://192.168.1.42:8081/v1", lanWithIp.baseUrl)

    val localhost = LocalApiState(host = "127.0.0.1", port = 9000, lanIp = "192.168.1.42")
    assertEquals("http://127.0.0.1:9000/v1", localhost.baseUrl)
  }

  @Test
  fun start_rejectsPortsOutside1024To65535() {
    for (invalidPort in listOf(0, 80, 1023, 65536, -1)) {
      controller.start(port = invalidPort, allowLan = true)
      assertFalse(controller.state.value.running)
      assertEquals(DEFAULT_LOCAL_API_PORT, controller.state.value.configuredPort)
      assertTrue(
        controller.state.value.error.orEmpty().contains("1024") &&
          controller.state.value.error.orEmpty().contains("65535")
      )
    }
  }

  @Test
  fun updatePortAndAllowLan_syncStoppedStateAndPreserveBoundStateWhileRunning() {
    controller.updatePort(9090)
    controller.updateAllowLan(false)
    assertEquals(9090, controller.state.value.configuredPort)
    assertEquals(9090, controller.state.value.port)
    assertFalse(controller.state.value.configuredAllowLan)
    assertFalse(controller.state.value.allowLan)
    assertEquals("127.0.0.1", controller.state.value.host)

    // Invalid port updates are ignored.
    controller.updatePort(80)
    assertEquals(9090, controller.state.value.configuredPort)

    // While running, edits update configured preferences without mutating active bound host/port.
    controller.onStarted(host = "127.0.0.1", port = 9090, locksHeld = true)
    assertTrue(controller.state.value.running)
    assertTrue(controller.state.value.locksHeld)

    controller.updatePort(8888)
    controller.updateAllowLan(true)
    assertEquals(9090, controller.state.value.port)
    assertEquals("127.0.0.1", controller.state.value.host)
    assertEquals(8888, controller.state.value.configuredPort)
    assertTrue(controller.state.value.configuredAllowLan)

    // Once stopped, stopped host/port sync back to configured values and locksHeld clears.
    controller.onStopped(error = null)
    assertFalse(controller.state.value.running)
    assertFalse(controller.state.value.locksHeld)
    assertEquals(8888, controller.state.value.port)
    assertEquals("0.0.0.0", controller.state.value.host)
  }

  @Test
  fun refreshLanIp_updatesStateOffMainDispatcher() = runTest {
    val dispatcher = StandardTestDispatcher(testScheduler)
    controller.ioDispatcher = dispatcher
    controller.lanIpResolver = { "10.0.0.25" }

    val resolved = controller.refreshLanIp()
    assertEquals("10.0.0.25", resolved)
    assertEquals("10.0.0.25", controller.state.value.lanIp)
    assertEquals("http://10.0.0.25:8080/v1", controller.state.value.baseUrl)
  }

  @Test
  fun onStopped_invokesStopListenerOnceAndNotRedundantly() {
    var stopCalls = 0
    controller.setOnServerStoppedListener { _ -> stopCalls++ }

    controller.onStarted(host = "0.0.0.0", port = 8080, locksHeld = true)
    controller.onStopped(error = null)
    controller.onStopped(error = null)

    assertEquals(1, stopCalls)
    assertFalse(controller.state.value.running)
    assertNull(registry.activeModelName())
  }

  @Test
  fun conversationExecutionGate_serializesConcurrentTurns() = runTest {
    val active = AtomicInteger(0)
    val maxConcurrent = AtomicInteger(0)
    val firstEntered = CompletableDeferred<Unit>()
    val allowFirstExit = CompletableDeferred<Unit>()

    val first = async {
      ConversationExecutionGate.withExclusiveConversation {
        val current = active.incrementAndGet()
        maxConcurrent.accumulateAndGet(current, ::maxOf)
        firstEntered.complete(Unit)
        allowFirstExit.await()
        active.decrementAndGet()
        "first"
      }
    }

    firstEntered.await()

    val second = async {
      ConversationExecutionGate.withExclusiveConversation {
        val current = active.incrementAndGet()
        maxConcurrent.accumulateAndGet(current, ::maxOf)
        active.decrementAndGet()
        "second"
      }
    }

    testScheduler.runCurrent()
    assertEquals(1, active.get())
    assertFalse(second.isCompleted)

    allowFirstExit.complete(Unit)
    assertEquals("first", first.await())
    assertEquals("second", second.await())
    assertEquals(1, maxConcurrent.get())
  }

  @Test
  fun devicePerformanceSnapshot_preservesBackwardCompatibleDefaults() {
    val snapshot =
      DevicePerformanceSnapshot(
        appMemoryMb = 128,
        availableRamMb = 4096,
        totalRamMb = 8192,
        lowMemory = false,
        batteryTempC = 32.5f,
        thermalStatusLabel = "Normal",
      )
    assertNull(snapshot.batteryLevelPercent)
    assertNull(snapshot.isCharging)
    assertFalse(snapshot.isIgnoringBatteryOptimizations)
    assertNull(snapshot.availableStorageMb)
  }
}
