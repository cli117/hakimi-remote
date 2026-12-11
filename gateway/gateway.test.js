'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const http = require('http');
const fs = require('fs');
const os = require('os');
const path = require('path');
const vm = require('vm');

const gwMod = require('./gateway.js');
const lrMod = require('./local-runtime.js');

function fetchRaw(port, reqPath, options = {}) {
  return new Promise((resolve, reject) => {
    const req = http.request(
      {
        hostname: '127.0.0.1',
        port,
        path: reqPath,
        method: options.method || 'GET',
        headers: options.headers || {},
      },
      (res) => {
        let body = '';
        res.on('data', (c) => { body += c; });
        res.on('end', () => resolve({ status: res.statusCode, headers: res.headers, body }));
      }
    );
    req.on('error', reject);
    if (options.body) req.write(options.body);
    req.end();
  });
}

/**
 * Build a minimal valid Chromium Pickle ASAR archive in memory for testing.
 */
function writeMiniAsar(asarPath, fileMap) {
  const header = { files: {} };
  const chunks = [];
  let offset = 0;

  for (const [rel, content] of Object.entries(fileMap)) {
    const buf = Buffer.isBuffer(content) ? content : Buffer.from(String(content), 'utf8');
    const parts = rel.split('/').filter(Boolean);
    let node = header;
    for (let i = 0; i < parts.length - 1; i++) {
      if (!node.files[parts[i]]) node.files[parts[i]] = { files: {} };
      node = node.files[parts[i]];
    }
    node.files[parts[parts.length - 1]] = { size: buf.length, offset: String(offset) };
    chunks.push(buf);
    offset += buf.length;
  }

  const headerStr = JSON.stringify(header);
  const headerBuf = Buffer.from(headerStr, 'utf8');
  const paddedLen = Math.ceil(headerBuf.length / 4) * 4;
  const padding = Buffer.alloc(paddedLen - headerBuf.length);
  const headerPayloadSize = 4 + paddedLen;
  const headerSizeField = 4 + headerPayloadSize;

  const pre = Buffer.alloc(16);
  pre.writeUInt32LE(4, 0);
  pre.writeUInt32LE(headerSizeField, 4);
  pre.writeUInt32LE(headerPayloadSize, 8);
  pre.writeUInt32LE(headerBuf.length, 12);

  fs.writeFileSync(asarPath, Buffer.concat([pre, headerBuf, padding, ...chunks]));
}

test('official Antigravity.app path guard strictly blocks read-only access', () => {
  assert.equal(gwMod.isOfficialAntigravityPath('/Applications/Antigravity.app/Contents/Resources/app.asar'), true);
  assert.equal(gwMod.isOfficialAntigravityPath('/Applications/Antigravity.app.orig/Contents/Resources/app.asar'), true);
  assert.equal(gwMod.isOfficialAntigravityPath('/Applications/哈基米.app/Contents/Resources/app.asar'), false);
  assert.throws(() => {
    gwMod.assertNotOfficialAntigravityPath('/Applications/Antigravity.app/Contents/Resources/app.asar');
  }, /official Antigravity\.app/i);
});

