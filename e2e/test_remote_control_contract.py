"""Black-box E2E contract tests for the Remote Control (/api/v1/*) API."""

from __future__ import annotations

import math
import re
import urllib.parse
from typing import Any, Dict, List, Optional

import httpx
import pytest

pytestmark = [pytest.mark.live, pytest.mark.remote_control]

VALID_THERMAL_STATUSES = {
    "Normal",
    "Light",
    "Moderate",
    "Severe",
    "Critical",
    "Emergency",
    "Shutdown",
    "Unknown",
}
RAW_HF_SECRET_PATTERN = re.compile(r"hf_[A-Za-z0-9]{8,}")


def _pick_target_model(models: List[Dict[str, Any]], active_model_name: Optional[str]) -> Optional[str]:
    """Select the safest model for config inspection/round-trip (prefer active or downloaded)."""
    if active_model_name:
        return active_model_name
    for model in models:
        if model.get("active") and model.get("name"):
            return str(model["name"])
    for model in models:
        if model.get("downloaded") and model.get("runtime") == "litert_lm" and model.get("name"):
            return str(model["name"])
    for model in models:
        if model.get("downloaded") and model.get("name"):
            return str(model["name"])
    if models and models[0].get("name"):
        return str(models[0]["name"])
    return None


def _find_config_entry(configs: List[Dict[str, Any]], key: str) -> Optional[Dict[str, Any]]:
    for entry in configs:
        if isinstance(entry, dict) and entry.get("key") == key:
            return entry
    return None


def test_remote_control_rejects_missing_and_invalid_bearer_token(
    require_live_server: str,
    remote_control_headers: Dict[str, str],
    http_client: httpx.Client,
) -> None:
    """Missing or invalid Bearer token on /api/v1/status returns 401 unauthorized without wildcard CORS."""
    unauth_resp = http_client.get("/api/v1/status")
    assert unauth_resp.status_code == 401
    assert unauth_resp.headers.get("access-control-allow-origin") != "*"
    assert unauth_resp.json()["error"]["code"] == "unauthorized"

    bad_token_resp = http_client.get(
        "/api/v1/status",
        headers={"Authorization": "Bearer invalid-e2e-token-000000"},
    )
    assert bad_token_resp.status_code == 401
    assert bad_token_resp.headers.get("access-control-allow-origin") != "*"
    assert bad_token_resp.json()["error"]["code"] == "unauthorized"


def test_remote_control_status_schema_and_no_wildcard_cors(
    require_live_server: str,
    remote_control_headers: Dict[str, str],
    api_token: Optional[str],
    http_client: httpx.Client,
) -> None:
    """GET /api/v1/status returns expected server metadata and never sets ACAO: *."""
    resp = http_client.get("/api/v1/status", headers=remote_control_headers)
    assert resp.status_code == 200
    assert resp.headers.get("access-control-allow-origin") != "*"

    if api_token:
        assert api_token not in resp.text

    body = resp.json()
    assert body["running"] is True
    assert isinstance(body["host"], str) and body["host"]
    assert isinstance(body["port"], int) and body["port"] > 0
    assert isinstance(body["base_url"], str) and body["base_url"]
    assert body["remote_control_enabled"] is True
    assert isinstance(body["allow_lan_remote_control"], bool)
    assert isinstance(body["auth_required"], bool)
    assert isinstance(body["model_loaded"], bool)
    assert isinstance(body["loading"], bool)


def test_remote_control_diagnostics_schema(
    require_live_server: str,
    remote_control_headers: Dict[str, str],
    http_client: httpx.Client,
) -> None:
    """GET /api/v1/diagnostics returns device, inference, and context_budget sections."""
    resp = http_client.get("/api/v1/diagnostics", headers=remote_control_headers)
    assert resp.status_code == 200
    body = resp.json()

    device = body["device"]
    assert isinstance(device["app_memory_mb"], (int, float))
    assert isinstance(device["available_ram_mb"], (int, float))
    assert isinstance(device["total_ram_mb"], (int, float))
    assert isinstance(device["low_memory"], bool)
    assert device["thermal_status"] in VALID_THERMAL_STATUSES

    inference = body["inference"]
    assert isinstance(inference["last_ttft_ms"], (int, float))
    assert isinstance(inference["last_tokens_per_second"], (int, float))
    assert isinstance(inference["last_generated_tokens"], int)
    assert isinstance(inference["total_requests"], int)

    ctx = body["context_budget"]
    assert isinstance(ctx["prompt_tokens"], int)
    assert isinstance(ctx["reserved_output_tokens"], int)
    assert isinstance(ctx["remaining_tokens"], int)
    assert isinstance(ctx["context_limit_tokens"], int)


