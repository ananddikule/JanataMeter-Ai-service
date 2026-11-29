#!/usr/bin/env bash
set -euo pipefail
source "$(dirname "$0")/environment.sh"
: "${IMAGE:?IMAGE is required}" "${KUBECONFIG:?KUBECONFIG is required}"
case "$IMAGE" in
  *:latest|*:dev|*:local|*:0.0.0-bootstrap) echo 'Use an immutable build tag or digest.' >&2; exit 1 ;;
esac
[[ "$IMAGE" == *@sha256:* || "${IMAGE##*/}" == *:* ]] || { echo 'Image tag or digest is required.' >&2; exit 1; }
if [[ "$SPRING_PROFILE" == uat && "$IMAGE" != "$IMAGE_REPOSITORY":* && "$IMAGE" != "$IMAGE_REPOSITORY"@sha256:* ]]; then
  echo "UAT image must come from $IMAGE_REPOSITORY" >&2; exit 1
fi
bash "$K8S_DIR/verify-jenkins-deploy-access.sh"
kubectl -n "$K8S_NAMESPACE" get secret "$REGISTRY_SECRET" -o name
if [[ "$IS_AI_SERVICE" == true ]]; then
  [[ "$(kubectl -n "$K8S_NAMESPACE" get secret janmeter-ai-secrets -o 'go-template={{if index .data "OPENAI_API_KEY"}}present{{end}}')" == present ]] || { echo 'OPENAI_API_KEY is missing.' >&2; exit 1; }
fi
PREVIOUS_REVISION=''
# Preserve the existing main-service dev/prod rollback behavior.
if [[ "$IS_AI_SERVICE" == false && "$SPRING_PROFILE" != uat ]]; then
  PREVIOUS_REVISION="$(kubectl -n "$K8S_NAMESPACE" get deployment "$SERVICE_NAME" -o 'jsonpath={.metadata.annotations.deployment\.kubernetes\.io/revision}' 2>/dev/null || true)"
fi
TEMP_DIR="$(mktemp -d)"
trap 'rm -rf "$TEMP_DIR"' EXIT
bash "$K8S_DIR/render-manifests.sh" > "$TEMP_DIR/runtime.yaml"
kubectl -n "$K8S_NAMESPACE" apply --dry-run=server -f "$TEMP_DIR/runtime.yaml"
if [[ "$SPRING_PROFILE" == uat ]]; then
  # A leftover autoscaler must not override the requested single UAT replica.
  kubectl -n "$K8S_NAMESPACE" delete hpa "$SERVICE_NAME" --ignore-not-found
fi
kubectl -n "$K8S_NAMESPACE" apply -f "$TEMP_DIR/runtime.yaml"
kubectl -n "$K8S_NAMESPACE" annotate deployment "$SERVICE_NAME" "kubernetes.io/change-cause=$IMAGE" --overwrite
if ! bash "$K8S_DIR/verify-rollout.sh"; then
  DIAGNOSTICS_SUFFIX=-failed-rollout bash "$K8S_DIR/collect-diagnostics.sh"
  if [[ -n "$PREVIOUS_REVISION" ]]; then
    echo "Restoring previous deployment revision $PREVIOUS_REVISION; database migrations are not rolled back." >&2
    kubectl -n "$K8S_NAMESPACE" rollout undo "deployment/$SERVICE_NAME" --to-revision="$PREVIOUS_REVISION" || true
    kubectl -n "$K8S_NAMESPACE" rollout status "deployment/$SERVICE_NAME" --timeout="$ROLLOUT_TIMEOUT" || true
  fi
  exit 1
fi
