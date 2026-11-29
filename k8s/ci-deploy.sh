#!/usr/bin/env bash
set -euo pipefail
set +x
umask 077
source "$(dirname "$0")/environment.sh"
: "${FULL_IMAGE:?FULL_IMAGE is required}" "${KUBECONFIG:?KUBECONFIG is required}"
bash "$K8S_DIR/verify-jenkins-deploy-access.sh"
DOCKER_CONFIG="$(mktemp -d)"
export DOCKER_CONFIG
trap 'rm -rf "$DOCKER_CONFIG"' EXIT
source "$K8S_DIR/registry-login.sh"
kubectl -n "$K8S_NAMESPACE" create secret generic "$REGISTRY_SECRET" \
  --type=kubernetes.io/dockerconfigjson --from-file=".dockerconfigjson=$DOCKER_CONFIG/config.json" \
  --dry-run=client -o yaml | kubectl -n "$K8S_NAMESPACE" apply -f -
if [[ "$IS_AI_SERVICE" == true ]]; then
  : "${OPENAI_API_KEY:?Bind the openai-api-key Jenkins secret text}"
  printf '%s' "$OPENAI_API_KEY" > "$DOCKER_CONFIG/openai-key"
  kubectl -n "$K8S_NAMESPACE" create secret generic janmeter-ai-secrets \
    --from-file="OPENAI_API_KEY=$DOCKER_CONFIG/openai-key" --dry-run=client -o yaml |
    kubectl -n "$K8S_NAMESPACE" apply -f -
fi
IMAGE="$FULL_IMAGE" bash "$K8S_DIR/jenkins-deploy.sh"
