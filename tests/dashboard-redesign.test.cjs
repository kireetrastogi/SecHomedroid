'use strict';
const {test} = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const html = fs.readFileSync('app/src/main/assets/dashboard.html', 'utf8');
const script = html.split('<script>')[1].split('</script>')[0];
test('module update calls the selected-phone API and recovers its button after failure', async () => {
  const start = script.indexOf('  async updateMod(b)');
  const method = script.slice(start, script.indexOf('\n  retry:', start));
  const calls = [], button = {dataset: {id: 'jellyfin'}, disabled: false};
  const context = vm.createContext({button, findMod: id => ({id, name: 'Jellyfin'}),
    api: async (path, options) => { calls.push({path, options}); throw new Error('Busy'); },
    run: async promise => { try { await promise; } catch {} },
  });
  await vm.runInContext(`const ACT = {${method}}; ACT.updateMod(button)`, context);
  assert.equal(calls[0].path, 'modules/jellyfin/update'); assert.equal(calls[0].options.method, 'POST');
  assert.equal(button.disabled, false);
});
test('SSH command and setup guides use the selected phone port', async () => {
  const elements = new Map();
  const element = s => { if (!elements.has(s)) elements.set(s, {textContent: ''}); return elements.get(s); };
  const context = vm.createContext({$: element, api: async p => p === 'ssh/history' ? {phone: []} : [], term: {histKind: 'phone'},
    sshPort: () => 2222, hostFor: () => 'den.local', setHTML() {}, icon() {}, esc: String, ext: (url, label) => label});
  const start = script.indexOf('async function renderSsh()');
  vm.runInContext(script.slice(start, script.indexOf("$('#keyForm').onsubmit", start)), context);
  await vm.runInContext('renderSsh()', context); assert.equal(element('#sshCmd').textContent, 'ssh -p 2222 den.local');
  const guides = script.slice(script.indexOf('const GUIDES ='), script.indexOf('/** The address this dashboard'));
  vm.runInContext(guides, context);
  const tunnel = vm.runInContext('GUIDES.tunnel.steps.at(-1).html()', context); // ext is needed by this step
  assert.match(tunnel, /port 2222/);
});
test('the Mosquitto card localizes connection details and reads them on demand', async () => {
  const start = script.indexOf('// ---- Modules');
  const end = script.indexOf('const findMod =', start);
  const requests = [], errors = [], form = {innerHTML: '', replaceChildren() { this.innerHTML = ''; }};
  const dialog = {showModal() { this.open = true; }};
  const ctx = vm.createContext({
    esc: s => String(s ?? '').replaceAll('<', '&lt;'), icon: () => '', badge: () => '', GUIDES: {},
    hostFor: () => 'remote-phone.local', toast: message => errors.push(message), navigator: {language: 'pt-BR'},
    api: async path => { requests.push(path); return {port: 18830, username: 'homedroid', password: '<secret>'}; },
    $: selector => selector === '#modal' ? dialog : form,
  });
  vm.runInContext(script.slice(start, end), ctx);
  const card = vm.runInContext(`modules = {job: {running: false}}; modCard({id: 'mosquitto', name: 'Eclipse Mosquitto',
    kind: 'app', installed: true, enabled: true, port: 18830, openable: false, hasConnection: true})`, ctx);
  assert.match(card, /Broker MQTT.*automação residencial/);
  assert.match(card, /Dados de conexão/);
  assert.doesNotMatch(card, />Open</);
  assert.deepEqual(requests, []);
  const action = script.slice(script.indexOf('  modConnection: b =>'), script.indexOf('  async updateMod(b)'));
  await vm.runInContext(`const testActions = {${action}}; testActions.modConnection({dataset: {id: 'mosquitto'}})`, ctx);
  assert.deepEqual(requests, ['modules/mosquitto/connection']);
  assert.equal(dialog.open, true);
  assert.match(form.innerHTML, /remote-phone\.local/);
  assert.match(form.innerHTML, /Senha padrão/);
  assert.match(form.innerHTML, /&lt;secret>/);
  assert.deepEqual(errors, []);
  dialog.onclose();
  assert.equal(form.innerHTML, '');
});
test('module cards render all five update states and header Update all controls', () => {
  const start = script.indexOf('// ---- Modules');
  const end = script.indexOf('const findMod =', start);
  assert.ok(start > 0 && end > start);
  const modSlice = script.slice(start, end);
  const ctx = vm.createContext({
    esc: s => String(s ?? '').replace(/[&<>"']/g, c => ({'&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;'}[c])),
    icon: name => `<i-${name}/>`,
    badge: st => `<badge>${st}</badge>`,
    appUrl: p => `http://host:${p}`,
    GUIDES: {},
    tailscaleInfo: () => '',
    setHTML() {},
    renderJob() {},
    $: () => ({}),
    api: async () => ({}),
    node: null,
  });
  vm.runInContext(modSlice + '\nthis.exports = {modUpdateBtn, renderModAppsActsMarkup, modCard, setModules: m => { modules = m; }};', ctx);
  const {modUpdateBtn, renderModAppsActsMarkup, modCard, setModules} = ctx.exports;
  const app = (id, name, update) => ({id, name, description: 'desc', port: 8000, kind: 'app', installed: true, enabled: true, state: 'running', update});

  const outBtn = modUpdateBtn(app('jellyfin', 'Jellyfin', {status: 'outdated', installedVersion: '10.10.6', availableVersion: '10.10.7'}), false);
  assert.match(outBtn, /class="btn primary sm"/);
  assert.doesNotMatch(outBtn, / disabled/);
  assert.match(outBtn, /10\.10\.6 → 10\.10\.7/);

  const curBtn = modUpdateBtn(app('qbittorrent', 'qBittorrent', {status: 'current', installedVersion: '5.1.0'}), false);
  assert.match(curBtn, /Up to date/);
  assert.match(curBtn, / disabled>/);

  const chkBtn = modUpdateBtn(app('adguard', 'AdGuard', {status: 'checking'}), false);
  assert.match(chkBtn, /Checking…/);
  assert.match(chkBtn, / disabled>/);

  const errApp = app('homeassistant', 'Home Assistant', {status: 'error', error: '<timeout>'});
  const errBtn = modUpdateBtn(errApp, false);
  assert.match(errBtn, /class="btn warn sm"/);
  assert.doesNotMatch(errBtn, / disabled/);
  setModules({job: {running: false}, core: [], apps: [errApp]});
  const errCard = modCard(errApp);
  assert.match(errCard, /Couldn't check for updates: &lt;timeout&gt;/);

  const unkBtn = modUpdateBtn(app('immich', 'Immich', {status: 'unknown'}), false);
  assert.match(unkBtn, /class="btn sm"/);
  assert.doesNotMatch(unkBtn, / disabled/);

  const actsOut = renderModAppsActsMarkup({
    job: {running: false},
    updateChecking: false,
    apps: [
      app('jellyfin', 'Jellyfin', {status: 'outdated'}),
      app('qbittorrent', 'qBittorrent', {status: 'current'}),
      app('adguard', 'AdGuard', {status: 'outdated'}),
      errApp,
    ],
  });
  assert.match(actsOut, /Update all \(2\)/);
  assert.match(actsOut, /data-act="updateAllMods" >/);

  const actsCur = renderModAppsActsMarkup({
    job: {running: false},
    updateChecking: false,
    apps: [app('qbittorrent', 'qBittorrent', {status: 'current'})],
  });
  assert.match(actsCur, /All up to date/);
  assert.match(actsCur, /data-act="updateAllMods" disabled>/);
});
test('the module catalog uses bundled app logos and meaningful fallback glyphs', () => {
  const start = script.indexOf('// ---- Modules');
  const end = script.indexOf('const findMod =', start);
  const context = vm.createContext({icon: name => `<i-${name}/>`});
  vm.runInContext(script.slice(start, end) + '\nthis.exports = {moduleAvatar, MODULE_LOGOS};', context);
  const {moduleAvatar, MODULE_LOGOS} = context.exports;
  const logoDir = 'app/src/main/assets/module-icons';
  const apps = JSON.parse(fs.readFileSync('app/src/main/assets/apps.json', 'utf8'));
  for (const {id} of apps) assert.match(moduleAvatar(id), /<img |<i-[a-z]+\/>/);
  const bundled = fs.readdirSync(logoDir).filter(name => name.endsWith('.png')).sort();
  assert.deepEqual(bundled, [...MODULE_LOGOS].map(id => `${id}.png`).sort());
  assert.match(moduleAvatar('jellyfin'), /src="\/module-icons\/jellyfin\.png" alt=""/);
  assert.match(moduleAvatar('aria2'), /<i-download\/>/);
  assert.match(moduleAvatar('ssh'), /<i-terminal\/>/);
  assert.match(moduleAvatar('"/untrusted'), /<i-modules\/>/);
});
test('renderModules triggers ?check=1 once per selected phone and retries after failure', async () => {
  const start = script.indexOf('// ---- Modules');
  const end = script.indexOf('const findMod =', start);
  const modSlice = script.slice(start, end);
  const calls = [];
  const elements = new Map();
  function element(id) {
    if (!elements.has(id)) elements.set(id, {value: '', classList: {toggle(_, hidden) { this.hidden = hidden; }}});
    return elements.get(id);
  }
  let failNext = true;
  const ctx = vm.createContext({
    esc: String,
    icon: n => `<i-${n}/>`,
    badge: String,
    appUrl: p => `http://host:${p}`,
    GUIDES: {},
    tailscaleInfo: () => '',
    setHTML(el, html) { el.html = html; },
    renderJob() {},
    $: element,
    node: null,
    api: async path => {
      calls.push(path);
      if (failNext) { failNext = false; throw new Error('Offline'); }
      return {core: [{name: "Zulu", id: "z"}, {name: "alpha", id: "a"}], apps: [{name: "Beta", id: "app-z"}], job: {running: false}, updateChecking: false};
    },
  });
  vm.runInContext(modSlice + '\nmodCard = x => x.name + "|"; this.exports = {drawModuleList, renderModules, setNodeVal: n => { node = n; }};', ctx);
  const {renderModules, setNodeVal} = ctx.exports;

  await assert.rejects(() => renderModules(), /Offline/);
  await renderModules();
  await renderModules();
  assert.equal(element('#modCore').html, 'alpha|Zulu|');
  assert.equal(element('#modApps').html, 'Beta|');
  element('#modSearch').value = ' Z ';
  ctx.exports.drawModuleList();
  assert.equal(element('#modCore').html, 'Zulu|');
  assert.equal(element('#modApps').html, 'Beta|');
  element('#modSearch').value = 'missing';
  setNodeVal('phone-2');
  await renderModules();
  await renderModules();

  assert.equal(element('#modCoreHeading').classList.hidden, true);
  assert.equal(element('#modAppsHeading').classList.hidden, true);
  assert.equal(element('#modNoMatches').classList.hidden, false);
  element('#modSearch').value = '';
  ctx.exports.drawModuleList();
  assert.equal(element('#modCore').html, 'alpha|Zulu|');
  assert.deepEqual(calls, ['modules?check=1', 'modules?check=1', 'modules', 'modules?check=1', 'modules']);
});
test('checkModUpdates and updateAllMods call expected APIs, prompt cleanly and recover button state', async () => {
  const start = script.indexOf('  async checkModUpdates(b)');
  const end = script.indexOf('\n  toggleMod,', start);
  assert.ok(start > 0 && end > start);
  const methods = script.slice(start, end);

  const calls = [], toasts = [], prompts = [];
  const apps = [
    {id: 'jellyfin', name: 'Jellyfin', installed: true, update: {status: 'outdated'}},
    {id: 'qbittorrent', name: 'qBittorrent', installed: true, update: {status: 'current'}},
    {id: 'adguard', name: 'AdGuard Home', installed: true, update: {status: 'outdated'}},
    {id: 'homeassistant', name: 'Home Assistant', installed: true, update: {status: 'error'}},
  ];
  let refreshed = 0, askResult = null, failNext = false;
  const ctx = vm.createContext({
    modules: {core: [], job: {running: false}, apps},
    $: () => ({}),
    setHTML() {},
    drawModuleList() {},
    toast: (msg, bad) => toasts.push({msg, bad: !!bad}),
    refresh: () => { refreshed++; },
    ask: async opts => { prompts.push(opts); return askResult; },
    run: async promise => { try { await promise; return true; } catch (e) { toasts.push({msg: e.message, bad: true}); return false; } },
    api: async (path, options) => {
      calls.push({path, options});
      if (failNext) { failNext = false; throw new Error('Busy'); }
      return {core: [], apps, job: {running: false}, updateChecking: false};
    },
  });
  vm.runInContext(`const ACT = {${methods}}; this.ACT = ACT;`, ctx);

  const chkBtn = {disabled: false};
  await ctx.ACT.checkModUpdates(chkBtn);
  assert.equal(calls[0].path, 'modules/check-updates');
  assert.equal(calls[0].options.method, 'POST');
  assert.equal(chkBtn.disabled, false);
  assert.equal(refreshed, 1);
  assert.equal(toasts[0].msg, 'Checked for updates');

  failNext = true;
  await ctx.ACT.checkModUpdates(chkBtn);
  assert.equal(chkBtn.disabled, false);
  assert.equal(refreshed, 2);
  assert.equal(toasts[1].bad, true);

  // Cancelled confirmation makes no API call.
  const allBtn = {disabled: false};
  askResult = null;
  await ctx.ACT.updateAllMods(allBtn);
  assert.equal(calls.length, 2);
  assert.match(prompts[0].text, /Jellyfin, AdGuard Home/);
  assert.doesNotMatch(prompts[0].text, /qBittorrent|Home Assistant/);

  // Confirmed sends only eligible outdated IDs and recovers button even on API error.
  askResult = {checks: []};
  failNext = true;
  await ctx.ACT.updateAllMods(allBtn);
  assert.equal(calls[2].path, 'modules/update-all');
  assert.equal(calls[2].options.method, 'POST');
  assert.deepEqual(JSON.parse(JSON.stringify(calls[2].options.body)), {ids: ['jellyfin', 'adguard']});
  assert.equal(allBtn.disabled, false);
});
test('deleting a library takes a typed word on top of the checkbox, for remove and clear', async () => {
  const start = script.indexOf('function libraryCheck(x)');
  const slice = script.slice(start, script.indexOf('async function toggleMod', start));
  assert.ok(start > 0);
  const media = {id: 'jellyfin', name: 'Jellyfin', storageLabel: 'Media library', storageDir: '/storage/emulated/0/Homedroid/Media', sharedWith: ['qBittorrent', 'Radarr']};
  const setup = answers => {
    const asked = [], calls = [], toasts = [];
    const ctx = vm.createContext({
      ask: async o => { asked.push(o); return answers.shift(); },
      api: (path, options) => { calls.push({path, body: options.body}); return Promise.resolve(); },
      run: async () => {}, toast: (m, bad) => toasts.push({m, bad}),
    });
    vm.runInContext(slice + '\nthis.exports = {removeMod, clearMod};', ctx);
    return {...ctx.exports, asked, calls, toasts};
  };

  // Library ticked, word typed: the second dialog names the folder and the other apps, and the word is sent.
  let s = setup([{checks: [false, true], value: ''}, {checks: [], value: 'DELETE'}]);
  await s.removeMod(media);
  assert.equal(s.asked.length, 2);
  assert.match(s.asked[1].text, /\/storage\/emulated\/0\/Homedroid\/Media/);
  assert.match(s.asked[1].text, /qBittorrent and Radarr use it too/);
  assert.equal(s.asked[1].input.placeholder, 'delete');
  assert.deepEqual(JSON.parse(JSON.stringify(s.calls)), [{path: 'modules/jellyfin/remove', body: {deleteData: true, deleteLibrary: true, confirmLibrary: 'DELETE'}}]);

  // Wrong word or cancel: nothing is sent.
  s = setup([{checks: [true, true], value: ''}, {checks: [], value: 'yes'}]);
  await s.removeMod(media);
  assert.equal(s.calls.length, 0); assert.equal(s.toasts[0].bad, true); assert.match(s.toasts[0].m, /Nothing was deleted/);
  s = setup([{checks: [true], value: ''}, null]);
  await s.clearMod(media);
  assert.equal(s.calls.length, 0);

  // Clear with the library and the word.
  s = setup([{checks: [true], value: ''}, {checks: [], value: 'delete'}]);
  await s.clearMod(media);
  assert.deepEqual(JSON.parse(JSON.stringify(s.calls)), [{path: 'modules/jellyfin/clear', body: {deleteLibrary: true, confirmLibrary: 'delete'}}]);

  // Without the library ticked there is no second step.
  s = setup([{checks: [true, false], value: ''}]);
  await s.removeMod(media);
  assert.equal(s.asked.length, 1);
  assert.deepEqual(JSON.parse(JSON.stringify(s.calls)), [{path: 'modules/jellyfin/remove', body: {deleteData: true, deleteLibrary: false}}]);
  s = setup([{checks: [false], value: ''}]);
  await s.clearMod(media);
  assert.deepEqual(JSON.parse(JSON.stringify(s.calls)), [{path: 'modules/jellyfin/clear', body: {deleteLibrary: false}}]);
});
test('Vaultwarden setup guide renders all steps and module card shows Setup guide button', () => {
  const guidesSlice = script.slice(script.indexOf('const GUIDES ='), script.indexOf('/** The address this dashboard'));
  const guideCtx = vm.createContext({
    lanIp: () => '192.168.1.20',
    tsDns: () => 'homedroid.tail1234.ts.net',
    sshPort: () => 8022,
    esc: s => String(s ?? ''),
    ext: (url, label) => `<a href="${url}">${label}</a>`,
  });
  vm.runInContext(guidesSlice + '\nthis.GUIDES = GUIDES;', guideCtx);
  const vwGuide = guideCtx.GUIDES.vaultwarden;
  assert.ok(vwGuide && vwGuide.steps.length === 6);
  const combined = vwGuide.steps.map(s => `${s.title}\n${s.html()}`).join('\n');
  assert.match(combined, /HTTPS/);
  assert.match(combined, /Cloudflare Tunnel/);
  assert.match(combined, /Cloudflare Access/);
  assert.match(combined, /Allow new signups/);
  assert.match(combined, /tailscale serve --bg --https=8443 http:\/\/127\.0\.0\.1:8000/);
  assert.match(combined, /Off.*Tailnet|serve reset.*funnel reset/);
  assert.match(combined, /caddy reverse-proxy --from https:\/\/127\.0\.0\.1:8443 --to http:\/\/127\.0\.0\.1:8000 --internal-certs --disable-redirects/);
  assert.match(combined, /ssh -L 8443:127\.0\.0\.1:8443/);
  assert.match(combined, /ws:\/\//);
  assert.match(combined, /cat \/var\/lib\/vaultwarden\/\.admin-token/);
  assert.match(combined, /homedroid\.tail1234\.ts\.net:8443/);
  assert.match(combined, /\/admin/);
  assert.match(combined, /Self-hosted/);

  const modSlice = script.slice(script.indexOf('// ---- Modules'), script.indexOf('const findMod ='));
  const modCtx = vm.createContext({
    esc: s => String(s ?? ''),
    icon: name => `<i-${name}/>`,
    badge: st => `<badge>${st}</badge>`,
    appUrl: p => `http://host:${p}`,
    GUIDES: guideCtx.GUIDES,
    tailscaleInfo: () => '',
    setHTML() {},
    renderJob() {},
    $: () => ({}),
    api: async () => ({}),
    node: null,
  });
  vm.runInContext(modSlice + '\nthis.exports = {modCard, setModules: m => { modules = m; }};', modCtx);
  const vwApp = {id: 'vaultwarden', name: 'Vaultwarden', description: 'desc', port: 8000, openable: false, kind: 'app', installed: true, enabled: true, state: 'running', update: {status: 'current'}};
  const jfApp = {id: 'jellyfin', name: 'Jellyfin', description: 'desc', port: 8096, openable: true, kind: 'app', installed: true, enabled: true, state: 'running', update: {status: 'current'}};
  modCtx.exports.setModules({job: {running: false}, core: [], apps: [vwApp, jfApp]});
  const card = modCtx.exports.modCard(vwApp);
  assert.match(card, /data-act="guide" data-id="vaultwarden"/);
  assert.match(card, /Setup guide/);
  assert.doesNotMatch(card, />.*Open</);
  assert.match(modCtx.exports.modCard(jfApp), />.*Open</);
});
test('two-factor login in Settings: off, setting up, on with few recovery codes, and codes shown once', async () => {
  const start = script.indexOf('// ---- Two-factor login');
  const box = {innerHTML: '', querySelectorAll: () => []};
  let status = {enabled: false, recoveryLeft: 0};
  const ctx = vm.createContext({
    $: s => s === '#twoFactorBox' ? box : null, setHTML: (el, h) => { el.innerHTML = h; },
    api: async path => { assert.equal(path, 'twofactor'); return status; },
    esc: s => String(s ?? '').replaceAll('&', '&amp;').replaceAll('<', '&lt;'), toast() {},
    notice: (kind, text) => `<div class="notice ${kind}">${text}</div>`,
    qrEncode: text => ({text}), qrSvg: (qr, label) => `<svg aria-label="${label}">${qr.text}</svg>`,
  });
  vm.runInContext(script.slice(start, script.indexOf('// ---- Passkeys', start)), ctx);
  await vm.runInContext('renderTwoFactor()', ctx);
  assert.match(box.innerHTML, /Set up two-factor login/);
  vm.runInContext(`tf.view = {secret: 'GEZDGNBVGY3TQOJQ', uri: 'otpauth://totp/Homedroid:x?secret=GEZDGNBVGY3TQOJQ'}`, ctx);
  await vm.runInContext('renderTwoFactor()', ctx);
  assert.match(box.innerHTML, /<svg aria-label="QR code for an authenticator app">otpauth:\/\/totp\//);
  assert.match(box.innerHTML, /GEZD GNBV GY3T QOJQ/, 'the key in groups of four, to type in');
  assert.match(box.innerHTML, /id="tfConfirm"[\s\S]*autocomplete="one-time-code"/);
  vm.runInContext(`tf.view = null`, ctx);
  status = {enabled: true, recoveryLeft: 2};
  await vm.runInContext('renderTwoFactor()', ctx);
  assert.match(box.innerHTML, /Two-factor login is on/);
  assert.match(box.innerHTML, /2 recovery codes left/);
  assert.match(box.innerHTML, /Few recovery codes are left/);
  assert.match(box.innerHTML, /in the Homedroid app on the phone itself/, 'how to get back in without the app or codes');
  assert.match(box.innerHTML, /data-do="disable"/);
  vm.runInContext(`tf.view = {codes: ['k7q2m-x9fbd', '<b>'], title: 'New recovery codes.'}`, ctx);
  await vm.runInContext('renderTwoFactor()', ctx);
  assert.match(box.innerHTML, /k7q2m-x9fbd\n&lt;b>/);
  assert.match(box.innerHTML, /aren't shown again/);
});
test('passkeys in Settings: explained on an IP address, offered with the password and code on a domain over HTTPS', async () => {
  const start = script.indexOf('// ---- Passkeys');
  const box = {innerHTML: '', querySelectorAll: () => []};
  let host = {hostname: '192.168.1.98', host: '192.168.1.98:8843'}, twoFactor = {enabled: true, recoveryLeft: 10};
  const passkeys = {site: null, passkeys: [{id: 'abc', name: 'Pixel <8>', rpId: 'hd.example.com', created: 1, lastUsed: 0}]};
  const ctx = vm.createContext({
    $: s => s === '#passkeyBox' ? box : s === '#passkeyLogin' ? {classList: {add() {}, remove() {}}} : null,
    setHTML: (el, h) => { el.innerHTML = h; }, esc: s => String(s ?? '').replaceAll('&', '&amp;').replaceAll('<', '&lt;'),
    notice: (kind, text) => `<div class="notice ${kind}">${text}</div>`, toast() {}, ask: async () => true,
    dateFmt: {format: ms => 'day ' + ms}, btoa, atob, Uint8Array, String,
    api: async path => path === 'passkeys' ? passkeys : twoFactor,
    location: host, PublicKeyCredential: function () {}, isSecureContext: true, navigator: {credentials: {}},
  });
  vm.runInContext(script.slice(start, script.indexOf('// ---- App updates', start)).replace(/^\$\('#passkeyLogin'\)\.onclick = [\s\S]*?\n\};\n/m, ''), ctx);
  assert.equal(vm.runInContext('b64u(unb64u("aGVsbG8_-w"))', ctx), 'aGVsbG8_-w', 'base64url round-trips');
  assert.equal(vm.runInContext('passkeysPossible()', ctx), false, 'not on an IP address');
  await vm.runInContext('renderPasskeys()', ctx);
  assert.match(box.innerHTML, /Pixel &lt;8>/);
  assert.match(box.innerHTML, /only when this dashboard is opened at a domain name over HTTPS/);
  assert.doesNotMatch(box.innerHTML, /id="pkAdd"/);
  // As in a real browser: the list is a GET, which carries no Origin, so the phone names no site.
  ctx.location = {hostname: 'hd.example.com', host: 'hd.example.com'}; passkeys.site = null;
  assert.equal(vm.runInContext('passkeysPossible()', ctx), true);
  await vm.runInContext('renderPasskeys()', ctx);
  assert.match(box.innerHTML, /id="pkAdd"[\s\S]*name="password"[\s\S]*name="code"[\s\S]*Add a passkey on this device/);
  assert.match(box.innerHTML, /instead of the password and code/);
  twoFactor = {enabled: false, recoveryLeft: 0};
  await vm.runInContext('renderPasskeys()', ctx);
  assert.doesNotMatch(box.innerHTML, /name="code"/, 'no code without two-factor login');
});
test('after a password login, the dashboard offers a passkey once and remembers the answer', async () => {
  const start = script.indexOf('// ---- Passkeys');
  const store = new Map(), calls = [], asked = [];
  let answer = false;
  const ctx = vm.createContext({
    $: sel => sel === '#passkeyLogin' ? {} : null, setHTML() {}, esc: String, notice: () => '', toast() {}, dateFmt: {format: String}, btoa, atob, Uint8Array, String,
    location: {hostname: 'hd.example.com', host: 'hd.example.com'}, PublicKeyCredential: function () {}, isSecureContext: true,
    navigator: {userAgent: 'Mozilla/5.0 (Linux; Android 15) Chrome/140.0 Mobile Safari/537.36',
      credentials: {create: async () => ({response: {clientDataJSON: new Uint8Array([1]), attestationObject: new Uint8Array([2])}})}},
    localStorage: {getItem: k => store.get(k) ?? null, setItem: (k, v) => store.set(k, v)},
    ask: async o => { asked.push(o.title); return answer; },
    api: async (path, o) => { calls.push([path, o?.body]); return path === 'passkeys/options'
      ? {challenge: 'AQ', user: {id: 'AQ'}, excludeCredentials: []} : {}; },
  });
  vm.runInContext(script.slice(start, script.indexOf('// ---- App updates', start)).replace(/^\$\('#passkeyLogin'\)\.onclick = [\s\S]*?\n\};\n/m, ''), ctx);
  assert.equal(vm.runInContext('deviceName()', ctx), 'Android (Chrome)');
  await vm.runInContext('offerPasskey("T1")', ctx);
  assert.deepEqual(asked, ['Log in with your fingerprint or face next time?']);
  assert.deepEqual(calls, [], '"Not now" does nothing');
  await vm.runInContext('offerPasskey("T2")', ctx);
  assert.equal(asked.length, 1, '"Not now" is remembered');
  store.clear(); answer = true;
  await vm.runInContext('offerPasskey("T3")', ctx);
  assert.equal(JSON.stringify(calls[0]), JSON.stringify(['passkeys/options', {ticket: 'T3'}]), 'the ticket, not the password');
  assert.equal(calls[1][1].name, 'Android (Chrome)');
  assert.equal(store.get('homedroid-passkey-here'), 'hd.example.com');
  await vm.runInContext('offerPasskey("T4")', ctx);
  assert.equal(asked.length, 2, 'a browser with a passkey here is not asked again');
});
