# Deploy dev, UAT and prod

Jenkins **Build with Parameters → DEPLOY_ENVIRONMENT** is the only environment
selection. The pipeline selects the folder, Spring active profile, image registry,
namespace and Kubernetes credential automatically. Do not edit the Dockerfile or
set `SPRING_PROFILES_ACTIVE` by hand when deploying.

| Selection | Runtime folder | Spring properties | Namespace | Registry | Jenkins kubeconfig |
| --- | --- | --- | --- | --- | --- |
| `dev` | `k8s/dev` | `application-dev.properties` | `default` | Docker Hub | `janmeter-kubeconfig` |
| `uat` | `k8s/uat` | `application-uat.properties` | `uat` | GCP Artifact Registry | `janmeter-uat-kubeconfig` |
| `prod` | `k8s/prod` | `application-prod.properties` | `default` | Docker Hub | `janmeter-kubeconfig` |

The production profile is **`prod`**, not `production`. Command-line scripts still
accept the old `production` and `development` names as aliases. Jenkins defaults
to `prod`. The existing dev/prod setup uses the same namespace and resource names;
those selections replace that installation, rather than creating simultaneous
dev and prod copies. UAT uses its own namespace and separate cluster credential.

## Step 1 — Prepare the GCP UAT cluster

Run the one-time setup from **JanmeterService**, which remains the home for shared
installation scripts. This assumes the GCP cluster and these services already exist:

| Dependency | UAT address |
| --- | --- |
| PostgreSQL | `postgresql.database.svc.cluster.local:5432`, database `janmeter`, user `janmeter_user` |
| Redis | `redis.cache.svc.cluster.local:6379`, empty password as configured for this UAT cluster |
| Kafka | `kafka.messaging.svc.cluster.local:9092`, `PLAINTEXT` |

Use the administrator kubeconfig for this GCP cluster. Find the Kubernetes node
name for application node 1; the script labels that node `workload=application`.
Do not run the old local K3s infrastructure installer against this cluster.

```sh
export KUBECONFIG=/secure/path/gcp-admin-kubeconfig
kubectl get nodes -o wide
export UAT_APPLICATION_NODE='ACTUAL_GCP_APPLICATION_NODE_NAME'
```

Create a private file outside Git, such as `/secure/path/uat-app.env`, with exactly
these two keys. Use the actual password of the existing PostgreSQL user and the
existing UAT JWT secret. Values are plain `KEY=value`, without shell quotes:

```dotenv
SPRING_DATASOURCE_PASSWORD=EXISTING_DATABASE_PASSWORD
JANMETER_JWT_SECRET=EXISTING_UAT_JWT_SECRET
```

```sh
chmod 600 /secure/path/uat-app.env
export UAT_APP_SECRETS_FILE=/secure/path/uat-app.env
bash k8s/uat/setup-uat.sh
```

The script creates/updates the `uat` namespace, the Jenkins service account and
permissions, the node label, and `uat/janmeter-secrets`. It stops if another node
already has the application label. The shared database password must match the
restored database; it is not generated or reset by deployment.

## Step 2 — Create the UAT Jenkins cluster credential

Still in JanmeterService with the administrator kubeconfig:

```sh
export UAT_JENKINS_KUBECONFIG=/tmp/janmeter-uat-kubeconfig.json
bash k8s/uat/create-jenkins-kubeconfig.sh
```

This creates a private kubeconfig for `uat/janmeter-jenkins`, rather than copying
the administrator identity. It can deploy the two services in `uat` and read node
readiness. If the administrator kubeconfig uses localhost, set `UAT_API_SERVER`
to the TLS-valid Kubernetes API URL reachable from Jenkins before running it.
The API server certificate must cover that address.

In **Manage Jenkins → Credentials → System → Global credentials → Add Credentials**:

| Credential ID | Kind | Value / file | Used by |
| --- | --- | --- | --- |
| `janmeter-uat-kubeconfig` | Secret file | The generated `/tmp/janmeter-uat-kubeconfig.json` | Both UAT pipelines |
| `gcp-artifact-registry-key` | Secret file | Google service-account JSON key with Artifact Registry Writer on the `janmeter` repository | Both UAT pipelines |
| `janmeter-db-password` | Secret text | Existing PostgreSQL password | Both UAT pipelines; creates `uat/janmeter-secrets` |
| `janmeter-jwt-secret` | Secret text | Existing JanMeter JWT signing secret | Both UAT pipelines; creates `uat/janmeter-secrets` |
| `openai-api-key` | Secret text | Existing OpenAI API key | AI service, all deployment environments |
| `janmeter-kubeconfig` | Secret file | Existing local/production cluster kubeconfig | Dev/prod only |
| `dockerhub-credentials` | Username with password | Existing Docker Hub username and access token | Dev/prod only |

After uploading the **generated kubeconfig file to Jenkins**, remove its temporary
local copy. Keep the source application secret file in your existing secret store.

```sh
rm /tmp/janmeter-uat-kubeconfig.json
```

The Jenkins service-account token is stored in `uat/janmeter-jenkins-token` and
reused by the helper. To rotate it, delete that Secret with an administrator,
rerun the helper with a new output path, and replace the Jenkins Secret file.
Google service-account keys also need rotation through your credential process.

