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

import android.content.Context
import android.util.Log
import com.google.ai.edge.gallery.common.SystemPromptHelper
import com.google.ai.edge.gallery.data.BuiltInTaskId
import com.google.ai.edge.gallery.data.Model
import com.google.ai.edge.gallery.data.SystemPromptRepository
import com.google.ai.edge.gallery.data.Task
import com.google.ai.edge.gallery.data.markInitializationFailed
import com.google.ai.edge.gallery.data.markInitializationStarted
import com.google.ai.edge.gallery.data.markInitialized
import com.google.ai.edge.gallery.data.resetInitialization
import com.google.ai.edge.gallery.di.ApplicationScope
import com.google.ai.edge.gallery.di.IoDispatcher
import com.google.ai.edge.gallery.ui.llmchat.LlmChatModelHelper
import com.google.ai.edge.gallery.ui.llmchat.LlmModelInstance
import com.google.ai.edge.litertlm.Contents
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private const val TAG = "ModelRuntimeController"
private const val CLEANUP_TIMEOUT_MS = 10_000L

class ModelRuntimeBusyException(message: String) : IllegalStateException(message)

/**
 * Serializes model initialization, switching, reloading, unloading, and deferred cleanup across
 * the UI and the Local API Server so native LiteRT-LM engines never overlap in memory or race
 * against active inference turns.
 */
