# AI Edge Gallery API — HTTP Schema Reference

Complete contract for the embedded Ktor CIO server running inside `LocalApiForegroundService` (`com.google.aiedge.gallery`).

Default listen address: `0.0.0.0:8080` (LAN enabled) or `127.0.0.1:8080` (loopback / `adb forward tcp:8080 tcp:8080`).

---

## 1. Authentication, Access Control & CORS

### CORS Headers (all routes)

- `Access-Control-Allow-Origin: *`
- `Access-Control-Allow-Methods: GET, POST, PUT, PATCH, DELETE, OPTIONS`
- `Access-Control-Allow-Headers: Authorization, Content-Type, Accept, Origin, X-Requested-With`
- Preflight `OPTIONS /{...}` returns `204 No Content`.

### Security Boundaries

| Route Group | Gate & Auth Rules |
| :--- | :--- |
| `GET /health`, `GET /v1/models` (`/models`), `POST /v1/chat/completions` (`/chat/completions`) | Available whenever the Local API Server is running on the bound interface. |
| `/api/v1/*` (Remote Control) | 1. Requires `enable_remote_control = true` (otherwise `403 Forbidden`, `code: "remote_control_disabled"`).<br>2. Non-loopback requests (`remoteHost` not `127.0.0.1` / `::1`) require `allow_lan_remote_control = true` (otherwise `403 Forbidden`, `code: "lan_remote_control_disabled"`).<br>3. Requires `Authorization: Bearer <token>` when a Remote Control token is configured (missing/invalid -> `401 Unauthorized`, `code: "unauthorized"`). |

> Raw Hugging Face (`hf_...`) tokens and Remote Control Bearer tokens are never returned in any HTTP response body.

---

## 2. OpenAI & Health Endpoints

### `GET /health`

Returns server liveness and whether a LiteRT-LM model is currently loaded.

```json
{
  "status": "ok",
  "server": "ai-edge-gallery",
  "model_loaded": true,
  "model": "Gemma-4-E2B-it"
}
```

### `GET /v1/models` (alias: `GET /models`)

Lists the single active model in OpenAI list format (or empty `data` when unloaded).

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

### `POST /v1/chat/completions` (alias: `POST /chat/completions`)

Executes inference against the active LiteRT-LM model (serialized via `ConversationExecutionGate`).

**Request Body:**

```json
{
  "model": "Gemma-4-E2B-it",
  "messages": [
    { "role": "system", "content": "You are a concise assistant." },
    {
      "role": "user",
      "content": [
        { "type": "image_url", "image_url": { "url": "data:image/png;base64,..." } },
        { "type": "text", "text": "Describe this image." }
      ]
    }
  ],
  "stream": false,
  "temperature": 0.7,
  "top_p": 0.9,
  "max_tokens": 512,
  "expose_thinking": true
}
```

- **Vision rules**: `image_url` must be a base64 data URL with MIME `image/jpeg`, `image/png`, or `image/webp`, decoded size `<= 8,388,608` bytes (`8 MiB`), allowed only in the final `user` message and only when the active model supports images (`supportImage == true`).
- **Thinking**: when `expose_thinking` is `true` (default) and model config `enable_thinking` is enabled, reasoning tokens are returned in `reasoning_content`; otherwise `reasoning_content` is omitted.
- **Token estimation & budget**: prompt tokens are estimated (`ceil(chars / 3.5)` + `256` per image) against `max_tokens` (default `4096`); exceeding context returns `400 context_length_exceeded`.

**Non-Streaming Response (`200 OK`):**

