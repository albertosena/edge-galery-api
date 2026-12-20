/*
 * Copyright 2025 Google LLC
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

import java.util.Base64
import kotlin.math.ceil
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

const val MAX_IMAGE_BYTES = 8 * 1024 * 1024

@Serializable
data class HealthResponse(
  val status: String = "ok",
  val server: String = "ai-edge-gallery",
  @SerialName("model_loaded") val modelLoaded: Boolean,
  val model: String?,
)

@Serializable
data class OpenAiModel(
  val id: String,
  @SerialName("object") val objectType: String = "model",
  val created: Long = 0L,
  @SerialName("owned_by") val ownedBy: String = "local",
)

@Serializable
data class OpenAiModelList(
  @SerialName("object") val objectType: String = "list",
  val data: List<OpenAiModel>,
)

@Serializable
data class OpenAiChatMessage(
  val role: String,
  val content: JsonElement,
)

@Serializable
data class OpenAiChatRequest(
  val model: String,
  val messages: List<OpenAiChatMessage>,
  val stream: Boolean = false,
  val temperature: Double? = null,
  @SerialName("top_p") val topP: Double? = null,
  @SerialName("max_tokens") val maxTokens: Int? = null,
  @SerialName("expose_thinking") val exposeThinking: Boolean = true,
)

@Serializable
data class OpenAiAssistantMessage(
  val role: String = "assistant",
  val content: String,
  @SerialName("reasoning_content") val reasoningContent: String? = null,
)

@Serializable
data class OpenAiChoice(
  val index: Int = 0,
  val message: OpenAiAssistantMessage,
  @SerialName("finish_reason") val finishReason: String = "stop",
)

@Serializable
data class OpenAiUsage(
  @SerialName("prompt_tokens") val promptTokens: Int = 0,
  @SerialName("completion_tokens") val completionTokens: Int = 0,
  @SerialName("total_tokens") val totalTokens: Int = 0,
)

@Serializable
data class OpenAiChatResponse(
  val id: String,
  @SerialName("object") val objectType: String = "chat.completion",
  val created: Long,
  val model: String,
  val choices: List<OpenAiChoice>,
  val usage: OpenAiUsage = OpenAiUsage(),
)

@Serializable
data class OpenAiDelta(
  val role: String? = null,
  val content: String? = null,
  @SerialName("reasoning_content") val reasoningContent: String? = null,
)

@Serializable
data class OpenAiChunkChoice(
  val index: Int = 0,
  val delta: OpenAiDelta,
  @SerialName("finish_reason") val finishReason: String? = null,
)

@Serializable
data class OpenAiChatChunk(
  val id: String,
  @SerialName("object") val objectType: String = "chat.completion.chunk",
  val created: Long,
  val model: String,
  val choices: List<OpenAiChunkChoice>,
)

@Serializable
data class OpenAiError(
  val message: String,
  val type: String = "invalid_request_error",
  val param: String? = null,
  val code: String? = null,
)

@Serializable
data class OpenAiErrorBody(
  val error: OpenAiError,
)

data class InferenceDelta(
  val content: String? = null,
  val reasoningContent: String? = null,
)

class OpenAiRequestException(
  message: String,
  val code: String,
) : IllegalArgumentException(message)

data class DecodedImageData(
  val mimeType: String,
  val bytes: ByteArray,
) {
  override fun equals(other: Any?): Boolean {
    if (this === other) return true
    if (other !is DecodedImageData) return false
    return mimeType == other.mimeType && bytes.contentEquals(other.bytes)
  }

  override fun hashCode(): Int {
    var result = mimeType.hashCode()
    result = 31 * result + bytes.contentHashCode()
    return result
  }
}

interface ActiveModelProvider {
  fun activeModelName(): String?
}

interface InferenceGateway {
  suspend fun complete(
    request: OpenAiChatRequest,
    onDelta: ((InferenceDelta) -> Unit)? = null,
  ): OpenAiChatResponse
}

interface LocalApiLogger {
  fun add(message: String)

  fun recordInference(startedAtMs: Long, firstTokenAtMs: Long, generatedTokens: Int)

  fun recordContextUsage(promptTokens: Int, reservedOutputTokens: Int, contextLimitTokens: Int)
}

private val DATA_URL_REGEX =
  Regex("^data:(image/(?:jpeg|png|webp));base64,(.*)$", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))

private val WHITESPACE_REGEX = Regex("\\s+")

fun OpenAiChatMessage.extractTextContent(): String {
  return when (val element = content) {
    is JsonNull -> ""
    is JsonPrimitive -> element.content
    is JsonArray -> {
      val parts = buildList {
        for (item in element) {
          when (item) {
            is JsonPrimitive -> {
              if (item !is JsonNull && item.content.isNotEmpty()) {
                add(item.content)
              }
            }
            is JsonObject -> {
              val type = item["type"]?.jsonPrimitive?.contentOrNull
              if (type == "text") {
                val text = item["text"]?.jsonPrimitive?.contentOrNull
                if (!text.isNullOrEmpty()) {
                  add(text)
                }
              }
            }
            else -> Unit
          }
        }
      }
      parts.joinToString("\n")
    }
    else -> ""
  }
}

fun OpenAiChatMessage.extractImageDataUrls(): List<String> {
  val array = content as? JsonArray ?: return emptyList()
  return buildList {
    for (item in array) {
      val obj = item as? JsonObject ?: continue
      val type = obj["type"]?.jsonPrimitive?.contentOrNull
      if (type != "image_url") continue
      val imageUrlElement = obj["image_url"] ?: continue
      val url = when (imageUrlElement) {
        is JsonObject -> imageUrlElement["url"]?.jsonPrimitive?.contentOrNull
        is JsonPrimitive -> imageUrlElement.contentOrNull
        else -> null
      }
      if (!url.isNullOrBlank()) {
        add(url)
      }
    }
  }
}

fun OpenAiChatMessage.extractTextOnlyOrThrow(): String {
  val hasImagePart =
    extractImageDataUrls().isNotEmpty() ||
      (content as? JsonArray)?.any { item ->
        (item as? JsonObject)?.get("type")?.jsonPrimitive?.contentOrNull == "image_url"
      } == true
  if (hasImagePart) {
    throw OpenAiRequestException(
      message = "Image content is not allowed in this message.",
      code = "invalid_messages",
    )
  }
  return extractTextContent()
}

fun decodeBase64DataUrl(
  dataUrl: String,
  maxBytes: Int = MAX_IMAGE_BYTES,
): DecodedImageData {
  val match = DATA_URL_REGEX.matchEntire(dataUrl.trim())
    ?: throw OpenAiRequestException(
      message = "Image must be a base64 data URL with mime type image/jpeg, image/png, or image/webp.",
      code = "invalid_image",
    )

  val mimeType = match.groupValues[1].lowercase()
  val cleanedBase64 = match.groupValues[2].replace(WHITESPACE_REGEX, "")
  if (cleanedBase64.isEmpty()) {
    throw OpenAiRequestException(
      message = "Image base64 payload is empty.",
      code = "invalid_image",
    )
  }

  val decoded = try {
    Base64.getDecoder().decode(cleanedBase64)
  } catch (_: IllegalArgumentException) {
    throw OpenAiRequestException(
      message = "Image payload is not valid base64.",
      code = "invalid_image",
    )
  }

  if (decoded.isEmpty()) {
    throw OpenAiRequestException(
      message = "Decoded image payload is empty.",
      code = "invalid_image",
    )
  }

  if (decoded.size > maxBytes) {
    throw OpenAiRequestException(
      message = "Image size (${decoded.size} bytes) exceeds maximum allowed size ($maxBytes bytes).",
      code = "image_too_large",
    )
  }

  return DecodedImageData(mimeType = mimeType, bytes = decoded)
}

fun estimateTokenCount(text: String): Int {
  val trimmed = text.trim()
  if (trimmed.isEmpty()) return 0
  return maxOf(1, ceil(trimmed.length / 3.5).toInt())
}
