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
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

@OptIn(ExperimentalSerializationApi::class)
class OpenAiModelsTest {

  private val json = Json {
    encodeDefaults = true
    ignoreUnknownKeys = true
    explicitNulls = false
  }

  @Test
  fun healthResponse_serializationUsesExpectedFieldNames() {
    val payload = json.encodeToString(
      HealthResponse.serializer(),
      HealthResponse(modelLoaded = true, model = "gemma-3n"),
    )
    assertTrue(payload.contains("\"status\":\"ok\""))
    assertTrue(payload.contains("\"server\":\"ai-edge-gallery\""))
    assertTrue(payload.contains("\"model_loaded\":true"))
    assertTrue(payload.contains("\"model\":\"gemma-3n\""))
  }

  @Test
  fun chatRequest_deserializationRespectsDefaultsAndSnakeCase() {
    val raw = """
      {
        "model": "gemma-3n",
        "messages": [{"role": "user", "content": "Hello"}],
        "top_p": 0.9,
        "max_tokens": 256,
        "expose_thinking": false
      }
    """.trimIndent()

    val request = json.decodeFromString(OpenAiChatRequest.serializer(), raw)
    assertEquals("gemma-3n", request.model)
    assertFalse(request.stream)
    assertNull(request.temperature)
    assertEquals(0.9, request.topP)
    assertEquals(256, request.maxTokens)
    assertFalse(request.exposeThinking)
    assertEquals("Hello", request.messages.single().extractTextContent())
  }

  @Test
  fun extractTextContent_handlesStringNullAndMultimodalArray() {
    val stringMsg = OpenAiChatMessage(role = "user", content = JsonPrimitive("Hi there"))
    assertEquals("Hi there", stringMsg.extractTextContent())

    val nullMsg = OpenAiChatMessage(role = "user", content = JsonNull)
    assertEquals("", nullMsg.extractTextContent())

    val multimodalContent = buildJsonArray {
      add(buildJsonObject {
        put("type", "text")
        put("text", "Describe this image:")
      })
      add(buildJsonObject {
        put("type", "image_url")
        put("image_url", buildJsonObject { put("url", "data:image/png;base64,AAAA") })
      })
      add(buildJsonObject {
        put("type", "text")
        put("text", "Be concise.")
      })
    }
    val multimodalMsg = OpenAiChatMessage(role = "user", content = multimodalContent)
    assertEquals("Describe this image:\nBe concise.", multimodalMsg.extractTextContent())
  }

  @Test
  fun extractImageDataUrls_returnsUrlsFromObjectAndStringParts() {
    val plainMsg = OpenAiChatMessage(role = "user", content = JsonPrimitive("No images"))
    assertTrue(plainMsg.extractImageDataUrls().isEmpty())

    val multimodalContent = buildJsonArray {
      add(buildJsonObject {
        put("type", "text")
        put("text", "Look at these")
      })
      add(buildJsonObject {
        put("type", "image_url")
        put("image_url", buildJsonObject { put("url", "data:image/png;base64,AAA=") })
      })
      add(buildJsonObject {
        put("type", "image_url")
        put("image_url", "data:image/jpeg;base64,BBB=")
      })
    }
    val msg = OpenAiChatMessage(role = "user", content = multimodalContent)
    assertEquals(
      listOf("data:image/png;base64,AAA=", "data:image/jpeg;base64,BBB="),
      msg.extractImageDataUrls(),
    )
  }

  @Test
  fun extractTextOnlyOrThrow_allowsTextAndRejectsImages() {
    val textOnlyArray = buildJsonArray {
      add(buildJsonObject {
        put("type", "text")
        put("text", "Only text")
      })
    }
    val textMsg = OpenAiChatMessage(role = "system", content = textOnlyArray)
    assertEquals("Only text", textMsg.extractTextOnlyOrThrow())

    val imageArray = buildJsonArray {
      add(buildJsonObject {
        put("type", "image_url")
        put("image_url", buildJsonObject { put("url", "data:image/png;base64,AAAA") })
      })
    }
    val imageMsg = OpenAiChatMessage(role = "system", content = imageArray)
    try {
      imageMsg.extractTextOnlyOrThrow()
      fail("Expected OpenAiRequestException for image content")
    } catch (e: OpenAiRequestException) {
      assertEquals("invalid_messages", e.code)
    }
  }

  @Test
  fun decodeBase64DataUrl_decodesSupportedMimeTypesAndStripsWhitespace() {
    val expectedBytes = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
    val encoded = Base64.getEncoder().encodeToString(expectedBytes)
    val encodedWithWhitespace = encoded.chunked(4).joinToString("\n  ")

    val png = decodeBase64DataUrl("data:image/PNG;base64,$encodedWithWhitespace")
    assertEquals("image/png", png.mimeType)
    assertArrayEquals(expectedBytes, png.bytes)

    val jpeg = decodeBase64DataUrl("data:image/jpeg;base64,$encoded")
    assertEquals("image/jpeg", jpeg.mimeType)
    assertArrayEquals(expectedBytes, jpeg.bytes)

    val webp = decodeBase64DataUrl("data:image/webp;base64,$encoded")
    assertEquals("image/webp", webp.mimeType)
    assertArrayEquals(expectedBytes, webp.bytes)
  }

  @Test
  fun decodeBase64DataUrl_rejectsInvalidFormatAndBase64() {
    val invalidInputs = listOf(
      "https://example.com/cat.png",
      "data:image/gif;base64,R0lGODlhAQABAAAAACw=",
      "data:image/png;base64,",
      "data:image/png;base64,!!!not-valid-base64!!!",
    )

    for (input in invalidInputs) {
      try {
        decodeBase64DataUrl(input)
        fail("Expected OpenAiRequestException for input: $input")
      } catch (e: OpenAiRequestException) {
        assertEquals("invalid_image", e.code)
      }
    }
  }

  @Test
  fun decodeBase64DataUrl_enforcesMaxBytesLimit() {
    val exactBytes = ByteArray(16) { it.toByte() }
    val exactUrl = "data:image/png;base64,${Base64.getEncoder().encodeToString(exactBytes)}"
    val decoded = decodeBase64DataUrl(exactUrl, maxBytes = 16)
    assertArrayEquals(exactBytes, decoded.bytes)

    val oversizedBytes = ByteArray(17) { it.toByte() }
    val oversizedUrl = "data:image/png;base64,${Base64.getEncoder().encodeToString(oversizedBytes)}"
    try {
      decodeBase64DataUrl(oversizedUrl, maxBytes = 16)
      fail("Expected OpenAiRequestException for oversized image")
    } catch (e: OpenAiRequestException) {
      assertEquals("image_too_large", e.code)
    }
  }

  @Test
  fun estimateTokenCount_returnsZeroForBlankAndConservativeEstimateOtherwise() {
    assertEquals(0, estimateTokenCount(""))
    assertEquals(0, estimateTokenCount("   \n\t  "))
    assertEquals(1, estimateTokenCount("a"))
    assertEquals(1, estimateTokenCount("hi"))
    assertEquals(2, estimateTokenCount("hello"))
    assertEquals(4, estimateTokenCount("  hello world!  "))
  }
}
