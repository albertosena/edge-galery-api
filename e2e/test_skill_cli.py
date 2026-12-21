"""Self-contained local E2E tests for edge_gallery_ctl.py against a contract-accurate mock server.

Runs entirely locally with ThreadingHTTPServer — requires zero connected Android devices.
"""

from __future__ import annotations

import base64
import copy
import json
import os
import re
import subprocess
import sys
import threading
import time
import urllib.parse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any, Dict, Iterator, List, Optional, Tuple

import pytest

pytestmark = pytest.mark.cli

REPO_ROOT = Path(__file__).resolve().parent.parent
CTL_SCRIPT = (
    REPO_ROOT / ".agents" / "skills" / "edge-gallery-api" / "scripts" / "edge_gallery_ctl.py"
)

TEST_BEARER_TOKEN = "e2e-mock-bearer-token-9f8e7d6c"
TEST_HF_SECRET = "hf_SuperSecretE2eToken9876543210"

# Valid 1x1 transparent PNG (67 bytes).
TINY_PNG_BYTES = base64.b64decode(
    "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNkYAAAAAYAAjCB0C8AAAAASUVORK5CYII="
)

DATA_URL_RE = re.compile(r"^data:(image/(?:jpeg|png|webp));base64,(.+)$", re.IGNORECASE | re.DOTALL)


def _default_model_configs(support_vision: bool = True, support_thinking: bool = True) -> List[Dict[str, Any]]:
    configs: List[Dict[str, Any]] = [
        {
            "key": "max_tokens",
            "label": "Max tokens",
            "editor_type": "NUMBER_SLIDER",
            "value_type": "INT",
            "value": 4000,
            "default_value": 4000,
            "min": 2000,
            "max": 32000,
            "read_only": False,
            "need_reinitialization": True,
        },
        {
            "key": "max_output_tokens",
            "label": "Max output tokens",
            "editor_type": "NUMBER_SLIDER",
            "value_type": "INT",
            "value": 1024,
            "default_value": 1024,
            "min": 100,
            "max": 4096,
            "read_only": False,
            "need_reinitialization": True,
        },
        {
            "key": "topk",
            "label": "TopK",
            "editor_type": "NUMBER_SLIDER",
            "value_type": "INT",
            "value": 64,
            "default_value": 64,
            "min": 1,
            "max": 100,
            "read_only": False,
            "need_reinitialization": True,
        },
        {
            "key": "topp",
            "label": "TopP",
            "editor_type": "NUMBER_SLIDER",
            "value_type": "FLOAT",
            "value": 0.95,
            "default_value": 0.95,
            "min": 0.0,
            "max": 1.0,
            "read_only": False,
            "need_reinitialization": True,
        },
        {
            "key": "temperature",
            "label": "Temperature",
            "editor_type": "NUMBER_SLIDER",
            "value_type": "FLOAT",
            "value": 1.0,
            "default_value": 1.0,
            "min": 0.0,
            "max": 2.0,
            "read_only": False,
            "need_reinitialization": True,
        },
        {
            "key": "accelerator",
            "label": "Accelerator",
            "editor_type": "SEGMENTED_BUTTON",
            "value_type": "STRING",
            "value": "GPU",
            "default_value": "GPU",
            "options": ["GPU", "CPU", "NPU"],
            "read_only": False,
            "need_reinitialization": True,
        },
        {
            "key": "enable_speculative_decoding",
            "label": "Speculative decoding",
            "editor_type": "SWITCH",
            "value_type": "BOOLEAN",
            "value": False,
            "default_value": False,
            "read_only": False,
            "need_reinitialization": True,
        },
    ]
    if support_vision:
        configs.extend(
            [
                {
                    "key": "vision_accelerator",
                    "label": "Vision accelerator",
                    "editor_type": "SEGMENTED_BUTTON",
                    "value_type": "STRING",
                    "value": "GPU",
                    "default_value": "GPU",
                    "options": ["GPU", "CPU", "NPU"],
                    "read_only": False,
                    "need_reinitialization": True,
                },
                {
                    "key": "visual_token_budget",
                    "label": "Visual token budget",
                    "editor_type": "DROPDOWN",
                    "value_type": "INT",
                    "value": 256,
                    "default_value": 256,
                    "options": [128, 256, 512],
                    "read_only": False,
                    "need_reinitialization": True,
                },
            ]
        )
    if support_thinking:
        configs.append(
            {
                "key": "enable_thinking",
                "label": "Enable thinking",
                "editor_type": "SWITCH",
                "value_type": "BOOLEAN",
                "value": True,
                "default_value": False,
                "read_only": False,
                "need_reinitialization": True,
            }
        )
    return configs


