# AI Edge Gallery API — End-to-End (E2E) Test Suite

Black-box HTTP & CLI E2E suite verifying the OpenAI-compatible (`/v1/*`, `/health`) and Remote Control (`/api/v1/*`) APIs alongside the Android JVM, Robolectric, and instrumented test tiers.

## Test Files

| File | Scope | Requires Phone? |
| :--- | :--- | :---: |
| [`conftest.py`](./conftest.py) | Shared fixtures (`EDGE_GALLERY_URL`, `EDGE_GALLERY_TOKEN`, `EDGE_GALLERY_MODEL`, `--require-live`, `http_client`, `openai_client`). | — |
| [`test_skill_cli.py`](./test_skill_cli.py) | Self-contained subprocess E2E tests of [`.agents/skills/edge-gallery-api/scripts/edge_gallery_ctl.py`](../.agents/skills/edge-gallery-api/scripts/edge_gallery_ctl.py) against a local `ThreadingHTTPServer` implementing the exact `/v1/*` and `/api/v1/*` contract. | No |
| [`test_openai_contract.py`](./test_openai_contract.py) | Live black-box tests for `/health`, `/v1/models`, `/models`, CORS preflight, OpenAI error contracts, official `openai.OpenAI` non-streaming & SSE streaming, and `expose_thinking: false`. | Yes |
| [`test_remote_control_contract.py`](./test_remote_control_contract.py) | Live black-box tests for `/api/v1/*` Bearer auth (`401`), absence of wildcard CORS on Remote Control routes, status, diagnostics, logs, model configs (safe `temperature` round-trip), task system prompts (safe round-trip), settings, masked `hf-token` safety, and input history. | Yes (`EDGE_GALLERY_TOKEN`) |

---

## Tier 1 — Headless Local & Fast JVM / CLI Verification (No Phone Required)

Run both Android JVM tests (unit + Ktor live-socket + Robolectric Compose UI) and the Python E2E suite:

```bash
# 1. Android JVM unit, live-socket & Robolectric Compose UI E2E
cd Android/src && ./gradlew :app:testDebugUnitTest

# 2. Local CLI contract E2E (zero phone required)
.venv-e2e/bin/pytest -v e2e/test_skill_cli.py

# Or run the full e2e/ directory: live-device tests skip cleanly when no server is reachable
.venv-e2e/bin/pytest -v e2e/
```

---

## Tier 2A — Physical Android Device via USB or Wireless ADB

### 1. Connect over Wireless ADB (or plug in USB)

On the phone: **Settings -> Developer options -> Wireless debugging**.

```bash
# First-time pairing (only needed once per host)
adb pair <device-ip>:<pairing-port>

# Connect to the Wireless ADB debugging port
adb connect <device-ip>:<debug-port>
adb devices -l
```

### 2. Run Instrumented + Black-Box Python E2E via `scripts/run_e2e_device.sh`

Ensure the Local API Server is running on the phone (and enable Remote Control + copy its Bearer token if running `test_remote_control_contract.py`):

```bash
# Wireless ADB: forwards tcp:8080, runs connectedDebugAndroidTest, then pytest e2e/
./scripts/run_e2e_device.sh --connect <device-ip>:<debug-port> --token "<bearer-token>"

# USB ADB (already connected)
./scripts/run_e2e_device.sh --token "<bearer-token>"

# Run only Python black-box contract tests against a running phone server
./scripts/run_e2e_device.sh --skip-instrumented --token "<bearer-token>"
```

On failure, `scripts/run_e2e_device.sh` automatically captures `adb logcat` and a device screenshot into `build/e2e-artifacts/`.

### Direct `pytest` Invocation (Wi-Fi LAN or `adb forward`)

```bash
export EDGE_GALLERY_URL="http://127.0.0.1:8080"   # or http://<phone-lan-ip>:8080
export EDGE_GALLERY_TOKEN="<bearer-token>"        # required for test_remote_control_contract.py
# export EDGE_GALLERY_MODEL="Gemma-4-E2B-it"      # optional override (auto-discovered from /v1/models)

# Fail instead of skipping if the server is unreachable (recommended for device CI)
.venv-e2e/bin/pytest -v e2e/ --require-live
```

---

## Tier 2B & 2C — CI KVM Emulator & Docker-Host AVD

### Tier 2B — GitHub Actions KVM Emulator Workflow

[`.github/workflows/e2e_android.yaml`](../.github/workflows/e2e_android.yaml) runs automatically on PRs touching `Android/src/app/src/**` (and via `workflow_dispatch`):

- **`jvm-e2e`**: runs `./gradlew :app:testDebugUnitTest` (unit, live-socket, and Robolectric E2E) and uploads HTML test reports.
- **`emulator-e2e`**: boots an API 35 `aosp_atd` (`x86_64`) KVM-accelerated Android Emulator via `reactivecircus/android-emulator-runner@v2` and runs `./gradlew :app:connectedDebugAndroidTest` (excluding `com.google.ai.edge.gallery.ddp`).

### Tier 2C — Local / Docker-Host KVM AVD

On a Linux host with `/dev/kvm` available (e.g., a Docker host or local workstation running an Android Virtual Device):

```bash
# 1. Boot headless KVM AVD on the host
emulator -avd <avd-name> -no-window -gpu swiftshader_indirect -noaudio -no-boot-anim &
adb wait-for-device

# 2. Forward the Local API Server port and execute Tier 2A runner or strict pytest
./scripts/run_e2e_device.sh --serial emulator-5554 --token "<bearer-token>"

# Or invoke pytest directly with strict live enforcement
EDGE_GALLERY_URL="http://127.0.0.1:8080" \
EDGE_GALLERY_TOKEN="<bearer-token>" \
EDGE_GALLERY_REQUIRE_LIVE=1 \
  .venv-e2e/bin/pytest -v e2e/
```

---

## Environment Variables & CLI Flags

| Variable / Flag | Default | Purpose |
| :--- | :--- | :--- |
| `EDGE_GALLERY_URL` (fallback: `GALLERY_BASE`) | `http://127.0.0.1:8080` | Base URL of the Android Local API Server (trailing `/v1` or `/api/v1` is stripped). |
| `EDGE_GALLERY_TOKEN` | _(unset)_ | Bearer token for `/api/v1/*` Remote Control contract tests. |
| `EDGE_GALLERY_MODEL` | _(auto via `/v1/models`)_ | Explicit active model ID override for OpenAI completion tests. |
| `--require-live` / `EDGE_GALLERY_REQUIRE_LIVE=1` | `false` | Fails live-server tests instead of skipping when `/health` is unreachable. |