```json
{
  "id": "chatcmpl-...",
  "object": "chat.completion",
  "created": 1766282414,
  "model": "Gemma-4-E2B-it",
  "choices": [
    {
      "index": 0,
      "message": {
        "role": "assistant",
        "content": "Final answer text.",
        "reasoning_content": "Optional thinking trace."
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

**Streaming Response (`stream: true`, `200 OK`, `text/event-stream`):**

The server awaits the first token delta before committing HTTP `200` headers so validation failures still return JSON `400`/`500` errors. Chunks emit `delta.reasoning_content` and `delta.content`, ending with `finish_reason: "stop"` and `data: [DONE]`.

---

## 3. Remote Control Endpoints (`/api/v1/*`)

### Status, Diagnostics & Logs

#### `GET /api/v1/status`
Returns server bind state, remote control flags, and active model status.

```json
{
  "running": true,
  "host": "0.0.0.0",
  "port": 8080,
  "base_url": "http://192.168.1.42:8080/v1",
  "remote_control_enabled": true,
  "allow_lan_remote_control": false,
  "auth_required": true,
  "model_loaded": true,
  "active_model": "Gemma-4-E2B-it",
  "active_task_id": "llm_chat",
  "loading": false
}
```

#### `GET /api/v1/diagnostics`
Returns point-in-time `DeviceDiagnostics` + `LocalApiTelemetryStore` metrics and context budget.

```json
{
  "device": {
    "app_memory_mb": 1420,
    "available_ram_mb": 4820,
    "total_ram_mb": 11500,
    "low_memory": false,
    "battery_temp_c": 34.5,
    "thermal_status": "Normal"
  },
  "inference": {
    "last_ttft_ms": 420,
    "last_tokens_per_second": 24.6,
    "last_generated_tokens": 64,
    "total_requests": 12
  },
  "context_budget": {
    "prompt_tokens": 128,
    "reserved_output_tokens": 1024,
    "remaining_tokens": 2944,
    "context_limit_tokens": 4096
  }
}
```

`thermal_status` values: `Normal`, `Light`, `Moderate`, `Severe`, `Critical`, `Emergency`, `Shutdown`, `Unknown`.

#### `GET /api/v1/logs` (query: `?tail=<N>`)
Returns rolling buffer of up to 100 timestamped (`HH:mm:ss`) log entries.

```json
{
  "entries": [
    { "timestamp": "14:22:05", "message": "Local API server ready at http://192.168.1.42:8080/v1 (bound 0.0.0.0:8080)" }
  ],
  "total": 1
}
```

#### `DELETE /api/v1/logs`
Clears the telemetry log buffer and resets counters. Returns `200 OK`: `{ "cleared": true }`.

---

### Models & Lifecycle

#### `GET /api/v1/models` (query: `?downloaded=true&runtime=litert_lm`)
Lists catalog and imported models with download state, runtime, capabilities, and active marker.

```json
{
  "active_model": "Gemma-4-E2B-it",
  "models": [
    {
      "name": "Gemma-4-E2B-it",
      "display_name": "Gemma-4-E2B-it",
      "runtime": "litert_lm",
      "downloaded": true,
      "active": true,
      "imported": false,
      "size_in_bytes": 2580000000,
      "support_image": true,
      "support_audio": true,
      "support_thinking": true,
      "support_speculative_decoding": false,
      "accelerators": ["GPU", "CPU"],
      "tasks": ["llm_chat", "llm_ask_image"]
    }
  ]
}
```

Valid `runtime` values (`RuntimeType`): `litert_lm`, `aicore`, `mlkit_speech`, `mlkit_asr`, `android_system`, `unknown`.

#### `GET /api/v1/models/{name}`
Returns full metadata and current config entries for model `{name}` (URL-encode `{name}`). Returns `404` if not found.

#### `POST /api/v1/models/load`
Loads or switches the active LiteRT-LM model.

- **Request**: `{ "model": "Gemma-4-E2B-it", "task_id": "llm_chat", "force": false }` (`task_id` and `force` optional)
- **Response (`200 OK`)**: `{ "status": "loaded", "model": "Gemma-4-E2B-it", "task_id": "llm_chat" }`
- **Errors**: `404 model_not_found`, `400 model_not_downloaded`, `409 busy`

#### `POST /api/v1/models/unload`
Unloads the active model and frees device memory.

- **Request**: `{}`
- **Response (`200 OK`)**: `{ "status": "unloaded", "previous_model": "Gemma-4-E2B-it" }`

#### `POST /api/v1/models/reload`
Reinitializes the currently loaded model with its current config values.

- **Request**: `{}`
- **Response (`200 OK`)**: `{ "status": "reloaded", "model": "Gemma-4-E2B-it" }`
- **Errors**: `400 model_not_loaded`, `409 busy`

---

### Model Configuration

#### `GET /api/v1/models/{name}/config`
Returns all declared `Config` entries and their current values, bounds, options, and `need_reinitialization` flags.

```json
{
  "model": "Gemma-4-E2B-it",
  "active": true,
  "configs": [
    {
      "key": "max_tokens",
      "label": "Max tokens",
      "editor_type": "NUMBER_SLIDER",
      "value_type": "INT",
      "value": 4000,
      "default_value": 4000,
      "min": 2000,
      "max": 32000,
      "read_only": false,
      "need_reinitialization": true
    }
  ]
}
```

#### `PATCH /api/v1/models/{name}/config`
Updates one or more config values keyed by `ConfigKey.id`.

- **Request**:
  ```json
  {
    "values": {
      "max_tokens": 8000,
      "topk": 40,
      "topp": 0.9,
      "temperature": 0.7,
      "accelerator": "GPU",
      "enable_thinking": true
    },
    "auto_reload": false
  }
  ```
- **Response (`200 OK`)**:
  ```json
  {
    "model": "Gemma-4-E2B-it",
    "updated_keys": ["max_tokens", "topk", "topp", "temperature", "accelerator", "enable_thinking"],
    "requires_reload": true,
    "reloaded": false,
    "configs": []
  }
  ```

#### `POST /api/v1/models/{name}/config/reset`
Restores all configs on `{name}` to their defaults.

- **Request**: `{ "auto_reload": false }`
- **Response (`200 OK`)**: `{ "model": "Gemma-4-E2B-it", "requires_reload": true, "reloaded": false, "configs": [] }`

---

### Tasks & System Prompts

#### `GET /api/v1/tasks`
Lists registered tasks and whether each has a custom system prompt.

Built-in `Task` IDs (`BuiltInTaskId`): `llm_chat`, `llm_test`, `llm_prompt_lab`, `llm_ask_image`, `llm_ask_audio`, `llm_mobile_actions`, `llm_tiny_garden`, `mp_scrapbook`, `llm_agent_chat`, `smart_album`, `video_moment_finder`, `decision_lab`, `llm_xr_language_teacher`.

#### `GET /api/v1/tasks/{taskId}/system-prompt`
Returns `{ "task_id": "llm_chat", "custom_system_prompt": "...", "default_system_prompt": "", "effective_system_prompt": "..." }`.

#### `PUT /api/v1/tasks/{taskId}/system-prompt`
- **Request**: `{ "system_prompt": "You are a concise assistant." }`
- **Response (`200 OK`)**: `{ "task_id": "llm_chat", "custom_system_prompt": "...", "effective_system_prompt": "..." }`

#### `DELETE /api/v1/tasks/{taskId}/system-prompt`
Clears the custom system prompt, reverting to `default_system_prompt`. Returns `{ "task_id": "llm_chat", "cleared": true, "effective_system_prompt": "" }`.

---

### App Settings, Hugging Face Token & Input History

#### `GET /api/v1/settings`
```json
{
  "theme": "auto",
  "analytics_enabled": true,
  "tos_accepted": true,
  "gemma_terms_accepted": true,
  "remote_control_enabled": true,
  "allow_lan_remote_control": false
}
```

#### `PATCH /api/v1/settings`
- **Request**: `{ "theme": "auto" | "light" | "dark", "analytics_enabled": true | false }` (all fields optional)
- **Response (`200 OK`)**: Updated settings object.

#### `GET /api/v1/settings/hf-token`
Returns masked status only (never exposes raw token):
`{ "configured": true, "masked": "hf_****abcd", "expires_at_ms": 0 }`.

#### `PUT /api/v1/settings/hf-token`
- **Request**: `{ "token": "hf_..." }`
- **Response (`200 OK`)**: `{ "configured": true, "masked": "hf_****abcd" }`

#### `DELETE /api/v1/settings/hf-token`
Clears stored Hugging Face credentials. Returns `{ "configured": false }`.

#### `GET /api/v1/settings/text-input-history`
Returns `{ "history": ["..."], "count": 1 }`.

#### `DELETE /api/v1/settings/text-input-history`
Clears saved text input history. Returns `{ "cleared": true, "count": 0 }`.

---

## 4. `ConfigKey.id` Bounds & Defaults

Derived from `Config.kt`, `Consts.kt`, `Types.kt`, and `ModelUtils.kt`:

| `ConfigKey.id` | Type | Editor | Bounds / Options | Default | Reload Needed |
| :--- | :--- | :--- | :--- | :--- | :---: |
| `max_tokens` | `INT` | Slider (variable-context) or Label (fixed-context) | `100..4096` (import/generic) or `2000..defaultMaxContextLength` (e.g. `2000..32000` on Gemma 4); read-only when `LABEL` | `1024` (or model allowlist default, e.g. `4000`) | Yes |
| `max_output_tokens` | `INT` | Slider | `100..4096` | `1024` | Yes |
| `topk` | `INT` | Slider | `1..100` | `64` | Yes |
| `topp` | `FLOAT` | Slider | `0.0..1.0` | `0.95` | Yes |
| `temperature` | `FLOAT` | Slider | `0.0..2.0` (`0.0..1.0` for AICore) | `1.0` | Yes |
| `accelerator` | `STRING` | Segmented | Model-supported subset of `CPU`, `GPU`, `NPU`, `TPU` | First compatible (`GPU`) | Yes |
| `vision_accelerator` | `STRING` | Segmented | Model-supported subset of `CPU`, `GPU`, `NPU` | `GPU` | Yes |
| `visual_token_budget` | `INT` | Dropdown | Model-specific budget presets (vision models only) | Model default | Yes |
| `enable_thinking` | `BOOLEAN` | Switch | `true` / `false` (thinking-capable models only) | `false` | Yes |
| `enable_speculative_decoding` | `BOOLEAN` | Switch | `true` / `false` (speculative-capable models only) | `false` | Yes |
| `enable_auto_context_compact` | `BOOLEAN` | Switch | `true` / `false` | `false` | No |

---

## 5. Error Format & Status Codes

All error responses use OpenAI-compatible JSON (`OpenAiErrorBody`):

```json
{
  "error": {
    "message": "Human-readable description of the failure.",
    "type": "invalid_request_error",
    "param": null,
    "code": "model_not_loaded"
  }
}
```

| HTTP | Typical `code` Values | Meaning / Resolution |
| :---: | :--- | :--- |
| `400` | `invalid_request`, `invalid_messages`, `model_not_loaded`, `model_not_found`, `model_not_downloaded`, `unsupported_modality`, `invalid_image`, `image_too_large`, `context_length_exceeded`, `config_validation_error` | Malformed request, out-of-range config, wrong/unloaded model ID, unsupported image, or prompt exceeds `max_tokens`. |
| `401` | `unauthorized` | Missing or invalid `Authorization: Bearer <token>` on `/api/v1/*`. |
| `403` | `remote_control_disabled`, `lan_remote_control_disabled` | Remote Control is disabled on the phone, or LAN Remote Control is disabled for non-loopback clients. |
| `404` | `not_found`, `model_not_found`, `task_not_found` | Unknown model name, task ID, or route. |
| `409` | `busy`, `conflict` | Another load/unload/reload or inference operation is already running. |
| `500` | `inference_error`, `internal_error` | LiteRT-LM runtime or server-side failure; inspect `GET /api/v1/logs`. |
| `503` | `service_unavailable` | Model engine not ready or service shutting down. |