class MockGalleryState:
    """Stateful in-memory backend mirroring the AI Edge Gallery API HTTP contract."""

    def __init__(self, port: int, token: str = TEST_BEARER_TOKEN) -> None:
        self.lock = threading.Lock()
        self.port = port
        self.token = token
        self.active_model: Optional[str] = "Gemma-4-E2B-it"
        self.active_task_id: str = "llm_chat"
        self.reload_count: int = 0
        self.total_requests: int = 2
        self.recorded_chats: List[Dict[str, Any]] = []

        self.logs: List[Dict[str, str]] = [
            {"timestamp": "12:00:01", "message": "Local API server ready on 127.0.0.1"},
            {"timestamp": "12:00:02", "message": "Loaded model Gemma-4-E2B-it"},
            {"timestamp": "12:00:03", "message": "GET /health from 127.0.0.1"},
            {"timestamp": "12:00:04", "message": "POST /v1/chat/completions completed"},
        ]

        self.models: Dict[str, Dict[str, Any]] = {
            "Gemma-4-E2B-it": {
                "name": "Gemma-4-E2B-it",
                "display_name": "Gemma-4-E2B-it",
                "runtime": "litert_lm",
                "downloaded": True,
                "imported": False,
                "size_in_bytes": 2_580_000_000,
                "support_image": True,
                "support_audio": True,
                "support_thinking": True,
                "support_speculative_decoding": True,
                "accelerators": ["GPU", "CPU", "NPU"],
                "tasks": ["llm_chat", "llm_ask_image"],
                "configs": _default_model_configs(support_vision=True, support_thinking=True),
            },
            "Gemma-3n-E4B-it": {
                "name": "Gemma-3n-E4B-it",
                "display_name": "Gemma-3n-E4B-it",
                "runtime": "litert_lm",
                "downloaded": True,
                "imported": False,
                "size_in_bytes": 4_100_000_000,
                "support_image": True,
                "support_audio": False,
                "support_thinking": False,
                "support_speculative_decoding": False,
                "accelerators": ["GPU", "CPU"],
                "tasks": ["llm_chat"],
                "configs": _default_model_configs(support_vision=True, support_thinking=False),
            },
            "Gemma-4-E4B-it": {
                "name": "Gemma-4-E4B-it",
                "display_name": "Gemma-4-E4B-it",
                "runtime": "litert_lm",
                "downloaded": False,
                "imported": False,
                "size_in_bytes": 4_900_000_000,
                "support_image": True,
                "support_audio": True,
                "support_thinking": True,
                "support_speculative_decoding": False,
                "accelerators": ["GPU", "CPU"],
                "tasks": ["llm_chat"],
                "configs": _default_model_configs(support_vision=True, support_thinking=True),
            },
            "Gemini-Nano-AICore": {
                "name": "Gemini-Nano-AICore",
                "display_name": "Gemini-Nano-AICore",
                "runtime": "aicore",
                "downloaded": True,
                "imported": False,
                "size_in_bytes": 0,
                "support_image": False,
                "support_audio": False,
                "support_thinking": False,
                "support_speculative_decoding": False,
                "accelerators": ["NPU"],
                "tasks": ["llm_chat"],
                "configs": _default_model_configs(support_vision=False, support_thinking=False),
            },
        }

        self.tasks: Dict[str, Dict[str, Any]] = {
            "llm_chat": {
                "id": "llm_chat",
                "label": "AI Chat",
                "support_image": False,
                "support_audio": False,
                "default_system_prompt": "",
                "custom_system_prompt": "",
            },
            "llm_ask_image": {
                "id": "llm_ask_image",
                "label": "Ask Image",
                "support_image": True,
                "support_audio": False,
                "default_system_prompt": "Describe images clearly.",
                "custom_system_prompt": "",
            },
        }

        self.settings: Dict[str, Any] = {
            "theme": "auto",
            "analytics_enabled": True,
            "tos_accepted": True,
            "gemma_terms_accepted": True,
            "remote_control_enabled": True,
            "allow_lan_remote_control": False,
        }

        self.hf_token: Optional[str] = None
        self.text_input_history: List[str] = [
            "Explain LiteRT-LM on Android.",
            "Summarize this photo.",
        ]

    @staticmethod
    def mask_hf_token(raw: str) -> str:
        if len(raw) <= 7:
            return "****"
        prefix = raw[:3] if raw.startswith("hf_") else raw[:2]
        return f"{prefix}****{raw[-4:]}"

    def model_summary(self, model: Dict[str, Any]) -> Dict[str, Any]:
        return {
            "name": model["name"],
            "display_name": model["display_name"],
            "runtime": model["runtime"],
            "downloaded": model["downloaded"],
            "active": model["name"] == self.active_model,
            "imported": model["imported"],
            "size_in_bytes": model["size_in_bytes"],
            "support_image": model["support_image"],
            "support_audio": model["support_audio"],
            "support_thinking": model["support_thinking"],
            "support_speculative_decoding": model["support_speculative_decoding"],
            "accelerators": list(model["accelerators"]),
            "tasks": list(model["tasks"]),
        }


