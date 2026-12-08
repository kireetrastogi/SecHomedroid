'use strict';
const {test} = require('node:test');
const assert = require('node:assert/strict');
const {createMockServer, CSP} = require('./dashboard-mock/server.cjs');
const sleep = ms => new Promise(resolve => setTimeout(resolve, ms));
// Mock jobs run on timers; poll for the result instead of guessing how long they take on this machine.
async function waitFor(get, ok, ms = 3000) {
  const end = Date.now() + ms; let v;
  do { v = await get(); if (ok(v)) return v; await sleep(10); } while (Date.now() < end);
  return v;
}
async function fixture(t) {
  const logs = [], server = createMockServer({log: s => logs.push(s), delayMs: 15, jobStepMs: 1});
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
  const base = `http://127.0.0.1:${server.address().port}`;
  t.after(() => { server.closeAllConnections(); server.close(); });
  const request = async (route, method = 'GET', body, auth = true) => {
    const res = await fetch(base + '/api/' + route, {method, headers: {...(auth ? {Authorization: 'Bearer demo'} : {}), ...(body === undefined ? {} : {'Content-Type': 'application/json'})}, body: body === undefined ? undefined : JSON.stringify(body)});
    return {status: res.status, data: await res.json(), headers: res.headers};
  };
  async function waitFor(route, ready) {
    const deadline = performance.now() + 5000;
    do {
      const {status, data} = await request(route);
      assert.equal(status, 200, route);
      if (ready(data)) return data;
      await sleep(15);
    } while (performance.now() < deadline);
    assert.fail(`${route} did not reach the expected state`);
  }
  return {base, server, request, logs, waitFor};
}
test('mock serves CSP dashboard/vendor assets, login cookies, and explicit unknown-route errors', async t => {
  const f = await fixture(t);
  const page = await fetch(f.base); assert.equal(page.status, 200); assert.equal(page.headers.get('content-security-policy'), CSP); assert.match(await page.text(), /How to add a page/);
  const font = await fetch(f.base + '/vendor/JetBrainsMono-Regular.woff2'); assert.equal(font.status, 200); assert.equal(font.headers.get('content-type'), 'font/woff2');
  assert.equal((await f.request('status', 'GET', undefined, false)).status, 401);
  assert.equal((await f.request('login', 'POST', {password: 'wrong'}, false)).status, 401);
  const login = await f.request('login', 'POST', {password: 'demo'}, false); assert.equal(login.status, 200);
  const cookie = login.headers.get('set-cookie').split(';')[0];
  assert.equal((await fetch(f.base + '/api/status', {headers: {Cookie: cookie}})).status, 200);
  assert.equal((await f.request('missing')).status, 404); assert.match(f.logs[0], /Unhandled GET \/api\/missing/);
  assert.equal((await fetch(f.base + '/vendor/%2e%2e%2fDashboard.kt')).status, 404);
});
test('mock direct share uses one-use invites and exchanges only browser descriptions', async t => {
  const f = await fixture(t);
  const request = async (action, body, headers = {}, route = `direct-share/${action}`) => {
    const res = await fetch(`${f.base}/api/${route}`, {method: 'POST',
      headers: {'Content-Type': 'application/json', 'X-Homedroid-Request': '1', ...headers}, body: JSON.stringify(body)});
    return {status: res.status, data: await res.json(), headers: res.headers};
  };
  const admin = {Authorization: 'Bearer demo'};
  assert.equal((await request('create', {})).status, 401);
  assert.equal((await request('create', {}, {...admin, Origin: 'https://example.org'})).status, 403);
  assert.equal((await request('create', {}, {...admin, 'Content-Type': 'text/plain'})).status, 400);
  assert.equal((await request('create', {}, admin, 'direct-share/create?token=not-accepted')).status, 400);
  assert.equal((await request('create', {file: 'x'.repeat(65_536)}, admin)).status, 400);
  const created = await request('create', {}, admin);
  assert.equal(created.status, 200);
  assert.equal(created.headers.get('cache-control'), 'no-store');
  assert.match(created.data.room, /^[a-f0-9]{32}$/);
  assert.match(created.data.token, /^[a-f0-9]{64}$/);
  const {room, invite} = created.data;
  const host = {room, token: created.data.token};
  const access = {room, token: invite};
  assert.deepEqual((await request('poll', host)).data, {joined: false, description: null, closed: false});
  assert.equal((await request('poll', access)).status, 404);
  assert.equal((await request('join', access, {'X-Homedroid-Request': ''})).status, 403);
  const joined = await request('join', access);
  assert.equal(joined.status, 200);
  assert.notEqual(joined.data.token, invite);
  const guest = {room, token: joined.data.token};
  assert.equal((await request('join', access)).status, 404);
  const sdp = ['v=0', 'm=application 9 UDP/DTLS/SCTP webrtc-datachannel',
    `a=fingerprint:sha-256 ${Array(32).fill('C4').join(':')}`, ''].join('\r\n');
  const offer = {type: 'offer', sdp}, answer = {type: 'answer', sdp};
  assert.equal((await request('signal', {...guest, description: answer})).status, 409);
  assert.equal((await request('signal', {...host, description: offer, file: 'file upload'})).status, 400);
  assert.equal((await request('signal', {...host, description: offer})).status, 200);
  assert.deepEqual((await request('poll', guest)).data.description, offer);
  assert.equal((await request('poll', host)).data.description, null);
  assert.equal((await request('signal', {...guest, description: answer})).status, 200);
  assert.deepEqual((await request('poll', host)).data.description, answer);
  assert.equal((await request('leave', guest)).status, 200);
  assert.deepEqual((await request('poll', host)).data, {joined: true, description: null, closed: true});
  const {members} = (await f.request('cluster')).data;
  assert.equal((await request('poll', host, admin, `nodes/${members[0].id}/direct-share/poll`)).status, 404);
});
test('mock guest devices only discover active browsers on the sharing origin', async t => {
  const f = await fixture(t);
  async function call(action, body, headers = {}) {
    const response = await fetch(f.base + '/api/direct-share/' + action, {
      method: 'POST', headers: {Origin: f.base, 'Content-Type': 'application/json', 'X-Homedroid-Request': '1', ...headers},
      body: JSON.stringify(body),
    });
    return {status: response.status, data: await response.json()};
  }
  assert.equal((await call('enter', {kind: 'computer'}, {Origin: 'http://alien.test'})).status, 403);
  const first = (await call('enter', {kind: 'computer'})).data;
  const second = (await call('enter', {kind: 'phone'})).data;
  const observed = await call('devices', first);
  assert.deepEqual(observed.data.peers, [{id: second.device, kind: 'phone', busy: false}]);
  const host = (await call('connect', {...first, peer: second.device})).data;
  const guest = (await call('devices', second)).data.connection;
  assert.equal(host.host, true);
  assert.equal(guest.host, false);
  assert.equal(guest.room, host.room);
  assert.notEqual(guest.token, host.token);
  assert.equal((await call('depart', first)).status, 200);
  assert.deepEqual((await call('devices', second)).data, {peers: [], connection: null});
});

