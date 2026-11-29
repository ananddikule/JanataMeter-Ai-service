#!/usr/bin/env bash
set -euo pipefail
set +x
umask 077
source "$(dirname "$0")/environment.sh"
: "${FULL_IMAGE:?FULL_IMAGE is required}"
DOCKER_CONFIG="$(mktemp -d)"
export DOCKER_CONFIG
trap 'rm -rf "$DOCKER_CONFIG"' EXIT
source "$K8S_DIR/registry-login.sh"
docker push "$FULL_IMAGE"