def _make_handler(state: MockGalleryState) -> type[BaseHTTPRequestHandler]:
    class Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, format: str, *args: Any) -> None:  # noqa: A002
            return

        def _is_remote_control(self, path: str) -> bool:
            return path.startswith("/api/v1/") or path == "/api/v1"

        def _send_cors_if_openai(self, path: str) -> None:
            if not self._is_remote_control(path):
                self.send_header("Access-Control-Allow-Origin", "*")
                self.send_header(
                    "Access-Control-Allow-Methods", "GET, POST, PUT, PATCH, DELETE, OPTIONS"
                )
                self.send_header(
                    "Access-Control-Allow-Headers",
                    "Authorization, Content-Type, Accept, Origin, X-Requested-With",
                )

        def _send_json(self, status: int, payload: Any, path: str) -> None:
            raw = json.dumps(payload).encode("utf-8")
            self.send_response(status)
            self._send_cors_if_openai(path)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(raw)))
            self.send_header("Connection", "close")
            self.end_headers()
            self.wfile.write(raw)

        def _send_error(
            self,
            status: int,
            code: str,
            message: str,
            path: str,
            err_type: str = "invalid_request_error",
        ) -> None:
            self._send_json(
                status,
                {
                    "error": {
                        "message": message,
                        "type": err_type,
                        "param": None,
                        "code": code,
                    }
                },
                path,
            )

        def _read_json_body(self) -> Optional[Dict[str, Any]]:
            length = int(self.headers.get("Content-Length", "0") or "0")
            if length == 0:
                return {}
            raw = self.rfile.read(length).decode("utf-8", errors="replace")
            try:
                parsed = json.loads(raw)
            except json.JSONDecodeError:
                return None
            return parsed if isinstance(parsed, dict) else None

        def _check_auth(self, path: str) -> bool:
            if not self._is_remote_control(path):
                return True
            auth = self.headers.get("Authorization", "")
            expected = f"Bearer {state.token}"
            if auth != expected:
                self._send_error(
                    401,
                    "unauthorized",
                    "Missing or invalid Bearer token.",
                    path,
                )
                return False
            return True

        def _parsed_path(self) -> Tuple[str, Dict[str, List[str]]]:
            parsed = urllib.parse.urlsplit(self.path)
            return parsed.path, urllib.parse.parse_qs(parsed.query)

        def do_OPTIONS(self) -> None:  # noqa: N802
            path, _ = self._parsed_path()
            self.send_response(204)
            self._send_cors_if_openai(path)
            self.send_header("Content-Length", "0")
            self.send_header("Connection", "close")
            self.end_headers()

        def do_GET(self) -> None:  # noqa: N802
            path, query = self._parsed_path()
            if not self._check_auth(path):
                return

            with state.lock:
                if path == "/health":
                    self._send_json(
                        200,
                        {
                            "status": "ok",
                            "server": "ai-edge-gallery",
                            "model_loaded": state.active_model is not None,
                            "model": state.active_model,
                        },
                        path,
                    )
                    return

                if path in ("/v1/models", "/models"):
                    data = (
                        [
                            {
                                "id": state.active_model,
                                "object": "model",
                                "created": 0,
                                "owned_by": "local",
                            }
                        ]
                        if state.active_model
                        else []
                    )
                    self._send_json(200, {"object": "list", "data": data}, path)
                    return

                if path == "/api/v1/status":
                    self._send_json(
                        200,
                        {
                            "running": True,
                            "host": "127.0.0.1",
                            "port": state.port,
                            "base_url": f"http://127.0.0.1:{state.port}/v1",
                            "remote_control_enabled": state.settings["remote_control_enabled"],
                            "allow_lan_remote_control": state.settings["allow_lan_remote_control"],
                            "auth_required": True,
                            "model_loaded": state.active_model is not None,
                            "active_model": state.active_model,
                            "active_task_id": state.active_task_id,
                            "loading": False,
                        },
                        path,
                    )
                    return

                if path == "/api/v1/diagnostics":
                    self._send_json(
                        200,
                        {
                            "device": {
                                "app_memory_mb": 1420,
                                "available_ram_mb": 4820,
                                "total_ram_mb": 11500,
                                "low_memory": False,
                                "battery_temp_c": 34.5,
                                "thermal_status": "Normal",
                            },
                            "inference": {
                                "last_ttft_ms": 380,
                                "last_tokens_per_second": 26.4,
                                "last_generated_tokens": 42,
                                "total_requests": state.total_requests,
                            },
                            "context_budget": {
                                "prompt_tokens": 128,
                                "reserved_output_tokens": 1024,
                                "remaining_tokens": 2848,
                                "context_limit_tokens": 4000,
                            },
                        },
                        path,
                    )
                    return

                if path == "/api/v1/logs":
                    entries = list(state.logs)
                    total = len(entries)
                    if "tail" in query and query["tail"]:
                        try:
                            n = int(query["tail"][0])
                            if n >= 0:
                                entries = entries[-n:] if n > 0 else []
                        except ValueError:
                            pass
                    self._send_json(200, {"entries": entries, "total": total}, path)
                    return

                if path == "/api/v1/models":
                    items = [state.model_summary(m) for m in state.models.values()]
                    if query.get("downloaded", [""])[0].lower() == "true":
                        items = [m for m in items if m["downloaded"]]
                    rt = query.get("runtime", [None])[0]
                    if rt:
                        items = [m for m in items if m["runtime"].lower() == rt.lower()]
                    self._send_json(
                        200,
                        {"active_model": state.active_model, "models": items},
                        path,
                    )
                    return

                if path.startswith("/api/v1/models/") and path.endswith("/config"):
                    encoded_name = path[len("/api/v1/models/") : -len("/config")]
                    name = urllib.parse.unquote(encoded_name)
                    model = state.models.get(name)
                    if not model:
                        self._send_error(404, "model_not_found", f"Unknown model '{name}'.", path)
                        return
                    self._send_json(
                        200,
                        {
                            "model": name,
                            "active": name == state.active_model,
                            "configs": copy.deepcopy(model["configs"]),
                        },
                        path,
                    )
                    return

                if path.startswith("/api/v1/models/"):
                    encoded_name = path[len("/api/v1/models/") :]
                    name = urllib.parse.unquote(encoded_name)
                    model = state.models.get(name)
                    if not model:
                        self._send_error(404, "model_not_found", f"Unknown model '{name}'.", path)
                        return
                    detail = state.model_summary(model)
                    detail["configs"] = copy.deepcopy(model["configs"])
                    self._send_json(200, detail, path)
                    return

                if path == "/api/v1/tasks":
                    items = [
                        {
                            "id": t["id"],
                            "label": t["label"],
                            "support_image": t["support_image"],
                            "support_audio": t["support_audio"],
                            "has_custom_system_prompt": bool(t["custom_system_prompt"]),
                        }
                        for t in state.tasks.values()
                    ]
                    self._send_json(200, {"tasks": items}, path)
                    return

                if path.startswith("/api/v1/tasks/") and path.endswith("/system-prompt"):
                    task_id = urllib.parse.unquote(
                        path[len("/api/v1/tasks/") : -len("/system-prompt")]
                    )
                    task = state.tasks.get(task_id)
                    if not task:
                        self._send_error(404, "task_not_found", f"Unknown task '{task_id}'.", path)
                        return
                    effective = task["custom_system_prompt"] or task["default_system_prompt"]
                    self._send_json(
                        200,
                        {
                            "task_id": task_id,
                            "custom_system_prompt": task["custom_system_prompt"],
                            "default_system_prompt": task["default_system_prompt"],
                            "effective_system_prompt": effective,
                        },
                        path,
                    )
                    return

                if path == "/api/v1/settings":
                    self._send_json(200, dict(state.settings), path)
                    return

                if path == "/api/v1/settings/hf-token":
                    if state.hf_token:
                        self._send_json(
                            200,
                            {
                                "configured": True,
                                "masked": state.mask_hf_token(state.hf_token),
                                "expires_at_ms": 0,
                            },
                            path,
                        )
                    else:
                        self._send_json(
                            200,
                            {"configured": False, "masked": "", "expires_at_ms": 0},
                            path,
                        )
                    return

                if path == "/api/v1/settings/text-input-history":
                    self._send_json(
                        200,
                        {
                            "history": list(state.text_input_history),
                            "count": len(state.text_input_history),
                        },
                        path,
                    )
                    return

            self._send_error(404, "not_found", f"Unknown route {path}", path)

        def do_POST(self) -> None:  # noqa: N802
            path, _ = self._parsed_path()
            if not self._check_auth(path):
                return

            body = self._read_json_body()
            if body is None:
                self._send_error(400, "invalid_request", "Invalid JSON request body.", path)
                return

            if path in ("/v1/chat/completions", "/chat/completions"):
                self._handle_chat(path, body)
                return

            with state.lock:
                if path == "/api/v1/models/load":
                    name = body.get("model")
                    if not name or name not in state.models:
                        self._send_error(404, "model_not_found", f"Unknown model '{name}'.", path)
                        return
                    if not state.models[name]["downloaded"]:
                        self._send_error(
                            400,
                            "model_not_downloaded",
                            f"Model '{name}' is not downloaded.",
                            path,
                        )
                        return
                    state.active_model = name
                    if body.get("task_id"):
                        state.active_task_id = str(body["task_id"])
                    state.logs.append({"timestamp": "12:01:00", "message": f"Loaded model {name}"})
                    self._send_json(
                        200,
                        {
                            "status": "loaded",
                            "model": name,
                            "task_id": state.active_task_id,
                        },
                        path,
                    )
                    return

                if path == "/api/v1/models/unload":
                    prev = state.active_model
                    state.active_model = None
                    self._send_json(
                        200,
                        {"status": "unloaded", "previous_model": prev},
                        path,
                    )
                    return

                if path == "/api/v1/models/reload":
                    if not state.active_model:
                        self._send_error(
                            400, "model_not_loaded", "No active model to reload.", path
                        )
                        return
                    state.reload_count += 1
                    self._send_json(
                        200,
                        {"status": "reloaded", "model": state.active_model},
                        path,
                    )
                    return

                if path.startswith("/api/v1/models/") and path.endswith("/config/reset"):
                    encoded_name = path[len("/api/v1/models/") : -len("/config/reset")]
                    name = urllib.parse.unquote(encoded_name)
                    model = state.models.get(name)
                    if not model:
                        self._send_error(404, "model_not_found", f"Unknown model '{name}'.", path)
                        return
                    for cfg in model["configs"]:
                        cfg["value"] = cfg["default_value"]
                    auto_reload = bool(body.get("auto_reload", False))
                    requires_reload = name == state.active_model
                    reloaded = bool(auto_reload and requires_reload)
                    if reloaded:
                        state.reload_count += 1
                    self._send_json(
                        200,
                        {
                            "model": name,
                            "requires_reload": requires_reload,
                            "reloaded": reloaded,
                            "configs": copy.deepcopy(model["configs"]),
                        },
                        path,
                    )
                    return

            self._send_error(404, "not_found", f"Unknown route {path}", path)

        def do_PATCH(self) -> None:  # noqa: N802
            path, _ = self._parsed_path()
            if not self._check_auth(path):
                return
            body = self._read_json_body()
            if body is None:
                self._send_error(400, "invalid_request", "Invalid JSON request body.", path)
                return

            with state.lock:
                if path.startswith("/api/v1/models/") and path.endswith("/config"):
                    encoded_name = path[len("/api/v1/models/") : -len("/config")]
                    name = urllib.parse.unquote(encoded_name)
                    model = state.models.get(name)
                    if not model:
                        self._send_error(404, "model_not_found", f"Unknown model '{name}'.", path)
                        return
                    values = body.get("values")
                    if not isinstance(values, dict) or not values:
                        self._send_error(
                            400, "config_validation_error", "Missing config values map.", path
                        )
                        return
                    by_key = {cfg["key"]: cfg for cfg in model["configs"]}
                    updated_keys: List[str] = []
                    requires_reload = False
                    for key, val in values.items():
                        if key not in by_key:
                            self._send_error(
                                400,
                                "config_validation_error",
                                f"Unknown config key '{key}' for model '{name}'.",
                                path,
                            )
                            return
                        by_key[key]["value"] = val
                        updated_keys.append(key)
                        if by_key[key].get("need_reinitialization"):
                            requires_reload = True
                    auto_reload = bool(body.get("auto_reload", False))
                    reloaded = bool(auto_reload and requires_reload and name == state.active_model)
                    if reloaded:
                        state.reload_count += 1
                    self._send_json(
                        200,
                        {
                            "model": name,
                            "updated_keys": updated_keys,
                            "requires_reload": requires_reload,
                            "reloaded": reloaded,
                            "configs": copy.deepcopy(model["configs"]),
                        },
                        path,
                    )
                    return

                if path == "/api/v1/settings":
                    if "theme" in body:
                        if body["theme"] not in ("auto", "light", "dark"):
                            self._send_error(
                                400, "invalid_request", "Invalid theme value.", path
                            )
                            return
                        state.settings["theme"] = body["theme"]
                    if "analytics_enabled" in body:
                        state.settings["analytics_enabled"] = bool(body["analytics_enabled"])
                    self._send_json(200, dict(state.settings), path)
                    return

            self._send_error(404, "not_found", f"Unknown route {path}", path)

        def do_PUT(self) -> None:  # noqa: N802
            path, _ = self._parsed_path()
            if not self._check_auth(path):
                return
            body = self._read_json_body()
            if body is None:
                self._send_error(400, "invalid_request", "Invalid JSON request body.", path)
                return

            with state.lock:
                if path.startswith("/api/v1/tasks/") and path.endswith("/system-prompt"):
                    task_id = urllib.parse.unquote(
                        path[len("/api/v1/tasks/") : -len("/system-prompt")]
                    )
                    task = state.tasks.get(task_id)
                    if not task:
                        self._send_error(404, "task_not_found", f"Unknown task '{task_id}'.", path)
                        return
                    prompt = str(body.get("system_prompt", ""))
                    task["custom_system_prompt"] = prompt
                    effective = prompt or task["default_system_prompt"]
                    self._send_json(
                        200,
                        {
                            "task_id": task_id,
                            "custom_system_prompt": prompt,
                            "effective_system_prompt": effective,
                        },
                        path,
                    )
                    return

                if path == "/api/v1/settings/hf-token":
                    token = str(body.get("token", "")).strip()
                    if not token:
                        self._send_error(400, "invalid_request", "Token must not be empty.", path)
                        return
                    state.hf_token = token
                    self._send_json(
                        200,
                        {"configured": True, "masked": state.mask_hf_token(token)},
                        path,
                    )
                    return

            self._send_error(404, "not_found", f"Unknown route {path}", path)

        def do_DELETE(self) -> None:  # noqa: N802
            path, _ = self._parsed_path()
            if not self._check_auth(path):
                return

            with state.lock:
                if path == "/api/v1/logs":
                    state.logs.clear()
                    state.total_requests = 0
                    self._send_json(200, {"cleared": True}, path)
                    return

                if path.startswith("/api/v1/tasks/") and path.endswith("/system-prompt"):
                    task_id = urllib.parse.unquote(
                        path[len("/api/v1/tasks/") : -len("/system-prompt")]
                    )
                    task = state.tasks.get(task_id)
                    if not task:
                        self._send_error(404, "task_not_found", f"Unknown task '{task_id}'.", path)
                        return
                    task["custom_system_prompt"] = ""
                    self._send_json(
                        200,
                        {
                            "task_id": task_id,
                            "cleared": True,
                            "effective_system_prompt": task["default_system_prompt"],
                        },
                        path,
                    )
                    return

                if path == "/api/v1/settings/hf-token":
                    state.hf_token = None
                    self._send_json(200, {"configured": False}, path)
                    return

                if path == "/api/v1/settings/text-input-history":
                    state.text_input_history.clear()
                    self._send_json(200, {"cleared": True, "count": 0}, path)
                    return

            self._send_error(404, "not_found", f"Unknown route {path}", path)

        def _handle_chat(self, path: str, body: Dict[str, Any]) -> None:
            with state.lock:
                active = state.active_model
                if not active:
                    self._send_error(
                        400, "model_not_loaded", "No LiteRT-LM model is currently loaded.", path
                    )
                    return
                if body.get("model") != active:
                    self._send_error(
                        400,
                        "model_not_found",
                        f"Requested model '{body.get('model')}' does not match active model '{active}'.",
                        path,
                    )
                    return

                messages = body.get("messages")
                if not isinstance(messages, list) or not messages:
                    self._send_error(
                        400, "invalid_messages", "Request must contain at least one message.", path
                    )
                    return
                non_system = [m for m in messages if m.get("role") != "system"]
                if not non_system or non_system[-1].get("role") != "user":
                    self._send_error(
                        400, "invalid_messages", "The final message must have role 'user'.", path
                    )
                    return

                decoded_images: List[Tuple[str, bytes]] = []
                user_content = non_system[-1].get("content")
                if isinstance(user_content, list):
                    for part in user_content:
                        if isinstance(part, dict) and part.get("type") == "image_url":
                            url = (part.get("image_url") or {}).get("url", "")
                            match = DATA_URL_RE.match(url.strip())
                            if not match:
                                self._send_error(
                                    400, "invalid_image", "Image must be a base64 data URL.", path
                                )
                                return
                            decoded_images.append(
                                (match.group(1).lower(), base64.b64decode(match.group(2)))
                            )

                expose_thinking = bool(body.get("expose_thinking", True))
                stream = bool(body.get("stream", False))
                state.total_requests += 1
                state.recorded_chats.append(
                    {
                        "model": active,
                        "messages": copy.deepcopy(messages),
                        "stream": stream,
                        "expose_thinking": expose_thinking,
                        "max_tokens": body.get("max_tokens"),
                        "decoded_images": decoded_images,
                    }
                )

            reasoning_text = "Analyzing prompt step by step."
            answer_text = (
                f"Saw {len(decoded_images)} image(s): PONG." if decoded_images else "PONG."
            )
            created = int(time.time())

            if not stream:
                assistant_msg: Dict[str, Any] = {
                    "role": "assistant",
                    "content": answer_text,
                }
                if expose_thinking:
                    assistant_msg["reasoning_content"] = reasoning_text
                self._send_json(
                    200,
                    {
                        "id": "chatcmpl-mock-001",
                        "object": "chat.completion",
                        "created": created,
                        "model": active,
                        "choices": [
                            {
                                "index": 0,
                                "message": assistant_msg,
                                "finish_reason": "stop",
                            }
                        ],
                        "usage": {
                            "prompt_tokens": 12,
                            "completion_tokens": 6,
                            "total_tokens": 18,
                        },
                    },
                    path,
                )
                return

            # SSE streaming response
            self.send_response(200)
            self._send_cors_if_openai(path)
            self.send_header("Content-Type", "text/event-stream; charset=utf-8")
            self.send_header("Cache-Control", "no-cache")
            self.send_header("Connection", "close")
            self.end_headers()

            chunks: List[Dict[str, Any]] = []
            role_sent = False
            if expose_thinking:
                chunks.append(
                    {
                        "id": "chatcmpl-mock-stream-001",
                        "object": "chat.completion.chunk",
                        "created": created,
                        "model": active,
                        "choices": [
                            {
                                "index": 0,
                                "delta": {
                                    "role": "assistant",
                                    "reasoning_content": reasoning_text,
                                },
                                "finish_reason": None,
                            }
                        ],
                    }
                )
                role_sent = True

            for piece in ("PO", "NG."):
                delta: Dict[str, Any] = {"content": piece}
                if not role_sent:
                    delta["role"] = "assistant"
                    role_sent = True
                chunks.append(
                    {
                        "id": "chatcmpl-mock-stream-001",
                        "object": "chat.completion.chunk",
                        "created": created,
                        "model": active,
                        "choices": [{"index": 0, "delta": delta, "finish_reason": None}],
                    }
                )

            chunks.append(
                {
                    "id": "chatcmpl-mock-stream-001",
                    "object": "chat.completion.chunk",
                    "created": created,
                    "model": active,
                    "choices": [{"index": 0, "delta": {}, "finish_reason": "stop"}],
                }
            )

            for chunk in chunks:
                line = f"data: {json.dumps(chunk)}\n\n".encode("utf-8")
                self.wfile.write(line)
                self.wfile.flush()
            self.wfile.write(b"data: [DONE]\n\n")
            self.wfile.flush()

    return Handler


