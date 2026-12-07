#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

if [ -z "${JAVA_HOME:-}" ]; then
  JAVA_HOME="$(/usr/libexec/java_home -v 19 2>/dev/null || /usr/libexec/java_home)"
  export JAVA_HOME
fi

MVN="${MVN:-mvn}"

echo "==> building"
"$MVN" -q -DskipTests package

echo "==> running experiments (S0 / S1 / S2)"
java -cp experiment/target/experiment-1.0.0.jar \
  com.example.volcengine.ecs.experiment.EcsSpotExperiment \
  --qps="${QPS:-200}" \
  --duration="${DURATION:-14}" \
  --trigger-at="${TRIGGER_AT:-4}" \
  --work-ms="${WORK_MS:-300}" "$@"
