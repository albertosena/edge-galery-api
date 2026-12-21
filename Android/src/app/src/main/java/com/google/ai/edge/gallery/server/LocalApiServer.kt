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
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.request.receive
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondTextWriter
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.options
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import java.security.MessageDigest
import java.util.Locale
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
class LocalApiServer
@Inject
constructor(
  private val activeModelProvider: ActiveModelProvider,
  private val inferenceGateway: InferenceGateway,
  private val logger: LocalApiLogger,
  private val remoteControlGateway: RemoteControlGateway,
  private val remoteControlSecurity: RemoteControlSecurityConfig,
) {
  private val lock = Any()
  private var server: EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>? = null

  fun start(host: String, port: Int) {
    synchronized(lock) {
      stop()
      val created =
        embeddedServer(CIO, host = host, port = port) {
          localApiModule(
            activeModelProvider = activeModelProvider,
            inferenceGateway = inferenceGateway,
            logger = logger,
            remoteControlGateway = remoteControlGateway,
            remoteControlSecurity = remoteControlSecurity,
          )
        }
      created.start(wait = false)
      server = created
      logger.add("Local API server started on http://$host:$port")
    }
  }

  fun stop() {
    synchronized(lock) {
      val current = server ?: return
      server = null
      runCatching { current.stop(gracePeriodMillis = 500L, timeoutMillis = 2000L) }
      logger.add("Local API server stopped")
    }
  }
}

private val OpenAiCorsPlugin =
  createRouteScopedPlugin(name = "OpenAiCors") {
    onCall { call ->
      call.response.header(HttpHeaders.AccessControlAllowOrigin, "*")
      call.response.header(HttpHeaders.AccessControlAllowMethods, "GET, POST, OPTIONS")
      call.response.header(
        HttpHeaders.AccessControlAllowHeaders,
        "Authorization, Content-Type, Accept, Origin, X-Requested-With",
      )
    }
  }

private class RemoteControlAuthConfig {
  lateinit var securityConfig: RemoteControlSecurityConfig
  lateinit var apiLogger: LocalApiLogger
  lateinit var peerAddressProvider: (ApplicationCall) -> String
}

private val RemoteControlAuthPlugin =
  createRouteScopedPlugin(
    name = "RemoteControlAuth",
    createConfiguration = ::RemoteControlAuthConfig,
  ) {
    val security = pluginConfig.securityConfig
    val auditLogger = pluginConfig.apiLogger
    val peerAddressProvider = pluginConfig.peerAddressProvider

    onCall { call ->
      val peerAddress = peerAddressProvider(call)
      // Audit-log method, path, and peer IP ONLY (never headers, tokens, or request bodies).
      auditLogger.add("API ${call.request.httpMethod.value} ${call.request.path()} from $peerAddress")

      if (call.request.httpMethod == HttpMethod.Options) {
        call.respondRemoteError(
          status = HttpStatusCode.Forbidden,
          code = "cors_not_allowed",
          message = "CORS preflight is not allowed on Remote Control endpoints.",
        )
        return@onCall
      }

      if (!security.isRemoteControlEnabled()) {
        call.respondRemoteError(
          status = HttpStatusCode.Forbidden,
          code = "remote_control_disabled",
          message = "Remote Control API is disabled. Enable it in Local API Server settings.",
        )
        return@onCall
      }

      if (!isLoopbackAddress(peerAddress) && !security.isLanRemoteControlAllowed()) {
        call.respondRemoteError(
          status = HttpStatusCode.Forbidden,
          code = "lan_remote_control_disabled",
          message =
            "LAN Remote Control is disabled. Connect over ADB loopback or enable LAN Remote Control.",
        )
        return@onCall
      }

      val expectedToken = security.expectedBearerToken()?.takeIf { it.isNotBlank() }
      val providedToken = extractBearerToken(call.request.headers[HttpHeaders.Authorization])
      if (
        expectedToken == null ||
          providedToken == null ||
          !constantTimeEquals(expectedToken, providedToken)
      ) {
        call.respondRemoteError(
          status = HttpStatusCode.Unauthorized,
          code = "unauthorized",
          message = "Missing or invalid Bearer token.",
        )
        return@onCall
      }
    }
  }