class RunningMockServer:
    """Wrapper holding a running local ThreadingHTTPServer and its state."""

    def __init__(self) -> None:
        self.state = MockGalleryState(port=0)
        self.httpd = ThreadingHTTPServer(("127.0.0.1", 0), _make_handler(self.state))
        self.port = int(self.httpd.server_address[1])
        self.state.port = self.port
        self.base_url = f"http://127.0.0.1:{self.port}"
        self.thread = threading.Thread(target=self.httpd.serve_forever, daemon=True)
        self.thread.start()

    def close(self) -> None:
        self.httpd.shutdown()
        self.httpd.server_close()
        self.thread.join(timeout=5.0)


@pytest.fixture()
def mock_server() -> Iterator[RunningMockServer]:
    """Fresh isolated mock AI Edge Gallery API server per test."""
    srv = RunningMockServer()
    try:
        yield srv
    finally:
        srv.close()


def run_ctl(
    *cli_args: str,
    base_url: Optional[str] = None,
    token: Optional[str] = None,
    env_overrides: Optional[Dict[str, str]] = None,
    stdin_text: Optional[str] = None,
) -> subprocess.CompletedProcess[str]:
    """Execute edge_gallery_ctl.py as a real subprocess with a clean environment."""
    assert CTL_SCRIPT.is_file(), f"CLI script not found: {CTL_SCRIPT}"
    cmd: List[str] = [sys.executable, str(CTL_SCRIPT)]
    if base_url is not None:
        cmd.extend(["--url", base_url])
    if token is not None:
        cmd.extend(["--token", token])
    cmd.extend(cli_args)

    env = dict(os.environ)
    for var in ("EDGE_GALLERY_URL", "GALLERY_BASE", "EDGE_GALLERY_TOKEN"):
        env.pop(var, None)
    if env_overrides:
        env.update(env_overrides)

    return subprocess.run(
        cmd,
        input=stdin_text,
        capture_output=True,
        text=True,
        timeout=30,
        env=env,
        check=False,
    )


