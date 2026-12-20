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

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.request.httpMethod
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondTextWriter
import io.ktor.server.routing.get
import io.ktor.server.routing.options
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.supervisorScope
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json

@Singleton
class LocalApiServer @Inject constructor(
  private val activeModelRegistry: ActiveModelRegistry,
  private val inferenceGateway: OpenAiInferenceGateway,
  private val telemetry: LocalApiTelemetryStore,
) {
  private val lock = Any()
  private var server: EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>? = null

  fun start(host: String, port: Int) {
    synchronized(lock) {
      stop()
      val created =
        embeddedServer(CIO, host = host, port = port) {
          localApiModule(activeModelRegistry, inferenceGateway, telemetry)
        }
      created.start(wait = false)
      server = created
      telemetry.add("Local API server started on http://$host:$port")
    }
  }

  fun stop() {
    synchronized(lock) {
      val current = server ?: return
      server = null
      runCatching { current.stop(gracePeriodMillis = 500L, timeoutMillis = 2000L) }
      telemetry.add("Local API server stopped")
    }
  }
}

@OptIn(ExperimentalSerializationApi::class)
internal fun Application.localApiModule(
  activeModelProvider: ActiveModelProvider,
  inferenceGateway: InferenceGateway,
  logger: LocalApiLogger,
) {
  val jsonFormat = Json {
    encodeDefaults = true
    ignoreUnknownKeys = true
    explicitNulls = false
  }

  install(ContentNegotiation) {
    json(jsonFormat)
  }

  // Allow browser-based clients and Open WebUI Direct Connections over LAN.
  intercept(ApplicationCallPipeline.Plugins) {
    call.response.header(HttpHeaders.AccessControlAllowOrigin, "*")
    call.response.header(HttpHeaders.AccessControlAllowMethods, "GET, POST, OPTIONS")
    call.response.header(
      HttpHeaders.AccessControlAllowHeaders,
      "Authorization, Content-Type, Accept, Origin, X-Requested-With",
    )
    if (call.request.httpMethod == HttpMethod.Options) {
      call.respond(HttpStatusCode.NoContent)
      finish()
    }
  }

  suspend fun handleModels(call: ApplicationCall) {
    val modelName = activeModelProvider.activeModelName()
    logger.add("GET models from ${call.request.local.remoteHost} -> ${modelName ?: "none"}")
    val models = modelName?.let { listOf(OpenAiModel(id = it)) } ?: emptyList()
    call.respond(
      HttpStatusCode.OK,
      OpenAiModelList(data = models),
    )
  }

  suspend fun handleChatCompletions(call: ApplicationCall) {
      logger.add("POST chat/completions from ${call.request.local.remoteHost}")
      val request = try {
        call.receive<OpenAiChatRequest>()
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        val message = e.message ?: "Invalid JSON request body."
        logger.add("Bad request on /v1/chat/completions: $message")
        call.respond(
          HttpStatusCode.BadRequest,
          OpenAiErrorBody(
            error = OpenAiError(
              message = message,
              type = "invalid_request_error",
              code = "invalid_request",
            )
          ),
        )
        return
      }

      try {
        if (!request.stream) {
          val startedAtMs = System.currentTimeMillis()
          var firstTokenAtMs = 0L
          val response = inferenceGateway.complete(request) { delta ->
            if (
              firstTokenAtMs == 0L &&
                (!delta.content.isNullOrEmpty() || !delta.reasoningContent.isNullOrEmpty())
            ) {
              firstTokenAtMs = System.currentTimeMillis()
            }
          }
          val effectiveFirstTokenAtMs =
            if (firstTokenAtMs > 0L) firstTokenAtMs else System.currentTimeMillis()
          val generatedTokens =
            if (response.usage.completionTokens > 0) {
              response.usage.completionTokens
            } else {
              val assistantMessage = response.choices.firstOrNull()?.message
              estimateTokenCount(
                (assistantMessage?.content ?: "") + (assistantMessage?.reasoningContent ?: "")
              )
            }
          logger.recordInference(startedAtMs, effectiveFirstTokenAtMs, generatedTokens)

          val finalResponse =
            if (request.exposeThinking) {
              response
            } else {
              response.copy(
                choices = response.choices.map { choice ->
                  choice.copy(message = choice.message.copy(reasoningContent = null))
                }
              )
            }
          call.respond(HttpStatusCode.OK, finalResponse)
          return
        }

        // Streaming response (SSE)
        val startedAtMs = System.currentTimeMillis()
        var firstTokenAtMs = 0L
        val deltaChannel = Channel<InferenceDelta>(Channel.UNLIMITED)

        supervisorScope {
          val inference = async {
            try {
              inferenceGateway.complete(request) { delta ->
                if (
                  firstTokenAtMs == 0L &&
                    (!delta.content.isNullOrEmpty() || !delta.reasoningContent.isNullOrEmpty())
                ) {
                  firstTokenAtMs = System.currentTimeMillis()
                }
                deltaChannel.trySend(delta)
              }
            } finally {
              deltaChannel.close()
            }
          }

          try {
            // Wait for either the first delta or completion/error before committing 200 SSE headers.
            val firstDeltaResult = deltaChannel.receiveCatching()
            if (firstDeltaResult.isClosed) {
              // Throws immediately if inference failed before producing any delta.
              val response = inference.await()
              val effectiveFirstTokenAtMs =
                if (firstTokenAtMs > 0L) firstTokenAtMs else System.currentTimeMillis()
              val assistantMessage = response.choices.firstOrNull()?.message
              val generatedTokens =
                if (response.usage.completionTokens > 0) {
                  response.usage.completionTokens
                } else {
                  estimateTokenCount(
                    (assistantMessage?.content ?: "") + (assistantMessage?.reasoningContent ?: "")
                  )
                }
              logger.recordInference(startedAtMs, effectiveFirstTokenAtMs, generatedTokens)

              val completionId = response.id.ifBlank { "chatcmpl-${UUID.randomUUID()}" }
              val created = response.created
              val model = response.model

              call.response.header(HttpHeaders.CacheControl, "no-cache")
              call.respondTextWriter(contentType = ContentType.Text.EventStream) {
                val content = assistantMessage?.content?.takeIf { it.isNotEmpty() }
                val reasoning =
                  if (request.exposeThinking) {
                    assistantMessage?.reasoningContent?.takeIf { it.isNotEmpty() }
                  } else {
                    null
                  }
                if (content != null || reasoning != null) {
                  val chunk = OpenAiChatChunk(
                    id = completionId,
                    created = created,
                    model = model,
                    choices = listOf(
                      OpenAiChunkChoice(
                        index = 0,
                        delta = OpenAiDelta(
                          role = "assistant",
                          content = content,
                          reasoningContent = reasoning,
                        ),
                        finishReason = null,
                      )
                    ),
                  )
                  write("data: ${jsonFormat.encodeToString(OpenAiChatChunk.serializer(), chunk)}\n\n")
                  flush()
                }
                val finalChunk = OpenAiChatChunk(
                  id = completionId,
                  created = created,
                  model = model,
                  choices = listOf(
                    OpenAiChunkChoice(
                      index = 0,
                      delta = OpenAiDelta(),
                      finishReason = response.choices.firstOrNull()?.finishReason ?: "stop",
                    )
                  ),
                )
                write("data: ${jsonFormat.encodeToString(OpenAiChatChunk.serializer(), finalChunk)}\n\n")
                write("data: [DONE]\n\n")
                flush()
              }
              return@supervisorScope
            }

            val streamId = "chatcmpl-${UUID.randomUUID()}"
            val streamCreated = System.currentTimeMillis() / 1000L
            val streamModel = activeModelProvider.activeModelName() ?: request.model
            var roleSent = false
            val accumulatedText = StringBuilder()

            call.response.header(HttpHeaders.CacheControl, "no-cache")
            call.respondTextWriter(contentType = ContentType.Text.EventStream) {
              fun writeDelta(delta: InferenceDelta) {
                val content = delta.content?.takeIf { it.isNotEmpty() }
                val reasoning =
                  if (request.exposeThinking) {
                    delta.reasoningContent?.takeIf { it.isNotEmpty() }
                  } else {
                    null
                  }
                if (content == null && reasoning == null) return
                if (content != null) accumulatedText.append(content)
                if (reasoning != null) accumulatedText.append(reasoning)

                val role = if (!roleSent) {
                  roleSent = true
                  "assistant"
                } else {
                  null
                }
                val chunk = OpenAiChatChunk(
                  id = streamId,
                  created = streamCreated,
                  model = streamModel,
                  choices = listOf(
                    OpenAiChunkChoice(
                      index = 0,
                      delta = OpenAiDelta(
                        role = role,
                        content = content,
                        reasoningContent = reasoning,
                      ),
                      finishReason = null,
                    )
                  ),
                )
                write("data: ${jsonFormat.encodeToString(OpenAiChatChunk.serializer(), chunk)}\n\n")
                flush()
              }

              writeDelta(firstDeltaResult.getOrThrow())
              for (delta in deltaChannel) {
                writeDelta(delta)
              }

              try {
                val response = inference.await()
                val effectiveFirstTokenAtMs =
                  if (firstTokenAtMs > 0L) firstTokenAtMs else System.currentTimeMillis()
                val generatedTokens =
                  if (response.usage.completionTokens > 0) {
                    response.usage.completionTokens
                  } else {
                    estimateTokenCount(accumulatedText.toString())
                  }
                logger.recordInference(startedAtMs, effectiveFirstTokenAtMs, generatedTokens)

                val finalChunk = OpenAiChatChunk(
                  id = streamId,
                  created = streamCreated,
                  model = response.model.ifBlank { streamModel },
                  choices = listOf(
                    OpenAiChunkChoice(
                      index = 0,
                      delta = OpenAiDelta(),
                      finishReason = response.choices.firstOrNull()?.finishReason ?: "stop",
                    )
                  ),
                )
                write("data: ${jsonFormat.encodeToString(OpenAiChatChunk.serializer(), finalChunk)}\n\n")
                write("data: [DONE]\n\n")
                flush()
              } catch (e: CancellationException) {
                throw e
              } catch (e: OpenAiRequestException) {
                logger.add("Streaming request error: ${e.message}")
                val errorBody = OpenAiErrorBody(
                  error = OpenAiError(
                    message = e.message ?: "Invalid request",
                    type = "invalid_request_error",
                    code = e.code,
                  )
                )
                write("data: ${jsonFormat.encodeToString(OpenAiErrorBody.serializer(), errorBody)}\n\n")
                write("data: [DONE]\n\n")
                flush()
              } catch (e: Exception) {
                logger.add("Streaming inference error: ${e.message}")
                val errorBody = OpenAiErrorBody(
                  error = OpenAiError(
                    message = e.message ?: "Inference failed",
                    type = "server_error",
                    code = "inference_error",
                  )
                )
                write("data: ${jsonFormat.encodeToString(OpenAiErrorBody.serializer(), errorBody)}\n\n")
                write("data: [DONE]\n\n")
                flush()
              }
            }
          } finally {
            if (inference.isActive) {
              inference.cancel()
            }
          }
        }
      } catch (e: CancellationException) {
        throw e
      } catch (e: OpenAiRequestException) {
        logger.add("Request error on /v1/chat/completions: ${e.message}")
        call.respond(
          HttpStatusCode.BadRequest,
          OpenAiErrorBody(
            error = OpenAiError(
              message = e.message ?: "Invalid request",
              type = "invalid_request_error",
              code = e.code,
            )
          ),
        )
      } catch (e: Exception) {
        logger.add("Inference error on /v1/chat/completions: ${e.message}")
        call.respond(
          HttpStatusCode.InternalServerError,
          OpenAiErrorBody(
            error = OpenAiError(
              message = e.message ?: "Inference failed",
              type = "server_error",
              code = "inference_error",
            )
          ),
        )
      }
  }

  routing {
    options("{...}") {
      call.respond(HttpStatusCode.NoContent)
    }

    get("/health") {
      val modelName = activeModelProvider.activeModelName()
      logger.add("GET /health from ${call.request.local.remoteHost}")
      call.respond(
        HttpStatusCode.OK,
        HealthResponse(modelLoaded = modelName != null, model = modelName),
      )
    }

    get("/v1/models") { handleModels(call) }
    get("/models") { handleModels(call) }

    post("/v1/chat/completions") { handleChatCompletions(call) }
    post("/chat/completions") { handleChatCompletions(call) }
  }
}
