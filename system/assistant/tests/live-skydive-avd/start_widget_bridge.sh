#!/usr/bin/env bash
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
ENV_FILE="${DEEPSEEK_ENV_FILE:-/Users/haipro/Library/Application Support/DSH-UniAPI/home/deepseek-official.env}"
HOST="${WIDGET_BRIDGE_HOST:-0.0.0.0}"
PORT="${WIDGET_BRIDGE_PORT:-18095}"
SERIAL="${ANDROID_SERIAL:-192.168.1.10:5555}"
REPO_ROOT="$(cd "$HERE/../../../.." && pwd)"
PREFIX_DEFAULT="$REPO_ROOT/out/skydive-prefix/prefix.js"
PREFIX_ARGS=()
if [ -f "$PREFIX_DEFAULT" ]; then
  PREFIX_ARGS=(--prefix "$PREFIX_DEFAULT")
fi

if [ ! -f "$ENV_FILE" ]; then
  echo "DeepSeek env file not found: $ENV_FILE" >&2
  exit 1
fi

exec node --env-file="$ENV_FILE" "$HERE/widget_bridge.mjs" \
  --host "$HOST" --port "$PORT" --serial "$SERIAL" "${PREFIX_ARGS[@]}" "$@"