internal fun isLoopbackAddress(rawAddress: String): Boolean {
  val normalized =
    rawAddress
      .trim()
      .removePrefix("[")
      .removeSuffix("]")
      .substringBefore('%')
      .lowercase(Locale.ROOT)
  return normalized == "127.0.0.1" ||
    normalized == "::1" ||
    normalized == "0:0:0:0:0:0:0:1" ||
    normalized == "::ffff:127.0.0.1" ||
    normalized == "localhost"
}

internal fun extractBearerToken(authorizationHeader: String?): String? {
  val header = authorizationHeader?.trim() ?: return null
  if (header.length <= 7 || !header.startsWith("Bearer ", ignoreCase = true)) {
    return null
  }
  return header.substring(7).trim().takeIf { it.isNotEmpty() }
}

internal fun constantTimeEquals(expected: String, actual: String): Boolean {
  return MessageDigest.isEqual(
    expected.toByteArray(Charsets.UTF_8),
    actual.toByteArray(Charsets.UTF_8),
  )
}

private suspend fun ApplicationCall.respondRemoteError(
  status: HttpStatusCode,
  code: String,
  message: String,
  details: Map<String, String>? = null,
) {
  respond(
    status,
    RemoteControlErrorBody(
      error =
        RemoteControlError(
          code = code,
          message = message,
          type =
            when (status.value) {
              401 -> "authentication_error"
              403 -> "permission_error"
              404 -> "not_found_error"
              409 -> "conflict_error"
              422 -> "validation_error"
              in 500..599 -> "server_error"
              else -> "invalid_request_error"
            },
          details = details,
        )
    ),
  )
}

private suspend inline fun <reified T> ApplicationCall.receiveRequiredJson(jsonFormat: Json): T {
  val text = receiveText().trim()
  if (text.isEmpty()) {
    throw RemoteControlException(
      httpStatus = HttpStatusCode.BadRequest.value,
      code = "invalid_request",
      message = "JSON request body is required.",
    )
  }
  return try {
    jsonFormat.decodeFromString<T>(text)
  } catch (e: CancellationException) {
    throw e
  } catch (e: Exception) {
    throw RemoteControlException(
      httpStatus = HttpStatusCode.BadRequest.value,
      code = "invalid_request",
      message = e.message ?: "Invalid JSON request body.",
    )
  }
}

private suspend inline fun <reified T> ApplicationCall.receiveOptionalJson(
  jsonFormat: Json,
  defaultValue: () -> T,
): T {
  val text = receiveText().trim()
  if (text.isEmpty()) return defaultValue()
  return try {
    jsonFormat.decodeFromString<T>(text)
  } catch (e: CancellationException) {
    throw e
  } catch (e: Exception) {
    throw RemoteControlException(
      httpStatus = HttpStatusCode.BadRequest.value,
      code = "invalid_request",
      message = e.message ?: "Invalid JSON request body.",
    )
  }
}

private suspend fun handleRemoteCall(
  call: ApplicationCall,
  logger: LocalApiLogger,
  block: suspend () -> Unit,
) {
  try {
    block()
  } catch (e: CancellationException) {
    throw e
  } catch (e: RemoteControlException) {
    call.respondRemoteError(
      status = HttpStatusCode.fromValue(e.httpStatus),
      code = e.code,
      message = e.message,
      details = e.details,
    )
  } catch (e: Exception) {
    logger.add("Remote Control error on ${call.request.path()}: ${e.javaClass.simpleName}")
    call.respondRemoteError(
      status = HttpStatusCode.InternalServerError,
      code = "internal_error",
      message = e.message ?: "Internal server error.",
    )
  }
}