test('patchMeterRendererForCompanion unlocks http on 127.0.0.1 only when __HAKIMI_COMPANION__ is true', () => {
  const stockRenderer = `(function () {
  'use strict';
  if (location.protocol !== 'https:' || location.hostname !== '127.0.0.1') return;
  globalThis.__RAN__ = true;
})();`;

  const patched = gwMod.patchMeterRendererForCompanion(stockRenderer);
  assert.notEqual(patched, stockRenderer);
  assert.equal(gwMod.patchMeterRendererForCompanion(patched), patched, 'patching must be idempotent');

  // 1. Companion http on 127.0.0.1 -> allowed
  const ctxOk = { location: { protocol: 'http:', hostname: '127.0.0.1' }, __HAKIMI_COMPANION__: true, __RAN__: false };
  ctxOk.globalThis = ctxOk;
  vm.runInNewContext(patched, ctxOk);
  assert.equal(ctxOk.__RAN__, true);

  // 2. Non-companion http on 127.0.0.1 -> blocked
  const ctxNoFlag = { location: { protocol: 'http:', hostname: '127.0.0.1' }, __RAN__: false };
  ctxNoFlag.globalThis = ctxNoFlag;
  vm.runInNewContext(patched, ctxNoFlag);
  assert.equal(ctxNoFlag.__RAN__, false);

  // 3. Companion http on non-loopback host -> blocked
  const ctxNonLoopback = { location: { protocol: 'http:', hostname: '10.0.0.1' }, __HAKIMI_COMPANION__: true, __RAN__: false };
  ctxNonLoopback.globalThis = ctxNonLoopback;
  vm.runInNewContext(patched, ctxNonLoopback);
  assert.equal(ctxNonLoopback.__RAN__, false);

  // 4. Desktop https on 127.0.0.1 -> allowed
  const ctxDesktop = { location: { protocol: 'https:', hostname: '127.0.0.1' }, __RAN__: false };
  ctxDesktop.globalThis = ctxDesktop;
  vm.runInNewContext(patched, ctxDesktop);
  assert.equal(ctxDesktop.__RAN__, true);
});

test('patchMeterRendererForCompanion opens shortcuts popover downward when quota card sits near mobile top bar', () => {
  const snippet = `function positionModelShortcutsPopover() {
    const vw = window.innerWidth;
    const vh = window.innerHeight;
    const popWidth = Math.min(296, vw - 24);
    const rect = anchorRect;
    let left = rect.right + 8;
    let bottom = Math.max(12, Math.round(vh - rect.bottom));
    if (left + popWidth > vw - 12) {
      left = Math.max(10, Math.min(vw - popWidth - 10, Math.round(rect.left)));
      bottom = Math.max(12, Math.round(vh - rect.top + 8));
    }
    msDom.popover.style.left = \`\${Math.round(left)}px\`;
    msDom.popover.style.bottom = \`\${Math.max(10, Math.min(vh - 140, bottom))}px\`;
  }
  positionModelShortcutsPopover();`;

  const patched = gwMod.patchMeterRendererForCompanion(snippet);
  assert.match(patched, /__HAKIMI_SHORTCUTS_DOWNWARD_FIX__/);

  const style = {};
  const ctx = {
    window: { innerWidth: 384, innerHeight: 784 },
    anchorRect: { left: 92, right: 372, top: 52, bottom: 210, width: 280, height: 158 },
    msDom: { popover: { style } },
  };
  vm.runInNewContext(patched, ctx);
  assert.equal(style.top, '218px');
  assert.equal(style.bottom, 'auto');
  assert.equal(style.left, '44px');
  assert.equal(style.maxHeight, '550px');
});