test('mock serves bundled module logo PNGs on the dashboard origin', async t => {
  const f = await fixture(t);
  const response = await fetch(f.base + '/module-icons/jellyfin.png');
  assert.equal(response.status, 200);
  assert.equal(response.headers.get('content-type'), 'image/png');
  assert.equal(Buffer.from(await response.arrayBuffer()).subarray(0, 8).toString('hex'), '89504e470d0a1a0a');
  assert.equal((await fetch(f.base + '/module-icons/missing.png')).status, 404);
  assert.equal((await fetch(f.base + '/module-icons/%2e%2e%2fapps.json')).status, 404);
});
test('mock reads every dashboard page with Kotlin-shaped fixtures and independent phones', async t => {
  const f = await fixture(t);
  for (const route of ['status', 'overview', 'settings', 'modules', 'deploys', 'services', 'job', 'files', 'files/media', 'files/transfers', 'ssh/keys', 'ssh/sessions', 'ssh/history', 'ai', 'ai/routines', 'ai/briefs', 'network', 'network/enabled', 'camera', 'camera/audio', 'cluster', 'wol', 'battery-guard', 'update', 'tailscale']) {
    const r = await f.request(route); assert.equal(r.status, 200, route); assert.ok(r.data, route);
  }
  const overview = (await f.request('overview')).data;
  assert.ok(overview.status.metrics.rxBps >= 0); assert.equal(typeof overview.status.metrics.cpu, 'number');
  assert.ok(overview.modules.apps.some(a => a.installed));
  const {members} = (await f.request('cluster')).data;
  const remote = `nodes/${members[0].id}/`;
  assert.equal((await f.request(remote + 'settings', 'POST', {sshPort: 2223})).status, 200);
  assert.equal((await f.request(remote + 'settings')).data.sshPort, 2223);
  assert.equal((await f.request('settings')).data.sshPort, 8022);
  assert.equal((await f.request(`nodes/${members[1].id}/status`)).status, 502);
});
test('mock validates and persists SSH/DNS settings, including server errors and password sessions', async t => {
  const f = await fixture(t);
  for (const sshPort of [22, 8800, 8080, 8801, 70000, 2222.5]) assert.equal((await f.request('settings', 'POST', {sshPort})).status, 400);
  assert.equal((await f.request('settings', 'POST', {appsDns: 'not-an-ip'})).status, 400);
  assert.equal((await f.request('settings', 'POST', {sshPort: 2222, appsDns: '1.1.1.1, 9.9.9.9'})).status, 200);
  const settings = (await f.request('settings')).data; assert.equal(settings.sshPort, 2222); assert.equal(settings.appsDns, '1.1.1.1, 9.9.9.9');
  assert.equal((await f.request('modules')).data.core.find(x => x.id === 'ssh').port, 2222);
  await f.request('settings', 'POST', {appsDns: ''}); assert.equal((await f.request('settings')).data.appsDns, '');
  assert.equal((await f.request('settings', 'POST', {password: 'new-demo-password', currentPassword: 'wrong'})).status, 403);
  const changed = await f.request('settings', 'POST', {password: 'new-demo-password', currentPassword: 'demo'}); assert.equal(changed.status, 200); assert.ok(changed.headers.get('set-cookie'));
  assert.equal((await f.request('status')).status, 401);
});

test('the Paper server settings and version picker follow the Minecraft module', async t => {
  const f = await fixture(t);
  // While the EULA is unaccepted the run script exits, so the card shows the crash loop.
  let mc = (await f.request('modules')).data.apps.find(a => a.id === 'minecraft');
  assert.equal(mc.state, 'backoff');
  assert.equal(mc.server.eula, false);
  assert.equal(mc.server.javaMajor, 25);
  assert.equal(mc.server.hasWorld, false);
  assert.ok(mc.notice.includes('EULA'));
  assert.equal((await f.request('modules/minecraft/server')).data.memoryMb, 1024);
  const versions = await f.request('modules/minecraft/versions');
  assert.equal(versions.status, 200);
  assert.equal(versions.data.currentVersion, '26.3');
  assert.equal(versions.data.javaMajor, 25);
  assert.ok(versions.data.versions.includes('1.21.4'));
  assert.ok(versions.data.versions.includes('1.17.1'));
  // Out-of-range and wrong-typed values are refused, like MinecraftCore.parsePatch/apply.
  assert.equal((await f.request('modules/minecraft/server', 'POST', {memoryMb: 4096})).status, 400);
  assert.equal((await f.request('modules/minecraft/server', 'POST', {memoryMb: '1024'})).status, 400);
  assert.equal((await f.request('modules/minecraft/server', 'POST', {players: 0})).status, 400);
  assert.equal((await f.request('modules/minecraft/server', 'POST', {players: 5.5})).status, 400);
  assert.equal((await f.request('modules/minecraft/server', 'POST', {acceptEula: 'yes'})).status, 400);
  assert.equal((await f.request('modules/minecraft/server', 'POST', {motd: 'x'.repeat(60)})).status, 400);
  assert.equal((await f.request('modules/minecraft/version', 'POST', {version: '1.16.5'})).status, 400);
  assert.equal((await f.request('modules/minecraft/version', 'POST', {version: '26.3-rc-3'})).status, 400);
  // Accepting only the EULA does not ask for a restart; the supervisor starts the server on its own.
  const accepted = await f.request('modules/minecraft/server', 'POST', {acceptEula: true});
  assert.equal(accepted.status, 200);
  assert.equal(accepted.data.eula, true);
  assert.equal(accepted.data.restart, false);
  // Saving settings while running reports a needed restart.
  const saved = await f.request('modules/minecraft/server', 'POST', {memoryMb: 1536, players: 12, onlineMode: false, motd: '  A12 world  '});
  assert.equal(saved.status, 200);
  assert.equal(saved.data.eula, true);
  assert.equal(saved.data.memoryMb, 1536);
  assert.equal(saved.data.players, 12);
  assert.equal(saved.data.onlineMode, false);
  assert.equal(saved.data.motd, 'A12 world');
  assert.equal(saved.data.restart, true);
  mc = (await f.request('modules')).data.apps.find(a => a.id === 'minecraft');
  assert.equal(mc.state, 'running');
  assert.equal(mc.server.eula, true);
  assert.equal(mc.notice, undefined);
  // Switching Paper versions runs as a job and updates version + javaMajor without dropping settings.
  const sw = await f.request('modules/minecraft/version', 'POST', {version: '1.21.4'});
  assert.equal(sw.status, 200);
  assert.equal(sw.data.job, true);
  await f.waitFor('job', j => !j.running);
  mc = (await f.request('modules')).data.apps.find(a => a.id === 'minecraft');
  assert.equal(mc.server.version, '1.21.4-100');
  assert.equal(mc.server.javaMajor, 21);
  assert.equal(mc.server.memoryMb, 1536);
  // Without the module there is nothing to configure; removal finishes as a job.
  await f.request('modules/minecraft/remove', 'POST', {deleteData: true});
  await f.waitFor('modules', d => !d.apps.find(a => a.id === 'minecraft')?.installed);
  assert.equal((await f.request('modules/minecraft/server')).status, 404);
  assert.equal((await f.request('modules/minecraft/versions')).status, 404);
  assert.equal((await f.request('modules/minecraft/version', 'POST', {version: '26.3'})).status, 404);
});

