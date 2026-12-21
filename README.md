# AI Edge Gallery API

[![Latest Release](https://img.shields.io/github/v/release/albertosena/edge-galery-api)](https://github.com/albertosena/edge-galery-api/releases/latest)
[![Android CI](https://github.com/albertosena/edge-galery-api/actions/workflows/build_android.yaml/badge.svg)](https://github.com/albertosena/edge-galery-api/actions/workflows/build_android.yaml)
![Android 12+](https://img.shields.io/badge/Android-12%2B%20%28API%2031%2B%29-3DDC84?logo=android&logoColor=white)
![OpenAI-Compatible API](https://img.shields.io/badge/API-OpenAI--Compatible-412991)
[![License](https://img.shields.io/badge/License-Apache%202.0-blue.svg)](LICENSE)
[![Upstream](https://img.shields.io/badge/Upstream-google--ai--edge%2Fgallery%20v1.0.25-4285F4)](https://github.com/google-ai-edge/gallery)

**Turn your Android device into a private, offline, OpenAI-compatible local LLM & multimodal vision API server.**

**AI Edge Gallery API** (`https://github.com/albertosena/edge-galery-api`) is an independent community fork of [Google AI Edge Gallery](https://github.com/google-ai-edge/gallery) (rebased on upstream `v1.0.25` with `litertlm-android:0.21.0`). It retains the full on-device AI Gallery experience and adds an embedded **Ktor CIO HTTP server** running in an Android foreground service, exposing your phone's downloaded LiteRT-LM models—such as **Gemma 4**, **Gemma 3n**, **Gemma 3**, or custom imported `.litertlm` checkpoints—over Wi-Fi LAN or USB (`adb forward`) to Open WebUI, the OpenAI Python/Node.js SDKs, `curl`, and OpenAI-compatible developer tools.

> [!NOTE]
> **Independent Community Fork:** This project is maintained independently from Google and is not an official Google product. The repository slug intentionally retains `edge-galery-api` to preserve existing links and bookmarks. Do not install the Google Play Store or Apple App Store releases if you want the Local API Server—those ship upstream Google AI Edge Gallery without this server.

---

## Table of Contents

- [At a Glance](#at-a-glance)
- [Qualcomm Hexagon NPU Acceleration](#qualcomm-hexagon-npu-acceleration)
- [Screenshots](#screenshots)
- [Quick Start (5 Minutes)](#quick-start-5-minutes)
  - [Hugging Face Access Token Setup (Gated Models)](#2-configure-your-hugging-face-access-token-gated-models)
- [Local API Server & On-Device UI](#local-api-server--on-device-ui)
- [OpenAI-Compatible HTTP API Reference](#openai-compatible-http-api-reference)
  - [Endpoints](#endpoints)
  - [Request Parameters & Behavior](#request-parameters--behavior)
  - [Multimodal Vision Inputs](#multimodal-vision-inputs)
  - [Thinking / Reasoning Traces (`reasoning_content`)](#thinking--reasoning-traces-reasoning_content)
  - [Token Estimation & Context Budgeting](#token-estimation--context-budgeting)
  - [Error Codes](#error-codes)
- [Client Integration Recipes](#client-integration-recipes)
  - [`curl`](#curl)
  - [Open WebUI (Standard & Direct Connections)](#open-webui-standard--direct-connections)
  - [OpenAI Python SDK](#openai-python-sdk)
  - [OpenAI Node.js / TypeScript SDK](#openai-nodejs--typescript-sdk)
  - [Coding Agents & CLI Tools](#coding-agents--cli-tools)
- [Architecture & Codebase Map](#architecture--codebase-map)
- [Retained Upstream Gallery Features](#retained-upstream-gallery-features)
- [Build from Source & Development](#build-from-source--development)
- [Security, Limitations & Troubleshooting FAQ](#security-limitations--troubleshooting-faq)
- [Feedback, License & Ecosystem Links](#feedback-license--ecosystem-links)

---

## At a Glance

| Property | Value |
| :--- | :--- |
| **Latest Release** | [`2.0.3`](https://github.com/albertosena/edge-galery-api/releases/latest) (`ai-edge-gallery-api-2.0.3-debug.apk`) |
| **Upstream Base** | [google-ai-edge/gallery](https://github.com/google-ai-edge/gallery) `v1.0.25` |
| **Inference Runtime** | `com.google.ai.edge.litertlm:litertlm-android:0.21.0` + `litert-npu-runtime-qualcomm:2.5.0` + `qnn-runtime:2.53.0` (CPU, GPU, and Qualcomm Hexagon NPU) |
| **Embedded HTTP Server** | Ktor CIO `3.4.3` inside `LocalApiForegroundService` (`FOREGROUND_SERVICE_DATA_SYNC`, `START_STICKY`) |
| **Android Compatibility** | Android 12+ (`minSdk = 31`), `targetSdk = 37` (Android 17), `compileSdk = 37.1` |
| **Application ID** | `com.google.aiedge.gallery` |
| **Supported Endpoints** | `GET /health`, `GET /v1/models` (`/models`), `POST /v1/chat/completions` (`/chat/completions`), `OPTIONS /{...}` |
| **Key API Capabilities** | Non-streaming JSON, SSE token streaming, base64 multimodal vision (`jpeg`/`png`/`webp`), Gemma 4 `reasoning_content`, wildcard CORS |
| **Default Listen Address** | `0.0.0.0:8080` (LAN enabled by default; switchable to `127.0.0.1` and ports `1024–65535`) |

---

## Qualcomm Hexagon NPU Acceleration

This fork bundles the official **LiteRT Qualcomm NPU Dispatch** (`com.google.ai.edge.litert:litert-npu-runtime-qualcomm:2.5.0`) and **Qualcomm QNN / QAIRT Runtime** (`com.qualcomm.qti:qnn-runtime:2.53.0`, with `useLegacyPackaging = true` so `.so` libraries unpack into `nativeLibraryDir`).

Compatible Snapdragon devices (e.g., **Snapdragon 8 Gen 2 / 8 Gen 3 / 8 Elite / 8 Elite Gen 5**) can run AOT-compiled `.litertlm` NPU models directly on the **Hexagon NPU**—such as `litert-community/Gemma3-1B-IT` (`*_sm8650.litertlm`) or community Gemma 4 NPU builds (`mortenfc/gemma-4-litert-npu`, `Fertroll10/gemma-4-E2B-it-litert-lm-npu`)—with dramatically lower latency, higher decode speed, and much lower App PSS RAM usage.

### Sample Benchmark — Galaxy Z Flip 6 (Snapdragon 8 Gen 3 / `SM8650`, Gemma 4 E2B)

| Metric | NPU (`SM8650`) | GPU | CPU |
| :--- | :---: | :---: | :---: |
| **Short prompt — TTFT (on-device)** | `105 ms` | `242 ms` | `2115 ms` |
| **Short prompt — Decode** | `70.51 tok/s` | `35.17 tok/s` | `12.55 tok/s` |
| **Long prompt — TTFT (on-device)** | `100 ms` | `314 ms` | `2164 ms` |
| **Long prompt — Decode** | `53.00 tok/s` | `32.63 tok/s` | `7.69 tok/s` |
| **App PSS RAM** | `893 MB` | `6573 MB` | `5651 MB` |
| **Battery Temp** | `35.0 °C` | `34.7 °C` | `36.0 °C` |

### Sustained Output Stress Test — NPU (`gemma-4-E2B-it_SM8650.litertlm`, up to `16000`)

| Requested `max_tokens` | Output Chunks (SSE) | Characters | Elapsed | TTFT (on-device) | Sustained Decode | App PSS RAM | Battery Temp (Thermal) |
| :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: |
| **`4000`** | `4000` | `9,508` | `85.37 s` | `129 ms` | `31.94 tok/s` | `773 MB` | `41.3 °C` (`Severe`) |
| **`8000`** | `4024` *(4K AOT cap)* | `9,566` | `89.42 s` | `95 ms` | `30.67 tok/s` | `774 MB` | `47.1 °C` (`Critical`) |
| **`16000`** | `4023` *(4K AOT cap)* | `9,565` | `95.91 s` | `110 ms` | `28.59 tok/s` | `777 MB` | `51.2 °C` (`Critical`) |

> **Note:** `gemma-4-E2B-it_SM8650.litertlm` (`mortenfc/gemma-4-litert-npu`) is AOT-compiled with a fixed **4,096-token** KV cache (`prompt + output ≈ 4,096`), so `8000` and `16000` requests cap cleanly at ~4,024 generated tokens while keeping App PSS RAM flat at ~775 MB. For true 16K context on `SM8650`, use a 16K AOT build such as `gemma-4-E2B-it-v3_Qualcomm_SM8650_4k-16k.litertlm`.

---

## Screenshots

Real screenshots from **AI Edge Gallery API** (`2.0.3`) running on Android:

| Home — Local API Entry | Status, LAN URL & Models | Model Configs Panel | Live Diagnostics & Logs |
| :---: | :---: | :---: | :---: |
| <img src="docs/screenshots/01-home-local-api-card.jpg" width="210" alt="Home screen showing the Local API Server quick-access card" /> | <img src="docs/screenshots/02-server-status-and-models.jpg" width="210" alt="Local API Server Status, OpenAI Base URL, Port, LAN toggle, and Downloaded Models" /> | <img src="docs/screenshots/03-model-configs-panel.jpg" width="210" alt="Local API Server Model configs panel with TopK, TopP, Temperature, Accelerator, and Battery optimization button" /> | <img src="docs/screenshots/04-live-diagnostics-and-logs.jpg" width="210" alt="Local API Server Live Diagnostics and Server Logs cards" /> |

---

## Quick Start (5 Minutes)

### 1. Install the APK on Android

1. Download **`ai-edge-gallery-api-2.0.3-debug.apk`** from the [**Latest Release**](https://github.com/albertosena/edge-galery-api/releases/latest).
2. Enable **Install unknown apps** if prompted and install the APK on an Android 12+ device.

> [!IMPORTANT]
> Because this fork uses `applicationId = com.google.aiedge.gallery`, uninstall the official Google Play version of Google AI Edge Gallery first if it is already installed on the same device to avoid a package signature conflict.

### 2. Configure Your Hugging Face Access Token (Gated Models)

Gated models in the catalog—such as **Gemma 4**, **Gemma 3n**, and **Gemma 3**—require a Hugging Face access token to download. Because this open-source fork does not bundle Google's private OAuth client credentials, the quickest way to authenticate in the prebuilt APK is pasting a free Hugging Face **Read** token directly inside the app:

1. **Accept the model license on Hugging Face:** Sign in to [Hugging Face](https://huggingface.co/), open the model page you want under the [LiteRT Community](https://huggingface.co/litert-community) (for example Gemma 4 / Gemma 3n), and accept its license agreement.
2. **Create a Read token:** Go to [**Hugging Face → Settings → Access Tokens**](https://huggingface.co/settings/tokens), click **Create new token**, choose **Read** permissions, and copy the generated `hf_...` token.
3. **Paste the token in the app:**
   - Open the app and tap the **menu button (☰)** in the top-left corner of the Home screen.
   - Tap **Settings** and scroll to **HuggingFace access token**.
   - Tap **"Enter token manually"**, paste your `hf_...` token, and tap the **checkmark icon** (or keyboard **Done**) to save it.

The token is stored locally on your device and sent automatically as a Bearer token whenever you download gated models or browse/import repositories from Hugging Face.

### 3. Download or Import a LiteRT-LM Model

Open the model catalog (via **Browse all models** inside Local API Server, or **Models** in the navigation drawer) and download a supported LiteRT-LM model (for example `Gemma-4-E2B-it`, `Gemma-4-E4B-it`, `Gemma-3n-E2B-it`, `Gemma-3n-E4B-it`, or `Gemma3-1B-IT` from [`model_allowlists/`](model_allowlists/)), or import your own local `.litertlm` file.

### 4. Start the Local API Server

1. Open **Local API Server** from the Home screen quick-access card (`Local API Server`) or the navigation drawer (`Local API`).
2. Select a downloaded LiteRT-LM model in the **Downloaded Models** card.
3. Adjust **Model configs** if desired (e.g., Accelerator, Max tokens, TopK, TopP, Temperature, Enable thinking).
4. Choose a port (default `8080`) and leave **Allow LAN access** enabled for Wi-Fi clients (or disable it to bind only to `127.0.0.1`).
5. Tap **Start Server**. On Android 17 (`targetSdk = 37`), approve the **Local network** (`ACCESS_LOCAL_NETWORK`) runtime permission prompt when prompted so LAN clients can connect.
6. Tap the copy button next to **OpenAI Base URL** (for example `http://192.168.1.42:8080/v1`).

> [!TIP]
> **Prefer a wired USB connection?** Keep **Allow LAN access** off (or on) and forward the port over ADB from your computer:
> ```bash
> adb forward tcp:8080 tcp:8080
> ```
> Then point any client on your host machine to `http://127.0.0.1:8080/v1`.

### 5. Verify the Server

```bash
export GALLERY_BASE="http://192.168.1.42:8080"

# 1. Health check
curl -s "$GALLERY_BASE/health"

# 2. Discover the exact active model ID
curl -s "$GALLERY_BASE/v1/models"

# 3. Run a chat completion
curl -s "$GALLERY_BASE/v1/chat/completions" \
  -H "Content-Type: application/json" \
  -d '{
    "model": "Gemma-4-E2B-it",
    "messages": [
      {"role": "system", "content": "You are a concise assistant."},
      {"role": "user", "content": "Explain on-device inference in one sentence."}
    ]
  }'
```

---

## Local API Server & On-Device UI

### Background Execution & Networking

- **Foreground Service Persistence:** `LocalApiForegroundService` runs with `FOREGROUND_SERVICE_DATA_SYNC` and `START_STICKY`, holds a non-reference-counted `PARTIAL_WAKE_LOCK` and `WIFI_MODE_FULL_LOW_LATENCY` `WifiLock`, and displays an ongoing notification showing the active base URL with a one-tap **Stop** action.
- **Smart LAN Binding & IP Discovery:**
  - **Allow LAN access = ON** (default): binds to `0.0.0.0` and resolves the device's LAN IPv4 address prioritizing `wlan*`/`wifi*` interfaces, then `eth*`/`en*`, then other non-loopback site-local interfaces.
  - **Allow LAN access = OFF**: binds strictly to `127.0.0.1` (localhost-only / `adb forward`).
- **Android 17 Local Network Permission:** Declares and dynamically checks/requests `android.permission.ACCESS_LOCAL_NETWORK` when starting with LAN access enabled on devices that define the permission.
- **Browser & Open WebUI Direct Connections CORS:** Every response includes:
  - `Access-Control-Allow-Origin: *`
  - `Access-Control-Allow-Methods: GET, POST, OPTIONS`
  - `Access-Control-Allow-Headers: Authorization, Content-Type, Accept, Origin, X-Requested-With`
  - Preflight `OPTIONS` requests on any path return `204 No Content`.

### On-Device UI Cards

The **Local API Server** screen ([`LocalApiServerScreen.kt`](Android/src/app/src/main/java/com/google/ai/edge/gallery/server/LocalApiServerScreen.kt)) is organized into five real-time cards:

| # | Card | Controls & Telemetry |
| :-: | :--- | :--- |
| **1** | **Status & Connection** | Live status badge (`Stopped` / `Starting` / `Running`), active model name, copyable **OpenAI Base URL**, editable **Port** (`1024–65535`), **Allow LAN access** toggle, inline error banner, and **Start Server / Stop Server** button. |
| **2** | **Downloaded Models** | Lists all downloaded LiteRT-LM models with radio selection, supported accelerators (e.g. `GPU / CPU`), **Vision** capability badge when `supportImage` is true, and a **Browse all models** shortcut. |
| **3** | **Model Configs** | Embeds the app's native `ConfigEditorsPanel` for the selected model: **Max tokens** (editable slider/input on variable-context models like Gemma 4: `2,000–32,000`, default `4,000`; read-only label on fixed-context and imported models), **TopK**, **TopP**, **Temperature**, **Visual token budget** dropdown (vision models), **Accelerator** segmented selector, **Enable thinking** switch (thinking-capable models), **Enable speculative decoding** switch (when supported by model metadata), **Restore default**, plus an **Allow unrestricted battery use** shortcut to Android battery optimization settings. |
| **4** | **Live Diagnostics** | Polled every **2 seconds**: App PSS RAM (`MB`), Device RAM (`Avail / Total MB` with `(Low)` warning), Android Thermal Status (`Normal` → `Shutdown`), Battery Temperature (`°C`), Last TTFT (`ms`), Decode Speed (`tok/s`), Requests / Last Tokens, and Context Budget (`Used / Reserved` & `Remaining / Limit`). |
| **5** | **Server Logs** | Monospace rolling buffer of the latest **100** timestamped (`[HH:mm:ss]`) events covering lifecycle transitions, `/health`, `/v1/models`, `/v1/chat/completions`, and errors, with a **Clear** button. |

---

## OpenAI-Compatible HTTP API Reference

### Endpoints

| Method | Path | Alias | Description |
| :--- | :--- | :--- | :--- |
| `GET` | `/health` | — | Server liveness and active loaded model status. |
| `GET` | `/v1/models` | `GET /models` | Lists the currently loaded model in OpenAI list format. |
| `POST` | `/v1/chat/completions` | `POST /chat/completions` | Runs chat inference (`stream: false` JSON or `stream: true` SSE). |
| `OPTIONS` | `/{...}` | — | CORS preflight (`204 No Content`). |

#### `GET /health`

```json
{
  "status": "ok",
  "server": "ai-edge-gallery",
  "model_loaded": true,
  "model": "Gemma-4-E2B-it"
}
```

#### `GET /v1/models` (or `GET /models`)

Returns the active model's exact `model.name` (or an empty `data` array if no model is loaded):

```json
{
  "object": "list",
  "data": [
    {
      "id": "Gemma-4-E2B-it",
      "object": "model",
      "created": 0,
      "owned_by": "local"
    }
  ]
}
```

#### `POST /v1/chat/completions` (Non-Streaming Response)

```json
{
  "id": "chatcmpl-8f4e2a1b9c7d4e6f8a0b1c2d",
  "object": "chat.completion",
  "created": 1766282414,
  "model": "Gemma-4-E2B-it",
  "choices": [
    {
      "index": 0,
      "message": {
        "role": "assistant",
        "content": "On-device inference executes AI models locally on your phone for privacy and offline speed.",
        "reasoning_content": "The user wants a one-sentence explanation..."
      },
      "finish_reason": "stop"
    }
  ],
  "usage": {
    "prompt_tokens": 24,
    "completion_tokens": 18,
    "total_tokens": 42
  }
}
```

*(When `reasoning_content` is null/disabled, the field is omitted because `explicitNulls = false`.)*

#### `POST /v1/chat/completions` (Streaming SSE Response)

When `"stream": true`, the server waits for the first token delta (or pre-inference validation failure) **before** committing HTTP `200 OK` SSE headers. This guarantees validation errors (`400`) and pre-first-token failures (`500`) still return standard JSON HTTP errors instead of broken streams.

Once streaming begins (`Content-Type: text/event-stream`, `Cache-Control: no-cache`), chunks are emitted as:

```text
data: {"id":"chatcmpl-...","object":"chat.completion.chunk","created":1766282414,"model":"Gemma-4-E2B-it","choices":[{"index":0,"delta":{"role":"assistant","reasoning_content":"Thinking..."}}]}

data: {"id":"chatcmpl-...","object":"chat.completion.chunk","created":1766282414,"model":"Gemma-4-E2B-it","choices":[{"index":0,"delta":{"content":"On-device inference..."}}]}

data: {"id":"chatcmpl-...","object":"chat.completion.chunk","created":1766282414,"model":"Gemma-4-E2B-it","choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}

data: [DONE]
```

If an error occurs **after** SSE headers have already been flushed, the server emits an OpenAI error JSON event (`data: {"error":{...}}`) followed by `data: [DONE]`.

---

### Request Parameters & Behavior

| Field | Type | Required | Default | Behavior |
| :--- | :--- | :---: | :--- | :--- |
| `model` | `string` | Yes | — | Must **exactly match** the active model's `id` returned by `GET /v1/models` (e.g., `Gemma-4-E2B-it`). |
| `messages` | `array` | Yes | — | Non-empty list of chat messages. See message ordering rules below. |
| `stream` | `boolean` | No | `false` | `false` returns a single `chat.completion` JSON object; `true` streams `chat.completion.chunk` SSE events ending with `data: [DONE]`. |
| `max_tokens` | `integer` | No | Model config / `2048` | Overrides the default output cap (`ConfigKeys.MAX_OUTPUT_TOKENS`, fallback `2048`). Automatically clamped to remaining context: `max(1, contextLimitTokens - promptTokens)`. |
| `expose_thinking` | `boolean` | No | `true` | Controls whether thinking traces are generated and exposed in `reasoning_content`. See [Thinking / Reasoning Traces](#thinking--reasoning-traces-reasoning_content). |
| `temperature` | `number` | No | `null` | Accepted in the JSON body for OpenAI client compatibility. Active sampling parameters (`Temperature`, `TopP`, `TopK`) are configured on-device in the **Model Configs** card (and LiteRT-LM sampler configuration is omitted on NPU/TPU backends). |
| `top_p` | `number` | No | `null` | Accepted in the JSON body for OpenAI client compatibility; active sampling is configured on-device in **Model Configs**. |

Unknown JSON fields sent by OpenAI SDKs or third-party clients are safely ignored (`ignoreUnknownKeys = true`).

#### Message Ordering & Role Rules

- **`system` messages (0 or more):** Text-only (`image_url` parts are rejected with `invalid_messages`). Multiple non-empty system messages are joined with `\n\n` and passed as LiteRT-LM `systemInstruction`.
- **Conversation history messages (all non-system messages before the last):** Must have role `user` or `assistant` and be **text-only**. Other roles (such as `tool`) return `invalid_messages`.
- **Final non-system message:** **Must** have role `user` and contain non-empty text and/or image part(s).
- **Content formats:** Supports plain string content (`"content": "Hello"`) and OpenAI multimodal content arrays (`[{"type": "text", "text": "..."}, {"type": "image_url", ...}]`).

---

### Multimodal Vision Inputs

Vision requests are supported when the active loaded model has `supportImage == true` (indicated by the **Vision** badge in the **Downloaded Models** card, e.g., `Gemma-4-E2B-it`, `Gemma-4-E4B-it`, `Gemma-3n-E2B-it`, `Gemma-3n-E4B-it`):

- **Allowed position:** Final `user` message only (images in `system` or earlier history turns return `invalid_messages`).
- **Accepted schemas:**
  - Standard OpenAI object form: `{"type": "image_url", "image_url": {"url": "data:image/png;base64,..."}}`
  - String shorthand form: `{"type": "image_url", "image_url": "data:image/png;base64,..."}`
- **Allowed MIME types:** `image/jpeg`, `image/png`, `image/webp` (case-insensitive).
- **Maximum decoded size:** **8 MiB** (`8,388,608` bytes) per image. Larger payloads return `400 image_too_large`.
- **Offline-only decoding:** Remote `http://` / `https://` image URLs are **not** fetched; images must be inline base64 data URLs. Decoded images are re-encoded to PNG via Android `BitmapFactory` before passing `Content.ImageBytes` to LiteRT-LM.

---

### Thinking / Reasoning Traces (`reasoning_content`)

For thinking-capable models such as **Gemma 4** (`Gemma-4-E2B-it`, `Gemma-4-E4B-it`), thinking is controlled by a two-key gate:

1. The model's on-device **Enable thinking** switch in **Model Configs** must be **ON** (`ConfigKeys.ENABLE_THINKING`), **AND**
2. The request must have `"expose_thinking": true` (which is the default when omitted).

When both are enabled, LiteRT-LM's thought channel is passed through in:
- Non-streaming responses: `choices[0].message.reasoning_content`
- Streaming chunks: `choices[0].delta.reasoning_content`

Setting `"expose_thinking": false` in the request disables thinking for that inference call and strips `reasoning_content` from both streaming and non-streaming responses.

---

### Token Estimation & Context Budgeting

- **Text token estimate:** `max(1, ceil(trimmedText.length / 3.5))`
- **Image token estimate:** `256` tokens per image
- **Context limit:** Reads the active model's configured `ConfigKeys.MAX_TOKENS` (fallback `4096`). If `promptTokens >= contextLimitTokens`, the request fails immediately with `400 context_length_exceeded`.
- **Output reservation:** `reservedOutputTokens = min(requestedMaxTokens, max(1, contextLimitTokens - promptTokens))`. Both prompt usage and reserved output budget are reflected live in the **Live Diagnostics** card.

---

### Error Codes

All error responses use the standard OpenAI error envelope:

```json
{
  "error": {
    "message": "Requested model 'gpt-4o' does not match active model 'Gemma-4-E2B-it'.",
    "type": "invalid_request_error",
    "code": "model_not_found"
  }
}
```

| Error Code | HTTP Status | Error Type | Cause |
| :--- | :---: | :--- | :--- |
| `invalid_request` | `400` | `invalid_request_error` | Malformed JSON body or missing required top-level fields (`model`, `messages`). |
| `model_not_loaded` | `400` | `invalid_request_error` | No LiteRT-LM model is currently initialized/active in `ActiveModelRegistry`. |
| `model_not_found` | `400` | `invalid_request_error` | `request.model` does not exactly match the active model's `id` from `/v1/models`. |
| `invalid_messages` | `400` | `invalid_request_error` | Empty `messages`, no non-system messages, final message role is not `user`, unsupported history role, empty final user message, or image placed in `system`/history. |
| `unsupported_modality` | `400` | `invalid_request_error` | Image input was sent to an active model with `supportImage == false`. |
| `invalid_image` | `400` | `invalid_request_error` | Non-data-URL image (e.g., `https://`), unsupported MIME type, malformed/empty base64, or undecodable image bytes. |
| `image_too_large` | `400` | `invalid_request_error` | Decoded image exceeds the **8 MiB** (`8,388,608` bytes) limit. |
| `context_length_exceeded` | `400` | `invalid_request_error` | Estimated prompt tokens are greater than or equal to the model's configured `MAX_TOKENS` context limit. |
| `inference_error` | `500` *(or mid-stream SSE event)* | `server_error` | Runtime failure inside LiteRT-LM conversation reset or generation. |

---

## Client Integration Recipes

### `curl`

#### Streaming SSE Chat Completion

```bash
curl -N http://192.168.1.42:8080/v1/chat/completions \
  -H "Content-Type: application/json" \
  -d '{
    "model": "Gemma-4-E2B-it",
    "stream": true,
    "expose_thinking": true,
    "max_tokens": 512,
    "messages": [
      {"role": "user", "content": "Give me 3 bullet points on edge AI."}
    ]
  }'
```

#### Multimodal Vision Request (Base64 Data URL)

```bash
IMG_B64=$(base64 -w 0 photo.jpg)

curl -s http://192.168.1.42:8080/v1/chat/completions \
  -H "Content-Type: application/json" \
  -d "{
    \"model\": \"Gemma-4-E2B-it\",
    \"messages\": [
      {
        \"role\": \"user\",
        \"content\": [
          {\"type\": \"text\", \"text\": \"Describe what you see in this image.\"},
          {\"type\": \"image_url\", \"image_url\": {\"url\": \"data:image/jpeg;base64,${IMG_B64}\"}}
        ]
      }
    ]
  }"
```

---

### Open WebUI (Standard & Direct Connections)

1. Ensure your computer/server running Open WebUI and your Android device are on the same Wi-Fi LAN (or bridged via `adb forward tcp:8080 tcp:8080`).
2. **Backend OpenAI Connection (Admin Settings → Connections → OpenAI API):**
   - **URL:** `http://<phone-ip>:8080/v1`
   - **API Key:** any non-empty placeholder (e.g., `local`)
   - Click **Verify Connection** — Open WebUI discovers the active model from `GET /v1/models`.
3. **Browser Direct Connections (Settings → Connections → Direct Connections):**
   - Supported out of the box thanks to wildcard CORS headers (`Access-Control-Allow-Origin: *` and `204 No Content` `OPTIONS` preflight).
   - Add `http://<phone-ip>:8080/v1` directly in your browser. *(Note: if Open WebUI is served over HTTPS, modern browsers may block mixed-content HTTP requests unless accessed over HTTP or localhost.)*

---

### OpenAI Python SDK

```bash
pip install openai
```

#### Streaming + `reasoning_content` (Thinking Traces)

```python
from openai import OpenAI

client = OpenAI(
    base_url="http://192.168.1.42:8080/v1",
    api_key="local",  # Required by SDK, ignored by server
)

# Discover active model dynamically
model_id = client.models.list().data[0].id
print(f"Using model: {model_id}\n")

stream = client.chat.completions.create(
    model=model_id,
    stream=True,
    max_tokens=512,
    extra_body={"expose_thinking": True},
    messages=[
        {"role": "system", "content": "Be clear and concise."},
        {"role": "user", "content": "Why is 17 a prime number?"},
    ],
)

for chunk in stream:
    delta = chunk.choices[0].delta
    reasoning = getattr(delta, "reasoning_content", None)
    if reasoning:
        print(f"\033[90m{reasoning}\033[0m", end="", flush=True)
    if delta.content:
        print(delta.content, end="", flush=True)
print()
```

#### Vision Request (Python)

```python
import base64
from pathlib import Path
from openai import OpenAI

client = OpenAI(base_url="http://192.168.1.42:8080/v1", api_key="local")
model_id = client.models.list().data[0].id

img_b64 = base64.b64encode(Path("photo.jpg").read_bytes()).decode("ascii")
resp = client.chat.completions.create(
    model=model_id,
    messages=[
        {
            "role": "user",
            "content": [
                {"type": "text", "text": "What objects are in this photo?"},
                {
                    "type": "image_url",
                    "image_url": {"url": f"data:image/jpeg;base64,{img_b64}"},
                },
            ],
        }
    ],
)
print(resp.choices[0].message.content)
```

---

### OpenAI Node.js / TypeScript SDK

```bash
npm install openai
```

```ts
import OpenAI from "openai";

const client = new OpenAI({
  baseURL: "http://192.168.1.42:8080/v1",
  apiKey: "local",
});

const models = await client.models.list();
const modelId = models.data[0]?.id;
if (!modelId) throw new Error("No active model loaded on device.");

const stream = await client.chat.completions.create({
  model: modelId,
  stream: true,
  max_tokens: 512,
  messages: [{ role: "user", content: "Write a TypeScript debounce helper." }],
});

for await (const chunk of stream) {
  const delta = chunk.choices[0]?.delta as {
    content?: string;
    reasoning_content?: string;
  };
  if (delta?.content) process.stdout.write(delta.content);
}
process.stdout.write("\n");
```

---

### Coding Agents & CLI Tools

Any client supporting custom OpenAI-compatible endpoints—such as **Continue**, **Cline**, **OpenCode**, or **Aider**—can connect using:

- **Base URL:** `http://<phone-ip>:8080/v1` (or `http://127.0.0.1:8080/v1` over `adb forward`)
- **API Key:** `local`
- **Model ID:** exact ID from `GET /v1/models` (e.g., `Gemma-4-E2B-it`)

> [!NOTE]
> The HTTP endpoint does **not** currently implement OpenAI `tools`/`tool_calls` schemas or `role: "tool"` history messages. Configure coding tools in standard chat/autocomplete/diff modes (or disable native OpenAI function-calling mode), and increase **Max tokens** on-device (e.g., `8,000–32,000` on Gemma 4) for larger code prompts.

---

## Architecture & Codebase Map

```text
OpenAI Clients (Open WebUI, Python/Node SDK, curl, LAN / adb forward)
                                │
                                ▼  HTTP / SSE + Wildcard CORS
        ┌───────────────────────────────────────────────┐
        │   LocalApiForegroundService (START_STICKY)    │
        │   WakeLock + Low-Latency WifiLock + Notif     │
        │                       │                       │
        │         LocalApiServer (Ktor CIO 3.4.3)       │
        │   /health · /v1/models · /v1/chat/completions │
        └───────────────────────┬───────────────────────┘
                                │
                                ▼
                     OpenAiInferenceGateway
           (validation, image PNG re-encode, budgeting)
                                │
                                ▼
              ConversationExecutionGate (Mutex)
                                │
                                ▼
                      ActiveModelRegistry
                                │
                                ▼
             LiteRT-LM 0.21.0 (CPU / GPU / NPU·TPU)
                                │
        ┌───────────────────────┴───────────────────────┐
        ▼                                               ▼
LocalApiTelemetryStore                          DeviceDiagnostics
(100-entry logs, TTFT, tok/s, budget)     (PSS RAM, Thermal, Battery °C)
        └───────────────────────┬───────────────────────┘
                                ▼
            LocalApiServerScreen (Jetpack Compose UI)
```

### Server Source Files

Located in [`Android/src/app/src/main/java/com/google/ai/edge/gallery/server/`](Android/src/app/src/main/java/com/google/ai/edge/gallery/server/):

| File | Responsibility |
| :--- | :--- |
| [`LocalApiServer.kt`](Android/src/app/src/main/java/com/google/ai/edge/gallery/server/LocalApiServer.kt) | Embedded Ktor CIO `3.4.3` engine, CORS interceptor, `/health`, `/v1/models` (`/models`), `/v1/chat/completions` (`/chat/completions`), non-streaming & SSE streaming pipelines. |
| [`OpenAiModels.kt`](Android/src/app/src/main/java/com/google/ai/edge/gallery/server/OpenAiModels.kt) | OpenAI request/response/chunk/error DTOs, multimodal text & image URL extractors, base64 data URL decoder (8 MiB cap), and token count estimator. |
| [`OpenAiInferenceGateway.kt`](Android/src/app/src/main/java/com/google/ai/edge/gallery/server/OpenAiInferenceGateway.kt) | Validates model/messages/images/context budget, re-encodes images to PNG, resets conversation under mutex, invokes LiteRT-LM `sendMessageAsync`, and surfaces `reasoning_content`. |
| [`LocalApiForegroundService.kt`](Android/src/app/src/main/java/com/google/ai/edge/gallery/server/LocalApiForegroundService.kt) | Foreground `DATA_SYNC` service owning server lifecycle, `PARTIAL_WAKE_LOCK`, `WIFI_MODE_FULL_LOW_LATENCY` `WifiLock`, and persistent notification with Stop action. |
| [`LocalApiController.kt`](Android/src/app/src/main/java/com/google/ai/edge/gallery/server/LocalApiController.kt) | Singleton coordinator exposing `StateFlow<LocalApiState>`, port validation, LAN IPv4 discovery (`wlan`/`wifi` → `eth`/`en` → others), and service start/stop dispatch. |
| [`ActiveModelRegistry.kt`](Android/src/app/src/main/java/com/google/ai/edge/gallery/server/ActiveModelRegistry.kt) | Thread-safe registry tracking the single currently initialized `LlmModelInstance` exposed to the HTTP API. |
| [`ConversationExecutionGate.kt`](Android/src/app/src/main/java/com/google/ai/edge/gallery/server/ConversationExecutionGate.kt) | Coroutine `Mutex` serializing LiteRT-LM conversation resets and inference execution across concurrent callers. |
| [`LocalApiTelemetryStore.kt`](Android/src/app/src/main/java/com/google/ai/edge/gallery/server/LocalApiTelemetryStore.kt) | Reactive store for the rolling 100-entry `[HH:mm:ss]` log buffer, TTFT, decode `tok/s`, request counters, and context budget snapshots. |
| [`DeviceDiagnostics.kt`](Android/src/app/src/main/java/com/google/ai/edge/gallery/server/DeviceDiagnostics.kt) | Point-in-time collector for app PSS RAM, device available/total RAM, low-memory flag, battery temperature (`°C`), and Android thermal status. |
| [`LocalApiServerScreen.kt`](Android/src/app/src/main/java/com/google/ai/edge/gallery/server/LocalApiServerScreen.kt) | Jetpack Compose UI implementing the 5 dashboard cards, Android 17 `ACCESS_LOCAL_NETWORK` permission flow, `ConfigEditorsPanel` integration, and battery settings shortcut. |

### Automated JVM Unit Tests (30 Tests)

Located in [`Android/src/app/src/test/java/com/google/ai/edge/gallery/server/`](Android/src/app/src/test/java/com/google/ai/edge/gallery/server/):

| Test Suite | Tests | Coverage |
| :--- | :---: | :--- |
| [`LocalApiServerRoutesTest.kt`](Android/src/app/src/test/java/com/google/ai/edge/gallery/server/LocalApiServerRoutesTest.kt) | 12 | Ktor test-host verification of `/health`, `/v1/models`, `/models`, `/v1/chat/completions`, `/chat/completions`, CORS headers & `OPTIONS` preflight, SSE streaming, `expose_thinking` toggle, and pre-first-token error status codes. |
| [`LocalApiTelemetryStoreTest.kt`](Android/src/app/src/test/java/com/google/ai/edge/gallery/server/LocalApiTelemetryStoreTest.kt) | 9 | 100-entry log eviction, TTFT & decode `tok/s` calculations, context budget clamping, and state clearing. |
| [`OpenAiModelsTest.kt`](Android/src/app/src/test/java/com/google/ai/edge/gallery/server/OpenAiModelsTest.kt) | 9 | Text extraction, object & string `image_url` parsing, base64 MIME/size validation (`8 MiB`), `extractTextOnlyOrThrow`, and token estimation. |

---

## Retained Upstream Gallery Features

In addition to the Local API Server, this fork preserves the full upstream [Google AI Edge Gallery `v1.0.25`](https://github.com/google-ai-edge/gallery) Android feature set—all running 100% on-device:

- **Agent Skills:** Modular on-device tool-augmented assistant (Wikipedia grounding, maps, visual summary cards, URL-loaded skills; see [`skills/README.md`](skills/README.md) and [`mcp/README.md`](mcp/README.md)).
- **AI Chat with ASR & TTS:** Conversational chat with on-device speech recognition dictation and text-to-speech playback.
- **Ask Image:** Multimodal visual Q&A from camera or gallery.
- **Audio Scribe:** Real-time on-device voice transcription and translation.
- **Prompt Lab:** Single-turn prompt playground with fine-grained sampling controls.
- **Decision Lab:** On-device structured decision-making demos (including AI Dino Run and Photo Check).
- **Scrapbook:** On-device interactive image segmentation (Magic Touch) to extract object cutouts and build collages.
- **XR Language Teacher:** Visual/voice/text language tutoring with vocabulary cards and Android XR glasses support.
- **Instant Media Search:** Local natural-language and image-similarity photo search.
- **Video Moment Finder:** Natural-language timestamp search and clip export for local videos.
- **Mobile Actions & Tiny Garden:** Offline function-calling demos powered by finetuned FunctionGemma 270M (see [`Function_Calling_Guide.md`](Function_Calling_Guide.md)).
- **Model Management & Benchmark:** Download allowlisted models ([`model_allowlists/`](model_allowlists/)), import custom `.litertlm` checkpoints, and benchmark hardware throughput.

---

## Build from Source & Development

### Toolchain & Dependencies

| Component | Version |
| :--- | :--- |
| **JDK** | 21 (Temurin / OpenJDK 21) |
| **Android SDK** | `compileSdk = 37.1`, `targetSdk = 37`, `minSdk = 31` |
| **Gradle Wrapper** | `9.3.1` (AGP `9.1.1`, Kotlin `2.2.21`) |
| **Ktor Server** | `3.4.3` (`ktor-server-core`, `ktor-server-cio`, `ktor-server-content-negotiation`, `ktor-serialization-kotlinx-json`) |
| **LiteRT-LM** | `com.google.ai.edge.litertlm:litertlm-android:0.21.0` |

### Clone, Test & Build Commands

```bash
git clone https://github.com/albertosena/edge-galery-api.git
cd edge-galery-api/Android/src

# Run JVM unit tests (includes all 30 server unit tests)
./gradlew :app:testDebugUnitTest

# Build debug APK
./gradlew assembleDebug

# Build release APK
./gradlew assembleRelease

# Install directly onto a connected Android device via ADB
./gradlew installDebug
```

- **Optional Hugging Face OAuth Setup:** To enable in-app sign-in for gated Hugging Face repositories in custom local builds, follow [`DEVELOPMENT.md`](DEVELOPMENT.md).

---

## Security, Limitations & Troubleshooting FAQ

### Security Notice

- **No Authentication & No TLS:** The embedded HTTP server serves plain HTTP with no API key validation and permissive CORS (`*`).
- **Use only on trusted private LANs** or disable **Allow LAN access** (`127.0.0.1` only) and tunnel over USB with `adb forward tcp:8080 tcp:8080`. Do not port-forward this service to the public internet.

### Current Limitations

- **Single Active Model:** One LiteRT-LM model is served at a time (switch models by stopping the server, selecting another model, and starting again).
- **Serialized Inference:** Concurrent HTTP requests are serialized cleanly through `ConversationExecutionGate` (`Mutex`) because LiteRT-LM owns a single active conversation session per model instance.
- **Estimated Token Usage:** `usage.prompt_tokens` and `usage.completion_tokens` are character/image heuristics (`ceil(chars / 3.5)`, `256` per image), not exact tokenizer counts.
- **No Remote Image Fetching:** Images must be inline `data:image/{jpeg,png,webp};base64,...` strings (≤ 8 MiB decoded).
- **On-Device Sampling Parameters:** `temperature` and `top_p` in HTTP payloads are accepted for compatibility, while active `Temperature`, `TopP`, and `TopK` values come from the on-device **Model Configs** card.
- **Not Yet Implemented on HTTP API:** `/v1/embeddings` and OpenAI `tools`/`tool_calls`/`role: "tool"` schemas.

### Troubleshooting FAQ

<details>
<summary><strong>1. LAN clients time out or get connection refused on Android 17</strong></summary>

- Confirm **Allow LAN access** is toggled **ON** (server binds `0.0.0.0`) and both devices are on the same Wi-Fi network without AP client isolation.
- On Android 17 (`targetSdk = 37`), ensure the **Local network** (`ACCESS_LOCAL_NETWORK`) permission is granted in **Android App Settings → Permissions**.
- Verify locally over USB using `adb forward tcp:8080 tcp:8080` and `curl http://127.0.0.1:8080/health`.

</details>

<details>
<summary><strong>2. HTTP 400 <code>model_not_found</code> when sending requests</strong></summary>

The `model` field in `POST /v1/chat/completions` must **exactly match** the active model's `id` returned by `GET /v1/models` (for example `Gemma-4-E2B-it`, case-sensitive). Query `/v1/models` first to copy the exact string.

</details>

<details>
<summary><strong>3. <code>reasoning_content</code> is missing on Gemma 4</strong></summary>

Both switches must be enabled:
1. On the phone, stop the server, open **Model Configs**, toggle **Enable thinking** ON, and restart the server.
2. In your HTTP request, omit `expose_thinking` (defaults to `true`) or explicitly pass `"expose_thinking": true`.

</details>

<details>
<summary><strong>4. HTTP 400 <code>context_length_exceeded</code> on moderate prompts (especially imported models)</strong></summary>

- **Variable-context models (e.g., `Gemma-4-E2B-it`, `Gemma-4-E4B-it`):** Stop the server, raise **Max tokens** in the **Model Configs** card (default `4,000`, up to `32,000` depending on device RAM), and start the server again.
- **Custom imported `.litertlm` models:** **Default max tokens** defaults to **1,024** and is configured in the **Import model** dialog (`100–4,096`) because imported models display `Max tokens` as a read-only label in **Model Configs**; re-import the model with a higher value if needed.
- **Fixed-context models (e.g., `Gemma3-1B-IT` at `1,024`, `Gemma-3n-*` at `4,096`):** Shorten the prompt/history or switch to a larger-context checkpoint such as Gemma 4.
- Monitor prompt + reserved output usage via the **Context Budget** rows in **Live Diagnostics**.

</details>

<details>
<summary><strong>5. Connections drop or stall when the phone screen turns off</strong></summary>

Tap **Allow unrestricted battery use** inside the **Model Configs** card to exempt the app from aggressive OEM battery optimization / Doze throttling. Keep the persistent foreground notification active while serving requests.

</details>

<details>
<summary><strong>6. Out-of-memory crashes, slow decode speed, or thermal throttling</strong></summary>

Watch **Live Diagnostics** while running requests:
- If **Device RAM** shows `(Low)` or the app exits during model load, lower **Max tokens** or switch to a smaller checkpoint (e.g., `Gemma-4-E2B-it` or `Gemma3-1B-IT`).
- If **Thermal Status** rises to `Moderate`/`Severe`, allow the device to cool or compare **GPU** vs **CPU** accelerators in **Model Configs**.

</details>

---

## Feedback, License & Ecosystem Links

### Issues & Support (This Fork)

Please open issues for the **Local API Server** and fork-specific behavior on this repository (not upstream):

- **All Issues:** [albertosena/edge-galery-api/issues](https://github.com/albertosena/edge-galery-api/issues)
- **Bug Report:** [Report a bug](https://github.com/albertosena/edge-galery-api/issues/new?template=bug_report.md) *(see also [`Bug_Reporting_Guide.md`](Bug_Reporting_Guide.md))*
- **Feature Request:** [Request a feature](https://github.com/albertosena/edge-galery-api/issues/new?template=feature_request.md)
- **Support Question:** [Ask for support](https://github.com/albertosena/edge-galery-api/issues/new?template=support_request.md)

### License

Licensed under the **Apache License, Version 2.0**. See [`LICENSE`](LICENSE) for full terms.

### Upstream & Ecosystem Resources

- [Google AI Edge Gallery (Upstream Repository)](https://github.com/google-ai-edge/gallery)
- [Google AI Edge Gallery Project Wiki](https://github.com/google-ai-edge/gallery/wiki)
- [LiteRT-LM Runtime](https://github.com/google-ai-edge/LiteRT-LM)
- [Hugging Face LiteRT Community Models](https://huggingface.co/litert-community)
- [Google AI Edge Documentation](https://ai.google.dev/edge)
