#!/usr/bin/env python3
"""Zero-dependency CLI controller for AI Edge Gallery API (/v1/* and /api/v1/*)."""

from __future__ import annotations

import argparse
import base64
import json
import mimetypes
import os
import shutil
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from typing import Any, Dict, List, Optional, Tuple

DEFAULT_PORT = 8080
DEFAULT_TIMEOUT = 30.0
LOAD_TIMEOUT = 180.0
CHAT_TIMEOUT = 300.0
MAX_IMAGE_BYTES = 8 * 1024 * 1024
ALLOWED_IMAGE_MIMES = {"image/jpeg", "image/png", "image/webp"}
TOOLCHAIN_ADB_PATH = "/home/paseo/toolchain/android-sdk/platform-tools/adb"


class CliError(Exception):
    """Structured CLI error with exit code and optional HTTP payload."""

    def __init__(
        self,
        message: str,
        exit_code: int = 1,
        status: Optional[int] = None,
        payload: Any = None,
    ) -> None:
        super().__init__(message)
        self.message = message
        self.exit_code = exit_code
        self.status = status
        self.payload = payload


def find_adb() -> Optional[str]:
    """Locate the adb executable across PATH, toolchain, and ANDROID_HOME."""
    candidates: List[Optional[str]] = [
        shutil.which("adb"),
        TOOLCHAIN_ADB_PATH,
    ]
    for env_var in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        sdk_root = os.environ.get(env_var)
        if sdk_root:
            candidates.append(os.path.join(sdk_root, "platform-tools", "adb"))

    for path in candidates:
        if path and os.path.isfile(path) and os.access(path, os.X_OK):
            return path
    return None


def normalize_base_url(raw_url: str) -> str:
    """Normalize a server URL by ensuring scheme and stripping trailing /v1 or /api/v1."""
    url = raw_url.strip()
    if not url:
        return f"http://127.0.0.1:{DEFAULT_PORT}"
    if "://" not in url:
        url = f"http://{url}"
    url = url.rstrip("/")
    for suffix in ("/api/v1", "/v1"):
        if url.endswith(suffix):
            url = url[: -len(suffix)].rstrip("/")
            break
    return url


def parse_on_off(value: str) -> bool:
    """Parse boolean on/off/true/false CLI arguments."""
    lowered = value.strip().lower()
    if lowered in ("on", "true", "1", "yes"):
        return True
    if lowered in ("off", "false", "0", "no"):
        return False
    raise argparse.ArgumentTypeError(f"Expected 'on' or 'off', got '{value}'")


def parse_accelerator(value: str) -> str:
    """Normalize and validate accelerator label."""
    upper = value.strip().upper()
    if upper not in ("CPU", "GPU", "NPU"):
        raise argparse.ArgumentTypeError(
            f"Expected one of CPU, GPU, NPU; got '{value}'"
        )
    return upper


def run_adb_cmd(
    adb_bin: str, args: List[str], serial: Optional[str] = None
) -> Tuple[int, str, str]:
    """Execute an adb command and capture returncode, stdout, stderr."""
    cmd = [adb_bin]
    if serial:
        cmd.extend(["-s", serial])
    cmd.extend(args)
    proc = subprocess.run(cmd, capture_output=True, text=True, check=False)
    return proc.returncode, proc.stdout.strip(), proc.stderr.strip()


def adb_list_devices(adb_bin: str) -> List[Dict[str, str]]:
    """Parse `adb devices -l` output into structured entries."""
    code, stdout, _ = run_adb_cmd(adb_bin, ["devices", "-l"])
    if code != 0:
        return []
    devices: List[Dict[str, str]] = []
    for line in stdout.splitlines():
        line = line.strip()
        if not line or line.startswith("List of devices"):
            continue
        parts = line.split()
        if len(parts) >= 2:
            devices.append(
                {
                    "serial": parts[0],
                    "state": parts[1],
                    "details": " ".join(parts[2:]),
                }
            )
    return devices


def setup_adb_forward(port: int, serial: Optional[str] = None) -> str:
    """Run `adb forward tcp:<port> tcp:<port>` and return the adb binary used."""
    adb_bin = find_adb()
    if not adb_bin:
        raise CliError(
            "adb binary not found. Checked PATH, "
            f"{TOOLCHAIN_ADB_PATH}, and $ANDROID_HOME/platform-tools/adb."
        )
    code, _, stderr = run_adb_cmd(
        adb_bin, ["forward", f"tcp:{port}", f"tcp:{port}"], serial=serial
    )
    if code != 0:
        detail = stderr or "adb forward failed"
        raise CliError(
            f"Failed to forward TCP port {port} via adb ({adb_bin}): {detail}"
        )
    return adb_bin


def detect_image_mime(path: str, raw: bytes) -> str:
    """Detect image MIME type restricted to jpeg/png/webp using magic bytes and extension."""
    if raw.startswith(b"\xff\xd8\xff"):
        return "image/jpeg"
    if raw.startswith(b"\x89PNG\r\n\x1a\n"):
        return "image/png"
    if len(raw) >= 12 and raw[:4] == b"RIFF" and raw[8:12] == b"WEBP":
        return "image/webp"

    guessed, _ = mimetypes.guess_type(path)
    if guessed and guessed.lower() in ALLOWED_IMAGE_MIMES:
        return guessed.lower()
    raise CliError(
        f"Unsupported image format for '{path}'. Supported formats: JPEG, PNG, WebP."
    )


def encode_image_data_url(path: str) -> str:
    """Read and validate a local image file, returning a base64 data URL."""
    if not os.path.isfile(path):
        raise CliError(f"Image file not found: {path}")
    with open(path, "rb") as fh:
        raw = fh.read()
    if not raw:
        raise CliError(f"Image file is empty: {path}")
    if len(raw) > MAX_IMAGE_BYTES:
        raise CliError(
            f"Image '{path}' is {len(raw)} bytes, exceeding max allowed {MAX_IMAGE_BYTES} bytes (8 MiB)."
        )
    mime = detect_image_mime(path, raw)
    encoded = base64.b64encode(raw).decode("ascii")
    return f"data:{mime};base64,{encoded}"


def format_http_error(status: int, path: str, body_text: str) -> CliError:
    """Create an informative CliError from an HTTP failure response."""
    parsed: Any = None
    msg = f"HTTP {status} on {path}"
    code_str: Optional[str] = None
    try:
        parsed = json.loads(body_text) if body_text else None
    except json.JSONDecodeError:
        parsed = None

    if isinstance(parsed, dict):
        err_obj = parsed.get("error")
        if isinstance(err_obj, dict):
            err_msg = err_obj.get("message")
            code_str = err_obj.get("code")
            if err_msg:
                msg = f"HTTP {status} ({code_str or 'error'}): {err_msg}"
        elif isinstance(parsed.get("message"), str):
            msg = f"HTTP {status}: {parsed['message']}"
    elif body_text.strip():
        msg = f"HTTP {status} on {path}: {body_text.strip()[:300]}"

    hints: List[str] = []
    if status == 401:
        hints.append(
            "Provide a valid Bearer token via --token or EDGE_GALLERY_TOKEN."
        )
    elif status == 403:
        hints.append(
            "Enable Remote Control (and LAN Remote Control if over Wi-Fi) in the phone's Local API Server UI, or connect via --adb."
        )
    elif status == 404 and path.startswith("/api/v1/"):
        hints.append(
            "Endpoint not found. Ensure the phone runs a build with Remote Control (/api/v1/*) enabled and check the resource ID."
        )
    elif status == 400 and code_str in ("model_not_loaded", "model_not_found"):
        hints.append("Run `models --downloaded` and `load <model_name>` first.")

    if hints:
        msg = f"{msg}\nHint: {' '.join(hints)}"
    return CliError(msg, exit_code=1, status=status, payload=parsed)


