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

import com.google.ai.edge.gallery.customtasks.common.CustomTask
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Single Hilt injection point for the unscoped `@IntoSet CustomTask` multibinding so UI
 * ViewModels and background server controllers share the exact same [CustomTask], `Task`, and
 * `Model` object instances.
 */
@Singleton
class CustomTaskRegistry
@Inject
constructor(
  val customTasks: Set<@JvmSuppressWildcards CustomTask>,
) {
  fun getActiveCustomTasks(): List<CustomTask> = customTasks.toList()

  fun getCustomTaskByTaskId(id: String): CustomTask? = customTasks.find { it.task.id == id }
}