@Singleton
class ModelRuntimeController
@Inject
constructor(
  @ApplicationContext private val context: Context,
  private val customTaskRegistry: CustomTaskRegistry,
  private val catalogState: ModelCatalogState,
  private val activeModelRegistry: ActiveModelRegistry,
  private val localApiController: LocalApiController,
  private val systemPromptRepository: SystemPromptRepository,
  @ApplicationScope private val applicationScope: CoroutineScope,
  @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {
  private val lifecycleMutex = Mutex()
  private val activeModelAndTask = AtomicReference<Pair<Model, Task>?>(null)
  private val deferredCleanups = ConcurrentHashMap<String, Pair<Model, Task>>()

  private val _loading = MutableStateFlow(false)
  val loading: StateFlow<Boolean> = _loading.asStateFlow()

  private val _activeTaskId = MutableStateFlow<String?>(null)
  val activeTaskId: StateFlow<String?> = _activeTaskId.asStateFlow()

  init {
    localApiController.addOnServerStoppedListener { previouslyActiveModel ->
      val deferredEntry = previouslyActiveModel?.let { deferredCleanups.remove(it.name) }
      if (deferredEntry != null) {
        val (deferredModel, deferredTask) = deferredEntry
        applicationScope.launch(ioDispatcher) {
          Log.d(
            TAG,
            "Executing deferred cleanup for '${deferredModel.name}' after Local API server stopped.",
          )
          cleanupModelNow(deferredModel, deferredTask)
        }
      } else if (previouslyActiveModel != null) {
        val currentActive = activeModelAndTask.get()
        if (currentActive?.first?.name == previouslyActiveModel.name) {
          activeModelAndTask.compareAndSet(currentActive, null)
          _activeTaskId.value = null
        }
      }
    }
  }

  fun markDeferredCleanup(model: Model, task: Task) {
    deferredCleanups[model.name] = model to task
  }

  fun clearDeferredCleanup(modelName: String) {
    deferredCleanups.remove(modelName)
  }

  fun hasDeferredCleanup(modelName: String): Boolean = deferredCleanups.containsKey(modelName)

  suspend fun loadModel(
    model: Model,
    task: Task? = null,
    force: Boolean = false,
    failIfBusy: Boolean = false,
  ): Result<Model> {
    return try {
      withLifecycleLock(failIfBusy = failIfBusy) {
        val resolvedTask =
          task
            ?: catalogState.getTasksForModel(model.name).firstOrNull()
            ?: catalogState.getTaskById(BuiltInTaskId.LLM_CHAT)
            ?: customTaskRegistry.getCustomTaskByTaskId(BuiltInTaskId.LLM_CHAT)?.task
            ?: return@withLifecycleLock Result.failure(
              IllegalStateException("No compatible task found to initialize model '${model.name}'.")
            )
        val customTask =
          customTaskRegistry.getCustomTaskByTaskId(resolvedTask.id)
            ?: return@withLifecycleLock Result.failure(
              IllegalStateException("CustomTask not registered for task '${resolvedTask.id}'.")
            )

        val currentActive = activeModelRegistry.activeLiteRtModel()
        val existingInstance = model.instance
        val visionSatisfied =
          existingInstance !is LlmModelInstance ||
            !resolvedTask.isVisionEnabled(model) ||
            existingInstance.hasVisionBackend

        if (!force && currentActive?.name == model.name && existingInstance != null && visionSatisfied) {
          activeModelAndTask.set(model to resolvedTask)
          _activeTaskId.value = resolvedTask.id
          catalogState.updateSelectedModel(model)
          clearDeferredCleanup(model.name)
          return@withLifecycleLock Result.success(model)
        }

        _loading.value = true
        try {
          // Hold ConversationExecutionGate while draining in-flight turns and tearing down any
          // previously loaded engine so we never double-allocate native model weights (OOM) or
          // close an engine mid-generation. Release the gate before initializeModelFn because
          // DefaultAgentRuntimeExecutor -> DefaultLlmSessionManager.resetSession acquires
          // ConversationExecutionGate internally (non-reentrant Mutex).
          ConversationExecutionGate.withExclusiveConversation {
            val previousActive =
              activeModelRegistry.activeLiteRtModel() ?: activeModelAndTask.get()?.first
            if (previousActive != null && previousActive.name != model.name) {
              val previousTask = activeModelAndTask.get()?.second
              cleanUpModelUnderGates(previousActive, previousTask)
            }
            if (force || model.instance == null || !visionSatisfied) {
              if (model.instance != null) {
                cleanUpModelUnderGates(model, resolvedTask)
              } else {
                activeModelRegistry.setActiveModel(null)
                activeModelAndTask.set(null)
                _activeTaskId.value = null
              }
            }
          }

          if (!force && model.instance != null && visionSatisfied) {
            model.markInitialized()
            activeModelRegistry.setActiveModel(model)
            activeModelAndTask.set(model to resolvedTask)
            _activeTaskId.value = resolvedTask.id
            catalogState.updateSelectedModel(model)
            clearDeferredCleanup(model.name)
            return@withLifecycleLock Result.success(model)
          }

          val effectiveSystemPrompt =
            SystemPromptHelper.getEffectiveSystemPrompt(systemPromptRepository, resolvedTask)
          val systemInstruction =
            effectiveSystemPrompt.takeIf { it.isNotEmpty() }?.let { Contents.of(it) }

          model.markInitializationStarted()
          val errorMessage =
            withContext(ioDispatcher) {
              suspendCancellableCoroutine<String> { continuation ->
                val resumed = AtomicBoolean(false)
                try {
                  customTask.initializeModelFn(
                    context = context,
                    coroutineScope = applicationScope,
                    model = model,
                    systemInstruction = systemInstruction,
                    onDone = { error ->
                      if (resumed.compareAndSet(false, true) && continuation.isActive) {
                        continuation.resume(error)
                      }
                    },
                  )
                } catch (e: CancellationException) {
                  throw e
                } catch (e: Exception) {
                  if (resumed.compareAndSet(false, true) && continuation.isActive) {
                    continuation.resume(e.message ?: "Model initialization failed unexpectedly.")
                  }
                }
              }
            }

          if (errorMessage.isNotEmpty() || model.instance == null) {
            val failureMessage =
              errorMessage.ifEmpty {
                "Model '${model.name}' finished initialization without a live runtime instance."
              }
            model.markInitializationFailed(failureMessage)
            return@withLifecycleLock Result.failure(IllegalStateException(failureMessage))
          }

          model.markInitialized()
          activeModelRegistry.setActiveModel(model)
          activeModelAndTask.set(model to resolvedTask)
          _activeTaskId.value = resolvedTask.id
          catalogState.updateSelectedModel(model)
          clearDeferredCleanup(model.name)
          Result.success(model)
        } finally {
          _loading.value = false
        }
      }
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      Result.failure(e)
    }
  }

  suspend fun unloadActiveModel(failIfBusy: Boolean = false): Result<String?> {
    return try {
      withLifecycleLock(failIfBusy = failIfBusy) {
        val currentPair = activeModelAndTask.get()
        val activeModel = activeModelRegistry.activeLiteRtModel() ?: currentPair?.first
        val activeTask = currentPair?.second
        if (activeModel == null) {
          activeModelRegistry.setActiveModel(null)
          activeModelAndTask.set(null)
          _activeTaskId.value = null
          return@withLifecycleLock Result.success(null)
        }
        _loading.value = true
        try {
          ConversationExecutionGate.withExclusiveConversation {
            cleanUpModelUnderGates(activeModel, activeTask)
          }
          Result.success(activeModel.name)
        } finally {
          _loading.value = false
        }
      }
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      Result.failure(e)
    }
  }

  suspend fun reloadActiveModel(failIfBusy: Boolean = false): Result<Model> {
    val currentPair = activeModelAndTask.get()
    val currentActive =
      activeModelRegistry.activeLiteRtModel()
        ?: currentPair?.first
        ?: return Result.failure(IllegalStateException("No active model is currently loaded."))
    return loadModel(
      model = currentActive,
      task = currentPair?.second,
      force = true,
      failIfBusy = failIfBusy,
    )
  }

  suspend fun cleanupModelNow(model: Model, task: Task) {
    lifecycleMutex.withLock {
      ConversationExecutionGate.withExclusiveConversation {
        cleanUpModelUnderGates(model = model, task = task)
      }
    }
  }

  private suspend fun <T> withLifecycleLock(failIfBusy: Boolean, block: suspend () -> T): T {
    if (failIfBusy) {
      if (!lifecycleMutex.tryLock()) {
        throw ModelRuntimeBusyException(
          "Another model load, reload, or unload operation is already in progress."
        )
      }
      return try {
        block()
      } finally {
        lifecycleMutex.unlock()
      }
    }
    return lifecycleMutex.withLock { block() }
  }

  private suspend fun cleanUpModelUnderGates(model: Model, task: Task?) {
    if (activeModelRegistry.activeLiteRtModel()?.name == model.name) {
      activeModelRegistry.setActiveModel(null)
    }
    val currentPair = activeModelAndTask.get()
    if (currentPair?.first?.name == model.name) {
      activeModelAndTask.compareAndSet(currentPair, null)
      _activeTaskId.value = null
    }
    deferredCleanups.remove(model.name)

    if (model.instance == null && !model.initializing) {
      return
    }

    val customTask =
      task?.let { customTaskRegistry.getCustomTaskByTaskId(it.id) }
        ?: catalogState.getTasksForModel(model.name).firstNotNullOfOrNull {
          customTaskRegistry.getCustomTaskByTaskId(it.id)
        }
        ?: customTaskRegistry.getCustomTaskByTaskId(BuiltInTaskId.LLM_CHAT)

    if (customTask != null) {
      withTimeoutOrNull(CLEANUP_TIMEOUT_MS) {
        suspendCancellableCoroutine<Unit> { continuation ->
          val resumed = AtomicBoolean(false)
          try {
            customTask.cleanUpModelFn(
              context = context,
              coroutineScope = applicationScope,
              model = model,
              onDone = {
                if (resumed.compareAndSet(false, true) && continuation.isActive) {
                  continuation.resume(Unit)
                }
              },
            )
          } catch (e: CancellationException) {
            throw e
          } catch (e: Exception) {
            Log.w(TAG, "cleanUpModelFn threw for '${model.name}': ${e.message}", e)
            if (resumed.compareAndSet(false, true) && continuation.isActive) {
              continuation.resume(Unit)
            }
          }
        }
      }
    }

    // Defensive fallback if the task executor held a different session (or none): guarantee any
    // remaining LiteRT-LM engine on this model is closed so native GPU/CPU memory cannot leak.
    if (model.instance is LlmModelInstance) {
      withContext(ioDispatcher) { LlmChatModelHelper.cleanUp(model = model, onDone = {}) }
    }
    if (model.instance != null) {
      model.resetInitialization()
    }
  }
}
