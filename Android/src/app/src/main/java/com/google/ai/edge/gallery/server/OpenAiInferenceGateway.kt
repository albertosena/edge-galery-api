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

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.google.ai.edge.gallery.data.ConfigKeys
import com.google.ai.edge.gallery.data.THOUGHT_CHANNEL
import com.google.ai.edge.gallery.ui.llmchat.LlmChatModelHelper
import com.google.ai.edge.gallery.ui.llmchat.LlmModelInstance
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.ExperimentalApi
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.MessageCallback
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine

private const val DEFAULT_CONTEXT_LIMIT_TOKENS = 4096
private const val DEFAULT_MAX_OUTPUT_TOKENS = 2048
private const val ESTIMATED_TOKENS_PER_IMAGE = 256

/** Executes OpenAI chat completion requests against the active LiteRT-LM model instance. */
@Singleton
class OpenAiInferenceGateway
@Inject
constructor(
  private val registry: ActiveModelRegistry,
  private val telemetry: LocalApiTelemetryStore,
) : InferenceGateway {

  @OptIn(ExperimentalApi::class)
  override suspend fun complete(
    request: OpenAiChatRequest,
    onDelta: ((InferenceDelta) -> Unit)?,
  ): OpenAiChatResponse {
    val model =
      registry.activeLiteRtModel()
        ?: throw OpenAiRequestException(
          message = "No LiteRT-LM model is currently loaded.",
          code = "model_not_loaded",
        )

    if (request.model != model.name) {
      throw OpenAiRequestException(
        message =
          "Requested model '${request.model}' does not match active model '${model.name}'.",
        code = "model_not_found",
      )
    }

    if (request.messages.isEmpty()) {
      throw OpenAiRequestException(
        message = "Request must contain at least one message.",
        code = "invalid_messages",
      )
    }

    val systemParts = mutableListOf<String>()
    val conversationMessages = mutableListOf<OpenAiChatMessage>()
    for (message in request.messages) {
      if (message.role.equals("system", ignoreCase = true)) {
        val text = message.extractTextOnlyOrThrow().trim()
        if (text.isNotEmpty()) {
          systemParts.add(text)
        }
      } else {
        conversationMessages.add(message)
      }
    }

    if (conversationMessages.isEmpty()) {
      throw OpenAiRequestException(
        message = "Request must contain at least one non-system message.",
        code = "invalid_messages",
      )
    }

    val finalUserMessage = conversationMessages.last()
    if (!finalUserMessage.role.equals("user", ignoreCase = true)) {
      throw OpenAiRequestException(
        message = "The final message must have role 'user'.",
        code = "invalid_messages",
      )
    }

    val historyMessages = conversationMessages.dropLast(1)
    val initialMessages = mutableListOf<Message>()
    var promptTokens = 0

    val systemPrompt = systemParts.joinToString("\n\n").takeIf { it.isNotBlank() }
    if (systemPrompt != null) {
      promptTokens += estimateTokenCount(systemPrompt)
    }

    for (historyMessage in historyMessages) {
      val text = historyMessage.extractTextOnlyOrThrow()
      promptTokens += estimateTokenCount(text)
      when {
        historyMessage.role.equals("user", ignoreCase = true) -> {
          initialMessages.add(Message.user(text))
        }
        historyMessage.role.equals("assistant", ignoreCase = true) -> {
          initialMessages.add(Message.model(text))
        }
        else -> {
          throw OpenAiRequestException(
            message =
              "Unsupported role '${historyMessage.role}' in conversation history. Only 'user' and 'assistant' are supported.",
            code = "invalid_messages",
          )
        }
      }
    }

    val userText = finalUserMessage.extractTextContent()
    val imageDataUrls = finalUserMessage.extractImageDataUrls()
    if (userText.isBlank() && imageDataUrls.isEmpty()) {
      throw OpenAiRequestException(
        message = "The final user message must contain non-empty text or an image.",
        code = "invalid_messages",
      )
    }

    if (imageDataUrls.isNotEmpty() && !model.supportImage) {
      throw OpenAiRequestException(
        message = "Active model '${model.name}' does not support image inputs.",
        code = "unsupported_modality",
      )
    }

    val userContents = mutableListOf<Content>()
    for (dataUrl in imageDataUrls) {
      val decoded = decodeBase64DataUrl(dataUrl)
      val pngBytes = reencodeToPng(decoded.bytes)
      userContents.add(Content.ImageBytes(pngBytes))
    }
    if (userText.isNotBlank()) {
      userContents.add(Content.Text(userText))
    }

    promptTokens += estimateTokenCount(userText) + (imageDataUrls.size * ESTIMATED_TOKENS_PER_IMAGE)

    val contextLimitTokens =
      model
        .getIntConfigValue(
          key = ConfigKeys.MAX_TOKENS,
          defaultValue = DEFAULT_CONTEXT_LIMIT_TOKENS,
        )
        .coerceAtLeast(1)
    val configuredMaxOutputTokens =
      model
        .getIntConfigValue(
          key = ConfigKeys.MAX_OUTPUT_TOKENS,
          defaultValue = DEFAULT_MAX_OUTPUT_TOKENS,
        )
        .coerceAtLeast(1)

    if (promptTokens >= contextLimitTokens) {
      throw OpenAiRequestException(
        message =
          "Prompt token estimate ($promptTokens) exceeds context limit ($contextLimitTokens).",
        code = "context_length_exceeded",
      )
    }

    val availableOutputTokens = (contextLimitTokens - promptTokens).coerceAtLeast(1)
    val requestedMaxOutputTokens = request.maxTokens?.takeIf { it > 0 } ?: configuredMaxOutputTokens
    val reservedOutputTokens = requestedMaxOutputTokens.coerceAtMost(availableOutputTokens)

    telemetry.recordContextUsage(
      promptTokens = promptTokens,
      reservedOutputTokens = reservedOutputTokens,
      contextLimitTokens = contextLimitTokens,
    )

    val startedAtMs = System.currentTimeMillis()
    val result =
      ConversationExecutionGate.withExclusiveConversation {
        val currentModel =
          registry.activeLiteRtModel()
            ?: throw OpenAiRequestException(
              message = "No LiteRT-LM model is currently loaded.",
              code = "model_not_loaded",
            )
        val instance =
          currentModel.instance as? LlmModelInstance
            ?: throw OpenAiRequestException(
              message = "Active model '${currentModel.name}' is not initialized.",
              code = "model_not_loaded",
            )

        LlmChatModelHelper.resetConversationOrThrow(
          model = currentModel,
          supportImage = currentModel.supportImage,
          supportAudio = currentModel.supportAudio,
          systemInstruction = systemPrompt?.let { Contents.of(it) },
          initialMessages = initialMessages,
        )

        val conversation = instance.requireConversation()
        val enableThinking =
          request.exposeThinking &&
            currentModel.getBooleanConfigValue(
              key = ConfigKeys.ENABLE_THINKING,
              defaultValue = false,
            )
        val extraContext: Map<String, Any> = mapOf("enable_thinking" to enableThinking)

        suspendCancellableCoroutine<InferenceResult> { continuation ->
          val contentBuilder = StringBuilder()
          val thinkingBuilder = StringBuilder()
          val firstTokenAtMs = AtomicLong(0L)

          continuation.invokeOnCancellation {
            synchronized(instance.conversationLock) { runCatching { conversation.cancelProcess() } }
          }

          conversation.sendMessageAsync(
            Contents.of(userContents),
            object : MessageCallback {
              override fun onMessage(message: Message) {
                val text = message.toString()
                val thinking =
                  if (enableThinking) {
                    message.channels[THOUGHT_CHANNEL]
                  } else {
                    null
                  }

                val hasText = text.isNotEmpty()
                val hasThinking = !thinking.isNullOrEmpty()
                if (!hasText && !hasThinking) return

                firstTokenAtMs.compareAndSet(0L, System.currentTimeMillis())
                if (hasText) {
                  contentBuilder.append(text)
                }
                if (hasThinking) {
                  thinkingBuilder.append(thinking)
                }

                onDelta?.invoke(
                  InferenceDelta(
                    content = text.takeIf { it.isNotEmpty() },
                    reasoningContent = thinking?.takeIf { it.isNotEmpty() },
                  )
                )
              }

              override fun onDone() {
                if (continuation.isActive) {
                  val reasoning =
                    if (enableThinking) {
                      thinkingBuilder.toString().takeIf { it.isNotBlank() }
                    } else {
                      null
                    }
                  continuation.resume(
                    InferenceResult(
                      content = contentBuilder.toString(),
                      reasoningContent = reasoning,
                      firstTokenAtMs = firstTokenAtMs.get(),
                    )
                  )
                }
              }

              override fun onError(throwable: Throwable) {
                if (continuation.isActive) {
                  continuation.resumeWithException(throwable)
                }
              }
            },
            extraContext,
            maxOutputToken = reservedOutputTokens,
          )
        }
      }

    val completionTokens =
      estimateTokenCount(result.content) + estimateTokenCount(result.reasoningContent.orEmpty())
    telemetry.recordInference(
      startedAtMs = startedAtMs,
      firstTokenAtMs = result.firstTokenAtMs,
      generatedTokens = completionTokens,
    )

    return OpenAiChatResponse(
      id = "chatcmpl-${UUID.randomUUID().toString().replace("-", "").take(24)}",
      created = System.currentTimeMillis() / 1000L,
      model = model.name,
      choices =
        listOf(
          OpenAiChoice(
            index = 0,
            message =
              OpenAiAssistantMessage(
                role = "assistant",
                content = result.content,
                reasoningContent = result.reasoningContent,
              ),
            finishReason = "stop",
          )
        ),
      usage =
        OpenAiUsage(
          promptTokens = promptTokens,
          completionTokens = completionTokens,
          totalTokens = promptTokens + completionTokens,
        ),
    )
  }

  private fun reencodeToPng(rawBytes: ByteArray): ByteArray {
    val bitmap =
      BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size)
        ?: throw OpenAiRequestException(
          message = "Unable to decode image bytes.",
          code = "invalid_image",
        )
    return try {
      ByteArrayOutputStream().use { output ->
        if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) {
          throw OpenAiRequestException(
            message = "Failed to encode image to PNG.",
            code = "invalid_image",
          )
        }
        output.toByteArray()
      }
    } finally {
      bitmap.recycle()
    }
  }

  private data class InferenceResult(
    val content: String,
    val reasoningContent: String?,
    val firstTokenAtMs: Long,
  )
}
