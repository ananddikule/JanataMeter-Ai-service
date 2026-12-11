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

## Automatic public-work news discovery (free local model)

The work-news worker searches GDELT in one-day windows, walks backward for ten years, downloads each public
article, and sends only readable article text to the locally hosted Granite model. One article can produce several
work records. Every extracted work can link to multiple JanMeter politician profiles, Assembly/Parliament
constituencies, and village/city/ward hashtags.

The worker never publishes a discovered work automatically. It saves the record with `PENDING_REVIEW`, preserves
the article URL and exact evidence excerpt, and requires an administrator to approve the evidence before the work
can be published. Publisher images are not copied into work media because their reuse rights may be unknown.

Install the verified free model on the Ollama host:

```bash
ollama pull ibm/granite3.3:8b
ollama list
```

Configure the AI Service environment:

```text
JANMETER_WORK_NEWS_ENABLED=true
OLLAMA_URL=http://192.168.0.105:11434
WORK_NEWS_MODEL=ibm/granite3.3:8b
WORK_NEWS_MODEL_TIMEOUT=PT9M
WORK_NEWS_CONTEXT_LENGTH=16384
WORK_NEWS_MAX_OUTPUT_TOKENS=3000
WORK_NEWS_LOOKBACK_YEARS=10
```

The enabled deployment creates these Kafka topics automatically:

```text
janmeter.work-news.search.v1
janmeter.work-news.process.v1
janmeter.work-news.retry.v1
janmeter.work-news.dlt.v1
```

JanMeter Service owns Liquibase changeset `106-work-news-discovery` and exposes read/review APIs. JanMeter AI
Service owns all discovery schedulers and background writes. Progress is read-only at
`GET /admin/work-news`; there is intentionally no manual rebuild endpoint.