def test_discover_health_status_and_diagnostics(mock_server: RunningMockServer) -> None:
    """Exercise discover, health, status, and diagnostics in both text and --json modes."""
    disc_json = run_ctl(
        "discover", "--json", base_url=mock_server.base_url, token=TEST_BEARER_TOKEN
    )
    assert disc_json.returncode == 0, disc_json.stderr
    disc = json.loads(disc_json.stdout)
    assert disc["reachable"] is True
    assert disc["health"]["model"] == "Gemma-4-E2B-it"
    assert disc["openai_models"]["data"][0]["id"] == "Gemma-4-E2B-it"
    assert disc["remote_control"]["accessible"] is True
    assert disc["remote_control"]["status"]["running"] is True

    disc_text = run_ctl("discover", base_url=mock_server.base_url, token=TEST_BEARER_TOKEN)
    assert disc_text.returncode == 0
    assert "Remote API : accessible" in disc_text.stdout

    health = run_ctl("health", "--json", base_url=mock_server.base_url)
    assert health.returncode == 0
    health_data = json.loads(health.stdout)
    assert health_data["status"] == "ok"
    assert health_data["server"] == "ai-edge-gallery"
    assert health_data["model_loaded"] is True
    assert health_data["model"] == "Gemma-4-E2B-it"

    health_text = run_ctl("health", base_url=mock_server.base_url)
    assert health_text.returncode == 0
    assert "model=Gemma-4-E2B-it" in health_text.stdout

    status = run_ctl("status", "--json", base_url=mock_server.base_url, token=TEST_BEARER_TOKEN)
    assert status.returncode == 0
    status_data = json.loads(status.stdout)
    assert status_data["running"] is True
    assert status_data["port"] == mock_server.port
    assert status_data["active_model"] == "Gemma-4-E2B-it"

    diag_json = run_ctl(
        "diagnostics", "--json", base_url=mock_server.base_url, token=TEST_BEARER_TOKEN
    )
    assert diag_json.returncode == 0
    diag_data = json.loads(diag_json.stdout)
    assert diag_data["device"]["app_memory_mb"] == 1420
    assert diag_data["device"]["thermal_status"] == "Normal"
    assert diag_data["inference"]["last_ttft_ms"] == 380
    assert diag_data["context_budget"]["context_limit_tokens"] == 4000

    diag_text = run_ctl("diagnostics", base_url=mock_server.base_url, token=TEST_BEARER_TOKEN)
    assert diag_text.returncode == 0
    assert "App PSS RAM" in diag_text.stdout
    assert "26.40 tok/s" in diag_text.stdout


