#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

if [ -z "${JAVA_HOME:-}" ]; then
  JAVA_HOME="$(/usr/libexec/java_home -v 19 2>/dev/null || /usr/libexec/java_home)"
  export JAVA_HOME
fi

MVN="${MVN:-mvn}"
"$MVN" -q -DskipTests package

mkdir -p logs
"$ROOT/scripts/stop-demo.sh" >/dev/null 2>&1 || true

start() {
  local name="$1"
  shift
  nohup java -jar "$@" > "logs/${name}.log" 2>&1 &
  echo $! > "logs/${name}.pid"
  echo "started ${name} (pid=$(cat "logs/${name}.pid"))"
}

# 三个源站实例；生产环境对应三台 ECS
start a service/target/service-1.0.0.jar --server.port=18101 --app.instance=a --app.work-ms=300
start b service/target/service-1.0.0.jar --server.port=18102 --app.instance=b --app.work-ms=300
start c service/target/service-1.0.0.jar --server.port=18103 --app.instance=c --app.work-ms=300

wait_for() {
  local name="$1"
  local url="$2"
  for _ in $(seq 1 60); do
    if curl -fsS "$url" >/dev/null 2>&1; then
      echo "ready: ${name}"
      return 0
    fi
    sleep 1
  done
  echo "timeout waiting for ${name} (${url})" >&2
  tail -40 "logs/${name}.log" >&2 || true
  exit 1
}

wait_for a http://127.0.0.1:18101/health
wait_for b http://127.0.0.1:18102/health
wait_for c http://127.0.0.1:18103/health

echo
echo "three instances are up. This script is for manual inspection:"
echo "  a http://127.0.0.1:18101/api/orders/1"
echo "  b http://127.0.0.1:18102/api/orders/1"
echo "  c http://127.0.0.1:18103/api/orders/1"
echo
echo "To reproduce the full CLB + spot-recycle comparison, run:"
echo "  ./scripts/benchmark.sh"
echo
echo "stop: ./scripts/stop-demo.sh"
