#!/usr/bin/env bash
# Start the Autobahn fuzzingserver container the same way build.gradle.kts's AutobahnDockerTask
# does, for CI jobs that run a prebuilt test binary directly (no Gradle). Requires .docker/config
# from a repo checkout. Reports land in ./.docker/reports (bind mount) and are read via docker exec.
#
# Runtime-agnostic: uses $CONTAINER_RUNTIME if set, else the first of docker / container (Apple
# Containerization, macOS 26+) / podman on PATH. Image overridable via $AUTOBAHN_IMAGE (e.g. the
# multi-arch Alpine fork ghcr.io/<owner>/autobahn-testsuite:alpine, which runs natively on arm64).
set -euo pipefail

AUTOBAHN_IMAGE="${AUTOBAHN_IMAGE:-crossbario/autobahn-testsuite}"

# Memory cap for the fuzzingserver. Measured peak for a full 517-case single-agent run against
# the in-repo Alpine/CPython image is ~340 MiB (wstest buffers per-case wire logs until the
# report flush), so 2g is ~6x headroom. The historical PyPy-based crossbario image needs the
# proven 8g (JIT + GC headroom on the compression cases), so it keeps that default.
if [ -z "${AUTOBAHN_MEMORY:-}" ]; then
  case "$AUTOBAHN_IMAGE" in
    crossbario/*) AUTOBAHN_MEMORY=8g ;;
    *) AUTOBAHN_MEMORY=2g ;;
  esac
fi
# --memory-swap is the TOTAL (mem + swap): keep the proven 8g+6g for the PyPy image,
# 2g+1g headroom for the Alpine one.
if [ -z "${AUTOBAHN_MEMORY_SWAP:-}" ]; then
  case "$AUTOBAHN_IMAGE" in
    crossbario/*) AUTOBAHN_MEMORY_SWAP=14g ;;
    *) AUTOBAHN_MEMORY_SWAP=3g ;;
  esac
fi

if [ -n "${CONTAINER_RUNTIME:-}" ]; then
  RUNTIME="$CONTAINER_RUNTIME"
elif command -v docker >/dev/null 2>&1; then
  RUNTIME=docker
elif command -v container >/dev/null 2>&1; then
  RUNTIME=container
elif command -v podman >/dev/null 2>&1; then
  RUNTIME=podman
else
  echo "no container runtime found (docker / container / podman)" >&2
  exit 1
fi
echo "using container runtime: $RUNTIME, image: $AUTOBAHN_IMAGE"

# One container per checkout (name from the checkout path) and a host port the runtime chooses, so
# two runs on one machine (second checkout, parallel CI job) never collide on name or port.
# AUTOBAHN_CONTAINER_NAME / AUTOBAHN_REPORTS_DIR override the name and the reports bind mount.
CONTAINER="${AUTOBAHN_CONTAINER_NAME:-fuzzingserver-$(printf '%s' "$PWD" | cksum | cut -d' ' -f1)}"
REPORTS="${AUTOBAHN_REPORTS_DIR:-$PWD/.docker/reports}"
mkdir -p "$REPORTS/clients"

"$RUNTIME" rm -f "$CONTAINER" >/dev/null 2>&1 || true

# Flags mirror build.gradle.kts AutobahnDockerTask (proven config): 8G memory for the compression
# cases, image default CMD runs `wstest -m fuzzingserver -s /config/fuzzingserver.json`.
# The fuzzingserver answers HTTP 400 to any handshake whose Host header port differs from the port
# in its spec's `url`, so a runtime-chosen host port would be refused. Pick a free port here and use
# the SAME number inside and outside the container: generate a spec with it and publish PORT:PORT.
PORT=$(python3 -c 'import socket; s = socket.socket(); s.bind(("", 0)); print(s.getsockname()[1])')
CONFIG_DIR="$REPORTS/config"
mkdir -p "$CONFIG_DIR"
sed "s#ws://127.0.0.1:9001#ws://127.0.0.1:$PORT#" .docker/config/fuzzingserver.json > "$CONFIG_DIR/fuzzingserver.json"
RUN_ARGS=(run -d --rm --name "$CONTAINER"
  -p "$PORT:$PORT"
  -v "$CONFIG_DIR:/config"
  -v "$REPORTS:/reports")

case "$RUNTIME" in
  container)
    # Apple container: VM-per-container; -m sizes the VM. No --memory-swap / --platform
    # pinning needed — images must be (and the Alpine fork is) native arm64.
    RUN_ARGS+=(-m "$AUTOBAHN_MEMORY")
    ;;
  *)
    RUN_ARGS+=(--memory="$AUTOBAHN_MEMORY" --memory-swap="$AUTOBAHN_MEMORY_SWAP")
    # The historical crossbario/autobahn-testsuite image is amd64-only; pin the platform so it
    # also runs (under QEMU, when binfmt is registered) on arm64 runners rather than failing the
    # manifest match. The Alpine fork is multi-arch, so no pin needed there.
    case "$AUTOBAHN_IMAGE" in
      crossbario/*) RUN_ARGS+=(--platform linux/amd64) ;;
    esac
    ;;
esac

"$RUNTIME" "${RUN_ARGS[@]}" "$AUTOBAHN_IMAGE"

echo "fuzzingserver container $CONTAINER listening on host port $PORT"

container_running() {
  case "$RUNTIME" in
    container) "$RUNTIME" list 2>/dev/null | awk '{print $1}' | grep -qx "$CONTAINER" ;;
    *) [ -n "$("$RUNTIME" ps -q --filter "name=^${CONTAINER}$" 2>/dev/null)" ] ;;
  esac
}

# Wait until wstest actually SERVES on $PORT. The runtime's port proxy binds the host port
# instantly - before the server inside is listening - so a plain TCP check races and the first
# client connect gets "Connection reset". Poll for a real HTTP response instead (mirrors
# AutobahnDockerTask.isServerReady). This is a readiness poll, not a deadline: it keeps going
# while the container is alive and fails as soon as the container has exited.
while true; do
  code=$(curl -s -o /dev/null -m 2 -w '%{http_code}' "http://localhost:$PORT" 2>/dev/null || echo 000)
  case "$code" in
    2??|3??|4??)
      echo "fuzzingserver is ready (HTTP $code)"
      # Hand the port + container to later steps / validators / the test binary.
      echo "AUTOBAHN_PORT=$PORT"
      echo "AUTOBAHN_CONTAINER=$CONTAINER"
      if [ -n "${GITHUB_ENV:-}" ]; then
        {
          echo "AUTOBAHN_PORT=$PORT"
          echo "AUTOBAHN_CONTAINER=$CONTAINER"
          echo "CONTAINER_RUNTIME=$RUNTIME"
        } >> "$GITHUB_ENV"
      fi
      exit 0
      ;;
  esac
  if ! container_running; then
    echo "fuzzingserver exited before it became ready" >&2
    exit 1
  fi
  sleep 1
done
