#!/usr/bin/env bash
# Start a natively installed wstest fuzzingserver (no container; see setup_autobahn_native.sh) on a
# free port, for the macOS CI leg and for local runs that have no container runtime.
#
#   usage: start_fuzzingserver_native.sh <path-to-wstest> [reports-dir]
#
# The reports directory (default ./.docker/reports) gets a generated config, the server log, a
# pid file and the report output (<reports-dir>/clients). Two instances with different reports
# directories never collide: both the fuzzingserver port and the web port are free ports chosen
# here. On success it prints AUTOBAHN_PORT / AUTOBAHN_REPORTS_DIR / AUTOBAHN_PID and, when
# $GITHUB_ENV is set, exports the first two (and AUTOBAHN_PID) to later steps.
set -euo pipefail

WSTEST="${1:?usage: start_fuzzingserver_native.sh <path-to-wstest> [reports-dir]}"
REPORTS="$(mkdir -p "${2:-.docker/reports}" && cd "${2:-.docker/reports}" && pwd)"
mkdir -p "$REPORTS/clients"

free_port() {
  python3 -c 'import socket; s = socket.socket(); s.bind(("127.0.0.1", 0)); print(s.getsockname()[1])'
}
PORT=$(free_port)
WEBPORT=$(free_port)
while [ "$WEBPORT" = "$PORT" ]; do WEBPORT=$(free_port); done

cat > "$REPORTS/fuzzingserver.json" <<JSON
{
  "url": "ws://127.0.0.1:$PORT",
  "outdir": "$REPORTS/clients",
  "cases": ["*"],
  "exclude-cases": [],
  "exclude-agent-cases": {},
  "options": { "failByDrop": false },
  "webport": $WEBPORT,
  "debug": false
}
JSON

# wstest takes the web port from its command line (the spec file's "webport" is ignored), and its
# default 8080 would collide between two instances.
nohup "$WSTEST" -m fuzzingserver -s "$REPORTS/fuzzingserver.json" --webport "$WEBPORT" > "$REPORTS/fuzzingserver.log" 2>&1 &
PID=$!
echo "$PID" > "$REPORTS/fuzzingserver.pid"

# Readiness poll, not a deadline: keep polling while the server process is alive.
while true; do
  code=$(curl -s -o /dev/null -m 2 -w '%{http_code}' "http://localhost:$PORT" 2>/dev/null || echo 000)
  case "$code" in
    2??|3??|4??)
      echo "fuzzingserver is ready (HTTP $code) on port $PORT"
      echo "AUTOBAHN_PORT=$PORT"
      echo "AUTOBAHN_REPORTS_DIR=$REPORTS"
      echo "AUTOBAHN_PID=$PID"
      if [ -n "${GITHUB_ENV:-}" ]; then
        { echo "AUTOBAHN_PORT=$PORT"; echo "AUTOBAHN_REPORTS_DIR=$REPORTS"; echo "AUTOBAHN_PID=$PID"; } >> "$GITHUB_ENV"
      fi
      exit 0
      ;;
  esac
  if ! kill -0 "$PID" 2>/dev/null; then
    echo "fuzzingserver exited before it became ready" >&2
    cat "$REPORTS/fuzzingserver.log" >&2
    exit 1
  fi
  sleep 1
done
