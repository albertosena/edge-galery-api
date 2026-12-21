#!/usr/bin/env bash
set -euo pipefail

# Tier 2A real-device / host-emulator E2E runner over ADB (USB or Wireless ADB).

export JAVA_HOME="${JAVA_HOME:-/home/paseo/toolchain/jdk21}"
export ANDROID_HOME="${ANDROID_HOME:-/home/paseo/toolchain/android-sdk}"
export ANDROID_SDK_ROOT="${ANDROID_SDK_ROOT:-$ANDROID_HOME}"
export PATH="$JAVA_HOME/bin:$ANDROID_HOME/platform-tools:$PATH"

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
ARTIFACT_DIR="$REPO_ROOT/build/e2e-artifacts"

CONNECT_ADDR=""
ADB_SERIAL="${ANDROID_SERIAL:-}"
PORT="8080"
BEARER_TOKEN="${EDGE_GALLERY_TOKEN:-}"
SKIP_INSTRUMENTED=0
SKIP_PYTEST=0

usage() {
  cat <<'EOF'
Usage: scripts/run_e2e_device.sh [OPTIONS]

Run Tier 2A E2E tests against a connected Android device or emulator over ADB.

Options:
  --connect <ip:port>    Connect to a Wireless ADB target before running tests.
  --serial <serial>      Target a specific ADB device serial (sets ANDROID_SERIAL).
  --port <port>          TCP port to forward and probe (default: 8080).
  --token <bearer>       Bearer token exported as EDGE_GALLERY_TOKEN for pytest.
  --skip-instrumented    Skip Gradle connectedDebugAndroidTest execution.
  --skip-pytest          Skip .venv-e2e/bin/pytest e2e/ execution.
  -h, --help             Show this help message and exit.

On failure, captures adb logcat and a device screenshot into build/e2e-artifacts/.
EOF
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --connect)
      [[ $# -ge 2 ]] || { echo "Error: --connect requires <ip:port>" >&2; exit 2; }
      CONNECT_ADDR="$2"
      shift 2
      ;;
    --serial)
      [[ $# -ge 2 ]] || { echo "Error: --serial requires <serial>" >&2; exit 2; }
      ADB_SERIAL="$2"
      shift 2
      ;;
    --port)
      [[ $# -ge 2 ]] || { echo "Error: --port requires <port>" >&2; exit 2; }
      PORT="$2"
      shift 2
      ;;
    --token)
      [[ $# -ge 2 ]] || { echo "Error: --token requires <bearer>" >&2; exit 2; }
      BEARER_TOKEN="$2"
      shift 2
      ;;
    --skip-instrumented)
      SKIP_INSTRUMENTED=1
      shift
      ;;
    --skip-pytest)
      SKIP_PYTEST=1
      shift
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    *)
      echo "Error: Unknown argument: $1" >&2
      usage >&2
      exit 2
      ;;
  esac
done

if ! [[ "$PORT" =~ ^[0-9]+$ ]] || (( PORT < 1 || PORT > 65535 )); then
  echo "Error: Invalid port '$PORT' (must be 1..65535)." >&2
  exit 2
fi

if ! command -v adb >/dev/null 2>&1; then
  echo "Error: adb not found in PATH ($PATH)." >&2
  exit 1
fi

adb_cmd() {
  if [[ -n "$ADB_SERIAL" ]]; then
    adb -s "$ADB_SERIAL" "$@"
  else
    adb "$@"
  fi
}

capture_failure_artifacts() {
  local exit_code=$?
  if (( exit_code == 0 )); then
    return 0
  fi

  echo "[e2e] Run failed (exit=$exit_code). Capturing diagnostics into $ARTIFACT_DIR ..." >&2
  mkdir -p "$ARTIFACT_DIR"
  local stamp
  stamp="$(date -u +%Y%m%dT%H%M%SZ)"

  {
    echo "timestamp_utc=$stamp"
    echo "exit_code=$exit_code"
    echo "port=$PORT"
    echo "adb_serial=${ADB_SERIAL:-<default>}"
    echo "--- adb devices -l ---"
    adb devices -l 2>&1 || true
    echo "--- adb forward --list ---"
    adb forward --list 2>&1 || true
  } > "$ARTIFACT_DIR/device-info.txt"

  if adb_cmd logcat -d > "$ARTIFACT_DIR/logcat.txt" 2>"$ARTIFACT_DIR/logcat.err"; then
    rm -f "$ARTIFACT_DIR/logcat.err"
    echo "[e2e] Saved logcat: $ARTIFACT_DIR/logcat.txt" >&2
  else
    echo "[e2e] Warning: failed to capture logcat (see $ARTIFACT_DIR/logcat.err)" >&2
  fi

  if adb_cmd exec-out screencap -p > "$ARTIFACT_DIR/screenshot.png" 2>"$ARTIFACT_DIR/screencap.err"; then
    rm -f "$ARTIFACT_DIR/screencap.err"
    echo "[e2e] Saved screenshot: $ARTIFACT_DIR/screenshot.png" >&2
  else
    rm -f "$ARTIFACT_DIR/screenshot.png"
    echo "[e2e] Warning: failed to capture screenshot (see $ARTIFACT_DIR/screencap.err)" >&2
  fi

  return "$exit_code"
}

trap capture_failure_artifacts EXIT

if [[ -n "$CONNECT_ADDR" ]]; then
  echo "[e2e] Connecting to Wireless ADB device $CONNECT_ADDR ..."
  adb connect "$CONNECT_ADDR"
  if [[ -z "$ADB_SERIAL" ]]; then
    ADB_SERIAL="$CONNECT_ADDR"
  fi
fi

if [[ -n "$ADB_SERIAL" ]]; then
  export ANDROID_SERIAL="$ADB_SERIAL"
fi

echo "[e2e] Checking ADB device state ..."
adb_cmd get-state >/dev/null
adb devices -l

echo "[e2e] Forwarding tcp:$PORT -> tcp:$PORT ..."
adb_cmd forward "tcp:$PORT" "tcp:$PORT"

if (( SKIP_INSTRUMENTED == 0 )); then
  echo "[e2e] Running Android instrumented tests (excluding ddp package) ..."
  (
    cd "$REPO_ROOT/Android/src"
    ./gradlew :app:connectedDebugAndroidTest \
      -Pandroid.testInstrumentationRunnerArguments.notPackage=com.google.ai.edge.gallery.ddp
  )
else
  echo "[e2e] Skipping instrumented tests (--skip-instrumented)."
fi

if (( SKIP_PYTEST == 0 )); then
  PYTEST_BIN="$REPO_ROOT/.venv-e2e/bin/pytest"
  if [[ ! -x "$PYTEST_BIN" ]]; then
    echo "Error: pytest not found at $PYTEST_BIN. Create .venv-e2e first or pass --skip-pytest." >&2
    exit 1
  fi
  if [[ ! -d "$REPO_ROOT/e2e" ]]; then
    echo "Error: e2e test directory not found at $REPO_ROOT/e2e." >&2
    exit 1
  fi

  echo "[e2e] Running Python E2E suite against http://127.0.0.1:$PORT ..."
  export EDGE_GALLERY_URL="http://127.0.0.1:$PORT"
  export GALLERY_BASE="http://127.0.0.1:$PORT"
  if [[ -n "$BEARER_TOKEN" ]]; then
    export EDGE_GALLERY_TOKEN="$BEARER_TOKEN"
  fi
  (
    cd "$REPO_ROOT"
    "$PYTEST_BIN" e2e/
  )
else
  echo "[e2e] Skipping pytest suite (--skip-pytest)."
fi

echo "[e2e] All requested E2E checks passed."