class ApiClient:
    """Minimal stdlib HTTP client for AI Edge Gallery API."""

    def __init__(
        self,
        base_url: str,
        token: Optional[str] = None,
        timeout: float = DEFAULT_TIMEOUT,
    ) -> None:
        self.base_url = normalize_base_url(base_url)
        self.token = token.strip() if token else None
        self.timeout = timeout

    def _headers(self, has_body: bool = False, accept: str = "application/json") -> Dict[str, str]:
        headers = {"Accept": accept}
        if has_body:
            headers["Content-Type"] = "application/json"
        if self.token:
            headers["Authorization"] = f"Bearer {self.token}"
        return headers

    def _build_url(self, path: str, query: Optional[Dict[str, str]] = None) -> str:
        url = f"{self.base_url}{path}"
        if query:
            qs = urllib.parse.urlencode({k: v for k, v in query.items() if v is not None})
            if qs:
                url = f"{url}?{qs}"
        return url

    def request_json(
        self,
        method: str,
        path: str,
        body: Optional[Dict[str, Any]] = None,
        query: Optional[Dict[str, str]] = None,
        timeout: Optional[float] = None,
    ) -> Any:
        url = self._build_url(path, query=query)
        data = json.dumps(body).encode("utf-8") if body is not None else None
        req = urllib.request.Request(
            url=url,
            data=data,
            headers=self._headers(has_body=data is not None),
            method=method.upper(),
        )
        eff_timeout = timeout if timeout is not None else self.timeout
        try:
            with urllib.request.urlopen(req, timeout=eff_timeout) as resp:
                raw = resp.read().decode("utf-8", errors="replace")
                if not raw.strip():
                    return {}
                try:
                    return json.loads(raw)
                except json.JSONDecodeError:
                    return {"raw": raw}
        except urllib.error.HTTPError as exc:
            body_text = ""
            try:
                body_text = exc.read().decode("utf-8", errors="replace")
            except Exception:
                pass
            raise format_http_error(exc.code, path, body_text) from exc
        except urllib.error.URLError as exc:
            raise CliError(
                f"Cannot reach {self.base_url}{path}: {exc.reason}\n"
                "Hint: Verify the Local API Server is running on the phone, check Wi-Fi LAN / Android 17 Local Network permission, or retry with --adb."
            ) from exc
        except TimeoutError as exc:
            raise CliError(
                f"Request to {self.base_url}{path} timed out after {eff_timeout:.0f}s."
            ) from exc

    def open_sse(
        self,
        path: str,
        body: Dict[str, Any],
        timeout: Optional[float] = None,
    ) -> Any:
        url = self._build_url(path)
        data = json.dumps(body).encode("utf-8")
        req = urllib.request.Request(
            url=url,
            data=data,
            headers=self._headers(has_body=True, accept="text/event-stream"),
            method="POST",
        )
        eff_timeout = timeout if timeout is not None else self.timeout
        try:
            return urllib.request.urlopen(req, timeout=eff_timeout)
        except urllib.error.HTTPError as exc:
            body_text = ""
            try:
                body_text = exc.read().decode("utf-8", errors="replace")
            except Exception:
                pass
            raise format_http_error(exc.code, path, body_text) from exc
        except urllib.error.URLError as exc:
            raise CliError(
                f"Cannot reach {self.base_url}{path}: {exc.reason}\n"
                "Hint: Verify the Local API Server is running on the phone or retry with --adb."
            ) from exc


def emit_json(data: Any) -> None:
    print(json.dumps(data, indent=2, ensure_ascii=False))


def first_key(mapping: Dict[str, Any], *keys: str, default: Any = None) -> Any:
    for key in keys:
        if key in mapping and mapping[key] is not None:
            return mapping[key]
    return default


def resolve_client(args: argparse.Namespace) -> Tuple[ApiClient, int]:
    """Resolve base URL, ADB forwarding, token, and timeout into an ApiClient."""
    port = getattr(args, "port", None)
    if port is None:
        port = DEFAULT_PORT

    use_adb = bool(getattr(args, "adb", False))
    serial = getattr(args, "serial", None)
    explicit_url = getattr(args, "url", None)

    if use_adb:
        setup_adb_forward(port=port, serial=serial)

    if explicit_url:
        base_url = normalize_base_url(explicit_url)
    elif use_adb:
        base_url = f"http://127.0.0.1:{port}"
    else:
        env_url = os.environ.get("EDGE_GALLERY_URL") or os.environ.get("GALLERY_BASE")
        base_url = normalize_base_url(env_url) if env_url else f"http://127.0.0.1:{port}"

    token = getattr(args, "token", None)
    if token is None:
        token = os.environ.get("EDGE_GALLERY_TOKEN")

    timeout = getattr(args, "timeout", None)
    eff_timeout = float(timeout) if timeout is not None else DEFAULT_TIMEOUT
    return ApiClient(base_url=base_url, token=token, timeout=eff_timeout), port


# ---------------------------------------------------------------------------
# Subcommand handlers
# ---------------------------------------------------------------------------


