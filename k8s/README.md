# JanMeter AI Service deployment

## Home-feed worker ownership

JanMeter AI Service is the sole asynchronous worker for the JanMeter home feed. With `JANMETER_FEED_WORKER_ENABLED=true`, it creates the feed Kafka topics, publishes pending rows from `janmeter_feed_outbox`, consumes engagement and vote signals, updates Redis ranking data, invalidates stale feed caches, decays ranking signals, and removes old published outbox rows.

JanMeter Service remains the authenticated public API and read path. Do not enable its feed workers when this deployment is active.

This service uses the same Kubernetes cluster and namespace as JanMeter Service,
but has separate Deployment, Service, ConfigMap, image, and OpenAI Secret.

## Environment selection and deployment

Jenkins provides **dev**, **uat**, and **prod**. It automatically selects the
matching properties, runtime folder, registry and Kubernetes credential. See
[Environment deployment steps](ENVIRONMENTS.md) for the complete setup and
credential instructions. The folders are `k8s/dev`, `k8s/uat`, and `k8s/prod`;
the production Spring profile is `prod`.

UAT uses the GCP Artifact Registry, namespace `uat`, one replica on the labeled
application node, and the shared database/cache/messaging services specified in
`application-uat.properties`. Deploy JanMeter Service first: it owns Liquibase
migrations, while AI Service validates the schema and owns asynchronous workers.

The pipeline creates the registry pull secret and `janmeter-ai-secrets` using
Jenkins credentials. Dev/prod still use `dockerhub-credentials`,
`janmeter-kubeconfig`, and `openai-api-key`; UAT uses
`gcp-artifact-registry-key`, `janmeter-uat-kubeconfig`, and `openai-api-key`.
Java 21, Docker, kubectl, Python 3, curl and Git are required on the Jenkins agent.

Shared infrastructure and UAT bootstrap helpers remain in JanmeterService.
Apply this repository's `k8s/jenkins-rbac.yaml` once for dev/prod to enable the
health-check port-forward permission. UAT uses the common
`k8s/uat/bootstrap-rbac.yaml`, installed by the main service's setup script.

JanMeter Service reaches AI Service inside the selected namespace at
`http://janmeter-ai-service:8089/janmeter-ai-service`. Model settings are in
`k8s/<profile>/configmap.yaml`. Public clients continue calling JanMeter Service.

# Automatic social feed (no AI model calls)

The worker discovers account URLs, queues `janmeter.social.sync.v1`, retrieves permitted platform media, and prepares the shared feed catalog and Redis snapshots. All three environment ConfigMaps enable this worker; the optional `janmeter-social-secrets` Secret supplies platform access. Local execution is opt-in with `JANMETER_SOCIAL_ENABLED=true` and `JANMETER_FEED_WORKER_ENABLED=true`.

Follow `JanmeterService/k8s/SOCIAL-FEED.md` in the companion service repository for ordered setup, required credentials, limits, and the automatic lifecycle. Deploy its Liquibase migrations first. Missing credentials are reported in Angular Settings → Social feed; galleries and published works remain available. The existing OpenAI configuration is unrelated to this pipeline.
