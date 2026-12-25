// SPDX-License-Identifier: Apache-2.0
// Run in the pinned n8n or derived image with --network none. Uses real n8n persistence and execution;
// only the Automation service is fake. All data and credentials are temporary.
const assert = require('node:assert/strict');
const { NodeHelpers } = require('n8n-workflow');
const { spawn, execFile } = require('node:child_process');
const { promisify } = require('node:util');
const { randomUUID } = require('node:crypto');
const { mkdtemp, mkdir, writeFile, rm } = require('node:fs/promises');
const http = require('node:http');
const { tmpdir } = require('node:os');
const { join } = require('node:path');
const { setTimeout: delay } = require('node:timers/promises');
// n8n's editor API serializes execution data with its bundled flatted dependency.
const { parse: parseExecution } = require(require.resolve('flatted', { paths: ['/usr/local/lib/node_modules/n8n'] }));

async function main() {
  const directory = await mkdtemp(join(tmpdir(), 'tatrman-workflow-'));
  const runtimeCommand = process.env.N8N_TEST_PACKAGE_ARCHIVE ? 'n8n' : '/opt/tatrman-entrypoint.sh';
  if (process.env.N8N_TEST_PACKAGE_ARCHIVE) {
    const installation = join(directory, '.n8n', 'nodes');
    await mkdir(installation, { recursive: true });
    await writeFile(join(installation, 'package.json'), JSON.stringify({ private: true }));
    await promisify(execFile)('npm', ['install', '--prefix', installation, '--offline', '--ignore-scripts', '--legacy-peer-deps', '--no-audit', '--no-fund', process.env.N8N_TEST_PACKAGE_ARCHIVE]);
  }
  const calls = [];
  const emitted = [];
  const failures = [];
  let pollPhase = 0;
  const startedAt = '2026-10-23T01:00:00.000Z';
  let runtime;
  let runtimeLog = '';
  let env;
  let ownerCookie;
  const fake = http.createServer(async (req, res) => {
    try {
      const url = new URL(req.url, 'http://fake');
      // What the workflow does with an emitted run: n8n's own HTTP Request node, without the credential.
      if (url.pathname.startsWith('/emitted/')) {
        emitted.push(url.pathname.slice('/emitted/'.length));
        res.setHeader('content-type', 'application/json');
        res.end('{}');
        return;
      }
      if (req.headers.authorization !== 'Bearer local-workflow-token') { res.writeHead(401); res.end(); return; }
      assert.equal(req.method, 'GET', 'The nodes only read');
      calls.push({ method: req.method, path: url.pathname, query: Object.fromEntries(url.searchParams) });
      let result;
      if (url.pathname === '/automation/') result = { deployments: [], recipes: [], programs: [] };
      else if (url.pathname === '/automation/runs') {
        assert.equal(url.searchParams.get('status'), 'closed');
        assert.ok(url.searchParams.get('since'));
        const deployment = url.searchParams.get('deployment');
        assert.equal(deployment, 'poll_fixture');
        const ids = pollPhase ? ['poll-late', 'poll-closed'] : ['poll-closed'];
        result = { runs: ids.map(runId => ({
          runId, deployment, status: 'closed', startedAt, protocolRef: `/automation/runs/${runId}/protocol`,
        })), next: null };
      } else throw new Error(`Unexpected request ${req.method} ${req.url}`);
      res.setHeader('content-type', 'application/json');
      res.end(JSON.stringify(result));
    } catch (error) {
      failures.push(error);
      res.writeHead(500, { 'content-type': 'application/json' });
      res.end(JSON.stringify({ error: { code: 'fake-assertion', message: error.message } }));
    }
  });
  await new Promise(resolve => fake.listen(0, '127.0.0.1', resolve));
  const baseUrl = `http://127.0.0.1:${fake.address().port}`;
  const n8nUrl = 'http://127.0.0.1:5678';
  env = {
    ...process.env, N8N_USER_FOLDER: directory, N8N_ENCRYPTION_KEY: 'ephemeral-local-workflow-key',
    N8N_LISTEN_ADDRESS: '127.0.0.1', N8N_PORT: '5678',
    N8N_WEBHOOK_URL: `${n8nUrl}/`, N8N_SECURE_COOKIE: 'false', N8N_DIAGNOSTICS_ENABLED: 'false',
    N8N_VERSION_NOTIFICATIONS_ENABLED: 'false', N8N_TEMPLATES_ENABLED: 'false', N8N_RUNNERS_MODE: 'external',
    N8N_RUNNERS_AUTH_TOKEN: 'ephemeral-runner-token-no-code-nodes-used',
    N8N_SSRF_ALLOWED_IP_RANGES: '127.0.0.0/8', EXECUTIONS_DATA_SAVE_ON_SUCCESS: 'all',
  };
  async function cli(...args) {
    const child = spawn(runtimeCommand, args, { env, stdio: ['ignore', 'pipe', 'pipe'] });
    let log = '';
    child.stdout.on('data', chunk => { log += chunk; });
    child.stderr.on('data', chunk => { log += chunk; });
    const watchdog = setTimeout(() => child.kill('SIGKILL'), 60_000);
    const code = await new Promise(resolve => child.once('exit', resolve));
    clearTimeout(watchdog);
    assert.equal(code, 0, `n8n ${args[0]} failed:\n${log}`);
  }
  async function until(predicate, description, timeout = 45_000) {
    const deadline = Date.now() + timeout;
    while (Date.now() < deadline) {
      if (failures.length) throw failures[0];
      if (runtime?.exitCode !== null && runtime?.exitCode !== undefined) throw new Error(`n8n exited:\n${runtimeLog}`);
      if (await predicate()) return;
      await delay(100);
    }
    if (ownerCookie) {
      const response = await fetch(`${n8nUrl}/rest/executions`, { headers: { cookie: ownerCookie } });
      const executions = (await response.json()).data?.results ?? [];
      for (const execution of executions.filter(item => item.status === 'error')) {
        const detail = await fetch(`${n8nUrl}/rest/executions/${execution.id}`, { headers: { cookie: ownerCookie } });
        const data = (await detail.json()).data;
        const result = (typeof data?.data === 'string' ? parseExecution(data.data) : data?.data)?.resultData;
        console.error('Workflow failure', JSON.stringify({ id: execution.id, status: execution.status, lastNode: result?.lastNodeExecuted, node: result?.error?.node?.name, message: result?.error?.message, description: result?.error?.description }));
      }
    }
    console.error('Automation calls', JSON.stringify(calls.map(call => ({ method: call.method, path: call.path }))));
    throw new Error(`Timed out: ${description}\n${runtimeLog}`);
  }
  const credentials = { tatrmanAutomationApi: { id: 'local-automation', name: 'Local Automation' } };
  const pollWorkflow = {
    id: 'tatrman-poll-proof', name: 'Tatrman polling proof', active: false, versionId: randomUUID(),
    settings: { executionOrder: 'v1' },
    nodes: [
      { id: randomUUID(), name: 'Trigger', type: '@collite/n8n-nodes-tatrman.tatrmanTrigger', typeVersion: 1, position: [0, 0], credentials,
        parameters: { deployment: 'poll_fixture', since: '2026-10-23T00:00:00Z', pollTimes: { item: [{ mode: 'custom', cronExpression: '* * * * *' }] } } },
      { id: randomUUID(), name: 'Emitted', type: 'n8n-nodes-base.httpRequest', typeVersion: 4.3, position: [200, 0],
        parameters: { method: 'GET', url: `=${baseUrl}/emitted/{{ $json.runId }}` } },
    ],
    connections: { Trigger: { main: [[{ node: 'Emitted', type: 'main', index: 0 }]] } },
  };
  try {
    await writeFile(join(directory, 'credentials.json'), JSON.stringify([{ id: 'local-automation', name: 'Local Automation', type: 'tatrmanAutomationApi', data: { baseUrl, token: 'local-workflow-token' } }]));
    await writeFile(join(directory, 'workflow.json'), JSON.stringify([pollWorkflow]));
    await cli('import:credentials', `--input=${join(directory, 'credentials.json')}`);
    await cli('import:workflow', `--input=${join(directory, 'workflow.json')}`);
    await cli('publish:workflow', `--id=${pollWorkflow.id}`);
    runtime = spawn(runtimeCommand, ['start'], { env, stdio: ['ignore', 'pipe', 'pipe'] });
    runtime.stdout.on('data', chunk => { runtimeLog += chunk; });
    runtime.stderr.on('data', chunk => { runtimeLog += chunk; });
    await until(async () => {
      try { return (await fetch(`${n8nUrl}/healthz/readiness`)).ok; } catch { return false; }
    }, 'workflow activation');
    const setup = await fetch(`${n8nUrl}/rest/owner/setup`, { method: 'POST', headers: { 'content-type': 'application/json' }, body: JSON.stringify({ email: 'runtime@example.test', firstName: 'Runtime', lastName: 'Proof', password: 'LocalRuntimeProof123!' }) });
    assert.equal(setup.status, 200, await setup.text());
    const cookie = setup.headers.getSetCookie().map(value => value.split(';')[0]).join('; ');
    ownerCookie = cookie;
    const types = await fetch(`${n8nUrl}/rest/node-types`, {
      method: 'POST', headers: { cookie, 'content-type': 'application/json' },
      body: JSON.stringify({ nodeInfos: [{ name: '@collite/n8n-nodes-tatrman.tatrmanTrigger', version: 1 }] }),
    });
    assert.equal(types.status, 200, await types.clone().text());
    const descriptions = (await types.json()).data;
    assert.deepEqual(descriptions.map(type => type.name), ['tatrmanTrigger']);
    const [step] = pollWorkflow.nodes;
    assert.equal(NodeHelpers.getNodeParametersIssues(descriptions[0].properties, step, descriptions[0]), null, 'Invalid fixture parameters');
    async function api(path, method = 'GET', body) {
      const response = await fetch(`${n8nUrl}/rest/${path}`, { method, headers: { cookie, 'content-type': 'application/json' }, ...(body ? { body: JSON.stringify(body) } : {}) });
      assert.equal(response.status, 200, await response.clone().text());
      return (await response.json()).data;
    }
    for (const [token, status] of [['wrong-token', 'Error'], ['local-workflow-token', 'OK']]) {
      const tested = await api('credentials/test', 'POST', { credentials: { id: '', name: 'Local test', type: 'tatrmanAutomationApi', data: { baseUrl, token } } });
      assert.equal(tested.status, status);
    }
    await until(() => emitted.includes('poll-closed'), 'first real poll execution', 70_000);
    await delay(1500);
    const saved = await api(`workflows/${pollWorkflow.id}`);
    assert.ok(saved.staticData?.['node:Trigger']?.pollSeen?.['poll-closed'], 'Seen poll run must be persisted before edit');
    saved.nodes[0].notes = 'Edited while active';
    const edited = await api(`workflows/${pollWorkflow.id}`, 'PATCH', { name: 'Edited active poll', nodes: saved.nodes, connections: saved.connections, settings: saved.settings, versionId: saved.versionId });
    assert.notEqual(edited.versionId, saved.activeVersionId, 'The edit must create a new version to republish');
    await api(`workflows/${pollWorkflow.id}/activate`, 'POST', { versionId: edited.versionId });
    pollPhase = 1;
    await until(() => emitted.includes('poll-late'), 'late visible run after active edit/save/republish', 70_000);
    await delay(1500);
    assert.equal(emitted.filter(id => id === 'poll-closed').length, 1, 'Republish must preserve deduplication');
    assert.equal(emitted.filter(id => id === 'poll-late').length, 1, 'Late run is emitted once');
    // Exercise real runtime deactivation through the local owner's authenticated editor API.
    await until(async () => {
      const response = await fetch(`${n8nUrl}/rest/executions`, { headers: { cookie } });
      assert.equal(response.status, 200, await response.clone().text());
      const body = await response.json();
      const successes = body.data.results.filter(execution => execution.status === 'success');
      return successes.some(execution => execution.workflowId === pollWorkflow.id);
    }, 'persisted successful executions');
    const deactivate = await fetch(`${n8nUrl}/rest/workflows/${pollWorkflow.id}/deactivate`, { method: 'POST', headers: { cookie, 'content-type': 'application/json' }, body: '{}' });
    assert.equal(deactivate.status, 200, await deactivate.text());
    console.log('PASS: scoped package ID, credential auth, real poll state across active edit/save/republish and deactivation');
  } catch (error) {
    console.error(runtimeLog);
    throw error;
  } finally {
    if (runtime && runtime.exitCode === null) {
      runtime.kill('SIGTERM');
      const watchdog = setTimeout(() => runtime.kill('SIGKILL'), 10_000);
      await new Promise(resolve => runtime.once('exit', resolve));
      clearTimeout(watchdog);
    }
    await new Promise(resolve => fake.close(resolve));
    await rm(directory, { recursive: true, force: true });
  }
}
main().catch(error => { console.error(error); process.exitCode = 1; });