def cmd_discover(args: argparse.Namespace) -> int:
    port = args.port if args.port is not None else DEFAULT_PORT
    adb_bin = find_adb()
    devices = adb_list_devices(adb_bin) if adb_bin else []
    forwarded = False

    if args.adb:
        setup_adb_forward(port=port, serial=getattr(args, "serial", None))
        forwarded = True

    explicit_url = getattr(args, "url", None)
    if explicit_url:
        target_url = normalize_base_url(explicit_url)
    elif args.adb:
        target_url = f"http://127.0.0.1:{port}"
    else:
        env_url = os.environ.get("EDGE_GALLERY_URL") or os.environ.get("GALLERY_BASE")
        target_url = normalize_base_url(env_url) if env_url else f"http://127.0.0.1:{port}"

    token = getattr(args, "token", None)
    if token is None:
        token = os.environ.get("EDGE_GALLERY_TOKEN")
    timeout = getattr(args, "timeout", None)
    client = ApiClient(
        base_url=target_url,
        token=token,
        timeout=float(timeout) if timeout is not None else 5.0,
    )

    result: Dict[str, Any] = {
        "base_url": client.base_url,
        "port": port,
        "adb_binary": adb_bin,
        "adb_forwarded": forwarded,
        "adb_devices": devices,
        "reachable": False,
        "health": None,
        "openai_models": None,
        "remote_control": {"accessible": False, "status": None, "error": None},
    }

    try:
        health = client.request_json("GET", "/health")
        result["reachable"] = True
        result["health"] = health
    except CliError as exc:
        result["health_error"] = exc.message

    if result["reachable"]:
        try:
            result["openai_models"] = client.request_json("GET", "/v1/models")
        except CliError as exc:
            result["openai_models_error"] = exc.message

        try:
            rc_status = client.request_json("GET", "/api/v1/status")
            result["remote_control"] = {
                "accessible": True,
                "status": rc_status,
                "error": None,
            }
        except CliError as exc:
            result["remote_control"] = {
                "accessible": False,
                "http_status": exc.status,
                "status": None,
                "error": exc.message,
            }

    if args.json:
        emit_json(result)
    else:
        print(f"Target URL : {result['base_url']}")
        print(f"ADB binary : {adb_bin or 'not found'}")
        if devices:
            dev_summary = ", ".join(f"{d['serial']} ({d['state']})" for d in devices)
            print(f"ADB devices: {dev_summary}")
        else:
            print("ADB devices: none")
        if forwarded:
            print(f"ADB forward: tcp:{port} -> tcp:{port}")
        if result["reachable"]:
            h = result["health"] or {}
            print(
                f"Health     : {h.get('status', 'ok')} "
                f"(model_loaded={h.get('model_loaded')}, model={h.get('model') or 'none'})"
            )
            rc = result["remote_control"]
            if rc["accessible"]:
                print("Remote API : accessible (/api/v1/status OK)")
            else:
                http_code = rc.get("http_status")
                print(
                    f"Remote API : unavailable (HTTP {http_code or 'error'} - {rc.get('error', '').splitlines()[0]})"
                )
        else:
            print(f"Reachable  : NO ({result.get('health_error', 'unreachable').splitlines()[0]})")

    return 0 if result["reachable"] else 1


def cmd_health(args: argparse.Namespace) -> int:
    client, _ = resolve_client(args)
    data = client.request_json("GET", "/health")
    if args.json:
        emit_json(data)
    else:
        print(
            f"status={data.get('status', 'ok')} "
            f"server={data.get('server', 'ai-edge-gallery')} "
            f"model_loaded={data.get('model_loaded')} "
            f"model={data.get('model') or 'none'}"
        )
    return 0


def cmd_status(args: argparse.Namespace) -> int:
    client, _ = resolve_client(args)
    data = client.request_json("GET", "/api/v1/status")
    if args.json:
        emit_json(data)
    else:
        if isinstance(data, dict):
            for key, val in data.items():
                print(f"{key}: {val}")
        else:
            print(data)
    return 0


def cmd_diagnostics(args: argparse.Namespace) -> int:
    client, _ = resolve_client(args)
    data = client.request_json("GET", "/api/v1/diagnostics")
    if args.json:
        emit_json(data)
        return 0

    if not isinstance(data, dict):
        print(data)
        return 0

    dev = data.get("device") if isinstance(data.get("device"), dict) else data
    inf = (
        data.get("inference")
        if isinstance(data.get("inference"), dict)
        else (data.get("metrics") if isinstance(data.get("metrics"), dict) else data)
    )
    ctx = (
        data.get("context_budget")
        if isinstance(data.get("context_budget"), dict)
        else data
    )

    app_mem = first_key(dev, "app_memory_mb", "appMemoryMb")
    avail_ram = first_key(dev, "available_ram_mb", "availableRamMb")
    total_ram = first_key(dev, "total_ram_mb", "totalRamMb")
    low_mem = first_key(dev, "low_memory", "lowMemory")
    thermal = first_key(dev, "thermal_status", "thermal_status_label", "thermalStatusLabel")
    batt = first_key(dev, "battery_temp_c", "batteryTempC")

    ttft = first_key(inf, "last_ttft_ms", "lastTtftMs")
    tps = first_key(inf, "last_tokens_per_second", "lastTokensPerSecond")
    last_tok = first_key(inf, "last_generated_tokens", "lastGeneratedTokens")
    total_req = first_key(inf, "total_requests", "totalRequests")

    prompt_tok = first_key(ctx, "prompt_tokens", "promptTokens")
    res_tok = first_key(ctx, "reserved_output_tokens", "reservedOutputTokens")
    rem_tok = first_key(ctx, "remaining_tokens", "remainingTokens")
    lim_tok = first_key(ctx, "context_limit_tokens", "contextLimitTokens")

    print("Device:")
    print(f"  App PSS RAM   : {app_mem} MB")
    print(f"  Device RAM    : {avail_ram} / {total_ram} MB (low_memory={low_mem})")
    print(f"  Thermal       : {thermal} (battery={batt} C)")
    print("Inference:")
    tps_str = f"{tps:.2f}" if isinstance(tps, (int, float)) else str(tps)
    print(f"  Last TTFT     : {ttft} ms")
    print(f"  Decode speed  : {tps_str} tok/s")
    print(f"  Tokens / Reqs : last={last_tok}, total_requests={total_req}")
    print("Context Budget:")
    print(
        f"  Prompt={prompt_tok} Reserved={res_tok} Remaining={rem_tok} Limit={lim_tok}"
    )
    return 0


def cmd_logs(args: argparse.Namespace) -> int:
    client, _ = resolve_client(args)
    if args.clear:
        data = client.request_json("DELETE", "/api/v1/logs")
        if args.json:
            emit_json(data)
        else:
            print("Server logs cleared.")
        return 0

    query: Dict[str, str] = {}
    if args.tail is not None:
        query["tail"] = str(args.tail)
    data = client.request_json("GET", "/api/v1/logs", query=query or None)

    entries: List[Any]
    if isinstance(data, list):
        entries = data
    elif isinstance(data, dict):
        entries = data.get("entries") or data.get("logs") or []
    else:
        entries = []

    if args.tail is not None and args.tail > 0 and len(entries) > args.tail:
        entries = entries[-args.tail :]
        if isinstance(data, dict):
            data = dict(data)
            if "entries" in data:
                data["entries"] = entries
            elif "logs" in data:
                data["logs"] = entries
        else:
            data = entries

    if args.json:
        emit_json(data)
    else:
        if not entries:
            print("(no log entries)")
        for entry in entries:
            if isinstance(entry, dict):
                ts = entry.get("timestamp", "")
                msg = entry.get("message", "")
                print(f"[{ts}] {msg}" if ts else str(msg))
            else:
                print(entry)
    return 0


