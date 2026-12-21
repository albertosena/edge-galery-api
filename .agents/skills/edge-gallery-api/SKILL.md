---
name: edge-gallery-api
description: >-
  Control, configure, inspect, and test the AI Edge Gallery API Android phone
  LLM server over Wi-Fi LAN or USB (adb forward). Use when the user asks to
  check server health or status, list/load/switch/reload/unload on-device
  LiteRT-LM models (such as Gemma 4, Gemma 3n, Gemma 3, or imported .litertlm
  checkpoints), tune or reset model configs (max_tokens, max_output_tokens,
  topk, topp, temperature, visual_token_budget, accelerator CPU/GPU/NPU,
  vision_accelerator, enable_thinking, enable_speculative_decoding), inspect
  live diagnostics (App PSS RAM, device RAM, thermal status, battery temp,
  TTFT, decode tok/s, context budget) or server logs, manage task system
  prompts, app settings, Hugging Face access token status, or text input
  history, or run OpenAI-compatible chat and multimodal vision smoke tests.
---

# AI Edge Gallery API Control Skill

Manage an Android phone running **AI Edge Gallery API** (`com.google.aiedge.gallery`) via its OpenAI-compatible (`/v1/*`) and Remote Control (`/api/v1/*`) HTTP APIs using the zero-dependency CLI helper [scripts/edge_gallery_ctl.py](./scripts/edge_gallery_ctl.py).

## Target URL & Auth Resolution

All commands accept global flags before or after the subcommand:

- **Base URL** (first match wins; trailing `/` and `/v1` are stripped automatically):
  1. `--url http://<host>:<port>`
  2. `EDGE_GALLERY_URL` environment variable
  3. `GALLERY_BASE` environment variable
  4. Default `http://127.0.0.1:8080`
- **USB ADB forwarding**: pass `--adb` (and optional `--serial <id>`) to auto-locate `adb`, run `adb forward tcp:<port> tcp:<port>`, and target `http://127.0.0.1:<port>`.
- **Bearer token**: `--token <bearer>` or `EDGE_GALLERY_TOKEN` (sent as `Authorization: Bearer <token>` for `/api/v1/*`).
- **Machine-readable output**: pass `--json` to any subcommand.

```bash
CTL="python3 /home/paseo/edge-galery-api/.agents/skills/edge-gallery-api/scripts/edge_gallery_ctl.py"
export EDGE_GALLERY_URL="http://192.168.1.42:8080"
# export EDGE_GALLERY_TOKEN="..."   # set when Remote Control requires Bearer auth
```

## Standard Workflow Recipes

### 1. Discover, Health, Status, Diagnostics & Logs

```bash
$CTL discover --adb --port 8080          # auto-forward via ADB & probe endpoints
$CTL health --json                       # verify liveness + active model ID
$CTL status                              # server bind, LAN/remote flags, active model
$CTL diagnostics                         # RAM, thermal status, battery °C, TTFT, tok/s
$CTL logs --tail 30                      # recent server event log
$CTL logs --clear                        # clear rolling log buffer
```

### 2. List, Inspect & Switch LiteRT-LM Models

```bash
$CTL models --downloaded --runtime litert_lm
$CTL models --openai-only                # GET /v1/models (active model only)
$CTL model Gemma-4-E2B-it                # capabilities, size, accelerators
$CTL load Gemma-4-E2B-it                 # alias: switch; optional --task llm_chat --force
$CTL reload                              # reinitialize active model with current config
$CTL unload                              # release loaded model from device memory
```

### 3. Inspect, Tune & Reset Model Configs

```bash
$CTL config get Gemma-4-E2B-it
$CTL config set Gemma-4-E2B-it \
  --max-tokens 8000 --topk 40 --topp 0.9 --temperature 0.7 \
  --accelerator GPU --thinking on --no-auto-reload
$CTL reload                              # apply changes if requires_reload=true
$CTL config set Gemma-4-E2B-it --visual-token-budget 256 --auto-reload
$CTL config reset Gemma-4-E2B-it --auto-reload
```

Supported `config set` flags: `--max-tokens`, `--max-output-tokens`, `--topk`, `--topp`, `--temperature`, `--accelerator CPU|GPU|NPU`, `--vision-accelerator CPU|GPU|NPU`, `--thinking on|off`, `--speculative on|off`, `--visual-token-budget`, `--auto-reload` / `--no-auto-reload`.

### 4. Tasks, System Prompts, App Settings & HF Token

```bash
$CTL tasks
$CTL prompt get llm_chat
$CTL prompt set llm_chat "You are a concise, accurate assistant."
$CTL prompt clear llm_chat
$CTL settings get
$CTL settings set --theme dark --analytics off
$CTL hf-token status                     # masked status only; never prints raw token
$CTL hf-token set -                      # reads token from stdin without shell history
$CTL hf-token clear
$CTL history get
$CTL history clear
```

### 5. OpenAI Chat & Vision Smoke Tests

```bash
# Auto-discovers active model from /v1/models when --model is omitted
$CTL chat "Explain on-device inference in one sentence." --stream
$CTL chat "Summarize this image." --image /path/to/photo.png --stream --hide-thinking
$CTL chat "Reply with PONG." --system "Be terse." --max-tokens 32 --json
```

## Safety & Validation Rules

1. **Verify before acting**: always run `health` (or `discover`) and confirm the exact active `model` ID before running chat tests or mutating configs.
2. **Respect `requires_reload`**: LiteRT-LM engine parameters (`max_tokens`, `accelerator`, `enable_thinking`, `visual_token_budget`, etc.) require reinitialization to take effect. Batch edits with `--no-auto-reload`, check `requires_reload` in the response, and invoke `reload` once (or pass `--auto-reload` on the final edit).
3. **Never expose secrets**: never echo, print, log, or commit raw Bearer tokens or Hugging Face (`hf_...`) tokens. Pass tokens via `EDGE_GALLERY_TOKEN` or stdin (`hf-token set -`), and use `hf-token status` to verify configuration.
4. **Serialize inference**: the phone executes one inference at a time via `ConversationExecutionGate`; avoid launching parallel chat requests.

## Troubleshooting

- **Connection refused / timeout**: confirm the server is started on the phone, verify LAN Wi-Fi reachability and Android 17 `ACCESS_LOCAL_NETWORK` permission, or switch to `--adb` (`adb forward tcp:8080 tcp:8080`).
- **`401 Unauthorized`**: Bearer token is missing or wrong. Copy the token from the phone's Local API Server screen and set `EDGE_GALLERY_TOKEN` or `--token`.
- **`403 Forbidden`**: Remote Control (`/api/v1/*`) is disabled—or LAN Remote Control is disabled for non-loopback requests. Enable it in the phone's Local API Server UI or connect via `--adb` (loopback).
- **`400 model_not_loaded` / `model_not_found`**: run `models --downloaded`, then `load <exact_model_name>`; `/v1/chat/completions` requires the exact active model ID.
- **`409 Conflict` / `503 Service Unavailable`**: a model load or inference is currently active. Check `status` and `logs`, then retry.

## Full API Schema Reference

See [references/api-schema.md](./references/api-schema.md) for every `/v1/*` and `/api/v1/*` endpoint, JSON request/response shape, `ConfigKey.id` bounds, CORS rules, and error code catalog.