def test_logs_read_tail_and_clear(mock_server: RunningMockServer) -> None:
    """Exercise logs read, --tail, --json, and --clear."""
    logs_tail = run_ctl(
        "logs", "--tail", "2", "--json", base_url=mock_server.base_url, token=TEST_BEARER_TOKEN
    )
    assert logs_tail.returncode == 0
    tail_data = json.loads(logs_tail.stdout)
    assert len(tail_data["entries"]) == 2
    assert tail_data["total"] == 4

    logs_text = run_ctl("logs", base_url=mock_server.base_url, token=TEST_BEARER_TOKEN)
    assert logs_text.returncode == 0
    assert "[12:00:01]" in logs_text.stdout

    clear_res = run_ctl(
        "logs", "--clear", "--json", base_url=mock_server.base_url, token=TEST_BEARER_TOKEN
    )
    assert clear_res.returncode == 0
    assert json.loads(clear_res.stdout)["cleared"] is True

    after_clear = run_ctl("logs", base_url=mock_server.base_url, token=TEST_BEARER_TOKEN)
    assert after_clear.returncode == 0
    assert "(no log entries)" in after_clear.stdout


def test_models_inspect_load_switch_reload_and_unload(mock_server: RunningMockServer) -> None:
    """Exercise models filters, model <name>, load, switch alias, reload, and unload."""
    filtered = run_ctl(
        "models",
        "--downloaded",
        "--runtime",
        "litert_lm",
        "--json",
        base_url=mock_server.base_url,
        token=TEST_BEARER_TOKEN,
    )
    assert filtered.returncode == 0
    names = [m["name"] for m in json.loads(filtered.stdout)["models"]]
    assert names == ["Gemma-4-E2B-it", "Gemma-3n-E4B-it"]

    openai_only = run_ctl(
        "models", "--openai-only", "--json", base_url=mock_server.base_url
    )
    assert openai_only.returncode == 0
    assert [m["id"] for m in json.loads(openai_only.stdout)["data"]] == ["Gemma-4-E2B-it"]

    detail = run_ctl(
        "model",
        "Gemma-4-E2B-it",
        "--json",
        base_url=mock_server.base_url,
        token=TEST_BEARER_TOKEN,
    )
    assert detail.returncode == 0
    detail_data = json.loads(detail.stdout)
    assert detail_data["name"] == "Gemma-4-E2B-it"
    assert detail_data["support_image"] is True
    assert len(detail_data["configs"]) > 0

    switch_res = run_ctl(
        "switch",
        "Gemma-3n-E4B-it",
        "--task",
        "llm_chat",
        "--json",
        base_url=mock_server.base_url,
        token=TEST_BEARER_TOKEN,
    )
    assert switch_res.returncode == 0
    assert json.loads(switch_res.stdout)["model"] == "Gemma-3n-E4B-it"
    assert mock_server.state.active_model == "Gemma-3n-E4B-it"

    load_res = run_ctl(
        "load",
        "Gemma-4-E2B-it",
        "--force",
        "--json",
        base_url=mock_server.base_url,
        token=TEST_BEARER_TOKEN,
    )
    assert load_res.returncode == 0
    assert json.loads(load_res.stdout)["status"] == "loaded"
    assert mock_server.state.active_model == "Gemma-4-E2B-it"

    reload_res = run_ctl(
        "reload", "--json", base_url=mock_server.base_url, token=TEST_BEARER_TOKEN
    )
    assert reload_res.returncode == 0
    assert json.loads(reload_res.stdout)["status"] == "reloaded"
    assert mock_server.state.reload_count == 1

    unload_res = run_ctl(
        "unload", "--json", base_url=mock_server.base_url, token=TEST_BEARER_TOKEN
    )
    assert unload_res.returncode == 0
    unload_data = json.loads(unload_res.stdout)
    assert unload_data["status"] == "unloaded"
    assert unload_data["previous_model"] == "Gemma-4-E2B-it"

    health_after = run_ctl("health", "--json", base_url=mock_server.base_url)
    assert health_after.returncode == 0
    assert json.loads(health_after.stdout)["model_loaded"] is False