def cmd_models(args: argparse.Namespace) -> int:
    client, _ = resolve_client(args)
    if args.openai_only:
        data = client.request_json("GET", "/v1/models")
        if args.json:
            emit_json(data)
        else:
            items = data.get("data", []) if isinstance(data, dict) else []
            if not items:
                print("(no active model loaded)")
            for item in items:
                print(f"* {item.get('id')} (owned_by={item.get('owned_by', 'local')})")
        return 0

    query: Dict[str, str] = {}
    if args.downloaded:
        query["downloaded"] = "true"
    if args.runtime:
        query["runtime"] = args.runtime

    data = client.request_json("GET", "/api/v1/models", query=query or None)

    items: List[Dict[str, Any]]
    if isinstance(data, list):
        items = data
    elif isinstance(data, dict):
        items = data.get("models") or data.get("data") or []
    else:
        items = []

    # Client-side filter fallback if server returned unfiltered list.
    if args.downloaded:
        items = [
            m
            for m in items
            if bool(first_key(m, "downloaded", "is_downloaded", default=False))
        ]
    if args.runtime:
        rt_lower = args.runtime.lower()
        items = [
            m
            for m in items
            if str(first_key(m, "runtime", "runtime_type", default="")).lower() == rt_lower
        ]

    if args.json:
        if isinstance(data, dict):
            out = dict(data)
            if "models" in out:
                out["models"] = items
            elif "data" in out:
                out["data"] = items
            emit_json(out)
        else:
            emit_json(items)
        return 0

    if not items:
        print("(no matching models)")
        return 0

    for m in items:
        name = first_key(m, "name", "id", default="?")
        active = bool(first_key(m, "active", "is_active", default=False))
        downloaded = bool(first_key(m, "downloaded", "is_downloaded", default=False))
        runtime = first_key(m, "runtime", "runtime_type", default="?")
        caps: List[str] = []
        if first_key(m, "support_image", "supportImage", default=False):
            caps.append("vision")
        if first_key(m, "support_audio", "supportAudio", default=False):
            caps.append("audio")
        if first_key(m, "support_thinking", "supportThinking", default=False):
            caps.append("thinking")
        if first_key(m, "support_speculative_decoding", default=False):
            caps.append("speculative")
        marker = "*" if active else " "
        dl_label = "downloaded" if downloaded else "remote"
        cap_str = f" [{', '.join(caps)}]" if caps else ""
        print(f"{marker} {name}  ({runtime}, {dl_label}){cap_str}")
    return 0


def cmd_model(args: argparse.Namespace) -> int:
    client, _ = resolve_client(args)
    encoded = urllib.parse.quote(args.name, safe="")
    data = client.request_json("GET", f"/api/v1/models/{encoded}")
    if args.json:
        emit_json(data)
    else:
        print(json.dumps(data, indent=2, ensure_ascii=False))
    return 0


def cmd_load(args: argparse.Namespace) -> int:
    client, _ = resolve_client(args)
    body: Dict[str, Any] = {"model": args.name}
    if args.task:
        body["task_id"] = args.task
    if args.force:
        body["force"] = True
    eff_timeout = (
        float(args.timeout)
        if getattr(args, "timeout", None) is not None
        else LOAD_TIMEOUT
    )
    data = client.request_json("POST", "/api/v1/models/load", body=body, timeout=eff_timeout)
    if args.json:
        emit_json(data)
    else:
        print(
            f"Loaded model: {first_key(data, 'model', 'active_model', default=args.name)} "
            f"(status={data.get('status', 'ok')})"
        )
    return 0


def cmd_unload(args: argparse.Namespace) -> int:
    client, _ = resolve_client(args)
    data = client.request_json("POST", "/api/v1/models/unload", body={})
    if args.json:
        emit_json(data)
    else:
        prev = first_key(data, "previous_model", "unloaded_model", default=None)
        if prev:
            print(f"Unloaded model: {prev}")
        else:
            print("Active model unloaded.")
    return 0


def cmd_reload(args: argparse.Namespace) -> int:
    client, _ = resolve_client(args)
    eff_timeout = (
        float(args.timeout)
        if getattr(args, "timeout", None) is not None
        else LOAD_TIMEOUT
    )
    data = client.request_json("POST", "/api/v1/models/reload", body={}, timeout=eff_timeout)
    if args.json:
        emit_json(data)
    else:
        model = first_key(data, "model", "active_model", default="active model")
        print(f"Reloaded: {model} (status={data.get('status', 'ok')})")
    return 0


def _print_configs(data: Any) -> None:
    configs = data.get("configs", []) if isinstance(data, dict) else []
    model = data.get("model", "") if isinstance(data, dict) else ""
    if model:
        print(f"Model: {model}")
    if not configs:
        print(json.dumps(data, indent=2, ensure_ascii=False))
        return
    for cfg in configs:
        if not isinstance(cfg, dict):
            print(f"  {cfg}")
            continue
        key = cfg.get("key", "?")
        val = cfg.get("value")
        default_val = cfg.get("default_value")
        extras: List[str] = []
        if cfg.get("min") is not None or cfg.get("max") is not None:
            extras.append(f"range={cfg.get('min')}..{cfg.get('max')}")
        if cfg.get("options"):
            extras.append(f"options={cfg.get('options')}")
        if cfg.get("read_only"):
            extras.append("read-only")
        if cfg.get("need_reinitialization"):
            extras.append("requires_reload")
        extra_str = f"  ({', '.join(extras)})" if extras else ""
        print(f"  {key} = {val!r}  [default={default_val!r}]{extra_str}")


def _maybe_follow_up_reload(
    client: ApiClient,
    data: Any,
    auto_reload: bool,
    explicit_timeout: Optional[float],
) -> Any:
    if (
        auto_reload
        and isinstance(data, dict)
        and data.get("requires_reload")
        and not data.get("reloaded")
    ):
        eff_timeout = float(explicit_timeout) if explicit_timeout is not None else LOAD_TIMEOUT
        reload_resp = client.request_json(
            "POST", "/api/v1/models/reload", body={}, timeout=eff_timeout
        )
        data = dict(data)
        data["reloaded"] = True
        data["reload_response"] = reload_resp
    return data


def cmd_config_get(args: argparse.Namespace) -> int:
    client, _ = resolve_client(args)
    encoded = urllib.parse.quote(args.model, safe="")
    data = client.request_json("GET", f"/api/v1/models/{encoded}/config")
    if args.json:
        emit_json(data)
    else:
        _print_configs(data)
    return 0