test('standalone gateway loads read-only from app.asar, exposes gatewayHash, patches meter.js, and guards mobile layout', async () => {
  let mintedCount = 0;
  const mockHub = http.createServer((req, res) => {
    if (req.url === '/healthz') {
      res.writeHead(200);
      res.end('ok');
      return;
    }
    if (req.url === '/auth/mint' && req.method === 'POST') {
      assert.equal(req.headers['x-codeium-csrf-token'], 'mock-csrf-secret-xyz');
      mintedCount++;
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ bootstrapToken: `bt-tok-${mintedCount}` }));
      return;
    }
    if (req.url === '/') {
      res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8' });
      res.end('<!doctype html><html><head><title>Antigravity</title></head><body><div id="root"></div><script src="/main.js"></script></body></html>');
      return;
    }
    if (req.url === '/main.js') {
      res.writeHead(200, { 'Content-Type': 'application/javascript' });
      res.end('console.log("hub-main");');
      return;
    }
    res.writeHead(404);
    res.end('not found');
  });

  await new Promise((r) => mockHub.listen(0, '127.0.0.1', r));
  const mockHubPort = mockHub.address().port;

  const tmpRoot = fs.mkdtempSync(path.join(os.tmpdir(), 'hakimi-remote-gw-'));
  const tmpDaemon = path.join(tmpRoot, 'daemon');
  const tmpCache = path.join(tmpRoot, 'asar-cache');
  const mockAsar = path.join(tmpRoot, 'mock-hakimi.asar');
  fs.mkdirSync(tmpDaemon, { recursive: true });

  writeMiniAsar(mockAsar, {
    'dist/asar-engine.js': 'module.exports = {};',
    'dist/local-api.js': 'module.exports = {};',
    'dist/meter-storage.js': 'module.exports = {};',
    'dist/meter-quota-cycle.js': 'module.exports = {};',
    'dist/meter-core.js': 'globalThis.__MOCK_METER_CORE__ = true;',
    'dist/meter-renderer.js': "(function(){'use strict';if (location.protocol !== 'https:' || location.hostname !== '127.0.0.1') return;globalThis.__MOCK_RENDERER_RAN__ = true;})();",
    'dist/modular-installer.js': "module.exports = { buildMarkdownMainWorldPatchScript: () => '/* md-fix-ok */' };",
    'dist/modules-config.js': "let cfg = { modules: { chinese: { enabled: true, language: 'zh-CN' } } }; module.exports = { loadModulesConfig: () => cfg, saveModulesConfig: (c) => { cfg = c; }, normalizeClientLanguage: (v) => v === 'en' ? 'en' : 'zh-CN' };",
    'dist/meter-collector.js': 'module.exports = { collectTokenHistoryAsync: async () => ({ schemaVersion: 1, planStatus: { tierName: "Ultra 20x" } }), recordModelCalls: () => ({ ok: true }), getPluginSettings: () => ({ ok: true, settings: {} }), savePluginSettings: () => ({ ok: true }) };',
    'dist/i18n/i18n-runtime.js': 'globalThis.__MOCK_I18N_RUNTIME__ = !!globalThis.__AGY_I18N_DATA__;',
    'dist/i18n/zh-CN.json': JSON.stringify({ exact: { Projects: '项目列表' }, patterns: [] }),
  });

  let gw = null;
  try {
    fs.writeFileSync(
      path.join(tmpDaemon, `hub_${mockHubPort}.json`),
      JSON.stringify({
        pid: process.pid,
        httpPort: mockHubPort,
        httpsPort: mockHubPort - 1,
        lsVersion: '2.38.0',
        csrfToken: 'mock-csrf-secret-xyz',
      })
    );

    gw = gwMod.createCompanionGatewayServer({
      hostLabel: 'TEST-MAC',
      hakimiAsarPath: mockAsar,
      asarCacheDir: tmpCache,
      resolveHub: () => gwMod.discoverLiveHub({
        daemonDir: tmpDaemon,
        checkPid: (pid) => pid === process.pid,
      }),
    });
    const addr = await gw.listen(0);
    assert.equal(addr.host, '127.0.0.1');

    // 1. Non-loopback Host rejected
    const badHost = await fetchRaw(addr.port, '/__hakimi__/health', { headers: { Host: 'evil.example.com' } });
    assert.equal(badHost.status, 403);

    // 2. Health includes gatewayHash and never leaks csrfToken
    const health = await fetchRaw(addr.port, '/__hakimi__/health');
    assert.equal(health.status, 200);
    assert.equal(health.body.includes('mock-csrf-secret-xyz'), false);
    const hj = JSON.parse(health.body);
    assert.equal(hj.ok, true);
    assert.equal(hj.hubAlive, true);
    assert.equal(hj.asarReady, true);
    assert.match(hj.gatewayHash, /^[a-f0-9]{64}$/);
    assert.equal(hj.gatewayHash, gwMod.SELF_GATEWAY_HASH);

    // 3. Root HTML injects bootstrap token & companion assets
    const rootRes = await fetchRaw(addr.port, '/', { headers: { Accept: 'text/html' } });
    assert.equal(rootRes.status, 200);
    assert.match(rootRes.body, /bt-tok-1/);
    assert.match(rootRes.body, /\/__hakimi__\/i18n\.js/);
    assert.match(rootRes.body, /\/__hakimi__\/meter\.js/);

    // 4. Assets verified
    const mdRes = await fetchRaw(addr.port, '/__hakimi__/markdown-fix.js');
    assert.equal(mdRes.status, 200);
    assert.match(mdRes.body, /md-fix-ok/);

    const i18nRes = await fetchRaw(addr.port, '/__hakimi__/i18n.js');
    assert.equal(i18nRes.status, 200);
    assert.match(i18nRes.body, /__AGY_I18N_DATA__/);
    assert.match(i18nRes.body, /__AGY_I18N_CONFIG__/);
    assert.match(i18nRes.body, /项目列表/);

    const meterRes = await fetchRaw(addr.port, '/__hakimi__/meter.js');
    assert.equal(meterRes.status, 200);
    assert.match(meterRes.body, /__HAKIMI_COMPANION__/);

    const cssRes = await fetchRaw(addr.port, '/__hakimi__/mobile.css');
    assert.equal(cssRes.status, 200);
    assert.equal(cssRes.body.includes('env(safe-area-inset-top'), false);
    assert.match(cssRes.body, /mobile-title-bar.*first-child/);
    assert.match(cssRes.body, /padding-right:\s*60px/);

    // 5. Companion APIs work cleanly via ASAR-extracted modules
    const tokRes = await fetchRaw(addr.port, '/__hakimi__/api/token-history', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: '{}',
    });
    assert.equal(tokRes.status, 200);
    assert.equal(JSON.parse(tokRes.body).data.planStatus.tierName, 'Ultra 20x');

    const modRes = await fetchRaw(addr.port, '/__hakimi__/api/modules-status', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: '{}',
    });
    assert.equal(modRes.status, 200);
    assert.equal(JSON.parse(modRes.body).data.modules.chinese.language, 'zh-CN');
  } finally {
    if (gw) await gw.close();
    await new Promise((r) => mockHub.close(r));
    fs.rmSync(tmpRoot, { recursive: true, force: true });
  }
});