def test_config_get_set_and_reset(mock_server: RunningMockServer) -> None:
    """Exercise config get, config set (with & without --auto-reload), and config reset."""
    get_res = run_ctl(
        "config",
        "get",
        "Gemma-4-E2B-it",
        "--json",
        base_url=mock_server.base_url,
        token=TEST_BEARER_TOKEN,
    )
    assert get_res.returncode == 0
    cfg_map = {c["key"]: c["value"] for c in json.loads(get_res.stdout)["configs"]}
    assert cfg_map["max_tokens"] == 4000
    assert cfg_map["temperature"] == 1.0

    set_res = run_ctl(
        "config",
        "set",
        "Gemma-4-E2B-it",
        "--max-tokens",
        "8000",
        "--max-output-tokens",
        "1536",
        "--topk",
        "40",
        "--topp",
        "0.9",
        "--temperature",
        "0.7",
        "--accelerator",
        "CPU",
        "--vision-accelerator",
        "NPU",
        "--thinking",
        "off",
        "--speculative",
        "on",
        "--visual-token-budget",
        "512",
        "--no-auto-reload",
        "--json",
        base_url=mock_server.base_url,
        token=TEST_BEARER_TOKEN,
    )
    assert set_res.returncode == 0, set_res.stderr
    set_data = json.loads(set_res.stdout)
    assert set_data["requires_reload"] is True
    assert set_data["reloaded"] is False
    updated_map = {c["key"]: c["value"] for c in set_data["configs"]}
    assert updated_map["max_tokens"] == 8000
    assert updated_map["max_output_tokens"] == 1536
    assert updated_map["topk"] == 40
    assert updated_map["topp"] == 0.9
    assert updated_map["temperature"] == 0.7
    assert updated_map["accelerator"] == "CPU"
    assert updated_map["vision_accelerator"] == "NPU"
    assert updated_map["enable_thinking"] is False
    assert updated_map["enable_speculative_decoding"] is True
    assert updated_map["visual_token_budget"] == 512
    assert mock_server.state.reload_count == 0

    reset_res = run_ctl(
        "config",
        "reset",
        "Gemma-4-E2B-it",
        "--auto-reload",
        "--json",
        base_url=mock_server.base_url,
        token=TEST_BEARER_TOKEN,
    )
    assert reset_res.returncode == 0, reset_res.stderr
    reset_data = json.loads(reset_res.stdout)
    assert reset_data["reloaded"] is True
    assert mock_server.state.reload_count == 1
    reset_map = {c["key"]: c["value"] for c in reset_data["configs"]}
    assert reset_map["max_tokens"] == 4000
    assert reset_map["temperature"] == 1.0
    assert reset_map["accelerator"] == "GPU"


def test_tasks_and_prompt_get_set_clear(mock_server: RunningMockServer) -> None:
    """Exercise tasks listing and prompt get/set (arg & stdin)/clear."""
    tasks_res = run_ctl("tasks", "--json", base_url=mock_server.base_url, token=TEST_BEARER_TOKEN)
    assert tasks_res.returncode == 0
    task_ids = [t["id"] for t in json.loads(tasks_res.stdout)["tasks"]]
    assert "llm_chat" in task_ids
    assert "llm_ask_image" in task_ids

    set_res = run_ctl(
        "prompt",
        "set",
        "llm_chat",
        "Be concise and accurate.",
        "--json",
        base_url=mock_server.base_url,
        token=TEST_BEARER_TOKEN,
    )
    assert set_res.returncode == 0
    assert json.loads(set_res.stdout)["effective_system_prompt"] == "Be concise and accurate."

    stdin_set = run_ctl(
        "prompt",
        "set",
        "llm_chat",
        "-",
        "--json",
        base_url=mock_server.base_url,
        token=TEST_BEARER_TOKEN,
        stdin_text="Prompt from stdin.",
    )
    assert stdin_set.returncode == 0
    assert json.loads(stdin_set.stdout)["custom_system_prompt"] == "Prompt from stdin."

    get_res = run_ctl(
        "prompt",
        "get",
        "llm_chat",
        "--json",
        base_url=mock_server.base_url,
        token=TEST_BEARER_TOKEN,
    )
    assert get_res.returncode == 0
    assert json.loads(get_res.stdout)["effective_system_prompt"] == "Prompt from stdin."

    clear_res = run_ctl(
        "prompt",
        "clear",
        "llm_chat",
        "--json",
        base_url=mock_server.base_url,
        token=TEST_BEARER_TOKEN,
    )
    assert clear_res.returncode == 0
    assert json.loads(clear_res.stdout)["cleared"] is True


def test_settings_hf_token_secret_safety_and_history(mock_server: RunningMockServer) -> None:
    """Exercise settings get/set, hf-token status/set/clear without secret leakage, and history."""
    settings_get = run_ctl(
        "settings", "get", "--json", base_url=mock_server.base_url, token=TEST_BEARER_TOKEN
    )
    assert settings_get.returncode == 0
    assert json.loads(settings_get.stdout)["theme"] == "auto"

    settings_set = run_ctl(
        "settings",
        "set",
        "--theme",
        "dark",
        "--analytics",
        "off",
        "--json",
        base_url=mock_server.base_url,
        token=TEST_BEARER_TOKEN,
    )
    assert settings_set.returncode == 0
    updated = json.loads(settings_set.stdout)
    assert updated["theme"] == "dark"
    assert updated["analytics_enabled"] is False

    # Hugging Face token set via stdin, text + --json status, and clear — raw token must NEVER leak.
    hf_set_text = run_ctl(
        "hf-token",
        "set",
        "-",
        base_url=mock_server.base_url,
        token=TEST_BEARER_TOKEN,
        stdin_text=f"{TEST_HF_SECRET}\n",
    )
    assert hf_set_text.returncode == 0
    assert TEST_HF_SECRET not in hf_set_text.stdout
    assert TEST_HF_SECRET not in hf_set_text.stderr
    assert "hf_****3210" in hf_set_text.stdout

    hf_set_json = run_ctl(
        "hf-token",
        "set",
        "-",
        "--json",
        base_url=mock_server.base_url,
        token=TEST_BEARER_TOKEN,
        stdin_text=TEST_HF_SECRET,
    )
    assert hf_set_json.returncode == 0
    assert TEST_HF_SECRET not in hf_set_json.stdout
    assert TEST_HF_SECRET not in hf_set_json.stderr
    assert json.loads(hf_set_json.stdout) == {"configured": True, "masked": "hf_****3210"}

    hf_status = run_ctl(
        "hf-token", "status", "--json", base_url=mock_server.base_url, token=TEST_BEARER_TOKEN
    )
    assert hf_status.returncode == 0
    assert TEST_HF_SECRET not in hf_status.stdout
    assert TEST_HF_SECRET not in hf_status.stderr
    hf_status_data = json.loads(hf_status.stdout)
    assert hf_status_data["configured"] is True
    assert hf_status_data["masked"] == "hf_****3210"

    hf_clear = run_ctl(
        "hf-token", "clear", "--json", base_url=mock_server.base_url, token=TEST_BEARER_TOKEN
    )
    assert hf_clear.returncode == 0
    assert json.loads(hf_clear.stdout)["configured"] is False
    assert mock_server.state.hf_token is None

    # Text input history get & clear
    hist_get = run_ctl(
        "history", "get", "--json", base_url=mock_server.base_url, token=TEST_BEARER_TOKEN
    )
    assert hist_get.returncode == 0
    hist_data = json.loads(hist_get.stdout)
    assert hist_data["count"] == 2
    assert len(hist_data["history"]) == 2

    hist_clear = run_ctl(
        "history", "clear", "--json", base_url=mock_server.base_url, token=TEST_BEARER_TOKEN
    )
    assert hist_clear.returncode == 0
    assert json.loads(hist_clear.stdout) == {"cleared": True, "count": 0}