def cmd_config_set(args: argparse.Namespace) -> int:
    values: Dict[str, Any] = {}
    if args.max_tokens is not None:
        values["max_tokens"] = args.max_tokens
    if args.max_output_tokens is not None:
        values["max_output_tokens"] = args.max_output_tokens
    if args.topk is not None:
        values["topk"] = args.topk
    if args.topp is not None:
        values["topp"] = args.topp
    if args.temperature is not None:
        values["temperature"] = args.temperature
    if args.accelerator is not None:
        values["accelerator"] = args.accelerator
    if args.vision_accelerator is not None:
        values["vision_accelerator"] = args.vision_accelerator
    if args.thinking is not None:
        values["enable_thinking"] = args.thinking
    if args.speculative is not None:
        values["enable_speculative_decoding"] = args.speculative
    if args.visual_token_budget is not None:
        values["visual_token_budget"] = args.visual_token_budget

    if not values:
        raise CliError(
            "No config parameters specified. Pass at least one of: "
            "--max-tokens, --max-output-tokens, --topk, --topp, --temperature, "
            "--accelerator, --vision-accelerator, --thinking, --speculative, --visual-token-budget."
        )

    client, _ = resolve_client(args)
    encoded = urllib.parse.quote(args.model, safe="")
    auto_reload = bool(args.auto_reload)
    eff_timeout = (
        float(args.timeout)
        if getattr(args, "timeout", None) is not None
        else (LOAD_TIMEOUT if auto_reload else DEFAULT_TIMEOUT)
    )
    body: Dict[str, Any] = {"values": values, "auto_reload": auto_reload}
    data = client.request_json(
        "PATCH", f"/api/v1/models/{encoded}/config", body=body, timeout=eff_timeout
    )
    data = _maybe_follow_up_reload(
        client, data, auto_reload=auto_reload, explicit_timeout=getattr(args, "timeout", None)
    )

    if args.json:
        emit_json(data)
    else:
        print(f"Updated config for {args.model}: {', '.join(values.keys())}")
        if isinstance(data, dict):
            req_reload = data.get("requires_reload")
            reloaded = data.get("reloaded")
            if reloaded:
                print("Active model reloaded with new config.")
            elif req_reload:
                print(
                    "Note: requires_reload=true. Run `reload` (or re-run with --auto-reload) to apply changes to the active engine."
                )
    return 0


def cmd_config_reset(args: argparse.Namespace) -> int:
    client, _ = resolve_client(args)
    encoded = urllib.parse.quote(args.model, safe="")
    auto_reload = bool(args.auto_reload)
    eff_timeout = (
        float(args.timeout)
        if getattr(args, "timeout", None) is not None
        else (LOAD_TIMEOUT if auto_reload else DEFAULT_TIMEOUT)
    )
    data = client.request_json(
        "POST",
        f"/api/v1/models/{encoded}/config/reset",
        body={"auto_reload": auto_reload},
        timeout=eff_timeout,
    )
    data = _maybe_follow_up_reload(
        client, data, auto_reload=auto_reload, explicit_timeout=getattr(args, "timeout", None)
    )

    if args.json:
        emit_json(data)
    else:
        print(f"Reset config to defaults for {args.model}.")
        if isinstance(data, dict):
            if data.get("reloaded"):
                print("Active model reloaded with default config.")
            elif data.get("requires_reload"):
                print("Note: requires_reload=true. Run `reload` to reinitialize the active model.")
    return 0


def cmd_tasks(args: argparse.Namespace) -> int:
    client, _ = resolve_client(args)
    data = client.request_json("GET", "/api/v1/tasks")
    if args.json:
        emit_json(data)
        return 0
    tasks = data.get("tasks", []) if isinstance(data, dict) else (data if isinstance(data, list) else [])
    if not tasks:
        print("(no tasks)")
        return 0
    for t in tasks:
        if not isinstance(t, dict):
            print(t)
            continue
        tid = t.get("id", "?")
        label = t.get("label", "")
        custom = bool(first_key(t, "has_custom_system_prompt", default=False))
        flags: List[str] = []
        if t.get("support_image"):
            flags.append("vision")
        if t.get("support_audio"):
            flags.append("audio")
        if custom:
            flags.append("custom-prompt")
        flag_str = f" [{', '.join(flags)}]" if flags else ""
        print(f"- {tid}: {label}{flag_str}")
    return 0


def cmd_prompt_get(args: argparse.Namespace) -> int:
    client, _ = resolve_client(args)
    encoded = urllib.parse.quote(args.task_id, safe="")
    data = client.request_json("GET", f"/api/v1/tasks/{encoded}/system-prompt")
    if args.json:
        emit_json(data)
    else:
        if isinstance(data, dict):
            custom = data.get("custom_system_prompt")
            effective = first_key(
                data, "effective_system_prompt", "system_prompt", default=""
            )
            print(f"task_id  : {data.get('task_id', args.task_id)}")
            print(f"custom   : {custom!r}")
            print(f"effective: {effective!r}")
        else:
            print(data)
    return 0


def cmd_prompt_set(args: argparse.Namespace) -> int:
    text = sys.stdin.read() if args.text == "-" else args.text
    client, _ = resolve_client(args)
    encoded = urllib.parse.quote(args.task_id, safe="")
    data = client.request_json(
        "PUT",
        f"/api/v1/tasks/{encoded}/system-prompt",
        body={"system_prompt": text},
    )
    if args.json:
        emit_json(data)
    else:
        print(f"Updated system prompt for task '{args.task_id}'.")
    return 0


def cmd_prompt_clear(args: argparse.Namespace) -> int:
    client, _ = resolve_client(args)
    encoded = urllib.parse.quote(args.task_id, safe="")
    data = client.request_json("DELETE", f"/api/v1/tasks/{encoded}/system-prompt")
    if args.json:
        emit_json(data)
    else:
        print(f"Cleared custom system prompt for task '{args.task_id}'.")
    return 0


def cmd_settings_get(args: argparse.Namespace) -> int:
    client, _ = resolve_client(args)
    data = client.request_json("GET", "/api/v1/settings")
    if args.json:
        emit_json(data)
    else:
        if isinstance(data, dict):
            for k, v in data.items():
                print(f"{k}: {v}")
        else:
            print(data)
    return 0


def cmd_settings_set(args: argparse.Namespace) -> int:
    body: Dict[str, Any] = {}
    if args.theme is not None:
        body["theme"] = args.theme
    if args.analytics is not None:
        body["analytics_enabled"] = args.analytics
    if not body:
        raise CliError("Specify at least one setting: --theme auto|light|dark or --analytics on|off.")

    client, _ = resolve_client(args)
    data = client.request_json("PATCH", "/api/v1/settings", body=body)
    if args.json:
        emit_json(data)
    else:
        print(f"Updated settings: {', '.join(body.keys())}")
    return 0


def cmd_hf_token_status(args: argparse.Namespace) -> int:
    client, _ = resolve_client(args)
    data = client.request_json("GET", "/api/v1/settings/hf-token")
    if args.json:
        emit_json(data)
    else:
        if isinstance(data, dict):
            configured = first_key(data, "configured", "has_token", default=False)
            masked = first_key(data, "masked", "masked_token", default="")
            expires = first_key(data, "expires_at_ms", "expiresAtMs", default=0)
            print(f"configured={configured} masked={masked or 'none'} expires_at_ms={expires}")
        else:
            print(data)
    return 0


def cmd_hf_token_set(args: argparse.Namespace) -> int:
    raw_token = sys.stdin.read().strip() if args.hf_token == "-" else args.hf_token.strip()
    if not raw_token:
        raise CliError("Hugging Face token must not be empty.")
    client, _ = resolve_client(args)
    data = client.request_json(
        "PUT", "/api/v1/settings/hf-token", body={"token": raw_token}
    )
    if args.json:
        # Never inject raw token; emit server's masked/safe response only.
        emit_json(data)
    else:
        masked = (
            first_key(data, "masked", "masked_token", default="configured")
            if isinstance(data, dict)
            else "configured"
        )
        print(f"Hugging Face token saved ({masked}).")
    return 0


