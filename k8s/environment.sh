#!/usr/bin/env bash
# Source this file so every deployment entry point uses the same selection.
K8S_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
source "$K8S_DIR/service.env"
case "${DEPLOY_ENVIRONMENT:-prod}" in
  dev|development) SPRING_PROFILE=dev ;;
  uat) SPRING_PROFILE=uat ;;
  prod|production) SPRING_PROFILE=prod ;;
  *) echo 'DEPLOY_ENVIRONMENT must be dev, uat, or prod.' >&2; exit 1 ;;
esac
DEPLOY_ENVIRONMENT="$SPRING_PROFILE"
SPRING_PROFILES_ACTIVE="$SPRING_PROFILE"
MANIFEST_DIR="$K8S_DIR/$SPRING_PROFILE"
if [[ "$SPRING_PROFILE" == uat ]]; then
  K8S_NAMESPACE="${K8S_NAMESPACE:-uat}"
  REGISTRY_HOST=asia-south1-docker.pkg.dev
  IMAGE_REPOSITORY="$REGISTRY_HOST/janata-meter/janmeter/$SERVICE_NAME"
  REGISTRY_SECRET=gcp-artifact-registry
  KUBECONFIG_CREDENTIAL_ID=janmeter-uat-kubeconfig
else
  K8S_NAMESPACE="${K8S_NAMESPACE:-default}"
  REGISTRY_HOST=docker.io
  IMAGE_REPOSITORY="docker.io/ananddikule/$SERVICE_NAME"
  REGISTRY_SECRET=dockerhub-registry
  KUBECONFIG_CREDENTIAL_ID=janmeter-kubeconfig
fi
ROLLOUT_TIMEOUT="${JANMETER_ROLLOUT_TIMEOUT:-900s}"
export DEPLOY_ENVIRONMENT SPRING_PROFILES_ACTIVE K8S_NAMESPACE
