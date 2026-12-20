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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class LocalApiTelemetryStoreTest {

  private lateinit var store: LocalApiTelemetryStore
  private var fakeNowMs: Long = 1_000L

  @Before
  fun setUp() {
    store = LocalApiTelemetryStore()
    fakeNowMs = 1_000L
    store.clockMs = { fakeNowMs }
    store.timestampProvider = { "12:00:00" }
  }

  @Test
  fun add_recordsLogEntryWithTimestamp() {
    store.add("Server started")

    val logs = store.logs.value
    assertEquals(1, logs.size)
    assertEquals("12:00:00", logs[0].timestamp)
    assertEquals("Server started", logs[0].message)
  }

  @Test
  fun add_capsLogEntriesAt100KeepingMostRecent() {
    for (i in 1..130) {
      store.add("Entry $i")
    }

    val logs = store.logs.value
    assertEquals(100, logs.size)
    assertEquals("Entry 31", logs.first().message)
    assertEquals("Entry 130", logs.last().message)
  }

  @Test
  fun recordInference_computesTtftTokensPerSecondAndTotalRequests() {
    val startedAtMs = 1_000L
    val firstTokenAtMs = 1_250L
    fakeNowMs = 3_250L // 2.0 seconds after first token

    store.recordInference(
      startedAtMs = startedAtMs,
      firstTokenAtMs = firstTokenAtMs,
      generatedTokens = 50,
    )

    val metrics = store.metrics.value
    assertEquals(250L, metrics.lastTtftMs)
    assertEquals(25.0, metrics.lastTokensPerSecond!!, 0.001)
    assertEquals(50, metrics.lastGeneratedTokens)
    assertEquals(1, metrics.totalRequests)
  }

  @Test
  fun recordInference_incrementsTotalRequestsAcrossCalls() {
    fakeNowMs = 2_000L
    store.recordInference(startedAtMs = 1_000L, firstTokenAtMs = 1_100L, generatedTokens = 10)

    fakeNowMs = 4_000L
    store.recordInference(startedAtMs = 3_000L, firstTokenAtMs = 3_200L, generatedTokens = 20)

    val metrics = store.metrics.value
    assertEquals(200L, metrics.lastTtftMs)
    assertEquals(20, metrics.lastGeneratedTokens)
    assertEquals(2, metrics.totalRequests)
  }

  @Test
  fun recordInference_handlesZeroFirstTokenTimestampAndZeroTokens() {
    fakeNowMs = 2_000L
    store.recordInference(startedAtMs = 1_000L, firstTokenAtMs = 0L, generatedTokens = 0)

    val metrics = store.metrics.value
    assertNull(metrics.lastTtftMs)
    assertNull(metrics.lastTokensPerSecond)
    assertEquals(0, metrics.lastGeneratedTokens)
    assertEquals(1, metrics.totalRequests)
  }

  @Test
  fun recordInference_fallsBackToTotalElapsedTimeWhenFirstTokenMissing() {
    fakeNowMs = 3_000L // 2.0 seconds after start
    store.recordInference(startedAtMs = 1_000L, firstTokenAtMs = 0L, generatedTokens = 40)

    val metrics = store.metrics.value
    assertNull(metrics.lastTtftMs)
    assertEquals(20.0, metrics.lastTokensPerSecond!!, 0.001)
    assertEquals(40, metrics.lastGeneratedTokens)
    assertEquals(1, metrics.totalRequests)
  }

  @Test
  fun recordContextUsage_updatesSnapshotAndComputesRemainingTokens() {
    store.recordContextUsage(
      promptTokens = 600,
      reservedOutputTokens = 1024,
      contextLimitTokens = 4096,
    )

    val snapshot = store.contextBudget.value
    assertEquals(600, snapshot.promptTokens)
    assertEquals(1024, snapshot.reservedOutputTokens)
    assertEquals(4096, snapshot.contextLimitTokens)
    assertEquals(2472, snapshot.remainingTokens)
  }

  @Test
  fun contextBudgetSnapshot_clampsRemainingTokensAtZero() {
    store.recordContextUsage(
      promptTokens = 3000,
      reservedOutputTokens = 2000,
      contextLimitTokens = 4096,
    )

    assertEquals(0, store.contextBudget.value.remainingTokens)
  }

  @Test
  fun clear_resetsLogsMetricsAndContextBudget() {
    store.add("Request received")
    fakeNowMs = 2_000L
    store.recordInference(startedAtMs = 1_000L, firstTokenAtMs = 1_200L, generatedTokens = 16)
    store.recordContextUsage(promptTokens = 100, reservedOutputTokens = 512, contextLimitTokens = 4096)

    store.clear()

    assertTrue(store.logs.value.isEmpty())
    assertEquals(InferenceMetrics(), store.metrics.value)
    assertEquals(ContextBudgetSnapshot(), store.contextBudget.value)
  }
}