test('read-only ASAR loader works against real installed /Applications/哈基米.app when present', { skip: !fs.existsSync(gwMod.DEFAULT_HAKIMI_ASAR) }, () => {
  const tmpCache = fs.mkdtempSync(path.join(os.tmpdir(), 'hakimi-real-asar-cache-'));
  try {
    const gw = gwMod.createCompanionGatewayServer({
      hakimiAsarPath: gwMod.DEFAULT_HAKIMI_ASAR,
      asarCacheDir: tmpCache,
    });
    const bundle = gw.resourceLoader.ensureLoaded();
    assert.ok(bundle.i18nBundle.includes('__AGY_I18N_DATA__'));
    assert.ok(bundle.meterBundle.includes('__HAKIMI_COMPANION__'));
    assert.ok(bundle.meterBundle.includes('__HAKIMI_SHORTCUTS_DOWNWARD_FIX__'));
    assert.ok(bundle.meterBundle.includes('__HAKIMI_NO_WCO_SPACER__'));
    assert.ok(bundle.markdownFixScript.length > 50);
    assert.equal(typeof bundle.collectTokenHistoryAsync, 'function');
  } finally {
    fs.rmSync(tmpCache, { recursive: true, force: true });
  }
});

test('parseCliArgs parses local mode flags cleanly', () => {
  const parsed = gwMod.parseCliArgs([
    '--mode', 'local',
    '--port=18081',
    '--payload-dist-dir', '/tmp/dist',
    '--local-runtime-dir=/tmp/rt',
    '--workspace-dir', '/tmp/ws',
    '--host-label=平板本机',
  ]);
  assert.equal(parsed.mode, 'local');
  assert.equal(parsed.port, 18081);
  assert.equal(parsed.payloadDistDir, '/tmp/dist');
  assert.equal(parsed.localRuntimeDir, '/tmp/rt');
  assert.equal(parsed.workspaceDir, '/tmp/ws');
  assert.equal(parsed.hostLabel, '平板本机');
});

