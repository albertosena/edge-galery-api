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

import java.time.LocalTime
import java.time.format.DateTimeFormatter
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

private const val MAX_LOG_ENTRIES = 100
private val LOG_TIME_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")

data class LocalApiLogEntry(val timestamp: String, val message: String)

data class InferenceMetrics(
  val lastTtftMs: Long? = null,
  val lastTokensPerSecond: Double? = null,
  val lastGeneratedTokens: Int = 0,
  val totalRequests: Int = 0,
)

data class ContextBudgetSnapshot(
  val promptTokens: Int = 0,
  val reservedOutputTokens: Int = 0,
  val contextLimitTokens: Int = 0,
) {
  val remainingTokens: Int
    get() = (contextLimitTokens - promptTokens - reservedOutputTokens).coerceAtLeast(0)
}

/** Stores bounded request logs, inference latency/throughput metrics, and context budget stats. */
@Singleton
class LocalApiTelemetryStore @Inject constructor() : LocalApiLogger {
  internal var clockMs: () -> Long = System::currentTimeMillis
  internal var timestampProvider: () -> String = { LocalTime.now().format(LOG_TIME_FORMATTER) }

  private val _logs = MutableStateFlow<List<LocalApiLogEntry>>(emptyList())
  val logs: StateFlow<List<LocalApiLogEntry>> = _logs.asStateFlow()

  private val _metrics = MutableStateFlow(InferenceMetrics())
  val metrics: StateFlow<InferenceMetrics> = _metrics.asStateFlow()

  private val _contextBudget = MutableStateFlow(ContextBudgetSnapshot())
  val contextBudget: StateFlow<ContextBudgetSnapshot> = _contextBudget.asStateFlow()

  override fun add(message: String) {
    val entry = LocalApiLogEntry(timestamp = timestampProvider(), message = message)
    _logs.update { current -> (current + entry).takeLast(MAX_LOG_ENTRIES) }
  }

  override fun recordInference(startedAtMs: Long, firstTokenAtMs: Long, generatedTokens: Int) {
    val nowMs = clockMs()
    val safeTokens = generatedTokens.coerceAtLeast(0)
    val ttftMs =
      if (firstTokenAtMs > 0L && firstTokenAtMs >= startedAtMs) {
        firstTokenAtMs - startedAtMs
      } else {
        null
      }

    val decodeDurationMs =
      when {
        firstTokenAtMs > 0L && nowMs > firstTokenAtMs -> nowMs - firstTokenAtMs
        nowMs > startedAtMs -> nowMs - startedAtMs
        else -> 0L
      }
    val tokensPerSecond =
      if (safeTokens > 0 && decodeDurationMs > 0L) {
        safeTokens.toDouble() / (decodeDurationMs / 1000.0)
      } else {
        null
      }

    _metrics.update { current ->
      current.copy(
        lastTtftMs = ttftMs,
        lastTokensPerSecond = tokensPerSecond,
        lastGeneratedTokens = safeTokens,
        totalRequests = current.totalRequests + 1,
      )
    }
  }

  override fun recordContextUsage(
    promptTokens: Int,
    reservedOutputTokens: Int,
    contextLimitTokens: Int,
  ) {
    _contextBudget.value =
      ContextBudgetSnapshot(
        promptTokens = promptTokens.coerceAtLeast(0),
        reservedOutputTokens = reservedOutputTokens.coerceAtLeast(0),
        contextLimitTokens = contextLimitTokens.coerceAtLeast(0),
      )
  }

  fun clear() {
    _logs.value = emptyList()
    _metrics.value = InferenceMetrics()
    _contextBudget.value = ContextBudgetSnapshot()
  }
}