def cmd_hf_token_clear(args: argparse.Namespace) -> int:
    client, _ = resolve_client(args)
    data = client.request_json("DELETE", "/api/v1/settings/hf-token")
    if args.json:
        emit_json(data)
    else:
        print("Hugging Face token cleared.")
    return 0


def cmd_history_get(args: argparse.Namespace) -> int:
    client, _ = resolve_client(args)
    data = client.request_json("GET", "/api/v1/settings/text-input-history")
    if args.json:
        emit_json(data)
    else:
        items = (
            data.get("history", [])
            if isinstance(data, dict)
            else (data if isinstance(data, list) else [])
        )
        if not items:
            print("(empty history)")
        for idx, item in enumerate(items, start=1):
            print(f"{idx}. {item}")
    return 0


def cmd_history_clear(args: argparse.Namespace) -> int:
    client, _ = resolve_client(args)
    data = client.request_json("DELETE", "/api/v1/settings/text-input-history")
    if args.json:
        emit_json(data)
    else:
        print("Text input history cleared.")
    return 0


def _resolve_active_model(client: ApiClient) -> str:
    data = client.request_json("GET", "/v1/models")
    items = data.get("data", []) if isinstance(data, dict) else []
    if not items or not isinstance(items[0], dict) or not items[0].get("id"):
        raise CliError(
            "No active model reported by /v1/models. Load a model first (e.g. `load <name>`) or pass --model."
        )
    return str(items[0]["id"])


def cmd_chat(args: argparse.Namespace) -> int:
    client, _ = resolve_client(args)
    eff_timeout = (
        float(args.timeout)
        if getattr(args, "timeout", None) is not None
        else CHAT_TIMEOUT
    )
    model_id = args.model or _resolve_active_model(client)

    messages: List[Dict[str, Any]] = []
    if args.system:
        messages.append({"role": "system", "content": args.system})

    if args.image:
        content_parts: List[Dict[str, Any]] = []
        for img_path in args.image:
            data_url = encode_image_data_url(img_path)
            content_parts.append(
                {"type": "image_url", "image_url": {"url": data_url}}
            )
        if args.prompt:
            content_parts.append({"type": "text", "text": args.prompt})
        messages.append({"role": "user", "content": content_parts})
    else:
        messages.append({"role": "user", "content": args.prompt})

    payload: Dict[str, Any] = {
        "model": model_id,
        "messages": messages,
        "stream": bool(args.stream),
        "expose_thinking": not bool(args.hide_thinking),
    }
    if args.max_tokens is not None:
        payload["max_tokens"] = args.max_tokens

    started = time.monotonic()

    if not args.stream:
        data = client.request_json(
            "POST", "/v1/chat/completions", body=payload, timeout=eff_timeout
        )
        elapsed_ms = int((time.monotonic() - started) * 1000)
        if args.json:
            emit_json(data)
            return 0
        choices = data.get("choices", []) if isinstance(data, dict) else []
        msg = choices[0].get("message", {}) if choices else {}
        reasoning = msg.get("reasoning_content")
        content = msg.get("content", "")
        if reasoning and not args.hide_thinking:
            print("[thinking]")
            print(reasoning)
            print("\n[answer]")
        print(content)
        usage = data.get("usage", {}) if isinstance(data, dict) else {}
        print(
            f"\n[stats] model={data.get('model', model_id)} "
            f"prompt_tokens={usage.get('prompt_tokens', 0)} "
            f"completion_tokens={usage.get('completion_tokens', 0)} "
            f"elapsed_ms={elapsed_ms}",
            file=sys.stderr,
        )
        return 0

    # Streaming SSE mode
    reasoning_parts: List[str] = []
    content_parts_out: List[str] = []
    ttft_ms: Optional[int] = None
    finish_reason: Optional[str] = None
    resolved_model = model_id
    chunk_count = 0
    in_thinking = False
    in_answer = False

    with client.open_sse("/v1/chat/completions", body=payload, timeout=eff_timeout) as resp:
        while True:
            raw_line = resp.readline()
            if not raw_line:
                break
            line = raw_line.decode("utf-8", errors="replace").strip()
            if not line or line.startswith(":"):
                continue
            if not line.startswith("data:"):
                continue
            data_str = line[5:].strip()
            if data_str == "[DONE]":
                break
            try:
                chunk = json.loads(data_str)
            except json.JSONDecodeError:
                continue

            if isinstance(chunk, dict) and "error" in chunk:
                err = chunk["error"]
                err_msg = err.get("message", "Streaming error") if isinstance(err, dict) else str(err)
                raise CliError(f"Stream error: {err_msg}", payload=chunk)

            chunk_count += 1
            if isinstance(chunk, dict) and chunk.get("model"):
                resolved_model = str(chunk["model"])

            choices = chunk.get("choices", []) if isinstance(chunk, dict) else []
            if not choices:
                continue
            choice0 = choices[0]
            if choice0.get("finish_reason"):
                finish_reason = str(choice0["finish_reason"])
            delta = choice0.get("delta") or {}
            rc = delta.get("reasoning_content")
            ct = delta.get("content")

            if ttft_ms is None and (rc or ct):
                ttft_ms = int((time.monotonic() - started) * 1000)

            if rc and not args.hide_thinking:
                reasoning_parts.append(rc)
                if not args.json:
                    if not in_thinking:
                        sys.stdout.write("[thinking]\n")
                        in_thinking = True
                    sys.stdout.write(rc)
                    sys.stdout.flush()

            if ct:
                content_parts_out.append(ct)
                if not args.json:
                    if in_thinking and not in_answer:
                        sys.stdout.write("\n\n[answer]\n")
                        in_answer = True
                    elif not in_answer:
                        in_answer = True
                    sys.stdout.write(ct)
                    sys.stdout.flush()

    elapsed_ms = int((time.monotonic() - started) * 1000)

    if args.json:
        summary: Dict[str, Any] = {
            "model": resolved_model,
            "content": "".join(content_parts_out),
            "finish_reason": finish_reason or "stop",
            "ttft_ms": ttft_ms,
            "elapsed_ms": elapsed_ms,
            "chunks": chunk_count,
        }
        if not args.hide_thinking and reasoning_parts:
            summary["reasoning_content"] = "".join(reasoning_parts)
        emit_json(summary)
    else:
        if in_thinking or in_answer:
            sys.stdout.write("\n")
            sys.stdout.flush()
        print(
            f"[stats] model={resolved_model} ttft_ms={ttft_ms} "
            f"elapsed_ms={elapsed_ms} finish_reason={finish_reason or 'stop'}",
            file=sys.stderr,
        )
    return 0


# ---------------------------------------------------------------------------
# Argument parser construction
# ---------------------------------------------------------------------------