@OptIn(ExperimentalSerializationApi::class)
internal fun Application.localApiModule(
  activeModelProvider: ActiveModelProvider,
  inferenceGateway: InferenceGateway,
  logger: LocalApiLogger,
  remoteControlGateway: RemoteControlGateway? = null,
  remoteControlSecurity: RemoteControlSecurityConfig? = null,
  remoteAddressProvider: (ApplicationCall) -> String = { call ->
    call.request.local.remoteAddress.ifBlank { call.request.local.remoteHost }
  },
) {
  val jsonFormat = Json {
    encodeDefaults = true
    ignoreUnknownKeys = true
    explicitNulls = false
  }

  install(ContentNegotiation) {
    json(jsonFormat)
  }

  suspend fun handleHealth(call: ApplicationCall) {
    val modelName = activeModelProvider.activeModelName()
    logger.add("GET /health from ${call.request.local.remoteHost}")
    call.respond(
      HttpStatusCode.OK,
      HealthResponse(modelLoaded = modelName != null, model = modelName),
    )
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
    val request =
      try {
        call.receive<OpenAiChatRequest>()
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        val message = e.message ?: "Invalid JSON request body."
        logger.add("Bad request on /v1/chat/completions: $message")
        call.respond(
          HttpStatusCode.BadRequest,
          OpenAiErrorBody(
            error =
              OpenAiError(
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
        val response =
          inferenceGateway.complete(request) { delta ->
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
              choices =
                response.choices.map { choice ->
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
                val chunk =
                  OpenAiChatChunk(
                    id = completionId,
                    created = created,
                    model = model,
                    choices =
                      listOf(
                        OpenAiChunkChoice(
                          index = 0,
                          delta =
                            OpenAiDelta(
                              role = "assistant",
                              content = content,
                              reasoningContent = reasoning,
                            ),
                          finishReason = null,
                        )
                      ),
                  )
                write(
                  "data: ${jsonFormat.encodeToString(OpenAiChatChunk.serializer(), chunk)}\n\n"
                )
                flush()
              }
              val finalChunk =
                OpenAiChatChunk(
                  id = completionId,
                  created = created,
                  model = model,
                  choices =
                    listOf(
                      OpenAiChunkChoice(
                        index = 0,
                        delta = OpenAiDelta(),
                        finishReason = response.choices.firstOrNull()?.finishReason ?: "stop",
                      )
                    ),
                )
              write(
                "data: ${jsonFormat.encodeToString(OpenAiChatChunk.serializer(), finalChunk)}\n\n"
              )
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

              val role =
                if (!roleSent) {
                  roleSent = true
                  "assistant"
                } else {
                  null
                }
              val chunk =
                OpenAiChatChunk(
                  id = streamId,
                  created = streamCreated,
                  model = streamModel,
                  choices =
                    listOf(
                      OpenAiChunkChoice(
                        index = 0,
                        delta =
                          OpenAiDelta(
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

              val finalChunk =
                OpenAiChatChunk(
                  id = streamId,
                  created = streamCreated,
                  model = response.model.ifBlank { streamModel },
                  choices =
                    listOf(
                      OpenAiChunkChoice(
                        index = 0,
                        delta = OpenAiDelta(),
                        finishReason = response.choices.firstOrNull()?.finishReason ?: "stop",
                      )
                    ),
                )
              write(
                "data: ${jsonFormat.encodeToString(OpenAiChatChunk.serializer(), finalChunk)}\n\n"
              )
              write("data: [DONE]\n\n")
              flush()
            } catch (e: CancellationException) {
              throw e
            } catch (e: OpenAiRequestException) {
              logger.add("Streaming request error: ${e.message}")
              val errorBody =
                OpenAiErrorBody(
                  error =
                    OpenAiError(
                      message = e.message ?: "Invalid request",
                      type = "invalid_request_error",
                      code = e.code,
                    )
                )
              write(
                "data: ${jsonFormat.encodeToString(OpenAiErrorBody.serializer(), errorBody)}\n\n"
              )
              write("data: [DONE]\n\n")
              flush()
            } catch (e: Exception) {
              logger.add("Streaming inference error: ${e.message}")
              val errorBody =
                OpenAiErrorBody(
                  error =
                    OpenAiError(
                      message = e.message ?: "Inference failed",
                      type = "server_error",
                      code = "inference_error",
                    )
                )
              write(
                "data: ${jsonFormat.encodeToString(OpenAiErrorBody.serializer(), errorBody)}\n\n"
              )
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
          error =
            OpenAiError(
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
          error =
            OpenAiError(
              message = e.message ?: "Inference failed",
              type = "server_error",
              code = "inference_error",
            )
        ),
      )
    }
  }

  routing {
    // OpenAI & health routes: wildcard CORS scoped strictly to these paths for Open WebUI /
    // browser OpenAI clients. Never applied to /api/v1/*.
    route("/health") {
      install(OpenAiCorsPlugin)
      options { call.respond(HttpStatusCode.NoContent) }
      get { handleHealth(call) }
    }

    route("/v1") {
      install(OpenAiCorsPlugin)
      options("/models") { call.respond(HttpStatusCode.NoContent) }
      get("/models") { handleModels(call) }
      options("/chat/completions") { call.respond(HttpStatusCode.NoContent) }
      post("/chat/completions") { handleChatCompletions(call) }
    }

    route("/models") {
      install(OpenAiCorsPlugin)
      options { call.respond(HttpStatusCode.NoContent) }
      get { handleModels(call) }
    }

    route("/chat/completions") {
      install(OpenAiCorsPlugin)
      options { call.respond(HttpStatusCode.NoContent) }
      post { handleChatCompletions(call) }
    }

    // Remote Control plane (/api/v1/*): NO wildcard CORS, opt-in + loopback-default + Bearer auth.
    if (remoteControlGateway != null && remoteControlSecurity != null) {
      route("/api/v1") {
        install(RemoteControlAuthPlugin) {
          securityConfig = remoteControlSecurity
          apiLogger = logger
          peerAddressProvider = remoteAddressProvider
        }

        options("{...}") {
          call.respondRemoteError(
            status = HttpStatusCode.Forbidden,
            code = "cors_not_allowed",
            message = "CORS preflight is not allowed on Remote Control endpoints.",
          )
        }

        get("/status") {
          handleRemoteCall(call, logger) {
            call.respond(HttpStatusCode.OK, remoteControlGateway.getStatus())
          }
        }

        get("/diagnostics") {
          handleRemoteCall(call, logger) {
            call.respond(HttpStatusCode.OK, remoteControlGateway.getDiagnostics())
          }
        }

        get("/logs") {
          handleRemoteCall(call, logger) {
            val rawTail = call.request.queryParameters["tail"]
            val tail =
              if (rawTail != null) {
                rawTail.toIntOrNull()
                  ?: throw RemoteControlException(
                    httpStatus = HttpStatusCode.BadRequest.value,
                    code = "invalid_request",
                    message = "Query parameter 'tail' must be an integer.",
                  )
              } else {
                null
              }
            call.respond(HttpStatusCode.OK, remoteControlGateway.getLogs(tail = tail))
          }
        }

        delete("/logs") {
          handleRemoteCall(call, logger) {
            call.respond(HttpStatusCode.OK, remoteControlGateway.clearLogs())
          }
        }

        get("/models") {
          handleRemoteCall(call, logger) {
            val rawDownloaded = call.request.queryParameters["downloaded"]
            val downloadedOnly =
              when (rawDownloaded?.trim()?.lowercase(Locale.ROOT)) {
                null,
                "" -> null
                "true",
                "1" -> true
                "false",
                "0" -> false
                else ->
                  throw RemoteControlException(
                    httpStatus = HttpStatusCode.BadRequest.value,
                    code = "invalid_request",
                    message = "Query parameter 'downloaded' must be 'true' or 'false'.",
                  )
              }
            val runtime = call.request.queryParameters["runtime"]
            call.respond(
              HttpStatusCode.OK,
              remoteControlGateway.listModels(downloadedOnly = downloadedOnly, runtime = runtime),
            )
          }
        }

        post("/models/load") {
          handleRemoteCall(call, logger) {
            val request = call.receiveRequiredJson<RemoteModelLoadRequest>(jsonFormat)
            call.respond(HttpStatusCode.OK, remoteControlGateway.loadModel(request))
          }
        }

        post("/models/unload") {
          handleRemoteCall(call, logger) {
            call.respond(HttpStatusCode.OK, remoteControlGateway.unloadModel())
          }
        }

        post("/models/reload") {
          handleRemoteCall(call, logger) {
            call.respond(HttpStatusCode.OK, remoteControlGateway.reloadModel())
          }
        }

        get("/models/{name}") {
          handleRemoteCall(call, logger) {
            val name =
              call.parameters["name"]?.takeIf { it.isNotBlank() }
                ?: throw RemoteControlException(
                  httpStatus = HttpStatusCode.BadRequest.value,
                  code = "invalid_request",
                  message = "Path parameter 'name' is required.",
                )
            call.respond(HttpStatusCode.OK, remoteControlGateway.getModel(name))
          }
        }

        get("/models/{name}/config") {
          handleRemoteCall(call, logger) {
            val name =
              call.parameters["name"]?.takeIf { it.isNotBlank() }
                ?: throw RemoteControlException(
                  httpStatus = HttpStatusCode.BadRequest.value,
                  code = "invalid_request",
                  message = "Path parameter 'name' is required.",
                )
            call.respond(HttpStatusCode.OK, remoteControlGateway.getModelConfig(name))
          }
        }

        patch("/models/{name}/config") {
          handleRemoteCall(call, logger) {
            val name =
              call.parameters["name"]?.takeIf { it.isNotBlank() }
                ?: throw RemoteControlException(
                  httpStatus = HttpStatusCode.BadRequest.value,
                  code = "invalid_request",
                  message = "Path parameter 'name' is required.",
                )
            val request = call.receiveRequiredJson<RemoteConfigPatchRequest>(jsonFormat)
            call.respond(HttpStatusCode.OK, remoteControlGateway.patchModelConfig(name, request))
          }
        }

        post("/models/{name}/config/reset") {
          handleRemoteCall(call, logger) {
            val name =
              call.parameters["name"]?.takeIf { it.isNotBlank() }
                ?: throw RemoteControlException(
                  httpStatus = HttpStatusCode.BadRequest.value,
                  code = "invalid_request",
                  message = "Path parameter 'name' is required.",
                )
            val request =
              call.receiveOptionalJson(jsonFormat) { RemoteConfigResetRequest(autoReload = false) }
            call.respond(
              HttpStatusCode.OK,
              remoteControlGateway.resetModelConfig(name = name, autoReload = request.autoReload),
            )
          }
        }

        get("/tasks") {
          handleRemoteCall(call, logger) {
            call.respond(HttpStatusCode.OK, remoteControlGateway.listTasks())
          }
        }

        get("/tasks/{taskId}/system-prompt") {
          handleRemoteCall(call, logger) {
            val taskId =
              call.parameters["taskId"]?.takeIf { it.isNotBlank() }
                ?: throw RemoteControlException(
                  httpStatus = HttpStatusCode.BadRequest.value,
                  code = "invalid_request",
                  message = "Path parameter 'taskId' is required.",
                )
            call.respond(HttpStatusCode.OK, remoteControlGateway.getTaskSystemPrompt(taskId))
          }
        }

        put("/tasks/{taskId}/system-prompt") {
          handleRemoteCall(call, logger) {
            val taskId =
              call.parameters["taskId"]?.takeIf { it.isNotBlank() }
                ?: throw RemoteControlException(
                  httpStatus = HttpStatusCode.BadRequest.value,
                  code = "invalid_request",
                  message = "Path parameter 'taskId' is required.",
                )
            val request = call.receiveRequiredJson<RemoteSystemPromptPutRequest>(jsonFormat)
            call.respond(
              HttpStatusCode.OK,
              remoteControlGateway.setTaskSystemPrompt(taskId, request.systemPrompt),
            )
          }
        }

        delete("/tasks/{taskId}/system-prompt") {
          handleRemoteCall(call, logger) {
            val taskId =
              call.parameters["taskId"]?.takeIf { it.isNotBlank() }
                ?: throw RemoteControlException(
                  httpStatus = HttpStatusCode.BadRequest.value,
                  code = "invalid_request",
                  message = "Path parameter 'taskId' is required.",
                )
            call.respond(HttpStatusCode.OK, remoteControlGateway.clearTaskSystemPrompt(taskId))
          }
        }

        get("/settings") {
          handleRemoteCall(call, logger) {
            call.respond(HttpStatusCode.OK, remoteControlGateway.getSettings())
          }
        }

        patch("/settings") {
          handleRemoteCall(call, logger) {
            val request = call.receiveRequiredJson<RemoteSettingsPatchRequest>(jsonFormat)
            call.respond(HttpStatusCode.OK, remoteControlGateway.patchSettings(request))
          }
        }

        get("/settings/hf-token") {
          handleRemoteCall(call, logger) {
            call.respond(HttpStatusCode.OK, remoteControlGateway.getHfTokenStatus())
          }
        }

        put("/settings/hf-token") {
          handleRemoteCall(call, logger) {
            val request = call.receiveRequiredJson<RemoteHfTokenPutRequest>(jsonFormat)
            call.respond(HttpStatusCode.OK, remoteControlGateway.setHfToken(request.token))
          }
        }

        delete("/settings/hf-token") {
          handleRemoteCall(call, logger) {
            call.respond(HttpStatusCode.OK, remoteControlGateway.clearHfToken())
          }
        }

        get("/settings/text-input-history") {
          handleRemoteCall(call, logger) {
            call.respond(HttpStatusCode.OK, remoteControlGateway.getTextInputHistory())
          }
        }

        delete("/settings/text-input-history") {
          handleRemoteCall(call, logger) {
            call.respond(HttpStatusCode.OK, remoteControlGateway.clearTextInputHistory())
          }
        }
      }
    }
  }
}
