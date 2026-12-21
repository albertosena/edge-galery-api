"""Shared pytest configuration and fixtures for AI Edge Gallery API E2E tests."""

from __future__ import annotations

import os
from typing import Dict, Iterator, Optional

import httpx
import openai
import pytest

DEFAULT_BASE_URL = "http://127.0.0.1:8080"


def normalize_base_url(raw_url: str) -> str:
    """Normalize a server base URL by ensuring scheme and stripping /v1 or /api/v1."""
    url = raw_url.strip()
    if not url:
        return DEFAULT_BASE_URL
    if "://" not in url:
        url = f"http://{url}"
    url = url.rstrip("/")
    for suffix in ("/api/v1", "/v1"):
        if url.endswith(suffix):
            url = url[: -len(suffix)].rstrip("/")
            break
    return url


def _is_truthy_env(name: str) -> bool:
    return os.environ.get(name, "").strip().lower() in {"1", "true", "yes", "on"}


def pytest_addoption(parser: pytest.Parser) -> None:
    parser.addoption(
        "--require-live",
        action="store_true",
        default=False,
        help=(
            "Fail live-server E2E tests instead of skipping when no AI Edge Gallery "
            "server is reachable at EDGE_GALLERY_URL (same as EDGE_GALLERY_REQUIRE_LIVE=1)."
        ),
    )


def pytest_configure(config: pytest.Config) -> None:
    config.addinivalue_line(
        "markers",
        "live: black-box E2E tests against a running AI Edge Gallery API server",
    )
    config.addinivalue_line(
        "markers",
        "remote_control: tests exercising /api/v1/* Remote Control endpoints (requires EDGE_GALLERY_TOKEN)",
    )
    config.addinivalue_line(
        "markers",
        "cli: self-contained local E2E tests of edge_gallery_ctl.py against an embedded mock server",
    )


@pytest.fixture(scope="session")
def base_url() -> str:
    """Base URL of the target AI Edge Gallery API server (without /v1 suffix)."""
    raw = os.environ.get("EDGE_GALLERY_URL") or os.environ.get("GALLERY_BASE") or DEFAULT_BASE_URL
    return normalize_base_url(raw)


@pytest.fixture(scope="session")
def api_token() -> Optional[str]:
    """Optional Bearer token for /api/v1/* Remote Control endpoints."""
    raw = os.environ.get("EDGE_GALLERY_TOKEN", "").strip()
    return raw or None


@pytest.fixture(scope="session")
def configured_model() -> Optional[str]:
    """Optional explicit model ID override from EDGE_GALLERY_MODEL."""
    raw = os.environ.get("EDGE_GALLERY_MODEL", "").strip()
    return raw or None


@pytest.fixture(scope="session")
def require_live_flag(request: pytest.FixtureRequest) -> bool:
    """True when missing live server must fail tests instead of skipping."""
    return bool(request.config.getoption("--require-live")) or _is_truthy_env(
        "EDGE_GALLERY_REQUIRE_LIVE"
    )


@pytest.fixture(scope="session")
def http_client(base_url: str) -> Iterator[httpx.Client]:
    """Reusable httpx.Client pointed at the target AI Edge Gallery server."""
    with httpx.Client(
        base_url=base_url,
        timeout=httpx.Timeout(120.0, connect=5.0),
        follow_redirects=False,
    ) as client:
        yield client


@pytest.fixture(scope="session")
def openai_client(base_url: str, api_token: Optional[str]) -> Iterator[openai.OpenAI]:
    """Official OpenAI Python SDK client targeting /v1 on the AI Edge Gallery server."""
    with openai.OpenAI(
        base_url=f"{base_url}/v1",
        api_key=api_token or "edge-gallery-local",
        timeout=120.0,
        max_retries=0,
    ) as client:
        yield client


@pytest.fixture(scope="session")
def live_server_available(base_url: str) -> bool:
    """Probe GET /health once per session to check whether a live server is reachable."""
    try:
        resp = httpx.get(f"{base_url}/health", timeout=2.0, follow_redirects=False)
        if resp.status_code != 200:
            return False
        payload = resp.json()
        return (
            isinstance(payload, dict)
            and payload.get("status") == "ok"
            and payload.get("server") == "ai-edge-gallery"
        )
    except (httpx.HTTPError, ValueError):
        return False


@pytest.fixture(scope="session")
def require_live_server(
    live_server_available: bool,
    require_live_flag: bool,
    base_url: str,
) -> str:
    """Ensure a live Android server is reachable; skip cleanly (or fail with --require-live)."""
    if live_server_available:
        return base_url
    msg = (
        f"No live AI Edge Gallery API server reachable at {base_url}/health. "
        "Start the server on a connected device (or forward via adb) and set EDGE_GALLERY_URL."
    )
    if require_live_flag:
        pytest.fail(f"{msg} (--require-live / EDGE_GALLERY_REQUIRE_LIVE=1 is enabled.)")
    pytest.skip(msg)


@pytest.fixture(scope="session")
def active_model(
    require_live_server: str,
    configured_model: Optional[str],
    http_client: httpx.Client,
) -> Optional[str]:
    """Discover the active model ID from EDGE_GALLERY_MODEL or GET /v1/models."""
    if configured_model:
        return configured_model
    resp = http_client.get("/v1/models")
    if resp.status_code != 200:
        return None
    payload = resp.json()
    items = payload.get("data", []) if isinstance(payload, dict) else []
    if items and isinstance(items[0], dict) and items[0].get("id"):
        return str(items[0]["id"])
    return None


@pytest.fixture(scope="session")
def require_active_model(active_model: Optional[str]) -> str:
    """Return the active model ID, or skip if no model is currently loaded."""
    if not active_model:
        pytest.skip(
            "No active LiteRT-LM model loaded on the live server "
            "(load a model or set EDGE_GALLERY_MODEL)."
        )
    return active_model


@pytest.fixture(scope="session")
def remote_control_headers(
    require_live_server: str,
    api_token: Optional[str],
) -> Dict[str, str]:
    """Authorization header for /api/v1/* Remote Control tests (skips if no token configured)."""
    if not api_token:
        pytest.skip(
            "EDGE_GALLERY_TOKEN is not set; skipping /api/v1/* Remote Control contract tests."
        )
    return {"Authorization": f"Bearer {api_token}"}