test('Mosquitto keeps its connection credentials out of polled status', async t => {
  const f = await fixture(t);
  const route = 'modules/mosquitto/connection';
  assert.equal((await f.request(route, 'GET', undefined, false)).status, 401);
  assert.equal((await f.request(route)).status, 404);
  assert.equal((await f.request('modules/mosquitto/install', 'POST')).status, 200);
  await f.waitFor('job', data => !data.running);
  const broker = (await f.request('modules')).data.apps.find(a => a.id === 'mosquitto');
  assert.equal(broker.hasConnection, true);
  assert.equal(broker.openable, false);
  assert.equal(broker.password, undefined);
  const connection = await f.request(route);
  assert.equal(connection.status, 200);
  assert.equal(connection.headers.get('cache-control'), 'no-store');
  assert.deepEqual(connection.data, {port: 18830, username: 'homedroid', password: 'mock-default-password'});
});
test('module update shares the install progress job and rejects overlapping work', async t => {
  const f = await fixture(t);
  assert.equal((await f.request('modules/jellyfin/update', 'POST')).status, 200);
  const started = (await f.request('job')).data; assert.equal(started.running, true); assert.match(started.title, /Updating Jellyfin/);
  assert.equal((await f.request('modules/jellyfin/update', 'POST')).status, 409);
  const finished = await f.waitFor('job', data => !data.running);
  assert.ok(finished.log.includes('Done'));
  assert.ok(f.server.state.self.apps.find(a => a.def.id === 'jellyfin').updatedAt);
  assert.equal(f.server.state.self.apps.find(a => a.def.id === 'jellyfin').update.status, 'current');
  assert.equal((await f.request('modules/immich/update', 'POST')).status, 409);
});
test('module check-updates and update-all update only eligible outdated apps sequentially', async t => {
  const f = await fixture(t);
  const before = (await f.request('modules')).data;
  const byId = id => before.apps.find(a => a.id === id);
  assert.equal(byId('jellyfin').update.status, 'outdated');
  assert.equal(byId('qbittorrent').update.status, 'current');
  assert.equal(byId('adguard').update.status, 'outdated');
  assert.equal(byId('homeassistant').update.status, 'error');
  assert.equal(before.updateChecking, false);

  const batch = await f.request('modules/update-all', 'POST', {});
  assert.equal(batch.status, 200);
  assert.deepEqual(batch.data.ids, ['jellyfin', 'adguard']);
  assert.equal((await f.request('modules/update-all', 'POST', {})).status, 409);
  assert.equal((await f.request('modules/check-updates', 'POST')).status, 409);
  const after = await f.waitFor('modules', data => !data.job.running);
  assert.ok(after.job.log.some(l => l.includes('Updating (1/2): Jellyfin')));
  assert.ok(after.job.log.some(l => l.includes('Updating (2/2): AdGuard Home')));
  assert.equal(after.apps.find(a => a.id === 'jellyfin').update.status, 'current');
  assert.equal(after.apps.find(a => a.id === 'adguard').update.status, 'current');
  assert.equal(after.apps.find(a => a.id === 'homeassistant').update.status, 'error');
  assert.equal((await f.request('modules/update-all', 'POST', {})).status, 409);

  const check = await f.request('modules/check-updates', 'POST');
  assert.equal(check.status, 200);
  assert.equal(check.data.updateChecking, true);
  const rechecked = await f.waitFor('modules', data => !data.updateChecking);
  assert.equal(rechecked.apps.find(a => a.id === 'homeassistant').update.status, 'outdated');
});
test('mock file upload, collision, move, cross-phone transfer, download and delete mutate memory', async t => {
  const f = await fixture(t), headers = {Authorization: 'Bearer demo'};
  await f.request('files/home/mkdir?path=demo', 'POST');
  const put = () => fetch(f.base + '/api/files/home?path=demo/readme.txt', {method: 'PUT', headers, body: 'hello from upload'});
  assert.equal((await put()).status, 201); assert.equal((await put()).status, 409);
  const dl = await fetch(f.base + '/api/files/home/download?path=demo/readme.txt', {headers}); assert.equal(await dl.text(), 'hello from upload');
  await f.request('files/home/move?path=demo/readme.txt', 'POST', {to: 'demo/renamed.txt'});
  const peer = f.server.state.members[0];
  const copy = await f.request(`nodes/${peer.id}/files/home/fetch?path=copy.txt`, 'POST', {from: f.server.state.self.id, root: 'home', path: 'demo/renamed.txt', move: false}); assert.equal(copy.status, 200);
  assert.equal((await waitFor(async () => (await f.request(`nodes/${peer.id}/files/transfers`)).data, d => d[0]?.state === 'done'))[0].state, 'done');
  const zip = await fetch(f.base + '/api/files/home/download?path=demo', {headers}); assert.equal(zip.headers.get('content-type'), 'application/zip'); assert.equal(Buffer.from(await zip.arrayBuffer()).readUInt32LE(), 0x04034b50);
  assert.equal((await f.request('files/home?path=demo/renamed.txt', 'DELETE')).status, 200);
  assert.equal((await f.request('files/home?path=demo')).data.entries.length, 0);
});
test('mock camera provides decodable media, state transitions, audio chunks and saved preferences', async t => {
  const f = await fixture(t);
  await f.request('camera/settings', 'POST', {id: '0', rotation: 180, fps: 10});
  assert.equal((await f.request('camera')).data.cameras[0].settings.rotation, 180);
  await f.request('camera/live/start', 'POST', {id: '0'});
  const frame = await fetch(f.base + '/api/camera/live/frame', {headers: {Authorization: 'Bearer demo'}});
  assert.equal(frame.status, 200); assert.equal(frame.headers.get('x-frame'), '1'); assert.equal(Buffer.from(await frame.arrayBuffer()).subarray(1, 4).toString(), 'PNG');
  await f.request('camera/photo', 'POST', {id: '0'});
  const c = await waitFor(async () => (await f.request('camera')).data, d => d.files.length >= 4); assert.equal(c.files.length, 4);
  await f.request('camera/microphone/start', 'POST', {record: true});
  assert.equal((await f.request('camera/audio')).data.running, true);
  await f.request('camera/microphone/stop', 'POST'); assert.equal((await f.request('camera')).data.files.length, 5);
});
test('mock network jobs, AI streaming/downloads/routines and deployments complete', async t => {
  const f = await fixture(t);
  const {waitFor} = f;
  assert.equal((await f.request('network/run/http', 'POST', {url: 'https://example.com'})).status, 200);
  const http = await waitFor('network', data => data.jobs[0]?.result);
  assert.equal(http.jobs[0].result.Status, 200);
  assert.equal((await f.request('network/run/ping', 'POST', {host: 'denied'})).status, 200);
  const ping = await waitFor('network', data => data.jobs.some(j => j.kind === 'ping' && !j.running));
  assert.equal(ping.jobs.find(j => j.kind === 'ping').tcpFallback, true);
  const ai = (await f.request('ai')).data;
  const chat = await fetch(f.base + '/api/ai/chat', {method: 'POST', headers: {Authorization: 'Bearer demo', 'Content-Type': 'application/json'}, body: JSON.stringify({model: ai.models[0].id, messages: [{role: 'user', content: 'Hello'}]})});
  assert.equal(chat.headers.get('content-type'), 'text/event-stream'); assert.match(await chat.text(), /data: \[DONE\]/);
  assert.equal((await f.request('ai/download', 'POST', {id: 'qwen2.5-0.5b'})).status, 200);
  await waitFor('ai', data => data.download.state === 'done');
  const id = (await f.request('ai/routines')).data.routines[0].id;
  const previousBrief = (await f.request('ai/briefs')).data[0]?.id;
  assert.equal((await f.request(`ai/routines/${id}/run`, 'POST')).status, 200);
  const briefs = await waitFor('ai/briefs', data => data[0] && data[0].id !== previousBrief);
  assert.match(briefs[0].text, /Demo brief/);
  assert.equal((await f.request('deploys', 'POST', {name: 'test', repo: 'https://example.com/test', port: 3300, runtime: 'node', env: {}})).status, 200);
  await waitFor('deploys', data => data.find(d => d.id === 'test')?.commit);
});
test('mock refuses to delete a library without the typed confirmation word', async t => {
  const f = await fixture(t);
  for (const [action, body] of [['remove', {deleteData: true, deleteLibrary: true}], ['clear', {deleteLibrary: true}],
    ['remove', {deleteLibrary: true, confirmLibrary: 'yes'}], ['clear', {deleteLibrary: true, confirmLibrary: ''}]]) {
    const r = await f.request(`modules/jellyfin/${action}`, 'POST', body);
    assert.equal(r.status, 400, `${action} ${JSON.stringify(body)}`); assert.match(r.data.error, /Type "delete"/);
  }
  assert.equal((await f.request('job')).data.running, false);
  assert.equal((await f.request('modules/jellyfin/clear', 'POST', {deleteLibrary: true, confirmLibrary: ' Delete '})).status, 200);
});
test('mock includes Vaultwarden and supports installing, running, notice and logs', async t => {
  const f = await fixture(t);
  const before = (await f.request('modules')).data.apps.find(a => a.id === 'vaultwarden');
  assert.ok(before);
  assert.equal(before.installed, false);
  assert.equal(before.port, 8000);
  assert.equal(before.openable, false);
  assert.ok(before.resources?.ram);
  assert.equal((await f.request('modules/vaultwarden/install', 'POST')).status, 200);
  await f.waitFor('job', data => !data.running);
  const after = (await f.request('modules')).data.apps.find(a => a.id === 'vaultwarden');
  assert.equal(after.installed, true);
  assert.ok(['starting', 'running'].includes(after.state));
  assert.match(after.notice, /HTTPS required/);
  assert.match(after.notice, /\/var\/lib\/vaultwarden\/\.admin-token/);
  assert.doesNotMatch(after.notice, /VwDemoToken/);
  const logs = await f.request('services/vaultwarden/logs');
  assert.equal(logs.status, 200);
  assert.ok(logs.data.lines.some(l => l.includes('vaultwarden')));
});