test('local-runtime URL whitelists, semver comparison, and runtime paths', () => {
  assert.equal(lrMod.isAllowedHttpsUrl('https://storage.googleapis.com/antigravity-public/a/b'), true);
  assert.equal(lrMod.isAllowedHttpsUrl('https://antigravity-hub-auto-updater-974169037036.us-central1.run.app/releases'), true);
  assert.equal(lrMod.isAllowedHttpsUrl('https://codeload.github.com/cli117/antigravity-hakimi/tar.gz/abc'), true);
  assert.equal(lrMod.isAllowedHttpsUrl('http://storage.googleapis.com/a'), false);
  assert.equal(lrMod.isAllowedHttpsUrl('https://evil.example.com/payload'), false);

  assert.equal(lrMod.isAllowedOpenSignInUrl('https://accounts.google.com/o/oauth2/v2/auth?client_id=1'), true);
  assert.equal(lrMod.isAllowedOpenSignInUrl('http://accounts.google.com/auth'), false);
  assert.equal(lrMod.isAllowedOpenSignInUrl('javascript:alert(1)'), false);
  assert.equal(lrMod.isAllowedOpenSignInUrl('https://phishing.example.com/login'), false);

  assert.equal(lrMod.compareSemver('2.39.0', '2.38.9'), 1);
  assert.equal(lrMod.compareSemver('2.39.0', '2.39.0'), 0);
  assert.equal(lrMod.compareSemver('2.38.0', '2.39.0'), -1);

  const p = lrMod.getRuntimePaths('/tmp/test-hakimi-local');
  assert.equal(p.lsBinary, path.resolve('/tmp/test-hakimi-local/bin/language_server'));
  assert.equal(p.hakimiDistDir, path.resolve('/tmp/test-hakimi-local/hakimi-dist'));
});