def test_remote_control_logs_schema_and_tail(
    require_live_server: str,
    remote_control_headers: Dict[str, str],
    http_client: httpx.Client,
) -> None:
    """GET /api/v1/logs returns timestamped log entries and respects ?tail=N."""
    resp = http_client.get("/api/v1/logs", headers=remote_control_headers)
    assert resp.status_code == 200
    body = resp.json()
    assert isinstance(body["entries"], list)
    assert isinstance(body["total"], int)
    assert body["total"] >= len(body["entries"])
    for entry in body["entries"]:
        assert isinstance(entry.get("timestamp"), str)
        assert isinstance(entry.get("message"), str)

    tail_resp = http_client.get(
        "/api/v1/logs",
        params={"tail": "3"},
        headers=remote_control_headers,
    )
    assert tail_resp.status_code == 200
    tail_body = tail_resp.json()
    assert isinstance(tail_body["entries"], list)
    assert len(tail_body["entries"]) <= 3


def test_remote_control_models_and_config_schema(
    require_live_server: str,
    remote_control_headers: Dict[str, str],
    http_client: httpx.Client,
) -> None:
    """GET /api/v1/models and GET /api/v1/models/{name}/config match the schema."""
    models_resp = http_client.get("/api/v1/models", headers=remote_control_headers)
    assert models_resp.status_code == 200
    models_body = models_resp.json()
    models = models_body["models"]
    assert isinstance(models, list)

    for model in models:
        assert isinstance(model["name"], str) and model["name"]
        assert isinstance(model["runtime"], str)
        assert isinstance(model["downloaded"], bool)
        assert isinstance(model["active"], bool)
        assert isinstance(model["accelerators"], list)
        assert isinstance(model["tasks"], list)

    target = _pick_target_model(models, models_body.get("active_model"))
    if not target:
        pytest.skip("No models registered in /api/v1/models catalog.")

    encoded = urllib.parse.quote(target, safe="")
    cfg_resp = http_client.get(
        f"/api/v1/models/{encoded}/config",
        headers=remote_control_headers,
    )
    assert cfg_resp.status_code == 200
    cfg_body = cfg_resp.json()
    assert cfg_body["model"] == target
    assert isinstance(cfg_body["active"], bool)
    assert isinstance(cfg_body["configs"], list)
    for entry in cfg_body["configs"]:
        assert isinstance(entry["key"], str) and entry["key"]
        assert "value" in entry
        assert "default_value" in entry
        assert isinstance(entry["need_reinitialization"], bool)


def test_remote_control_safe_temperature_config_round_trip(
    require_live_server: str,
    remote_control_headers: Dict[str, str],
    http_client: httpx.Client,
) -> None:
    """Patch temperature with auto_reload=false, verify update, and always restore original."""
    models_resp = http_client.get("/api/v1/models", headers=remote_control_headers)
    assert models_resp.status_code == 200
    models_body = models_resp.json()
    target = _pick_target_model(models_body["models"], models_body.get("active_model"))
    if not target:
        pytest.skip("No model available for temperature config round-trip.")

    encoded = urllib.parse.quote(target, safe="")
    cfg_url = f"/api/v1/models/{encoded}/config"

    initial_resp = http_client.get(cfg_url, headers=remote_control_headers)
    assert initial_resp.status_code == 200
    temp_cfg = _find_config_entry(initial_resp.json()["configs"], "temperature")
    if temp_cfg is None or temp_cfg.get("read_only"):
        pytest.skip(f"Model '{target}' has no editable 'temperature' config.")

    orig_temp = float(temp_cfg["value"])
    min_temp = float(temp_cfg["min"]) if temp_cfg.get("min") is not None else 0.0
    max_temp = float(temp_cfg["max"]) if temp_cfg.get("max") is not None else 1.0
    candidate = 0.55 if abs(orig_temp - 0.55) > 0.05 else 0.75
    new_temp = round(max(min_temp, min(max_temp, candidate)), 2)
    if math.isclose(new_temp, orig_temp, abs_tol=1e-3):
        new_temp = round(min_temp if not math.isclose(min_temp, orig_temp, abs_tol=1e-3) else max_temp, 2)

    try:
        patch_resp = http_client.patch(
            cfg_url,
            headers=remote_control_headers,
            json={"values": {"temperature": new_temp}, "auto_reload": False},
        )
        assert patch_resp.status_code == 200
        patch_body = patch_resp.json()
        assert patch_body["model"] == target
        assert "temperature" in patch_body["updated_keys"]
        assert patch_body["reloaded"] is False

        verify_resp = http_client.get(cfg_url, headers=remote_control_headers)
        assert verify_resp.status_code == 200
        updated_cfg = _find_config_entry(verify_resp.json()["configs"], "temperature")
        assert updated_cfg is not None
        assert math.isclose(float(updated_cfg["value"]), new_temp, abs_tol=1e-2)
    finally:
        restore_resp = http_client.patch(
            cfg_url,
            headers=remote_control_headers,
            json={"values": {"temperature": orig_temp}, "auto_reload": False},
        )
        assert restore_resp.status_code == 200