Artifact Registry must contain Docker repository `janmeter` in project
`janata-meter`, location `asia-south1`. Images are pushed as:

```text
asia-south1-docker.pkg.dev/janata-meter/janmeter/janmeter-service:BUILD-SHA
asia-south1-docker.pkg.dev/janata-meter/janmeter/janmeter-ai-service:BUILD-SHA
```

The pipeline creates/updates `uat/gcp-artifact-registry` for pod image pulls and,
for AI Service, `uat/janmeter-ai-secrets` containing `OPENAI_API_KEY`. Secret values
are passed through private temporary files and are not printed in the build log.

## Step 3 — Deploy both jobs

The Jenkins agent needs Java 21, Docker, kubectl, Python 3, curl and Git, plus
network access to the selected Kubernetes API and registry. Configure each job as
**Pipeline script from SCM** using its repository's `Jenkinsfile`.

1. In the JanmeterService job, select **Build with Parameters → `uat` → Build**.
2. Wait for the deployment and health check to pass. This service runs Liquibase
   against the restored database; politician seed imports are disabled in UAT.
3. In the JanMeterAiService job, select **`uat`** and build. AI Service validates
   the resulting schema and runs the asynchronous Kafka/feed workers. It does
   not run Liquibase. Kafka remains enabled in both services.

If an existing job still shows old parameter choices, reload its Jenkinsfile
through SCM or add `uat` to that job's choice parameter before the first UAT run.
Do not start a default prod build just to refresh the parameter list.

Each build automatically:

- Resolves the profile and runs deployment-script and application tests.
- Checks permissions and required secret keys before making changes. It supports
  a first deployment with no existing Deployment.
- For UAT, requires exactly one Ready, schedulable node labeled
  `workload=application`.
- Builds/pushes an immutable build tag and applies the selected runtime files.
  A ConfigMap content hash triggers a new pod when runtime configuration changes.
- Removes an old HPA for the selected UAT service, preserving **one replica**.
- Waits for rollout, verifies the actual image and active profile, then starts a
  temporary connection to the Service and checks health. It chooses a free local
  port and waits for that connection, avoiding a hardcoded `18080` port.
- Archives pod, deployment and event diagnostics if the job fails.

UAT uses `maxUnavailable: 0`, `maxSurge: 1`, `minReadySeconds: 15`, and a 900-second
rollout timeout. Each application requests 150m CPU / 512Mi memory. Main Service
limits are 750m / 768Mi; AI Service limits are 750m / 1Gi to allow native face-model
memory. The node needs room for the additional rollout pod as well as the existing
pods. One replica on one node is not highly available during node failure or drain;
the UAT disruption budget permits drain. Existing dev/prod scaling remains in
their own folders.

The JVM uses the manifest's `JAVA_TOOL_OPTIONS`, including the UAT 60% heap limit.
Containers run as non-root with a read-only filesystem and writable `/tmp`.
UAT retains temporary OTP `000000` from the supplied UAT properties; prod disables
fixed OTPs. Public API calls continue through JanMeter Service to AI Service.

A failed release is reported as failed. The existing main-service dev/prod
rollback restores the previous Deployment revision after capturing diagnostics;
it does not undo database migrations, ConfigMaps or secrets. UAT and AI releases
remain available for inspection after a failure; inspect diagnostics before
choosing a previous image. During the normal zero-unavailable rollout,
an unready replacement does not displace the old healthy UAT pod.

## Step 4 — Check UAT after deployment

```sh
kubectl -n uat get deployments,pods,services -o wide
DEPLOY_ENVIRONMENT=uat bash k8s/verify-rollout.sh
```

Run `verify-rollout.sh` from the repository of the service you want to check, with
the UAT kubeconfig selected. UAT services are internal `ClusterIP` services:

- Main Service: `http://janmeter-service.uat.svc.cluster.local/janmeter-service`
- AI Service: `http://janmeter-ai-service.uat.svc.cluster.local:8089/janmeter-ai-service`

For a local health check, keep this command running:

```sh
kubectl -n uat port-forward service/janmeter-service 3000:80
```

Then, in another terminal:

```sh
curl --fail http://127.0.0.1:3000/janmeter-service/health/ready
```

Expose the main service through your GCP ingress/load balancer before connecting
an external Android device or Angular installation. No external hostname was
supplied, so this change does not invent one or expose AI Service publicly.

## Offline verification and file layout

```sh
python3 k8s/tests/test_deployment.py
DEPLOY_ENVIRONMENT=uat IMAGE=asia-south1-docker.pkg.dev/janata-meter/janmeter/janmeter-service:123-abcdef0 bash k8s/render-manifests.sh
```

Use the AI image repository in the second command when running from AI Service.
These commands do not contact the cluster. Runtime folders include a
`kustomization.yaml` for inspection; bootstrap RBAC is intentionally excluded.
Use the deployment scripts to render the build image and configuration checksum.
Root-level runtime YAML files are retained for legacy callers; Jenkins uses only
the selected environment folder. Update runtime settings in that folder.

References: [Spring profiles](https://docs.spring.io/spring-boot/reference/features/profiles.html),
[Kubernetes node selection](https://kubernetes.io/docs/concepts/scheduling-eviction/assign-pod-node/),
[Artifact Registry authentication](https://cloud.google.com/artifact-registry/docs/docker/authentication).
