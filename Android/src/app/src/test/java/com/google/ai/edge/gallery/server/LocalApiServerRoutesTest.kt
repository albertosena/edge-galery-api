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

import io.ktor.client.request.get
import io.ktor.client.request.options
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalSerializationApi::class)
class LocalApiServerRoutesTest {

  private val json = Json {
    encodeDefaults = true
    ignoreUnknownKeys = true
    explicitNulls = false
  }

  private class FakeActiveModelProvider(private var modelName: String?) : ActiveModelProvider {
    override fun activeModelName(): String? = modelName
  }

  private class FakeLogger : LocalApiLogger {
    val messages = mutableListOf<String>()
    val recordedInferences = mutableListOf<Triple<Long, Long, Int>>()
    val recordedContextUsages = mutableListOf<Triple<Int, Int, Int>>()

    override fun add(message: String) {
      messages.add(message)
    }

    override fun recordInference(startedAtMs: Long, firstTokenAtMs: Long, generatedTokens: Int) {
      recordedInferences.add(Triple(startedAtMs, firstTokenAtMs, generatedTokens))
    }

    override fun recordContextUsage(
      promptTokens: Int,
      reservedOutputTokens: Int,
      contextLimitTokens: Int,
    ) {
      recordedContextUsages.add(Triple(promptTokens, reservedOutputTokens, contextLimitTokens))
    }
  }

  private class FakeInferenceGateway(
    private val handler: suspend (OpenAiChatRequest, ((InferenceDelta) -> Unit)?) -> OpenAiChatResponse,
  ) : InferenceGateway {
    override suspend fun complete(
      request: OpenAiChatRequest,
      onDelta: ((InferenceDelta) -> Unit)?,
    ): OpenAiChatResponse = handler(request, onDelta)
  }

  @Test
  fun healthEndpoint_returnsModelLoadedFalseWhenNoActiveModel() = testApplication {
    val logger = FakeLogger()
    application {
      localApiModule(
        activeModelProvider = FakeActiveModelProvider(null),
        inferenceGateway = FakeInferenceGateway { _, _ -> error("unused") },
        logger = logger,
      )
    }

    val response = client.get("/health")
    assertEquals(HttpStatusCode.OK, response.status)
    val body = json.decodeFromString(HealthResponse.serializer(), response.bodyAsText())
    assertEquals("ok", body.status)
    assertEquals("ai-edge-gallery", body.server)
    assertFalse(body.modelLoaded)
    assertNull(body.model)
  }

  @Test
  fun healthEndpoint_returnsActiveModelWhenLoaded() = testApplication {
    val logger = FakeLogger()
    application {
      localApiModule(
        activeModelProvider = FakeActiveModelProvider("gemma-3n-e2b"),
        inferenceGateway = FakeInferenceGateway { _, _ -> error("unused") },
        logger = logger,
      )
    }

    val response = client.get("/health")
    assertEquals(HttpStatusCode.OK, response.status)
    val body = json.decodeFromString(HealthResponse.serializer(), response.bodyAsText())
    assertTrue(body.modelLoaded)
    assertEquals("gemma-3n-e2b", body.model)
  }

  @Test
  fun modelsEndpoint_returnsEmptyListOrActiveModel() = testApplication {
    val logger = FakeLogger()
    application {
      localApiModule(
        activeModelProvider = FakeActiveModelProvider("gemma-3n-e4b"),
        inferenceGateway = FakeInferenceGateway { _, _ -> error("unused") },
        logger = logger,
      )
    }

    val response = client.get("/v1/models")
    assertEquals(HttpStatusCode.OK, response.status)
    val body = json.decodeFromString(OpenAiModelList.serializer(), response.bodyAsText())
    assertEquals("list", body.objectType)
    assertEquals(1, body.data.size)
    assertEquals("gemma-3n-e4b", body.data.single().id)
    assertEquals("local", body.data.single().ownedBy)
  }

  @Test
  fun modelsEndpoint_returnsEmptyListWhenNoModelLoaded() = testApplication {
    application {
      localApiModule(
        activeModelProvider = FakeActiveModelProvider(null),
        inferenceGateway = FakeInferenceGateway { _, _ -> error("unused") },
        logger = FakeLogger(),
      )
    }

    val response = client.get("/v1/models")
    assertEquals(HttpStatusCode.OK, response.status)
    val body = json.decodeFromString(OpenAiModelList.serializer(), response.bodyAsText())
    assertTrue(body.data.isEmpty())
  }

