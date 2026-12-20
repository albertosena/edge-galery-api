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

import com.google.ai.edge.gallery.data.Model
import com.google.ai.edge.gallery.ui.llmchat.LlmModelInstance
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Tracks the currently active initialized LiteRT-LM model exposed to the local OpenAI API. */
@Singleton
class ActiveModelRegistry @Inject constructor() : ActiveModelProvider {
  @Volatile private var activeModel: Model? = null

  private val _activeModelNameFlow = MutableStateFlow<String?>(null)
  val activeModelNameFlow: StateFlow<String?> = _activeModelNameFlow.asStateFlow()

  fun setActiveModel(model: Model?) {
    activeModel = model
    _activeModelNameFlow.value = activeLiteRtModel()?.name
  }

  fun activeLiteRtModel(): Model? {
    val model = activeModel ?: return null
    return if (model.instance is LlmModelInstance) model else null
  }

  override fun activeModelName(): String? = activeLiteRtModel()?.name
}
