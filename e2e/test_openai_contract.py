"""Black-box E2E contract tests for the OpenAI-compatible (/v1/* & /health) API."""

from __future__ import annotations

import json
from typing import List

import httpx
import openai
import pytest

pytestmark = pytest.mark.live


def test_health_schema(require_live_server: str, http_client: httpx.Client) -> None:
    """GET /health returns expected liveness fields and model status."""
    resp = http_client.get("/health")
    assert resp.status_code == 200
    body = resp.json()

    assert body["status"] == "ok"
    assert body["server"] == "ai-edge-gallery"
    assert isinstance(body["model_loaded"], bool)
    if body["model_loaded"]:
        assert isinstance(body.get("model"), str) and body["model"].strip()
    else:
        assert body.get("model") is None


def test_models_and_root_alias_with_cors(
    require_live_server: str,
    http_client: httpx.Client,
) -> None:
    """GET /v1/models and root alias GET /models match and expose wildcard CORS."""
    v1_resp = http_client.get("/v1/models")
    root_resp = http_client.get("/models")

    for resp in (v1_resp, root_resp):
        assert resp.status_code == 200
        assert resp.headers.get("access-control-allow-origin") == "*"
        body = resp.json()
        assert body["object"] == "list"
        assert isinstance(body["data"], list)
        for item in body["data"]:
            assert isinstance(item["id"], str) and item["id"].strip()
            assert item["object"] == "model"
            assert item["owned_by"] == "local"

    v1_ids = [item["id"] for item in v1_resp.json()["data"]]
    root_ids = [item["id"] for item in root_resp.json()["data"]]
    assert v1_ids == root_ids


def test_options_cors_preflight_chat_completions(
    require_live_server: str,
    http_client: httpx.Client,
) -> None:
    """OPTIONS /v1/chat/completions returns 204 No Content with wildcard CORS headers."""
    resp = http_client.options(
        "/v1/chat/completions",
        headers={
            "Origin": "http://localhost:3000",
            "Access-Control-Request-Method": "POST",
            "Access-Control-Request-Headers": "Authorization, Content-Type",
        },
    )
    assert resp.status_code == 204
    assert resp.headers.get("access-control-allow-origin") == "*"
    allow_methods = resp.headers.get("access-control-allow-methods", "")
    assert "POST" in allow_methods
    assert "OPTIONS" in allow_methods
    allow_headers = resp.headers.get("access-control-allow-headers", "")
    assert "Authorization" in allow_headers
    assert "Content-Type" in allow_headers


def test_chat_completions_error_malformed_json(
    require_live_server: str,
    http_client: httpx.Client,
) -> None:
    """Malformed JSON payload returns 400 OpenAI error body."""
    resp = http_client.post(
        "/v1/chat/completions",
        content="{not-valid-json",
        headers={"Content-Type": "application/json"},
    )
    assert resp.status_code == 400
    err = resp.json()["error"]
    assert err["type"] == "invalid_request_error"
    assert err["code"] == "invalid_request"
    assert isinstance(err["message"], str) and err["message"]


def test_chat_completions_error_model_not_found(
    require_active_model: str,
    http_client: httpx.Client,
) -> None:
    """Requesting a non-active model ID returns 400 model_not_found."""
    resp = http_client.post(
        "/v1/chat/completions",
        json={
            "model": "__e2e_nonexistent_model__",
            "messages": [{"role": "user", "content": "ping"}],
            "stream": False,
        },
    )
    assert resp.status_code == 400
    err = resp.json()["error"]
    assert err["type"] == "invalid_request_error"
    assert err["code"] == "model_not_found"


def test_chat_completions_error_invalid_messages_empty(
    require_active_model: str,
    http_client: httpx.Client,
) -> None:
    """Empty messages array returns 400 invalid_messages."""
    resp = http_client.post(
        "/v1/chat/completions",
        json={
            "model": require_active_model,
            "messages": [],
            "stream": False,
        },
    )
    assert resp.status_code == 400
    err = resp.json()["error"]
    assert err["type"] == "invalid_request_error"
    assert err["code"] == "invalid_messages"


def test_chat_completions_error_invalid_messages_final_role_not_user(
    require_active_model: str,
    http_client: httpx.Client,
) -> None:
    """Conversation whose final message role is not 'user' returns 400 invalid_messages."""
    resp = http_client.post(
        "/v1/chat/completions",
        json={
            "model": require_active_model,
            "messages": [
                {"role": "user", "content": "Hello"},
                {"role": "assistant", "content": "Hi there!"},
            ],
            "stream": False,
        },
    )
    assert resp.status_code == 400
    err = resp.json()["error"]
    assert err["type"] == "invalid_request_error"
    assert err["code"] == "invalid_messages"


