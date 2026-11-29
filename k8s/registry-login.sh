#!/usr/bin/env bash
# Sourced only with tracing disabled and a private temporary DOCKER_CONFIG.
if [[ "$SPRING_PROFILE" == uat ]]; then
  : "${GCP_ARTIFACT_REGISTRY_KEY:?Bind the gcp-artifact-registry-key Jenkins secret file}"
  docker login "https://$REGISTRY_HOST" --username _json_key --password-stdin < "$GCP_ARTIFACT_REGISTRY_KEY"
else
  : "${DOCKER_USER:?DOCKER_USER is required}" "${DOCKER_TOKEN:?DOCKER_TOKEN is required}"
  printf '%s' "$DOCKER_TOKEN" | docker login --username "$DOCKER_USER" --password-stdin
fi
