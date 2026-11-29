#!/usr/bin/env bash
set -euo pipefail
source "$(dirname "$0")/environment.sh"
TEMP_DIR="$(mktemp -d)"
FORWARD_PID=''
cleanup() {
  if [[ -n "$FORWARD_PID" ]]; then kill "$FORWARD_PID" 2>/dev/null || true; wait "$FORWARD_PID" 2>/dev/null || true; fi
  rm -rf "$TEMP_DIR"
}
trap cleanup EXIT
kubectl -n "$K8S_NAMESPACE" rollout status "deployment/$SERVICE_NAME" --timeout="$ROLLOUT_TIMEOUT"
ACTUAL_PROFILE="$(kubectl -n "$K8S_NAMESPACE" get deployment "$SERVICE_NAME" -o "jsonpath={.spec.template.spec.containers[?(@.name=='$SERVICE_NAME')].env[?(@.name=='SPRING_PROFILES_ACTIVE')].value}")"
[[ "$ACTUAL_PROFILE" == "$SPRING_PROFILE" ]] || { echo "Wrong active profile: $ACTUAL_PROFILE, expected $SPRING_PROFILE" >&2; exit 1; }
ACTUAL_IMAGE="$(kubectl -n "$K8S_NAMESPACE" get deployment "$SERVICE_NAME" -o "jsonpath={.spec.template.spec.containers[?(@.name=='$SERVICE_NAME')].image}")"
if [[ -n "${IMAGE:-}" && "$ACTUAL_IMAGE" != "$IMAGE" ]]; then echo 'Deployed image does not match this build.' >&2; exit 1; fi
if [[ "$SPRING_PROFILE" == uat ]]; then
  [[ "$(kubectl -n "$K8S_NAMESPACE" get deployment "$SERVICE_NAME" -o 'jsonpath={.spec.replicas}')" == 1 ]]
  [[ "$(kubectl -n "$K8S_NAMESPACE" get deployment "$SERVICE_NAME" -o 'jsonpath={.spec.template.spec.nodeSelector.workload}')" == application ]]
fi
HEALTH_URL="${JANMETER_HEALTH_URL:-}"
if [[ -z "$HEALTH_URL" ]]; then
  # Allocate a free local port and wait for the tunnel before attempting HTTP.
  kubectl -n "$K8S_NAMESPACE" port-forward --address=127.0.0.1 "service/$SERVICE_NAME" ":$SERVICE_PORT" > "$TEMP_DIR/forward.log" 2>&1 &
  FORWARD_PID=$!
  for ((attempt=0; attempt<40; attempt++)); do
    if ! kill -0 "$FORWARD_PID" 2>/dev/null; then cat "$TEMP_DIR/forward.log" >&2; exit 1; fi
    LOCAL_PORT="$(sed -n 's/^Forwarding from 127\.0\.0\.1:\([0-9]*\) ->.*/\1/p' "$TEMP_DIR/forward.log" | head -n 1)"
    if [[ -n "$LOCAL_PORT" ]]; then HEALTH_URL="http://127.0.0.1:$LOCAL_PORT$HEALTH_PATH"; break; fi
    sleep 1
  done
  [[ -n "$HEALTH_URL" ]] || { cat "$TEMP_DIR/forward.log" >&2; echo 'Health-check tunnel did not start.' >&2; exit 1; }
fi
for ((attempt=0; attempt<20; attempt++)); do
  if curl --fail --silent --max-time 5 "$HEALTH_URL" > "$TEMP_DIR/health.json"; then
    cat "$TEMP_DIR/health.json"
    printf '\nVerified %s: profile=%s namespace=%s image=%s\n' "$SERVICE_NAME" "$SPRING_PROFILE" "$K8S_NAMESPACE" "$ACTUAL_IMAGE"
    exit 0
  fi
  sleep 2
done
echo "Readiness endpoint failed: $HEALTH_URL" >&2
exit 1