def test_chat_completions_error_invalid_image_non_data_url(
    require_active_model: str,
    http_client: httpx.Client,
) -> None:
    """Non-data HTTP image_url is rejected with 400 invalid_image (when model supports vision)."""
    resp = http_client.post(
        "/v1/chat/completions",
        json={
            "model": require_active_model,
            "messages": [
                {
                    "role": "user",
                    "content": [
                        {
                            "type": "image_url",
                            "image_url": {"url": "https://example.com/not-allowed.png"},
                        },
                        {"type": "text", "text": "Describe this image."},
                    ],
                }
            ],
            "stream": False,
        },
    )
    assert resp.status_code == 400
    err = resp.json()["error"]
    assert err["type"] == "invalid_request_error"
    if err.get("code") == "unsupported_modality":
        pytest.skip(
            f"Active model '{require_active_model}' does not have vision enabled; "
            "server rejected image modality before data-URL validation."
        )
    assert err["code"] == "invalid_image"


def test_openai_sdk_non_streaming_chat_completion(
    require_active_model: str,
    openai_client: openai.OpenAI,
) -> None:
    """Official openai.OpenAI SDK succeeds on a non-streaming completion."""
    completion = openai_client.chat.completions.create(
        model=require_active_model,
        messages=[
            {"role": "system", "content": "Reply tersely."},
            {"role": "user", "content": "Reply with the single word PONG."},
        ],
        max_tokens=32,
        temperature=0.0,
        stream=False,
    )

    assert completion.id.startswith("chatcmpl-")
    assert completion.object == "chat.completion"
    assert completion.model == require_active_model
    assert len(completion.choices) >= 1
    choice = completion.choices[0]
    assert choice.message.role == "assistant"
    assert isinstance(choice.message.content, str) and choice.message.content.strip()
    assert choice.finish_reason in {"stop", "length"}
    assert completion.usage is not None
    assert completion.usage.prompt_tokens > 0
    assert completion.usage.total_tokens >= completion.usage.prompt_tokens


def test_openai_sdk_streaming_chat_completion(
    require_active_model: str,
    openai_client: openai.OpenAI,
) -> None:
    """Official openai.OpenAI SDK parses SSE streaming chunks into non-empty text."""
    stream = openai_client.chat.completions.create(
        model=require_active_model,
        messages=[{"role": "user", "content": "Say hello in three words."}],
        max_tokens=32,
        temperature=0.0,
        stream=True,
    )

    chunk_count = 0
    content_parts: List[str] = []
    finish_reasons: List[str] = []

    for chunk in stream:
        chunk_count += 1
        assert chunk.object == "chat.completion.chunk"
        if not chunk.choices:
            continue
        choice = chunk.choices[0]
        if choice.delta and choice.delta.content:
            content_parts.append(choice.delta.content)
        if choice.finish_reason:
            finish_reasons.append(choice.finish_reason)

    assert chunk_count >= 1
    assert "".join(content_parts).strip() != ""
    assert finish_reasons and finish_reasons[-1] in {"stop", "length"}


def test_expose_thinking_false_suppresses_reasoning_content(
    require_active_model: str,
    http_client: httpx.Client,
) -> None:
    """expose_thinking: false omits reasoning_content in both JSON and SSE responses."""
    non_stream_resp = http_client.post(
        "/v1/chat/completions",
        json={
            "model": require_active_model,
            "messages": [{"role": "user", "content": "What is 2 + 2? Reply with just the number."}],
            "stream": False,
            "max_tokens": 32,
            "expose_thinking": False,
        },
    )
    assert non_stream_resp.status_code == 200
    msg = non_stream_resp.json()["choices"][0]["message"]
    assert msg.get("reasoning_content") is None
    assert isinstance(msg.get("content"), str) and msg["content"].strip()

    saw_done = False
    saw_content = False
    with http_client.stream(
        "POST",
        "/v1/chat/completions",
        json={
            "model": require_active_model,
            "messages": [{"role": "user", "content": "Reply with OK."}],
            "stream": True,
            "max_tokens": 32,
            "expose_thinking": False,
        },
    ) as stream_resp:
        assert stream_resp.status_code == 200
        assert "text/event-stream" in stream_resp.headers.get("content-type", "")
        for line in stream_resp.iter_lines():
            if not line or not line.startswith("data:"):
                continue
            payload_str = line[5:].strip()
            if payload_str == "[DONE]":
                saw_done = True
                break
            chunk = json.loads(payload_str)
            for choice in chunk.get("choices", []):
                delta = choice.get("delta") or {}
                assert not delta.get("reasoning_content"), (
                    f"Unexpected reasoning_content when expose_thinking=false: {delta!r}"
                )
                if delta.get("content"):
                    saw_content = True

    assert saw_done, "SSE stream did not terminate with data: [DONE]"
    assert saw_content, "SSE stream produced no content deltas"