  @Test
  fun chatCompletions_nonStreamingReturnsResponseAndRecordsMetrics() = testApplication {
    val logger = FakeLogger()
    application {
      localApiModule(
        activeModelProvider = FakeActiveModelProvider("gemma-3n"),
        inferenceGateway = FakeInferenceGateway { req, onDelta ->
          onDelta?.invoke(InferenceDelta(reasoningContent = "thinking..."))
          onDelta?.invoke(InferenceDelta(content = "Hello!"))
          OpenAiChatResponse(
            id = "chatcmpl-123",
            created = 1700000000L,
            model = req.model,
            choices = listOf(
              OpenAiChoice(
                message = OpenAiAssistantMessage(
                  content = "Hello!",
                  reasoningContent = "thinking...",
                )
              )
            ),
            usage = OpenAiUsage(promptTokens = 5, completionTokens = 7, totalTokens = 12),
          )
        },
        logger = logger,
      )
    }

    val response = client.post("/v1/chat/completions") {
      contentType(ContentType.Application.Json)
      setBody(
        """
        {
          "model": "gemma-3n",
          "messages": [{"role": "user", "content": "Hi"}],
          "stream": false
        }
        """.trimIndent()
      )
    }

    assertEquals(HttpStatusCode.OK, response.status)
    val body = json.decodeFromString(OpenAiChatResponse.serializer(), response.bodyAsText())
    assertEquals("chatcmpl-123", body.id)
    assertEquals("Hello!", body.choices.single().message.content)
    assertEquals("thinking...", body.choices.single().message.reasoningContent)
    assertEquals(1, logger.recordedInferences.size)
    assertEquals(7, logger.recordedInferences.single().third)
  }

  @Test
  fun chatCompletions_nonStreamingHidesReasoningWhenExposeThinkingIsFalse() = testApplication {
    application {
      localApiModule(
        activeModelProvider = FakeActiveModelProvider("gemma-3n"),
        inferenceGateway = FakeInferenceGateway { req, _ ->
          OpenAiChatResponse(
            id = "chatcmpl-124",
            created = 1700000000L,
            model = req.model,
            choices = listOf(
              OpenAiChoice(
                message = OpenAiAssistantMessage(
                  content = "Final answer",
                  reasoningContent = "secret reasoning",
                )
              )
            ),
          )
        },
        logger = FakeLogger(),
      )
    }

    val response = client.post("/v1/chat/completions") {
      contentType(ContentType.Application.Json)
      setBody(
        """
        {
          "model": "gemma-3n",
          "messages": [{"role": "user", "content": "Hi"}],
          "stream": false,
          "expose_thinking": false
        }
        """.trimIndent()
      )
    }

    assertEquals(HttpStatusCode.OK, response.status)
    val body = json.decodeFromString(OpenAiChatResponse.serializer(), response.bodyAsText())
    assertEquals("Final answer", body.choices.single().message.content)
    assertNull(body.choices.single().message.reasoningContent)
  }

  @Test
  fun chatCompletions_streamingEmitsSseChunksWithReasoningAndDone() = testApplication {
    val logger = FakeLogger()
    application {
      localApiModule(
        activeModelProvider = FakeActiveModelProvider("gemma-3n"),
        inferenceGateway = FakeInferenceGateway { req, onDelta ->
          onDelta?.invoke(InferenceDelta(reasoningContent = "step 1"))
          onDelta?.invoke(InferenceDelta(content = "Hello "))
          onDelta?.invoke(InferenceDelta(content = "world"))
          OpenAiChatResponse(
            id = "chatcmpl-stream-1",
            created = 1700000000L,
            model = req.model,
            choices = listOf(
              OpenAiChoice(
                message = OpenAiAssistantMessage(
                  content = "Hello world",
                  reasoningContent = "step 1",
                )
              )
            ),
            usage = OpenAiUsage(promptTokens = 4, completionTokens = 6, totalTokens = 10),
          )
        },
        logger = logger,
      )
    }

    val response = client.post("/v1/chat/completions") {
      contentType(ContentType.Application.Json)
      setBody(
        """
        {
          "model": "gemma-3n",
          "messages": [{"role": "user", "content": "Say hi"}],
          "stream": true,
          "expose_thinking": true
        }
        """.trimIndent()
      )
    }

    assertEquals(HttpStatusCode.OK, response.status)
    assertTrue(response.contentType()?.match(ContentType.Text.EventStream) == true)

    val dataLines = response.bodyAsText()
      .lines()
      .filter { it.startsWith("data: ") }
      .map { it.removePrefix("data: ") }

    assertEquals("[DONE]", dataLines.last())
    val chunks = dataLines.dropLast(1).map {
      json.decodeFromString(OpenAiChatChunk.serializer(), it)
    }

    assertEquals(4, chunks.size)
    assertEquals("assistant", chunks[0].choices.single().delta.role)
    assertEquals("step 1", chunks[0].choices.single().delta.reasoningContent)
    assertEquals("Hello ", chunks[1].choices.single().delta.content)
    assertNull(chunks[1].choices.single().delta.role)
    assertEquals("world", chunks[2].choices.single().delta.content)
    assertEquals("stop", chunks[3].choices.single().finishReason)
    assertEquals(1, logger.recordedInferences.size)
    assertEquals(6, logger.recordedInferences.single().third)
  }