test('API tokens: made and revoked from a browser session, shown once, scoped, and never able to make more', async t => {
  const f = await fixture(t);
  const login = await f.request('login', 'POST', {password: 'demo'}, false);
  const cookie = login.headers.get('set-cookie').split(';')[0];
  const call = async (route, {method = 'GET', body, auth = {Cookie: cookie}} = {}) => {
    const res = await fetch(f.base + '/api/' + route, {method, headers: {...auth, 'X-Homedroid-Request': '1', ...(body ? {'Content-Type': 'application/json'} : {})}, body: body && JSON.stringify(body)});
    return {status: res.status, data: await res.json()};
  };
  assert.deepEqual((await call('tokens')).data.tokens, []);
  assert.equal((await call('tokens', {method: 'POST', body: {name: '', scope: 'read'}})).status, 400);
  assert.equal((await call('tokens', {method: 'POST', body: {name: 'x', scope: 'root'}})).status, 400);

  const made = await call('tokens', {method: 'POST', body: {name: 'grafana', scope: 'read', days: 30}});
  assert.equal(made.status, 200);
  assert.match(made.data.token, /^hdt_[A-Za-z0-9_-]{43}$/);
  const [listed] = made.data.tokens;
  assert.equal(listed.name, 'grafana'); assert.equal(listed.scope, 'read'); assert.ok(listed.expires > listed.created);
  assert.ok(!JSON.stringify((await call('tokens')).data).includes(made.data.token), 'never listed again');

  const read = {Authorization: 'Bearer ' + made.data.token};
  assert.equal((await call('status', {auth: read})).status, 200, 'a read token reads');
  assert.equal((await call('services/jellyfin/restart', {method: 'POST', auth: read})).status, 403, 'but changes nothing');
  assert.equal((await call('tokens', {auth: read})).status, 403);
  const admin = await call('tokens', {method: 'POST', body: {name: 'deploy bot', scope: 'admin', days: 0}});
  assert.equal(admin.data.tokens.find(x => x.name === 'deploy bot').expires, 0, 'never expires');
  const adminAuth = {Authorization: 'Bearer ' + admin.data.token};
  assert.equal((await call('tokens', {method: 'POST', body: {name: 'more', scope: 'admin'}, auth: adminAuth})).status, 403, "a token can't make tokens");
  assert.ok((await call('tokens')).data.tokens.find(x => x.name === 'grafana').lastUsed > 0, 'last use is shown');

  const left = await call(`tokens/${listed.id}`, {method: 'DELETE'});
  assert.deepEqual(left.data.tokens.map(x => x.name), ['deploy bot']);
  assert.equal((await call('status', {auth: read})).status, 401, 'a revoked token stops working');
  assert.equal((await call('tokens/nope', {method: 'DELETE'})).status, 404);
});