def test_remote_control_tasks_and_safe_system_prompt_round_trip(
    require_live_server: str,
    remote_control_headers: Dict[str, str],
    http_client: httpx.Client,
) -> None:
    """GET /api/v1/tasks and safe PUT/GET/restore round-trip on a task system prompt."""
    tasks_resp = http_client.get("/api/v1/tasks", headers=remote_control_headers)
    assert tasks_resp.status_code == 200
    tasks = tasks_resp.json()["tasks"]
    assert isinstance(tasks, list) and len(tasks) > 0

    task_ids = [t["id"] for t in tasks if isinstance(t, dict) and t.get("id")]
    task_id = "llm_chat" if "llm_chat" in task_ids else task_ids[0]
    prompt_url = f"/api/v1/tasks/{urllib.parse.quote(task_id, safe='')}/system-prompt"

    orig_resp = http_client.get(prompt_url, headers=remote_control_headers)
    assert orig_resp.status_code == 200
    orig_body = orig_resp.json()
    assert orig_body["task_id"] == task_id
    orig_custom = orig_body.get("custom_system_prompt")

    test_prompt = "Temporary E2E contract test system prompt."
    try:
        put_resp = http_client.put(
            prompt_url,
            headers=remote_control_headers,
            json={"system_prompt": test_prompt},
        )
        assert put_resp.status_code == 200
        put_body = put_resp.json()
        assert put_body["task_id"] == task_id
        assert put_body["custom_system_prompt"] == test_prompt
        assert put_body["effective_system_prompt"] == test_prompt

        verify_resp = http_client.get(prompt_url, headers=remote_control_headers)
        assert verify_resp.status_code == 200
        assert verify_resp.json()["custom_system_prompt"] == test_prompt
    finally:
        if orig_custom:
            restore_resp = http_client.put(
                prompt_url,
                headers=remote_control_headers,
                json={"system_prompt": orig_custom},
            )
            assert restore_resp.status_code == 200
        else:
            del_resp = http_client.delete(prompt_url, headers=remote_control_headers)
            assert del_resp.status_code == 200
            assert del_resp.json().get("cleared") is True


def test_remote_control_settings_and_hf_token_never_leaks_secret(
    require_live_server: str,
    remote_control_headers: Dict[str, str],
    http_client: httpx.Client,
) -> None:
    """GET /api/v1/settings and /api/v1/settings/hf-token never expose raw hf_ secrets."""
    settings_resp = http_client.get("/api/v1/settings", headers=remote_control_headers)
    assert settings_resp.status_code == 200
    settings_body = settings_resp.json()
    assert settings_body["theme"] in {"auto", "light", "dark"}
    assert isinstance(settings_body["analytics_enabled"], bool)
    assert isinstance(settings_body["remote_control_enabled"], bool)
    assert isinstance(settings_body["allow_lan_remote_control"], bool)

    hf_resp = http_client.get("/api/v1/settings/hf-token", headers=remote_control_headers)
    assert hf_resp.status_code == 200
    hf_body = hf_resp.json()
    assert isinstance(hf_body["configured"], bool)
    assert "token" not in hf_body
    assert RAW_HF_SECRET_PATTERN.search(hf_resp.text) is None, (
        "GET /api/v1/settings/hf-token leaked an unmasked hf_ token!"
    )
    masked = hf_body.get("masked")
    if hf_body["configured"] and isinstance(masked, str) and masked:
        assert "*" in masked or "•" in masked


def test_remote_control_text_input_history_schema(
    require_live_server: str,
    remote_control_headers: Dict[str, str],
    http_client: httpx.Client,
) -> None:
    """GET /api/v1/settings/text-input-history returns history list and matching count."""
    resp = http_client.get(
        "/api/v1/settings/text-input-history",
        headers=remote_control_headers,
    )
    assert resp.status_code == 200
    body = resp.json()
    assert isinstance(body["history"], list)
    assert body["count"] == len(body["history"])
    for item in body["history"]:
        assert isinstance(item, str)
