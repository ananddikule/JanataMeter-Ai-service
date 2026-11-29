pipeline {
    agent any
    parameters {
        choice(name: 'DEPLOY_ENVIRONMENT', choices: ['prod', 'uat', 'dev'],
            description: 'Automatically selects the Spring profile, manifests, registry and cluster credential. UAT deploys on the GCP application node.')
    }
    options {
        timestamps()
        disableConcurrentBuilds()
        buildDiscarder(logRotator(numToKeepStr: '20', artifactNumToKeepStr: '10'))
        skipDefaultCheckout(true)
    }
    stages {
        stage('Checkout and select profile') {
            steps {
                checkout scm
                script {
                    // One environment mapping for Jenkins and command-line deployments.
                    def selectedEnvironment = sh(returnStdout: true, script: '''
                        bash -c '
                          set -eu
                          source k8s/environment.sh
                          printf "%s\\n%s\\n%s\\n%s\\n%s\\n" \
                            "$DEPLOY_ENVIRONMENT" \
                            "$SPRING_PROFILE" \
                            "$K8S_NAMESPACE" \
                            "$KUBECONFIG_CREDENTIAL_ID" \
                            "$IMAGE_REPOSITORY"
                        '
                    ''').readLines()
                    if (selectedEnvironment.size() != 5) {
                        error('Environment selection returned an unexpected result.')
                    }
                    env.DEPLOY_ENVIRONMENT = selectedEnvironment[0]
                    env.SPRING_PROFILES_ACTIVE = selectedEnvironment[1]
                    env.K8S_NAMESPACE = selectedEnvironment[2]
                    env.KUBECONFIG_CREDENTIAL_ID = selectedEnvironment[3]
                    env.IMAGE_REPOSITORY = selectedEnvironment[4]
                    def sha = sh(script: 'git rev-parse --short=7 HEAD', returnStdout: true).trim()
                    env.FULL_IMAGE = "${env.IMAGE_REPOSITORY}:${env.BUILD_NUMBER}-${sha}"
                    echo "Profile: ${env.SPRING_PROFILES_ACTIVE}; namespace: ${env.K8S_NAMESPACE}; image: ${env.FULL_IMAGE}"
                }
            }
        }
        stage('Check tools and deployment scripts') {
            steps {
                sh '''
                    set -eu
                    docker --version
                    kubectl --kubeconfig=/dev/null version --client
                    java -version
                    python3 --version
                    curl --version
                    for script_file in k8s/*.sh k8s/uat/*.sh; do [ ! -f "$script_file" ] || bash -n "$script_file"; done
                    python3 k8s/tests/test_deployment.py
                '''
            }
        }
        stage('Check Kubernetes access') {
            steps {
                script {
                    def accessBindings = [file(credentialsId: env.KUBECONFIG_CREDENTIAL_ID, variable: 'KUBECONFIG')]
                    if (env.SPRING_PROFILES_ACTIVE == 'uat') {
                        accessBindings.add(string(credentialsId: 'janmeter-db-password', variable: 'SPRING_DATASOURCE_PASSWORD'))
                        accessBindings.add(string(credentialsId: 'janmeter-jwt-secret', variable: 'JANMETER_JWT_SECRET'))
                    }
                    withCredentials(accessBindings) {
                        sh '''
                            set -eu
                            if [ "$SPRING_PROFILES_ACTIVE" = "uat" ]; then
                                export JENKINS_PROVIDES_APP_SECRETS=true
                            fi
                            bash k8s/verify-jenkins-deploy-access.sh
                        '''
                    }
                }
            }
        }
        stage('Unit tests') {
            steps { sh './gradlew --no-daemon test' }
        }
        stage('Build Docker image') {
            steps { sh 'docker build --pull -t "$FULL_IMAGE" .' }
        }
        stage('Push Docker image') {
            steps {
                script {
                    def registryCredentials = env.SPRING_PROFILES_ACTIVE == 'uat'
                        ? [file(credentialsId: 'gcp-artifact-registry-key', variable: 'GCP_ARTIFACT_REGISTRY_KEY')]
                        : [usernamePassword(credentialsId: 'dockerhub-credentials', usernameVariable: 'DOCKER_USER', passwordVariable: 'DOCKER_TOKEN')]
                    withCredentials(registryCredentials) { sh 'bash k8s/ci-push.sh' }
                }
            }
        }
        stage('Deploy and verify') {
            steps {
                script {
                    def bindings = [file(credentialsId: env.KUBECONFIG_CREDENTIAL_ID, variable: 'KUBECONFIG')]
                    if (env.SPRING_PROFILES_ACTIVE == 'uat') {
                        bindings.add(file(credentialsId: 'gcp-artifact-registry-key', variable: 'GCP_ARTIFACT_REGISTRY_KEY'))
                        bindings.add(string(credentialsId: 'janmeter-db-password', variable: 'SPRING_DATASOURCE_PASSWORD'))
                        bindings.add(string(credentialsId: 'janmeter-jwt-secret', variable: 'JANMETER_JWT_SECRET'))
                    } else {
                        bindings.add(usernamePassword(credentialsId: 'dockerhub-credentials', usernameVariable: 'DOCKER_USER', passwordVariable: 'DOCKER_TOKEN'))
                    }
                    bindings.add(string(credentialsId: 'openai-api-key', variable: 'OPENAI_API_KEY'))
                    withCredentials(bindings) { sh 'bash k8s/ci-deploy.sh' }
                }
            }
        }
    }
    post {
        success { echo 'Deployment and active-profile verification completed successfully.' }
        failure {
            script {
                if (env.KUBECONFIG_CREDENTIAL_ID?.trim()) {
                    try {
                        withCredentials([file(credentialsId: env.KUBECONFIG_CREDENTIAL_ID, variable: 'KUBECONFIG')]) {
                            sh 'bash k8s/collect-diagnostics.sh'
                        }
                    } catch (Exception error) {
                        echo "Unable to collect deployment diagnostics: ${error.message}"
                    }
                }
            }
        }
        always {
            junit(testResults: 'build/test-results/test/*.xml', allowEmptyResults: true)
            archiveArtifacts(artifacts: 'k8s-diagnostics/*.txt', allowEmptyArchive: true)
        }
    }
}