test('the dashboard shows API tokens in Settings: made once, copied, revoked', () => {
  const html = require('node:fs').readFileSync('app/src/main/assets/dashboard.html', 'utf8');
  assert.match(html, /<h2>API tokens<\/h2>[\s\S]*id="apiTokenForm"/);
  assert.match(html, /<option value="read">Read only<\/option><option value="admin">/);
  assert.match(html, /api\('tokens', \{local: true\}\)/, 'always this phone: tokens are managed where you are logged in');
  assert.match(html, /copyLine\(r\.token, 'Token copied'\)/, 'the new token is offered once to copy');
  assert.match(html, /async revokeApiToken\(b\) \{[\s\S]*?danger: true[\s\S]*?method: 'DELETE'/, 'revoking asks first');
  assert.match(html, /function renderSettings\(\) \{\r?\n  renderUpdate\(\);\r?\n  renderApiTokens\(\);/);
});

test('notifications: the inbox, marking read, rules that keep security events on, and test sends', async t => {
  const f = await fixture(t);
  const n = (await f.request('notify')).data;
  assert.ok(n.items.length >= 3); assert.ok(n.unread > 0);
  assert.deepEqual(Object.keys(n.settings.channels), ['phone', 'ntfy', 'telegram', 'webhook']);
  assert.ok(n.types.some(x => x.security));
  const one = n.items.find(i => !i.read);
  const after = (await f.request('notify/read', 'POST', {ids: [one.id]})).data;
  assert.equal(after.unread, n.unread - 1);
  assert.equal((await f.request('notify/read', 'POST', {})).data.unread, 0);

  assert.equal((await f.request('notify/settings', 'POST', {muted: ['device.paired']})).status, 400, "security events can't be muted");
  assert.equal((await f.request('notify/settings', 'POST', {quietStart: 60, quietEnd: null})).status, 400, 'both ends or neither');
  assert.equal((await f.request('notify/settings', 'POST', {channels: {webhook: {enabled: true}}, webhookUrl: ''})).status, 400);
  const saved = (await f.request('notify/settings', 'POST', {muted: ['battery.hot'], quietStart: null, quietEnd: null,
    channels: {webhook: {enabled: true, min: 'critical'}}, webhookUrl: 'https://hooks.example/h', webhookSecret: 's3cret'})).data;
  assert.deepEqual(saved.settings.muted, ['battery.hot']);
  assert.equal(saved.settings.quietStart, null);
  assert.deepEqual(saved.settings.channels.webhook, {enabled: true, min: 'critical'});
  assert.equal(saved.settings.hasWebhookSecret, true);
  assert.ok(!JSON.stringify(saved).includes('s3cret'), 'the secret is never sent back');

  assert.equal((await f.request('notify/test', 'POST', {channel: 'webhook'})).status, 200);
  assert.equal((await f.request('notify/test', 'POST', {channel: 'telegram'})).status, 409, 'not set up yet');
  assert.equal((await f.request('notify/clear', 'POST', {})).data.items.length, 0);
});

test('the mock lists the same notification events as NotifyCore', () => {
  const kt = require('node:fs').readFileSync('app/src/main/java/dev/homedroid/NotifyCore.kt', 'utf8');
  const ids = [...kt.matchAll(/EventType\("([a-z.]+)", "([^"]+)", Severity\.([A-Z]+)(, security = true)?/g)]
    .filter(m => m[1] !== 'notify.test').map(m => ({id: m[1], label: m[2], severity: m[3].toLowerCase(), security: !!m[4]}));
  assert.ok(ids.length >= 9);
  assert.deepEqual(require('./dashboard-mock/fixtures.cjs').NOTIFY_TYPES, ids);
});

test('the dashboard has a Notifications page with an unread dot, channels and rules', () => {
  const html = require('node:fs').readFileSync('app/src/main/assets/dashboard.html', 'utf8');
  assert.match(html, /<a title="Notifications" href="#notify" data-tab="notify">[\s\S]*?data-notifydot/);
  assert.match(html, /<section data-view="notify" class="hidden">[\s\S]*?id="notifyInbox"[\s\S]*?id="notifyChannels"[\s\S]*?id="notifyRules"/);
  assert.match(html, /registerPage\('notify', renderNotify, 30000\)/);
  assert.match(html, /api\('ai\/routines\/settings', \{local: true, method: 'POST', body: rt\}\)/, 'ntfy and Telegram stay shared with AI briefs');
  assert.match(html, /\$\{t\.security \? 'disabled' : ''\}/, "security events can't be switched off in the page either");
});

test('HTTPS: the root certificate to download, its fingerprint, and HTTPS only refused from plain HTTP', async t => {
  const f = await fixture(t);
  const h = (await f.request('https')).data;
  assert.equal(h.port, 8843); assert.equal(h.secure, false); assert.equal(h.httpsOnly, false);
  assert.match(h.root.fingerprint, /^([0-9A-F]{2}:){31}[0-9A-F]{2}$/);
  assert.ok(h.server.names.includes('localhost'));
  const crt = await fetch(f.base + '/ca.crt');
  assert.equal(crt.status, 200, 'public: no login needed to download it');
  assert.equal(crt.headers.get('content-type'), 'application/x-x509-ca-cert');
  const der = Buffer.from(await crt.arrayBuffer());
  const crypto = require('node:crypto');
  assert.equal(crypto.createHash('sha256').update(der).digest('hex').toUpperCase().match(/../g).join(':'), h.root.fingerprint, 'the file is the one fingerprinted');
  const pem = await (await fetch(f.base + '/ca.pem')).text();
  assert.equal(new crypto.X509Certificate(pem).fingerprint256, h.root.fingerprint);
  const on = await f.request('https', 'POST', {httpsOnly: true});
  assert.equal(on.status, 409, 'not from a plain HTTP page'); assert.match(on.data.error, /over HTTPS first/);
});

test('the dashboard explains HTTPS in Settings, with install steps for each system', () => {
  const html = require('node:fs').readFileSync('app/src/main/assets/dashboard.html', 'utf8');
  assert.match(html, /<h2>Secure connection \(HTTPS\)<\/h2>[\s\S]*?id="httpsBox"/);
  assert.match(html, /function renderSettings\(\) \{\r?\n  renderUpdate\(\);\r?\n  renderApiTokens\(\);\r?\n  renderHttps\(\);/);
  for (const os of ['Windows', 'macOS', 'iPhone and iPad', 'Android', 'Linux', 'Firefox (any system)']) assert.ok(html.includes(`['${os}', `), os);
  assert.match(html, /href="\/ca\.crt" download/); assert.match(html, /href="\/ca\.pem" download/);
  // Saved from the page's own fetch: Chrome won't download a link from a page whose certificate it doesn't trust yet.
  assert.equal((html.match(/data-ca-download>/g) || []).length, 2);
  assert.match(html, /\$\$\('#httpsBox \[data-ca-download\]'\)\.forEach\(a => a\.onclick = saveCaFile\)/);
  assert.match(html, /async function saveCaFile\(e\) \{[\s\S]*?fetch\(a\.getAttribute\('href'\)[\s\S]*?URL\.createObjectURL[\s\S]*?save\.download = a\.getAttribute\('download'\)/);
  assert.match(html, /\$\{h\.secure \|\| h\.httpsOnly \? '' : 'disabled'\}/, 'HTTPS only can only be switched on from an HTTPS page');
});

test('Home Assistant is served by the login gate, so it opens over HTTPS too', () => {
  const catalog = JSON.parse(require('node:fs').readFileSync('app/src/main/assets/apps.json', 'utf8'));
  const ha = catalog.find(a => a.id === 'homeassistant');
  assert.equal(ha.port, 8123);
  assert.equal(ha.gate.internalPort, 18123);
  // The companion app's own login and API pass without a dashboard session; setup (onboarding) does not.
  for (const p of ['/auth/', '/api/websocket', '/api/webhook/']) assert.ok(ha.gate.open.includes(p), p);
  assert.ok(!ha.gate.open.some(p => p === '/' || p === '/api/' || p.startsWith('/api/onboarding') || p.startsWith('/onboarding')));
  const run = ha.run.join('\n');
  // 2026.12+ keeps its HTTP settings in .storage/http and reads the YAML only once, so both are set.
  assert.match(run, /"server_host": \["127\.0\.0\.1"\], "server_port": 18123/);
  assert.match(run, /os\.path\.join\(d, "\.storage", "http"\)/);
  // The gate adds X-Forwarded-For: Home Assistant trusts it (and keeps any proxy of the user's) or answers 400.
  assert.match(run, /ours = "\\nhttp:\\n  server_host: 127\.0\.0\.1\\n  server_port: 18123\\n  use_x_forwarded_for: true\\n  trusted_proxies:\\n    - 127\.0\.0\.1\\n"/);
  assert.match(run, /c\["trusted_proxies"\] = proxies \+ \["127\.0\.0\.1"\]/);
  assert.match(run, /exec \/opt\/homeassistant\/bin\/hass --config \/var\/lib\/homeassistant$/);
});

test('Open links use https:// only for apps whose port answers it, and only when the page itself is HTTPS', async t => {
  const f = await fixture(t);
  const apps = (await f.request('modules')).data.apps;
  assert.equal(apps.find(a => a.id === 'syncthing').https, true, 'behind a login gate that also speaks TLS');
  assert.equal(apps.find(a => a.id === 'jellyfin').https, false, 'plain HTTP only');
  // appUrl as the dashboard defines it, run with a stand-in location.
  const html = require('node:fs').readFileSync('app/src/main/assets/dashboard.html', 'utf8');
  const src = /const appUrl = \(port, https = false\) => \{[^\n]*\};/.exec(html)[0];
  const make = protocol => new Function('location', 'node', 'hostFor', src + '; return appUrl;')({protocol}, null, () => '192.168.1.82');
  assert.equal(make('https:')(8384, true), 'https://192.168.1.82:8384');
  assert.equal(make('https:')(8096, false), 'http://192.168.1.82:8096', 'the cause of ERR_SSL_PROTOCOL_ERROR: https:// to a plain port');
  assert.equal(make('http:')(8384, true), 'http://192.168.1.82:8384');
  assert.match(html, /href="\$\{appUrl\(x\.port, x\.https\)\}"/);
  assert.match(html, /href="\$\{appUrl\(o\.port, o\.https\)\}"/);
});

test('the Cloudflare solver module can be turned on and off like the other built-in modules', async t => {
  const f = await fixture(t);
  const find = async () => (await f.request('modules')).data.core.find(m => m.id === 'solver');
  const before = await find();
  assert.ok(before, 'the module is listed');
  assert.equal(before.kind, 'core');
  assert.equal(before.port, 0, 'nothing to open: it only listens on the phone');
  assert.equal(before.enabled, false);
  assert.equal(before.state, 'stopped');
  assert.equal((await f.request('modules/solver/enable', 'POST', {})).status, 200);
  const on = await find();
  assert.equal(on.enabled, true);
  assert.equal(on.state, 'running');
  assert.equal((await f.request('modules/solver/disable', 'POST', {})).status, 200);
  assert.equal((await find()).state, 'stopped');
  assert.equal((await f.request('modules/solver/install', 'POST', {})).status, 400, 'a built-in module can only be turned on or off');
});

test('the Cloudflare solver has its own log for the Logs button', async t => {
  const f = await fixture(t);
  assert.deepEqual((await f.request('services/solver/logs')).data.lines, [], 'nothing while it is off');
  await f.request('modules/solver/enable', 'POST', {});
  const lines = (await f.request('services/solver/logs')).data.lines;
  assert.ok(lines.some(l => /Listening on 127\.0\.0\.1:8191/.test(l)));
  assert.ok(lines.some(l => /answered in \d+ ms/.test(l)));
});

test('two-factor login: set up with a code, then the code at login; recovery codes once each; only from a browser', async t => {
  const f = await fixture(t);
  const browser = {cookie: ''};
  const call = async (route, method = 'GET', body) => {
    const res = await fetch(f.base + '/api/' + route, {method, headers: {'X-Homedroid-Request': '1', ...(browser.cookie ? {Cookie: browser.cookie} : {}), ...(body === undefined ? {} : {'Content-Type': 'application/json'})}, body: body === undefined ? undefined : JSON.stringify(body)});
    const set = res.headers.get('set-cookie'); if (set) browser.cookie = set.split(';')[0];
    return {status: res.status, data: await res.json()};
  };
  // API tokens are refused on the phone (ApiTokensCoreTest); the mock takes "Bearer demo" as a browser.
  assert.equal((await call('login', 'POST', {password: 'demo'})).status, 200, 'off: the password alone');
  assert.deepEqual((await call('twofactor')).data, {enabled: false, recoveryLeft: 0});
  const setup = (await call('twofactor/start', 'POST')).data;
  assert.match(setup.uri, /^otpauth:\/\/totp\/Homedroid:.+\?secret=[A-Z2-7]+&issuer=Homedroid/);
  assert.equal((await call('twofactor/confirm', 'POST', {code: '000000'})).status, 400, 'a wrong first code turns nothing on');
  const on = await call('twofactor/confirm', 'POST', {code: '123456'});
  assert.equal(on.status, 200); assert.equal(on.data.recoveryCodes.length, 10);
  assert.equal((await call('twofactor')).status, 200, 'this browser got a new session');
  const old = browser.cookie; browser.cookie = '';
  const half = await call('login', 'POST', {password: 'demo'});
  assert.equal(half.status, 401); assert.equal(half.data.needCode, true, 'the right password asks for the code');
  assert.equal((await call('login', 'POST', {password: 'wrong'})).data.needCode, undefined, 'a wrong password does not');
  assert.equal((await call('login', 'POST', {password: 'demo', code: '654321'})).status, 401);
  assert.equal((await call('login', 'POST', {password: 'demo', code: on.data.recoveryCodes[0]})).status, 200, 'a recovery code instead');
  browser.cookie = '';
  assert.equal((await call('login', 'POST', {password: 'demo', code: on.data.recoveryCodes[0]})).status, 401, 'only once');
  assert.equal((await call('login', 'POST', {password: 'demo', code: '123 456'})).status, 200);
  assert.equal((await call('twofactor')).data.recoveryLeft, 9);
  assert.equal((await call('twofactor/disable', 'POST', {code: '111111'})).status, 400, 'turning it off needs a code');
  assert.equal((await call('twofactor/recovery', 'POST', {code: '123456'})).data.recoveryCodes.length, 10);
  assert.deepEqual((await call('twofactor/disable', 'POST', {code: '123456'})).data, {enabled: false, recoveryLeft: 0});
  assert.ok(old, 'turning it on gave the browser a session');
});

test('the dashboard asks for the code only when needed, and shows two-factor login in Settings', () => {
  const html = require('node:fs').readFileSync('app/src/main/assets/dashboard.html', 'utf8');
  assert.match(html, /<label class="field hidden" id="loginCodeField">[^\n]*autocomplete="one-time-code"/);
  assert.match(html, /if \(err\.data\?\.needCode\) \{ \$\('#loginCodeField'\)\.classList\.remove\('hidden'\)/);
  assert.match(html, /<h2>Two-factor login<\/h2>\s*<div class="card pad ipcam-stack" id="twoFactorBox">/);
  assert.match(html, /renderHttps\(\);\r?\n  renderTwoFactor\(\);/);
  assert.match(html, /qrSvg\(qrEncode\(v\.uri\), 'QR code for an authenticator app'\)/);
});

test('passkeys: only on a domain over HTTPS, added after the password and code, used once per challenge', async t => {
  const f = await fixture(t);
  const http = require('node:http');
  const site = {origin: 'https://hd.example.test', host: 'hd.example.test'};
  const browser = {cookie: ''};
  const call = (route, method = 'GET', body, at = site) => new Promise((resolve, reject) => {
    const data = body === undefined ? undefined : JSON.stringify(body);
    const req = http.request(f.base + '/api/' + route, {method, headers: {Host: at.host, Origin: at.origin, 'X-Homedroid-Request': '1',
      ...(browser.cookie ? {Cookie: browser.cookie} : {}), ...(data ? {'Content-Type': 'application/json', 'Content-Length': Buffer.byteLength(data)} : {})}}, res => {
      let s = ''; res.on('data', c => s += c); res.on('end', () => {
        const set = res.headers['set-cookie']; if (set) browser.cookie = set[0].split(';')[0];
        resolve({status: res.statusCode, data: s ? JSON.parse(s) : {}});
      });
    });
    req.on('error', reject); if (data) req.write(data); req.end();
  });
  const clientData = (type, challenge) => Buffer.from(JSON.stringify({type, challenge, origin: site.origin})).toString('base64url');
  const byIp = {origin: 'https://192.168.1.98:8843', host: '192.168.1.98:8843'};
  assert.equal((await call('passkey-login/options', 'POST', {}, byIp)).status, 409, 'browsers refuse passkeys on IP addresses');
  assert.equal((await call('passkey-login/options', 'POST', {}, {origin: 'http://hd.example.test', host: 'hd.example.test'})).status, 409, 'and on plain HTTP');
  assert.deepEqual((await call('passkey-login/options', 'POST', {})).data, {available: false});

  assert.equal((await call('login', 'POST', {password: 'demo'})).status, 200);
  assert.equal((await call('passkeys/options', 'POST', {password: 'wrong'})).status, 401, 'a session alone is not enough to add one');
  const o = (await call('passkeys/options', 'POST', {password: 'demo'})).data;
  assert.equal(o.rp.id, 'hd.example.test'); assert.equal(o.authenticatorSelection.userVerification, 'required');
  assert.deepEqual(o.pubKeyCredParams.map(x => x.alg), [-7, -257]);
  const added = await call('passkeys', 'POST', {name: 'Pixel', clientDataJSON: clientData('webauthn.create', o.challenge), attestationObject: ''});
  assert.equal(added.status, 200); assert.equal(added.data.passkeys[0].name, 'Pixel');
  assert.equal((await call('passkeys', 'POST', {clientDataJSON: clientData('webauthn.create', o.challenge)})).status, 400, 'a challenge works once');

  browser.cookie = '';
  const l = (await call('passkey-login/options', 'POST', {})).data;
  assert.equal(l.available, true); assert.equal(l.rpId, 'hd.example.test');
  const id = added.data.passkeys[0].id;
  assert.equal((await call('passkey-login', 'POST', {id: 'unknown', clientDataJSON: clientData('webauthn.get', l.challenge)})).status, 401);
  const l2 = (await call('passkey-login/options', 'POST', {})).data;
  assert.equal((await call('passkey-login', 'POST', {id, clientDataJSON: clientData('webauthn.get', l2.challenge)})).status, 200, 'logged in by passkey');
  assert.ok(browser.cookie, 'with a session');
  assert.equal((await call('passkeys')).data.passkeys[0].lastUsed > 0, true);
  assert.equal((await call('passkeys/' + id, 'DELETE')).data.passkeys.length, 0);
  assert.equal((await f.request('passkeys', 'GET', undefined)).status, 200, 'the mock takes "Bearer demo" as a browser (ApiTokensCoreTest covers real tokens)');
});

test('the login screen offers a passkey only where one can work', () => {
  const html = require('node:fs').readFileSync('app/src/main/assets/dashboard.html', 'utf8');
  assert.match(html, /<button class="btn hidden" type="button" id="passkeyLogin"/);
  assert.match(html, /\$\('#password'\)\.focus\(\);\r?\n  offerPasskeyLogin\(\);/);
  assert.match(html, /renderTwoFactor\(\);\r?\n  renderPasskeys\(\);/);
  assert.match(html, /<h2>Passkeys<\/h2>\s*<div class="card pad ipcam-stack" id="passkeyBox">/);
  assert.match(html, /const signIn = path === 'login' \|\| path\.startsWith\('passkey-login'\);/);
});

test('passkeys: a full login on a domain offers one at once, with a ticket that works once and only there', async t => {
  const f = await fixture(t);
  const http = require('node:http');
  const at = {origin: 'https://hd.example.test', host: 'hd.example.test'};
  let cookie = '';
  const call = (route, method, body, site = at) => new Promise((resolve, reject) => {
    const data = body === undefined ? undefined : JSON.stringify(body);
    const req = http.request(f.base + '/api/' + route, {method, headers: {Host: site.host, Origin: site.origin, 'X-Homedroid-Request': '1',
      ...(cookie ? {Cookie: cookie} : {}), ...(data ? {'Content-Type': 'application/json', 'Content-Length': Buffer.byteLength(data)} : {})}}, res => {
      let s = ''; res.on('data', c => s += c); res.on('end', () => {
        const set = res.headers['set-cookie']; if (set) cookie = set[0].split(';')[0];
        resolve({status: res.statusCode, data: s ? JSON.parse(s) : {}});
      });
    });
    req.on('error', reject); if (data) req.write(data); req.end();
  });
  const login = await call('login', 'POST', {password: 'demo'});
  assert.equal(login.status, 200);
  assert.match(login.data.passkeyOffer, /^[A-Za-z0-9_-]{20,}$/, 'a ticket comes with the login');
  const ip = await call('login', 'POST', {password: 'demo'}, {origin: 'https://192.168.1.98:8843', host: '192.168.1.98:8843'});
  assert.equal(ip.data.passkeyOffer, undefined, 'none on an IP address, where passkeys can\'t work');
  assert.equal((await call('passkeys/options', 'POST', {ticket: login.data.passkeyOffer}, {origin: 'https://other.example.test', host: 'other.example.test'})).status, 401, 'only for its own address');
  const fresh = (await call('login', 'POST', {password: 'demo'})).data.passkeyOffer;
  const o = await call('passkeys/options', 'POST', {ticket: fresh});
  assert.equal(o.status, 200, 'no password or code to retype'); assert.equal(o.data.rp.id, 'hd.example.test');
  assert.equal((await call('passkeys/options', 'POST', {ticket: fresh})).status, 401, 'a ticket works once');
  assert.equal((await call('passkeys/options', 'POST', {})).status, 401, 'a session alone still needs the password');
});