def build_shared_options_parser() -> argparse.ArgumentParser:
    """Shared options allowed after any subcommand (using SUPPRESS so root args are kept)."""
    shared = argparse.ArgumentParser(add_help=False)
    shared.add_argument(
        "--url",
        default=argparse.SUPPRESS,
        help="Server base URL (overrides EDGE_GALLERY_URL / GALLERY_BASE).",
    )
    shared.add_argument(
        "--token",
        default=argparse.SUPPRESS,
        help="Bearer token for Remote Control API (overrides EDGE_GALLERY_TOKEN).",
    )
    shared.add_argument(
        "--adb",
        action="store_true",
        default=argparse.SUPPRESS,
        help="Run `adb forward tcp:<port> tcp:<port>` and connect over 127.0.0.1.",
    )
    shared.add_argument(
        "--serial",
        default=argparse.SUPPRESS,
        help="Optional ADB device serial when multiple devices are connected.",
    )
    shared.add_argument(
        "--port",
        type=int,
        default=argparse.SUPPRESS,
        help=f"Server TCP port (default: {DEFAULT_PORT}).",
    )
    shared.add_argument(
        "--timeout",
        type=float,
        default=argparse.SUPPRESS,
        help="HTTP request timeout in seconds.",
    )
    shared.add_argument(
        "--json",
        action="store_true",
        default=argparse.SUPPRESS,
        help="Emit raw/structured JSON output.",
    )
    return shared