test('local mode gateway discovers ls_*.json, streams code-block-run + open-url via SSE, and manages file account vault without leaking tokens', async () => {
  const mockHub = http.createServer((req, res) => {
    if (req.url === '/healthz') {
      res.writeHead(200);
      res.end('ok');
      return;
    }
    if (req.url === '/exa.language_server_pb.LanguageServerService/GetUserStatus') {
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ userStatus: { email: 'tablet@example.com', userTier: { name: 'Google AI Pro' } } }));
      return;
    }
    res.writeHead(404);
    res.end();
  });
  await new Promise((r) => mockHub.listen(0, '127.0.0.1', r));
  const mockHubPort = mockHub.address().port;

  const tmpRoot = fs.mkdtempSync(path.join(os.tmpdir(), 'hakimi-local-mode-test-'));
  const tmpDaemon = path.join(tmpRoot, 'daemon');
  const tmpDist = path.join(tmpRoot, 'hakimi-dist');
  const tmpRuntime = path.join(tmpRoot, 'runtime');
  const tmpWorkspace = path.join(tmpRoot, 'workspace');
  const tmpOauthFile = path.join(tmpRoot, 'jetski-standalone-oauth-token');
  fs.mkdirSync(tmpDaemon, { recursive: true });
  fs.mkdirSync(path.join(tmpDist, 'i18n'), { recursive: true });
  fs.mkdirSync(path.join(tmpRuntime, 'state'), { recursive: true });
  fs.mkdirSync(tmpWorkspace, { recursive: true });

  fs.writeFileSync(path.join(tmpDist, 'modular-installer.js'), "module.exports = { buildMarkdownMainWorldPatchScript: () => '/* md */' };");
  fs.writeFileSync(path.join(tmpDist, 'modules-config.js'), "module.exports = { loadModulesConfig: () => ({ modules: { chinese: { enabled: true, language: 'zh-CN' } } }), saveModulesConfig: () => {}, normalizeClientLanguage: (v) => v };");
  fs.writeFileSync(path.join(tmpDist, 'meter-collector.js'), "module.exports = { collectTokenHistoryAsync: async () => ({}), recordModelCalls: () => ({ ok: true }), getPluginSettings: () => ({ ok: true, settings: {} }), savePluginSettings: () => ({ ok: true }) };");
  fs.writeFileSync(path.join(tmpDist, 'meter-quota-cycle.js'), "module.exports = { saveQuotaCycleConfig: (p) => ({ ok: true, saved: p }), resetQuotaCycleManual: () => ({ ok: true }), calibrateQuotaCycleGroup: () => ({ ok: true }) };");
  fs.writeFileSync(path.join(tmpDist, 'meter-core.js'), 'globalThis.__CORE__ = true;');
  fs.writeFileSync(path.join(tmpDist, 'meter-renderer.js'), "if (location.protocol !== 'https:' || location.hostname !== '127.0.0.1') return; globalThis.__RENDERER__ = true;");
  fs.writeFileSync(path.join(tmpDist, 'i18n', 'i18n-runtime.js'), 'globalThis.__I18N__ = true;');
  fs.writeFileSync(path.join(tmpDist, 'i18n', 'zh-CN.json'), JSON.stringify({ exact: {}, patterns: [] }));

  // Write ls_<hex>.json (standalone persistent_mode format)
  fs.writeFileSync(
    path.join(tmpDaemon, 'ls_e3b0c44298fc1c14.json'),
    JSON.stringify({ pid: process.pid, httpPort: mockHubPort, httpsPort: mockHubPort + 1, lsVersion: '2.39.0', csrfToken: 'local-csrf-123' })
  );

  // Write mock OAuth token secret
  const SECRET_TOKEN = 'SECRET_OAUTH_TOKEN_NEVER_LEAK_987654';
  fs.writeFileSync(tmpOauthFile, SECRET_TOKEN, { mode: 0o600 });

  let lsRestartCalls = 0;
  let gw = null;
  let sseReq = null;
  try {
    gw = gwMod.createCompanionGatewayServer({
      mode: 'local',
      hostLabel: '平板本机',
      payloadDistDir: tmpDist,
      localRuntimeDir: tmpRuntime,
      workspaceDir: tmpWorkspace,
      oauthTokenPath: tmpOauthFile,
      restartLocalLs: async () => { lsRestartCalls++; return { ok: true }; },
      resolveHub: () => gwMod.discoverLiveHub({
        daemonDir: tmpDaemon,
        checkPid: (pid) => pid === process.pid,
      }),
    });
    const addr = await gw.listen(0);

    // 1. Health & Bridge script checks
    const health = JSON.parse((await fetchRaw(addr.port, '/__hakimi__/health')).body);
    assert.equal(health.ok, true);
    assert.equal(health.mode, 'local');
    assert.equal(health.hubAlive, true);
    assert.equal(health.asarReady, true);
    assert.equal(health.hasAuthToken, true);

    const bridge = (await fetchRaw(addr.port, '/__hakimi__/bridge.js')).body;
    assert.match(bridge, /globalThis\.__AGContextMeterRemote = null;/);
    assert.match(bridge, /globalThis\.__HAKIMI_MODE__ = "local";/);

    // 2. Connect SSE and verify open-url + code-block-run streaming
    const sseEvents = [];
    await new Promise((resolve, reject) => {
      let buf = '';
      sseReq = http.get({ hostname: '127.0.0.1', port: addr.port, path: '/__hakimi__/events' }, (res) => {
        res.on('data', (chunk) => {
          buf += chunk.toString('utf8');
          let idx;
          while ((idx = buf.indexOf('\n\n')) !== -1) {
            const frame = buf.slice(0, idx);
            buf = buf.slice(idx + 2);
            const evMatch = frame.match(/^event:\s*(.+)$/m);
            const dataMatch = frame.match(/^data:\s*(.+)$/m);
            if (evMatch && dataMatch) {
              try { sseEvents.push({ event: evMatch[1].trim(), data: JSON.parse(dataMatch[1]) }); } catch {}
              if (evMatch[1].trim() === 'connected') resolve();
            }
          }
        });
      });
      sseReq.on('error', reject);
    });

    // Write pending-open-url.json and confirm SSE relays & cleans it
    const pendingPath = path.join(tmpRuntime, 'state', 'pending-open-url.json');
    fs.writeFileSync(pendingPath, JSON.stringify({
      id: 'url-test-1',
      url: 'https://accounts.google.com/o/oauth2/v2/auth?test=1',
      createdAt: Date.now(),
    }));

    // Run local shell code block
    const runRes = await fetchRaw(addr.port, '/__hakimi__/api/run-code-block', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ command: 'echo hello-android-local' }),
    });
    assert.equal(runRes.status, 200);
    const runJson = JSON.parse(runRes.body);
    assert.equal(runJson.ok, true);
    assert.equal(runJson.mode, 'inline');

    // Wait up to 2.5s for both SSE events to arrive
    for (let i = 0; i < 25; i++) {
      const hasOpenUrl = sseEvents.some((e) => e.event === 'open-url' && e.data.id === 'url-test-1');
      const hasExit = sseEvents.some((e) => e.event === 'code-block-run' && e.data.runId === runJson.runId && e.data.type === 'exit');
      if (hasOpenUrl && hasExit) break;
      await new Promise((r) => setTimeout(r, 100));
    }
    assert.ok(sseEvents.some((e) => e.event === 'open-url' && e.data.url.startsWith('https://accounts.google.com/')));
    assert.equal(fs.existsSync(pendingPath), false, 'pending-open-url.json should be consumed after relay');
    assert.ok(sseEvents.some((e) => e.event === 'code-block-run' && e.data.stream === 'stdout' && e.data.text.includes('hello-android-local')));
    assert.ok(sseEvents.some((e) => e.event === 'code-block-run' && e.data.type === 'exit' && e.data.exitCode === 0));

    // 3. Quota cycle config endpoint
    const qcRes = JSON.parse((await fetchRaw(addr.port, '/__hakimi__/api/quota-cycle-save-config', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ enabled: true }),
    })).body);
    assert.equal(qcRes.ok, true);
    assert.equal(qcRes.saved.enabled, true);

    // 4. Local file account vault CRUD (strictly zero token leakage)
    const saveAcc = await fetchRaw(addr.port, '/__hakimi__/api/accounts-save', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ label: '主力号' }),
    });
    assert.equal(saveAcc.status, 200);
    assert.equal(saveAcc.body.includes(SECRET_TOKEN), false, 'OAuth token must never appear in API responses');
    const savedJson = JSON.parse(saveAcc.body);
    assert.equal(savedJson.ok, true);
    assert.equal(savedJson.status.hasActiveToken, true);
    assert.equal(savedJson.status.activeEmail, 'tablet@example.com');
    assert.equal(savedJson.status.profiles.length, 1);
    assert.equal(savedJson.status.profiles[0].vaultPresent, true);
    assert.equal(savedJson.status.profiles[0].isActive, true);

    const targetId = savedJson.profile.id;
    const renameRes = JSON.parse((await fetchRaw(addr.port, '/__hakimi__/api/accounts-rename', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ targetId, label: '平板专用' }),
    })).body);
    assert.equal(renameRes.ok, true);
    assert.equal(renameRes.status.profiles[0].label, '平板专用');

    const switchRes = JSON.parse((await fetchRaw(addr.port, '/__hakimi__/api/accounts-switch', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ targetId }),
    })).body);
    assert.equal(switchRes.ok, true);
    assert.equal(switchRes.coldSwitching, true);
    assert.equal(lsRestartCalls, 1);

    const removeRes = JSON.parse((await fetchRaw(addr.port, '/__hakimi__/api/accounts-remove', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ targetId }),
    })).body);
    assert.equal(removeRes.ok, true);
    assert.equal(removeRes.status.profiles.length, 0);

    // 5. Upgrade status
    const upgRes = JSON.parse((await fetchRaw(addr.port, '/__hakimi__/api/upgrade-status', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: '{}',
    })).body);
    assert.equal(upgRes.ok, true);
    assert.equal(upgRes.supported, true);
    assert.equal(upgRes.status, 'idle');
  } finally {
    if (sseReq) sseReq.destroy();
    if (gw) await gw.close();
    await new Promise((r) => mockHub.close(r));
    fs.rmSync(tmpRoot, { recursive: true, force: true });
  }
});
