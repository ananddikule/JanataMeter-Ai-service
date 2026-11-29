#!/usr/bin/env bash
set -euo pipefail
set +x
source "$(dirname "$0")/environment.sh"
: "${KUBECONFIG:?KUBECONFIG is required}"
echo "Checking $SERVICE_NAME: profile=$SPRING_PROFILE namespace=$K8S_NAMESPACE"
kubectl config current-context
kubectl config view --minify -o 'jsonpath={.clusters[0].cluster.server}'
printf '\n'
FAILED=0
permission() {
  local answer
  case "$2" in
    pods/log) answer="$(kubectl -n "$K8S_NAMESPACE" auth can-i "$1" pods --subresource=log 2>/dev/null || true)" ;;
    pods/portforward) answer="$(kubectl -n "$K8S_NAMESPACE" auth can-i "$1" pods --subresource=portforward 2>/dev/null || true)" ;;
    *) answer="$(kubectl -n "$K8S_NAMESPACE" auth can-i "$1" "$2" 2>/dev/null || true)" ;;
  esac
  if [[ "$answer" != yes ]]; then
    echo "Missing permission: $1 $2 in $K8S_NAMESPACE" >&2
    FAILED=1
  fi
}
for resource in deployments.apps services configmaps; do
  for verb in get create patch; do permission "$verb" "$resource"; done
done
permission watch deployments.apps
permission list deployments.apps
for verb in get list watch; do permission "$verb" pods; done
permission get pods/log
permission create pods/portforward
permission create secrets
permission get secret/janmeter-secrets
permission patch secret/janmeter-secrets
permission get "secret/$REGISTRY_SECRET"
permission patch "secret/$REGISTRY_SECRET"
if [[ "$IS_AI_SERVICE" == true ]]; then
  permission get secret/janmeter-ai-secrets
  permission patch secret/janmeter-ai-secrets
fi
if [[ -f "$MANIFEST_DIR/pod-disruption-budget.yaml" ]]; then
  for verb in get create patch; do permission "$verb" poddisruptionbudgets.policy; done
fi
if [[ -f "$MANIFEST_DIR/hpa.yaml" ]]; then
  for verb in get create patch; do permission "$verb" horizontalpodautoscalers.autoscaling; done
elif [[ "$SPRING_PROFILE" == uat ]]; then
  permission get "horizontalpodautoscalers.autoscaling/$SERVICE_NAME"
  permission delete "horizontalpodautoscalers.autoscaling/$SERVICE_NAME"
fi
if [[ "$SPRING_PROFILE" != uat ]]; then permission get secret/janmeter-redis-secret; fi
if [[ "$FAILED" != 0 ]]; then
  echo "Restore deployment RBAC with a cluster administrator: k8s/uat/bootstrap-rbac.yaml for UAT, k8s/jenkins-rbac.yaml otherwise. Jenkins cannot grant itself access." >&2
  exit 1
fi
require_key() {
  local found
  found="$(kubectl -n "$K8S_NAMESPACE" get secret "$1" -o "go-template={{if index .data \"$2\"}}present{{end}}")"
  [[ "$found" == present ]] || { echo "Missing or empty secret key: $K8S_NAMESPACE/$1/$2" >&2; exit 1; }
}
if [[ "${JENKINS_PROVIDES_APP_SECRETS:-false}" != true ]]; then
  require_key janmeter-secrets SPRING_DATASOURCE_PASSWORD
  if [[ "$IS_AI_SERVICE" == false ]]; then require_key janmeter-secrets JANMETER_JWT_SECRET; fi
fi
if [[ "$SPRING_PROFILE" != uat ]]; then
  require_key janmeter-secrets SPRING_DATASOURCE_URL
  require_key janmeter-secrets SPRING_DATASOURCE_USERNAME
  require_key janmeter-redis-secret REDIS_PASSWORD
else
  kubectl get nodes -l workload=application -o json | python3 -c '
import json, sys
nodes = json.load(sys.stdin)["items"]
if len(nodes) != 1:
    sys.exit("UAT requires exactly one node labelled workload=application; found " + str(len(nodes)))
node = nodes[0]
ready = any(c["type"] == "Ready" and c["status"] == "True" for c in node.get("status", {}).get("conditions", []))
blocked = node.get("spec", {}).get("unschedulable", False) or any(t.get("effect") in ("NoSchedule", "NoExecute") for t in node.get("spec", {}).get("taints", []))
if not ready or blocked:
    sys.exit("UAT application node is not ready or cannot accept these pods")
print("UAT application node: " + node["metadata"]["name"])
'
fi
echo 'Deployment access and prerequisite secrets verified.'
