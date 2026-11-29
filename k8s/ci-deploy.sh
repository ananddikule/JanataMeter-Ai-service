#!/usr/bin/env bash
set -euo pipefail
set +x
umask 077
source "$(dirname "$0")/environment.sh"
: "${FULL_IMAGE:?FULL_IMAGE is required}" "${KUBECONFIG:?KUBECONFIG is required}"
if [[ "$SPRING_PROFILE" == uat ]]; then
  [[ -n "${SPRING_DATASOURCE_PASSWORD:-}" ]] || { echo 'Bind the janmeter-db-password Jenkins secret text.' >&2; exit 1; }
  [[ -n "${JANMETER_JWT_SECRET:-}" ]] || { echo 'Bind the janmeter-jwt-secret Jenkins secret text.' >&2; exit 1; }
fi
TEMP_DIR="$(mktemp -d)"
DOCKER_CONFIG="$TEMP_DIR/docker"
mkdir -p "$DOCKER_CONFIG"
export DOCKER_CONFIG
cleanup() {
  local exit_code=$?
  trap - EXIT
  rm -rf "$TEMP_DIR"
  exit "$exit_code"
}
trap cleanup EXIT

if [[ "$SPRING_PROFILE" == uat ]]; then
  case "$SPRING_DATASOURCE_PASSWORD$JANMETER_JWT_SECRET" in
    *$'\n'*|*$'\r'*) echo 'UAT application credentials cannot contain newline characters.' >&2; exit 1 ;;
  esac

  # Check access before changing the cluster, then validate the generated Secret.
  export JENKINS_PROVIDES_APP_SECRETS=true
  bash "$K8S_DIR/verify-jenkins-deploy-access.sh"
  printf '%s' "$SPRING_DATASOURCE_PASSWORD" > "$TEMP_DIR/database-password"
  printf '%s' "$JANMETER_JWT_SECRET" > "$TEMP_DIR/jwt-secret"
  kubectl -n "$K8S_NAMESPACE" create secret generic janmeter-secrets \
    --from-file="SPRING_DATASOURCE_PASSWORD=$TEMP_DIR/database-password" \
    --from-file="JANMETER_JWT_SECRET=$TEMP_DIR/jwt-secret" \
    --dry-run=client -o yaml | kubectl -n "$K8S_NAMESPACE" apply -f -
  unset JENKINS_PROVIDES_APP_SECRETS
fi

bash "$K8S_DIR/verify-jenkins-deploy-access.sh"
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