def test_chat_non_streaming_streaming_and_vision_image(
    mock_server: RunningMockServer,
    tmp_path: Path,
) -> None:
    """Exercise chat non-streaming, --stream (reasoning + content), --hide-thinking, and --image."""
    # 1. Non-streaming JSON with system prompt & thinking
    non_stream = run_ctl(
        "chat",
        "Reply with PONG.",
        "--system",
        "Be terse.",
        "--max-tokens",
        "64",
        "--json",
        base_url=mock_server.base_url,
    )
    assert non_stream.returncode == 0, non_stream.stderr
    ns_data = json.loads(non_stream.stdout)
    assert ns_data["model"] == "Gemma-4-E2B-it"
    assert ns_data["choices"][0]["message"]["content"] == "PONG."
    assert ns_data["choices"][0]["message"]["reasoning_content"] == "Analyzing prompt step by step."

    # 2. Streaming human-readable output with reasoning_content + content
    stream_text = run_ctl(
        "chat",
        "Stream PONG.",
        "--stream",
        base_url=mock_server.base_url,
    )
    assert stream_text.returncode == 0, stream_text.stderr
    assert "[thinking]" in stream_text.stdout
    assert "Analyzing prompt step by step." in stream_text.stdout
    assert "[answer]" in stream_text.stdout
    assert "PONG." in stream_text.stdout
    assert "[stats]" in stream_text.stderr

    # 3. Streaming JSON output with reasoning_content + content
    stream_json = run_ctl(
        "chat",
        "Stream PONG JSON.",
        "--stream",
        "--json",
        base_url=mock_server.base_url,
    )
    assert stream_json.returncode == 0, stream_json.stderr
    sj_data = json.loads(stream_json.stdout)
    assert sj_data["content"] == "PONG."
    assert sj_data["reasoning_content"] == "Analyzing prompt step by step."
    assert sj_data["finish_reason"] == "stop"
    assert sj_data["chunks"] == 4

    # 4. Streaming with --hide-thinking suppresses reasoning_content
    stream_hidden = run_ctl(
        "chat",
        "Stream without thinking.",
        "--stream",
        "--hide-thinking",
        "--json",
        base_url=mock_server.base_url,
    )
    assert stream_hidden.returncode == 0, stream_hidden.stderr
    sh_data = json.loads(stream_hidden.stdout)
    assert sh_data["content"] == "PONG."
    assert "reasoning_content" not in sh_data

    # 5. Vision --image with a real base64 PNG file
    img_path = tmp_path / "pixel.png"
    img_path.write_bytes(TINY_PNG_BYTES)
    vision_res = run_ctl(
        "chat",
        "Describe this pixel.",
        "--image",
        str(img_path),
        "--hide-thinking",
        "--json",
        base_url=mock_server.base_url,
    )
    assert vision_res.returncode == 0, vision_res.stderr
    vis_data = json.loads(vision_res.stdout)
    assert vis_data["choices"][0]["message"]["content"] == "Saw 1 image(s): PONG."
    assert "reasoning_content" not in vis_data["choices"][0]["message"]

    last_chat = mock_server.state.recorded_chats[-1]
    assert len(last_chat["decoded_images"]) == 1
    mime, raw_bytes = last_chat["decoded_images"][0]
    assert mime == "image/png"
    assert raw_bytes == TINY_PNG_BYTES


def test_unauthorized_401_and_env_url_normalization(mock_server: RunningMockServer) -> None:
    """Verify 401 error formatting (text & --json) and EDGE_GALLERY_URL/TOKEN env resolution."""
    # Missing token -> non-zero exit with helpful 401 message on stderr
    no_tok = run_ctl("status", base_url=mock_server.base_url)
    assert no_tok.returncode == 1
    assert "401" in no_tok.stderr
    assert "EDGE_GALLERY_TOKEN" in no_tok.stderr

    # Wrong token with --json -> structured error JSON on stdout
    bad_tok_json = run_ctl(
        "status",
        "--json",
        base_url=mock_server.base_url,
        token="wrong-token-value",
    )
    assert bad_tok_json.returncode == 1
    err_payload = json.loads(bad_tok_json.stdout)
    assert err_payload["status"] == 401
    assert err_payload["details"]["error"]["code"] == "unauthorized"

    # discover without token still succeeds because /health is reachable, reporting RC 401
    disc_unauth = run_ctl("discover", "--json", base_url=mock_server.base_url)
    assert disc_unauth.returncode == 0
    disc_data = json.loads(disc_unauth.stdout)
    assert disc_data["reachable"] is True
    assert disc_data["remote_control"]["accessible"] is False
    assert disc_data["remote_control"]["http_status"] == 401

    # Env vars with trailing /v1 are normalized automatically
    env_res = run_ctl(
        "status",
        "--json",
        env_overrides={
            "EDGE_GALLERY_URL": f"{mock_server.base_url}/v1",
            "EDGE_GALLERY_TOKEN": TEST_BEARER_TOKEN,
        },
    )
    assert env_res.returncode == 0, env_res.stderr
    assert json.loads(env_res.stdout)["running"] is True