  @Test
  fun chatCompletions_streamingSuppressesReasoningWhenExposeThinkingIsFalse() = testApplication {
    application {
      localApiModule(
        activeModelProvider = FakeActiveModelProvider("gemma-3n"),
        inferenceGateway = FakeInferenceGateway { req, onDelta ->
          onDelta?.invoke(InferenceDelta(reasoningContent = "hidden thought"))
          onDelta?.invoke(InferenceDelta(content = "Visible"))
          OpenAiChatResponse(
            id = "chatcmpl-stream-2",
            created = 1700000000L,
            model = req.model,
            choices = listOf(OpenAiChoice(message = OpenAiAssistantMessage(content = "Visible"))),
          )
        },
        logger = FakeLogger(),
      )
    }

    val response = client.post("/v1/chat/completions") {
      contentType(ContentType.Application.Json)
      setBody(
        """
        {
          "model": "gemma-3n",
          "messages": [{"role": "user", "content": "Say hi"}],
          "stream": true,
          "expose_thinking": false
        }
        """.trimIndent()
      )
    }

    assertEquals(HttpStatusCode.OK, response.status)
    val raw = response.bodyAsText()
    assertFalse(raw.contains("hidden thought"))
    assertTrue(raw.contains("Visible"))
    assertTrue(raw.contains("data: [DONE]"))
  }

  @Test
  fun chatCompletions_returns400OnOpenAiRequestExceptionForNonStreamingAndStreaming() = testApplication {
    application {
      localApiModule(
        activeModelProvider = FakeActiveModelProvider(null),
        inferenceGateway = FakeInferenceGateway { _, _ ->
          throw OpenAiRequestException("No model loaded", "model_not_loaded")
        },
        logger = FakeLogger(),
      )
    }

    for (stream in listOf(false, true)) {
      val response = client.post("/v1/chat/completions") {
        contentType(ContentType.Application.Json)
        setBody(
          """
          {
            "model": "gemma-3n",
            "messages": [{"role": "user", "content": "Hi"}],
            "stream": $stream
          }
          """.trimIndent()
        )
      }

      assertEquals(HttpStatusCode.BadRequest, response.status)
      val body = json.decodeFromString(OpenAiErrorBody.serializer(), response.bodyAsText())
      assertEquals("invalid_request_error", body.error.type)
      assertEquals("model_not_loaded", body.error.code)
      assertEquals("No model loaded", body.error.message)
    }
  }

  @Test
  fun chatCompletions_returns500OnUnexpectedInferenceError() = testApplication {
    application {
      localApiModule(
        activeModelProvider = FakeActiveModelProvider("gemma-3n"),
        inferenceGateway = FakeInferenceGateway { _, _ ->
          throw IllegalStateException("Engine crashed")
        },
        logger = FakeLogger(),
      )
    }

    val response = client.post("/v1/chat/completions") {
      contentType(ContentType.Application.Json)
      setBody(
        """
        {
          "model": "gemma-3n",
          "messages": [{"role": "user", "content": "Hi"}]
        }
        """.trimIndent()
      )
    }

    assertEquals(HttpStatusCode.InternalServerError, response.status)
    val body = json.decodeFromString(OpenAiErrorBody.serializer(), response.bodyAsText())
    assertEquals("server_error", body.error.type)
    assertEquals("inference_error", body.error.code)
    assertEquals("Engine crashed", body.error.message)
  }

  @Test
  fun chatCompletions_returns400OnMalformedJson() = testApplication {
    application {
      localApiModule(
        activeModelProvider = FakeActiveModelProvider("gemma-3n"),
        inferenceGateway = FakeInferenceGateway { _, _ -> error("unused") },
        logger = FakeLogger(),
      )
    }

    val response = client.post("/v1/chat/completions") {
      contentType(ContentType.Application.Json)
      setBody("{not valid json")
    }

    assertEquals(HttpStatusCode.BadRequest, response.status)
    val body = json.decodeFromString(OpenAiErrorBody.serializer(), response.bodyAsText())
    assertEquals("invalid_request_error", body.error.type)
  }

  @Test
  fun corsPreflightAndRootModelsAliasWorkForOpenWebUi() = testApplication {
    application {
      localApiModule(
        activeModelProvider = FakeActiveModelProvider("gemma-4"),
        inferenceGateway = FakeInferenceGateway { _, _ -> error("unused") },
        logger = FakeLogger(),
      )
    }

    val preflight = client.options("/v1/chat/completions")
    assertEquals(HttpStatusCode.NoContent, preflight.status)
    assertEquals("*", preflight.headers[HttpHeaders.AccessControlAllowOrigin])

    val modelsResponse = client.get("/models")
    assertEquals(HttpStatusCode.OK, modelsResponse.status)
    assertEquals("*", modelsResponse.headers[HttpHeaders.AccessControlAllowOrigin])
    val body = json.decodeFromString(OpenAiModelList.serializer(), modelsResponse.bodyAsText())
    assertEquals(listOf("gemma-4"), body.data.map { it.id })
  }
}
