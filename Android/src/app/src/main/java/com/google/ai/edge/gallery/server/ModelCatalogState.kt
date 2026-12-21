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

import com.google.ai.edge.gallery.data.BuiltInTaskId
import com.google.ai.edge.gallery.data.EMPTY_MODEL
import com.google.ai.edge.gallery.data.Model
import com.google.ai.edge.gallery.data.ModelDownloadStatus
import com.google.ai.edge.gallery.data.ModelDownloadStatusType
import com.google.ai.edge.gallery.data.Task
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.updateAndGet

private val CATALOG_TASK_SELECTOR_ORDER =
  listOf(
    BuiltInTaskId.LLM_CHAT,
    BuiltInTaskId.LLM_AGENT_CHAT,
    BuiltInTaskId.LLM_XR_LANGUAGE_TEACHER,
    BuiltInTaskId.SMART_ALBUM,
    BuiltInTaskId.VIDEO_MOMENT_FINDER,
    BuiltInTaskId.MP_SCRAPBOOK,
    BuiltInTaskId.DECISION_LAB,
    BuiltInTaskId.LLM_MOBILE_ACTIONS,
    BuiltInTaskId.LLM_TINY_GARDEN,
    BuiltInTaskId.LLM_PROMPT_LAB,
    BuiltInTaskId.LLM_ASK_IMAGE,
    BuiltInTaskId.LLM_ASK_AUDIO,
  )

/**
 * Process-wide singleton mirror of the model catalog, download states, active selection, text
 * input history, and config change trigger shared between `ModelManagerViewModel` and the embedded
 * Local API Remote Control plane.
 */
@Singleton
class ModelCatalogState @Inject constructor() {
  private val _tasks = MutableStateFlow<List<Task>>(emptyList())
  val tasks: StateFlow<List<Task>> = _tasks.asStateFlow()

  private val _modelDownloadStatus = MutableStateFlow<Map<String, ModelDownloadStatus>>(emptyMap())
  val modelDownloadStatus: StateFlow<Map<String, ModelDownloadStatus>> =
    _modelDownloadStatus.asStateFlow()

  private val _selectedModel = MutableStateFlow(EMPTY_MODEL)
  val selectedModel: StateFlow<Model> = _selectedModel.asStateFlow()

  private val _textInputHistory = MutableStateFlow<List<String>>(emptyList())
  val textInputHistory: StateFlow<List<String>> = _textInputHistory.asStateFlow()

  private val _configValuesUpdateTrigger = MutableStateFlow(0L)
  val configValuesUpdateTrigger: StateFlow<Long> = _configValuesUpdateTrigger.asStateFlow()

  private val _supplementaryModels = MutableStateFlow<List<Model>>(emptyList())
  val supplementaryModels: StateFlow<List<Model>> = _supplementaryModels.asStateFlow()

  @Volatile var onEnsureAllowlistLoaded: (suspend () -> Unit)? = null
  @Volatile var onTextInputHistoryCleared: (() -> Unit)? = null

  fun updateFromUiState(
    tasks: List<Task>,
    modelDownloadStatus: Map<String, ModelDownloadStatus>,
    selectedModel: Model,
    textInputHistory: List<String>,
    configValuesUpdateTrigger: Long,
    supplementaryModels: List<Model> = emptyList(),
  ) {
    _tasks.value = tasks
    _modelDownloadStatus.value = modelDownloadStatus
    _selectedModel.value = selectedModel
    _textInputHistory.value = textInputHistory
    _supplementaryModels.value = supplementaryModels
    _configValuesUpdateTrigger.updateAndGet { current ->
      maxOf(current, configValuesUpdateTrigger)
    }
  }

  /**
   * Mirrors unidirectional catalog snapshots from `ModelManagerViewModel` without clobbering
   * bidirectional fields (`selectedModel`, `textInputHistory`, `configValuesUpdateTrigger`) that
   * may have been mutated concurrently by the Remote Control API.
   */
  internal fun updateCatalogSnapshot(
    tasks: List<Task>,
    modelDownloadStatus: Map<String, ModelDownloadStatus>,
    supplementaryModels: List<Model> = emptyList(),
  ) {
    _tasks.value = tasks
    _modelDownloadStatus.value = modelDownloadStatus
    _supplementaryModels.value = supplementaryModels
  }

  fun bumpConfigValuesUpdateTrigger(): Long {
    val now = System.currentTimeMillis()
    return _configValuesUpdateTrigger.updateAndGet { current -> maxOf(now, current + 1L) }
  }

  fun updateSelectedModel(model: Model) {
    _selectedModel.value = model
  }

  fun updateTextInputHistory(history: List<String>) {
    _textInputHistory.value = history
    if (history.isEmpty()) {
      onTextInputHistoryCleared?.invoke()
    }
  }

  fun getAllModels(): List<Model> {
    val seenByName = LinkedHashMap<String, Model>()
    for (task in _tasks.value) {
      for (model in task.models) {
        seenByName.putIfAbsent(model.name, model)
      }
    }
    return seenByName.values.sortedBy { it.displayName.ifEmpty { it.name } }
  }

  fun getAllDownloadedModels(): List<Model> {
    val statuses = _modelDownloadStatus.value
    return getAllModels().filter {
      statuses[it.name]?.status == ModelDownloadStatusType.SUCCEEDED && it.isLlm
    }
  }

  fun getModelByName(name: String): Model? {
    for (task in _tasks.value) {
      for (model in task.models) {
        if (model.name == name) {
          return model
        }
      }
    }
    return _supplementaryModels.value.find { it.name == name }
  }

  fun getTaskById(id: String): Task? = _tasks.value.find { it.id == id }

  fun getTasksForModel(modelName: String): List<Task> {
    return _tasks.value
      .filter { task -> task.models.any { it.name == modelName } }
      .sortedWith(
        compareBy<Task>(
          { task ->
            CATALOG_TASK_SELECTOR_ORDER.indexOf(task.id).let { if (it >= 0) it else Int.MAX_VALUE }
          },
          { it.label.lowercase(Locale.ROOT) },
          { it.id },
        )
      )
  }

  fun isModelDownloaded(modelName: String): Boolean =
    _modelDownloadStatus.value[modelName]?.status == ModelDownloadStatusType.SUCCEEDED
}