def build_parser() -> argparse.ArgumentParser:
    shared = build_shared_options_parser()

    parser = argparse.ArgumentParser(
        prog="edge_gallery_ctl.py",
        description="CLI controller for AI Edge Gallery API Android LLM server.",
    )
    parser.add_argument(
        "--url",
        default=None,
        help="Server base URL (overrides EDGE_GALLERY_URL / GALLERY_BASE).",
    )
    parser.add_argument(
        "--token",
        default=None,
        help="Bearer token for Remote Control API (overrides EDGE_GALLERY_TOKEN).",
    )
    parser.add_argument(
        "--adb",
        action="store_true",
        default=False,
        help="Run `adb forward tcp:<port> tcp:<port>` and connect over 127.0.0.1.",
    )
    parser.add_argument(
        "--serial",
        default=None,
        help="Optional ADB device serial when multiple devices are connected.",
    )
    parser.add_argument(
        "--port",
        type=int,
        default=DEFAULT_PORT,
        help=f"Server TCP port (default: {DEFAULT_PORT}).",
    )
    parser.add_argument(
        "--timeout",
        type=float,
        default=None,
        help="HTTP request timeout in seconds.",
    )
    parser.add_argument(
        "--json",
        action="store_true",
        default=False,
        help="Emit raw/structured JSON output.",
    )

    sub = parser.add_subparsers(dest="command", required=True)

    # discover
    p_disc = sub.add_parser(
        "discover",
        parents=[shared],
        help="Discover device via ADB/LAN and probe /health, /v1/models, /api/v1/status.",
    )
    p_disc.set_defaults(func=cmd_discover)

    # health
    p_health = sub.add_parser("health", parents=[shared], help="GET /health")
    p_health.set_defaults(func=cmd_health)

    # status
    p_status = sub.add_parser("status", parents=[shared], help="GET /api/v1/status")
    p_status.set_defaults(func=cmd_status)

    # diagnostics
    p_diag = sub.add_parser(
        "diagnostics",
        parents=[shared],
        help="GET /api/v1/diagnostics (RAM, thermal, TTFT, tok/s, context budget)",
    )
    p_diag.set_defaults(func=cmd_diagnostics)

    # logs
    p_logs = sub.add_parser(
        "logs", parents=[shared], help="View or clear server logs (/api/v1/logs)"
    )
    p_logs.add_argument("--tail", type=int, default=None, help="Show only the last N log entries.")
    p_logs.add_argument("--clear", action="store_true", help="Clear server logs (DELETE /api/v1/logs).")
    p_logs.set_defaults(func=cmd_logs)

    # models
    p_models = sub.add_parser("models", parents=[shared], help="List models")
    p_models.add_argument(
        "--downloaded", action="store_true", help="Only show downloaded models."
    )
    p_models.add_argument(
        "--runtime",
        default=None,
        help="Filter by runtime (e.g. litert_lm, aicore).",
    )
    p_models.add_argument(
        "--openai-only",
        action="store_true",
        help="Query GET /v1/models (active model only) instead of /api/v1/models.",
    )
    p_models.set_defaults(func=cmd_models)

    # model <name>
    p_model = sub.add_parser(
        "model", parents=[shared], help="Inspect a single model (GET /api/v1/models/{name})"
    )
    p_model.add_argument("name", help="Exact model name.")
    p_model.set_defaults(func=cmd_model)

    # load / switch
    p_load = sub.add_parser(
        "load",
        aliases=["switch"],
        parents=[shared],
        help="Load or switch active model (POST /api/v1/models/load)",
    )
    p_load.add_argument("name", help="Exact downloaded model name to load.")
    p_load.add_argument("--task", default=None, help="Optional task ID (e.g. llm_chat).")
    p_load.add_argument(
        "--force", action="store_true", help="Force re-load even if already active."
    )
    p_load.set_defaults(func=cmd_load)

    # unload
    p_unload = sub.add_parser(
        "unload", parents=[shared], help="Unload active model (POST /api/v1/models/unload)"
    )
    p_unload.set_defaults(func=cmd_unload)

    # reload
    p_reload = sub.add_parser(
        "reload", parents=[shared], help="Reload active model (POST /api/v1/models/reload)"
    )
    p_reload.set_defaults(func=cmd_reload)

    # config {get, set, reset}
    p_cfg = sub.add_parser(
        "config", parents=[shared], help="Inspect, update, or reset model configurations"
    )
    sub_cfg = p_cfg.add_subparsers(dest="config_action", required=True)

    p_cfg_get = sub_cfg.add_parser(
        "get", parents=[shared], help="GET /api/v1/models/{model}/config"
    )
    p_cfg_get.add_argument("model", help="Exact model name.")
    p_cfg_get.set_defaults(func=cmd_config_get)

    p_cfg_set = sub_cfg.add_parser(
        "set", parents=[shared], help="PATCH /api/v1/models/{model}/config"
    )
    p_cfg_set.add_argument("model", help="Exact model name.")
    p_cfg_set.add_argument("--max-tokens", type=int, default=None, help="Context max_tokens.")
    p_cfg_set.add_argument(
        "--max-output-tokens", type=int, default=None, help="Max output tokens."
    )
    p_cfg_set.add_argument("--topk", type=int, default=None, help="Sampling TopK (1-100).")
    p_cfg_set.add_argument("--topp", type=float, default=None, help="Sampling TopP (0.0-1.0).")
    p_cfg_set.add_argument(
        "--temperature", type=float, default=None, help="Sampling temperature (0.0-2.0)."
    )
    p_cfg_set.add_argument(
        "--accelerator",
        type=parse_accelerator,
        default=None,
        help="Execution accelerator: CPU, GPU, or NPU.",
    )
    p_cfg_set.add_argument(
        "--vision-accelerator",
        type=parse_accelerator,
        default=None,
        help="Vision encoder accelerator: CPU, GPU, or NPU.",
    )
    p_cfg_set.add_argument(
        "--thinking",
        type=parse_on_off,
        default=None,
        help="Enable/disable model thinking (on|off).",
    )
    p_cfg_set.add_argument(
        "--speculative",
        type=parse_on_off,
        default=None,
        help="Enable/disable speculative decoding (on|off).",
    )
    p_cfg_set.add_argument(
        "--visual-token-budget",
        type=int,
        default=None,
        help="Visual token budget for vision models.",
    )
    reload_grp = p_cfg_set.add_mutually_exclusive_group()
    reload_grp.add_argument(
        "--auto-reload",
        dest="auto_reload",
        action="store_true",
        default=False,
        help="Automatically reload if active model requires reinitialization.",
    )
    reload_grp.add_argument(
        "--no-auto-reload",
        dest="auto_reload",
        action="store_false",
        help="Do not auto-reload after updating config (default).",
    )
    p_cfg_set.set_defaults(func=cmd_config_set)

    p_cfg_reset = sub_cfg.add_parser(
        "reset", parents=[shared], help="POST /api/v1/models/{model}/config/reset"
    )
    p_cfg_reset.add_argument("model", help="Exact model name.")
    reset_reload_grp = p_cfg_reset.add_mutually_exclusive_group()
    reset_reload_grp.add_argument(
        "--auto-reload",
        dest="auto_reload",
        action="store_true",
        default=False,
        help="Automatically reload if active model requires reinitialization.",
    )
    reset_reload_grp.add_argument(
        "--no-auto-reload",
        dest="auto_reload",
        action="store_false",
        help="Do not auto-reload after resetting config (default).",
    )
    p_cfg_reset.set_defaults(func=cmd_config_reset)

    # tasks
    p_tasks = sub.add_parser("tasks", parents=[shared], help="GET /api/v1/tasks")
    p_tasks.set_defaults(func=cmd_tasks)

    # prompt {get, set, clear}
    p_prompt = sub.add_parser(
        "prompt", parents=[shared], help="Manage per-task custom system prompts"
    )
    sub_prompt = p_prompt.add_subparsers(dest="prompt_action", required=True)

    p_prompt_get = sub_prompt.add_parser(
        "get", parents=[shared], help="GET /api/v1/tasks/{task_id}/system-prompt"
    )
    p_prompt_get.add_argument("task_id", help="Task ID (e.g. llm_chat).")
    p_prompt_get.set_defaults(func=cmd_prompt_get)

    p_prompt_set = sub_prompt.add_parser(
        "set", parents=[shared], help="PUT /api/v1/tasks/{task_id}/system-prompt"
    )
    p_prompt_set.add_argument("task_id", help="Task ID (e.g. llm_chat).")
    p_prompt_set.add_argument("text", help="System prompt text (pass '-' to read stdin).")
    p_prompt_set.set_defaults(func=cmd_prompt_set)

    p_prompt_clear = sub_prompt.add_parser(
        "clear", parents=[shared], help="DELETE /api/v1/tasks/{task_id}/system-prompt"
    )
    p_prompt_clear.add_argument("task_id", help="Task ID (e.g. llm_chat).")
    p_prompt_clear.set_defaults(func=cmd_prompt_clear)

    # settings {get, set}
    p_settings = sub.add_parser("settings", parents=[shared], help="Manage app settings")
    sub_settings = p_settings.add_subparsers(dest="settings_action", required=True)

    p_settings_get = sub_settings.add_parser(
        "get", parents=[shared], help="GET /api/v1/settings"
    )
    p_settings_get.set_defaults(func=cmd_settings_get)

    p_settings_set = sub_settings.add_parser(
        "set", parents=[shared], help="PATCH /api/v1/settings"
    )
    p_settings_set.add_argument(
        "--theme",
        choices=["auto", "light", "dark"],
        default=None,
        help="App theme preference.",
    )
    p_settings_set.add_argument(
        "--analytics",
        type=parse_on_off,
        default=None,
        help="Enable/disable Firebase analytics (on|off).",
    )
    p_settings_set.set_defaults(func=cmd_settings_set)

    # hf-token {status, set, clear}
    p_hf = sub.add_parser(
        "hf-token", parents=[shared], help="Manage Hugging Face access token"
    )
    sub_hf = p_hf.add_subparsers(dest="hf_action", required=True)

    p_hf_status = sub_hf.add_parser(
        "status", parents=[shared], help="GET /api/v1/settings/hf-token"
    )
    p_hf_status.set_defaults(func=cmd_hf_token_status)

    p_hf_set = sub_hf.add_parser(
        "set", parents=[shared], help="PUT /api/v1/settings/hf-token"
    )
    p_hf_set.add_argument(
        "hf_token", help="Hugging Face token (pass '-' to read from stdin)."
    )
    p_hf_set.set_defaults(func=cmd_hf_token_set)

    p_hf_clear = sub_hf.add_parser(
        "clear", parents=[shared], help="DELETE /api/v1/settings/hf-token"
    )
    p_hf_clear.set_defaults(func=cmd_hf_token_clear)

    # history {get, clear}
    p_hist = sub.add_parser(
        "history", parents=[shared], help="Manage text input history"
    )
    sub_hist = p_hist.add_subparsers(dest="history_action", required=True)

    p_hist_get = sub_hist.add_parser(
        "get", parents=[shared], help="GET /api/v1/settings/text-input-history"
    )
    p_hist_get.set_defaults(func=cmd_history_get)

    p_hist_clear = sub_hist.add_parser(
        "clear", parents=[shared], help="DELETE /api/v1/settings/text-input-history"
    )
    p_hist_clear.set_defaults(func=cmd_history_clear)

    # chat
    p_chat = sub.add_parser(
        "chat",
        parents=[shared],
        help="Run OpenAI chat/vision completion (POST /v1/chat/completions)",
    )
    p_chat.add_argument("prompt", help="User prompt text.")
    p_chat.add_argument(
        "--model",
        default=None,
        help="Model ID (auto-discovered from GET /v1/models if omitted).",
    )
    p_chat.add_argument("--system", default=None, help="Optional system prompt.")
    p_chat.add_argument(
        "--stream", action="store_true", help="Enable SSE token streaming."
    )
    p_chat.add_argument(
        "--image",
        action="append",
        default=None,
        help="Path to local JPEG/PNG/WebP image (repeatable).",
    )
    p_chat.add_argument(
        "--max-tokens", type=int, default=None, help="Max output tokens for this request."
    )
    p_chat.add_argument(
        "--hide-thinking",
        action="store_true",
        help="Set expose_thinking=false and omit reasoning traces.",
    )
    p_chat.set_defaults(func=cmd_chat)

    return parser


def main(argv: Optional[List[str]] = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    try:
        return int(args.func(args))
    except CliError as exc:
        if getattr(args, "json", False):
            emit_json(
                {
                    "error": exc.message,
                    "status": exc.status,
                    "details": exc.payload,
                }
            )
        else:
            print(f"Error: {exc.message}", file=sys.stderr)
        return exc.exit_code
    except KeyboardInterrupt:
        print("\nInterrupted.", file=sys.stderr)
        return 130


if __name__ == "__main__":
    sys.exit(main())
