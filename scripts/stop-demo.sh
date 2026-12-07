#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

for pidfile in logs/*.pid; do
  [ -e "$pidfile" ] || continue
  pid="$(cat "$pidfile")"
  if kill -0 "$pid" 2>/dev/null; then
    kill "$pid" 2>/dev/null || true
    echo "stopped $(basename "$pidfile" .pid) (pid=$pid)"
  fi
  rm -f "$pidfile"
done

# 实验进程会直接拉起 18101-18103，正常退出后不应残留
for port in 18101 18102 18103; do
  pids="$(lsof -tiTCP:"$port" -sTCP:LISTEN 2>/dev/null || true)"
  if [ -n "$pids" ]; then
    echo "killing leftover listeners on :$port -> $pids"
    kill $pids 2>/dev/null || true
  fi
done
