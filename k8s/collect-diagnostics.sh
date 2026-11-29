#!/usr/bin/env bash
set +e
set +x
source "$(dirname "$0")/environment.sh"
DIAGNOSTICS_SUFFIX="${DIAGNOSTICS_SUFFIX:-}"
mkdir -p k8s-diagnostics
kubectl -n "$K8S_NAMESPACE" get pods -l "app.kubernetes.io/name=$SERVICE_NAME" -o wide > "k8s-diagnostics/pods${DIAGNOSTICS_SUFFIX}.txt" 2>&1
kubectl -n "$K8S_NAMESPACE" describe deployment "$SERVICE_NAME" > "k8s-diagnostics/deployment${DIAGNOSTICS_SUFFIX}.txt" 2>&1
kubectl -n "$K8S_NAMESPACE" logs "deployment/$SERVICE_NAME" --all-pods=true --all-containers=true --prefix=true --tail=300 --max-log-requests=20 > "k8s-diagnostics/logs${DIAGNOSTICS_SUFFIX}.txt" 2>&1
kubectl -n "$K8S_NAMESPACE" get events --sort-by=.metadata.creationTimestamp > "k8s-diagnostics/events${DIAGNOSTICS_SUFFIX}.txt" 2>&1
exit 0
