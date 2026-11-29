"""Offline deployment contract tests. No cluster, registry or network is contacted."""
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

K8S = Path(__file__).resolve().parents[1]
SERVICE = dict(line.split('=', 1) for line in (K8S / 'service.env').read_text().splitlines())['SERVICE_NAME']
FAKE_CLI = r'''#!/usr/bin/env python3
import json, os, sys, time
from pathlib import Path
tool = Path(sys.argv[0]).name
args = sys.argv[1:]
with open(os.environ['FAKE_LOG'], 'a') as log:
    log.write(json.dumps([tool] + args) + '\n')
if tool == 'docker':
    if 'login' in args:
        sys.stdin.read()
        Path(os.environ['DOCKER_CONFIG'], 'config.json').write_text('{"auths":{"test-registry":{}}}')
    sys.exit(0)
if tool == 'curl':
    print('{"status":"UP"}')
    sys.exit(0)
if args[:1] == ['-n']:
    args = args[2:]
if args[:2] == ['auth', 'can-i']:
    request = ' '.join(args[2:])
    if '--subresource=log' in args:
        request = args[2] + ' pods/log'
    elif '--subresource=portforward' in args:
        request = args[2] + ' pods/portforward'
    print('no' if os.environ.get('FAKE_DENY') == request else 'yes')
elif args[:2] == ['config', 'current-context']:
    print('test-uat-context')
elif args[:2] == ['config', 'view']:
    print('https://test-cluster.invalid:6443')
elif args[:2] == ['get', 'nodes']:
    print(json.dumps({'items': [{'metadata': {'name': 'gcp-node-1'}, 'spec': {},
                               'status': {'conditions': [{'type': 'Ready', 'status': 'True'}]}}
                              for _ in range(int(os.environ.get('FAKE_NODE_COUNT', '1')))]}))
elif args[:2] == ['get', 'secret']:
    query = args[-1]
    if query.startswith('go-template='):
        if os.environ.get('FAKE_MISSING_KEY', 'not-a-key') not in query:
            print('present')
    else:
        print('secret/' + args[2])
elif args[:2] == ['get', 'deployment']:
    query = args[-1]
    if 'SPRING_PROFILES_ACTIVE' in query:
        print(os.environ.get('FAKE_ACTUAL_PROFILE', os.environ['DEPLOY_ENVIRONMENT']))
    elif '.image}' in query:
        print(os.environ['FULL_IMAGE'])
    elif '.replicas}' in query:
        print('1')
    elif 'nodeSelector.workload' in query:
        print('application')
    elif 'annotations' in query:
        print('8')
elif args[:2] == ['rollout', 'status']:
    sys.exit(int(os.environ.get('FAKE_ROLLOUT_EXIT', '0')))
elif args[:1] == ['port-forward']:
    if os.environ.get('FAKE_FORWARD_FAIL'):
        print('Unable to open health-check tunnel', flush=True)
        sys.exit(1)
    print('Forwarding from 127.0.0.1:45678 -> 3000', flush=True)
    while True:
        time.sleep(1)
elif args[:1] == ['apply']:
    path = args[args.index('-f') + 1]
    if path == '-':
        sys.stdin.read()
    elif '--dry-run=server' not in args:
        Path(os.environ['FAKE_RENDERED']).write_text(Path(path).read_text())
elif args[:2] == ['create', 'secret']:
    print('apiVersion: v1\nkind: Secret')
'''


class DeploymentContractTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.directory = Path(self.temp.name)
        self.env = os.environ.copy()
        for key in ('K8S_NAMESPACE', 'JANMETER_HEALTH_URL', 'SPRING_PROFILES_ACTIVE'):
            self.env.pop(key, None)
        self.env.update(DEPLOY_ENVIRONMENT='uat', KUBECONFIG='/test-kubeconfig',
                        FULL_IMAGE=f'asia-south1-docker.pkg.dev/janata-meter/janmeter/{SERVICE}:123-abcdef0',
                        FAKE_LOG=str(self.directory / 'commands'), FAKE_RENDERED=str(self.directory / 'runtime.yaml'),
                        GCP_ARTIFACT_REGISTRY_KEY=str(self.directory / 'gcp.json'),
                        OPENAI_API_KEY='offline-test-key', DOCKER_USER='offline-user', DOCKER_TOKEN='offline-token',
                        SPRING_DATASOURCE_PASSWORD='offline-db-secret', JANMETER_JWT_SECRET='offline-jwt-secret')
        self.env['IMAGE'] = self.env['FULL_IMAGE']
        (self.directory / 'gcp.json').write_text('{}')
        for tool in ('kubectl', 'docker', 'curl'):
            path = self.directory / tool
            path.write_text(FAKE_CLI)
            path.chmod(0o700)
        self.env['PATH'] = str(self.directory) + os.pathsep + self.env['PATH']

    def run_script(self, name, **overrides):
        return subprocess.run(['bash', str(K8S / name)], env={**self.env, **overrides},
                              text=True, capture_output=True, timeout=20, cwd=self.directory)

    def commands(self):
        path = self.directory / 'commands'
        return [json.loads(line) for line in path.read_text().splitlines()] if path.exists() else []

    def test_jenkinsfile_avoids_dynamic_environment_assignment(self):
        pipeline = (K8S.parent / 'Jenkinsfile').read_text()
        self.assertNotIn('env[', pipeline)
        for name in ('DEPLOY_ENVIRONMENT', 'SPRING_PROFILES_ACTIVE', 'K8S_NAMESPACE',
                     'KUBECONFIG_CREDENTIAL_ID', 'IMAGE_REPOSITORY'):
            self.assertIn('env.' + name + ' =', pipeline)
        self.assertGreaterEqual(pipeline.count("credentialsId: 'janmeter-db-password'"), 2)
        self.assertGreaterEqual(pipeline.count("credentialsId: 'janmeter-jwt-secret'"), 2)
        self.assertIn('JENKINS_PROVIDES_APP_SECRETS=true', pipeline)

    def test_environment_names_aliases_and_credentials(self):
        for selection, profile in [('dev', 'dev'), ('development', 'dev'), ('uat', 'uat'), ('prod', 'prod'), ('production', 'prod')]:
            with self.subTest(selection=selection):
                result = subprocess.run(['bash', '-c', 'source "$1"; echo "$SPRING_PROFILE|$K8S_NAMESPACE|$KUBECONFIG_CREDENTIAL_ID"',
                                         'test', str(K8S / 'environment.sh')],
                                        env={**self.env, 'DEPLOY_ENVIRONMENT': selection}, text=True, capture_output=True)
                expected = f'{profile}|uat|janmeter-uat-kubeconfig' if profile == 'uat' else f'{profile}|default|janmeter-kubeconfig'
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertEqual(result.stdout.strip(), expected)

    def test_invalid_environment_and_image_are_rejected(self):
        self.assertNotEqual(self.run_script('render-manifests.sh', DEPLOY_ENVIRONMENT='staging').returncode, 0)
        self.assertNotEqual(self.run_script('render-manifests.sh', IMAGE='broken|image').returncode, 0)
        self.assertNotEqual(self.run_script('jenkins-deploy.sh', IMAGE='wrong-registry/app:1').returncode, 0)
        self.assertNotEqual(self.run_script('jenkins-deploy.sh', IMAGE=self.env['IMAGE'].split(':')[0] + ':latest').returncode, 0)
        self.assertEqual(self.commands(), [])

    def test_render_all_environments(self):
        for profile in ('dev', 'uat', 'prod'):
            with self.subTest(profile=profile):
                result = self.run_script('render-manifests.sh', DEPLOY_ENVIRONMENT=profile)
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertIn('value: ' + profile, result.stdout)
                self.assertIn('SPRING_PROFILES_ACTIVE: ' + profile, result.stdout)
                self.assertIn('image: ' + self.env['IMAGE'], result.stdout)
                self.assertNotIn('CONFIG_HASH', result.stdout)
                self.assertNotIn('bootstrap', result.stdout)
                if profile == 'uat':
                    self.assertIn('replicas: 1', result.stdout)
                    self.assertNotIn('kind: HorizontalPodAutoscaler', result.stdout)

    def test_first_deployment_does_not_require_existing_application(self):
        result = self.run_script('verify-jenkins-deploy-access.sh')
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertFalse(any('deployment' in cmd and 'get' in cmd for cmd in self.commands()))

    def test_missing_secret_blocks_before_mutation(self):
        result = self.run_script('ci-deploy.sh', FAKE_MISSING_KEY='SPRING_DATASOURCE_PASSWORD')
        self.assertNotEqual(result.returncode, 0)
        self.assertIn('Missing or empty secret key', result.stderr)
        self.assertFalse(any(('delete' in cmd or cmd[0] == 'docker') and 'auth' not in cmd for cmd in self.commands()))

    def test_missing_jenkins_application_credential_blocks_without_cluster_changes(self):
        result = self.run_script('ci-deploy.sh', SPRING_DATASOURCE_PASSWORD='')
        self.assertNotEqual(result.returncode, 0)
        self.assertIn('janmeter-db-password', result.stderr)
        self.assertEqual(self.commands(), [])

    def test_rbac_denial_blocks_before_mutation(self):
        result = self.run_script('ci-deploy.sh', FAKE_DENY='create pods/portforward')
        self.assertNotEqual(result.returncode, 0)
        self.assertIn('Missing permission: create pods/portforward', result.stderr)
        self.assertFalse(any('apply' in cmd for cmd in self.commands()))

    def test_rbac_subresources_use_explicit_kubectl_syntax(self):
        result = self.run_script('verify-jenkins-deploy-access.sh')
        self.assertEqual(result.returncode, 0, result.stderr)
        commands = self.commands()
        self.assertTrue(any('pods' in cmd and '--subresource=log' in cmd for cmd in commands))
        self.assertTrue(any('pods' in cmd and '--subresource=portforward' in cmd for cmd in commands))

    def test_wrong_application_node_count_blocks(self):
        for count in ('0', '2'):
            result = self.run_script('verify-jenkins-deploy-access.sh', FAKE_NODE_COUNT=count)
            self.assertNotEqual(result.returncode, 0)
            self.assertIn('exactly one node', result.stderr)

    def test_complete_uat_deploy_and_health_verification(self):
        result = self.run_script('ci-deploy.sh')
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        commands = self.commands()
        self.assertTrue(any('--dry-run=server' in cmd for cmd in commands))
        self.assertTrue(any('delete' in cmd and 'hpa' in cmd for cmd in commands))
        self.assertTrue(any('port-forward' in cmd and ':80' in cmd for cmd in commands) if SERVICE == 'janmeter-service'
                        else any('port-forward' in cmd and ':8089' in cmd for cmd in commands))
        self.assertTrue(any(cmd[0] == 'curl' and '127.0.0.1:45678' in cmd[-1] for cmd in commands))
        self.assertIn(self.env['FULL_IMAGE'], Path(self.env['FAKE_RENDERED']).read_text())
        self.assertNotIn('offline-test-key', result.stdout + result.stderr)
        self.assertNotIn('offline-db-secret', result.stdout + result.stderr)
        self.assertNotIn('offline-jwt-secret', result.stdout + result.stderr)
        for cmd in commands:
            if cmd[0] == 'kubectl' and any(verb in cmd for verb in ('apply', 'delete', 'annotate', 'rollout', 'port-forward')):
                self.assertEqual(cmd[1:3], ['-n', 'uat'])

    def test_rollout_failure_stops_before_health_call(self):
        result = self.run_script('jenkins-deploy.sh', FAKE_ROLLOUT_EXIT='1')
        self.assertNotEqual(result.returncode, 0)
        self.assertFalse(any('port-forward' in cmd or cmd[0] == 'curl' for cmd in self.commands()))

    def test_existing_main_dev_prod_rollback_is_preserved(self):
        result = self.run_script('jenkins-deploy.sh', DEPLOY_ENVIRONMENT='prod', FAKE_ROLLOUT_EXIT='1')
        self.assertNotEqual(result.returncode, 0)
        rollback = any('rollout' in cmd and 'undo' in cmd and '--to-revision=8' in cmd for cmd in self.commands())
        self.assertEqual(rollback, SERVICE == 'janmeter-service')

    def test_prod_uses_default_namespace_without_deleting_autoscaler(self):
        result = self.run_script('ci-deploy.sh', DEPLOY_ENVIRONMENT='prod')
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertFalse(any('delete' in cmd and 'auth' not in cmd for cmd in self.commands()))
        self.assertTrue(any('default' in cmd and 'apply' in cmd for cmd in self.commands()))

    def test_wrong_active_profile_is_rejected(self):
        result = self.run_script('verify-rollout.sh', FAKE_ACTUAL_PROFILE='prod')
        self.assertNotEqual(result.returncode, 0)
        self.assertIn('Wrong active profile', result.stderr)

    def test_failed_health_tunnel_does_not_repeat_connection_errors(self):
        result = self.run_script('verify-rollout.sh', FAKE_FORWARD_FAIL='1')
        self.assertNotEqual(result.returncode, 0)
        self.assertIn('Unable to open health-check tunnel', result.stderr)
        self.assertFalse(any(cmd[0] == 'curl' for cmd in self.commands()))


if __name__ == '__main__':
    unittest.main()
