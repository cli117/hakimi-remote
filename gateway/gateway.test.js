'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const crypto = require('crypto');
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

test('assistant overlay APIs (assist-ask, assist-poll, assist-cancel) select audio-capable model and relay multimodal media', async () => {
  // 1. Unit check selectAssistantModel & summarizeAssistTrajectory
  const mockStatus = {
    userStatus: {
      cascadeModelConfigData: {
        defaultOverrideModelConfig: { modelOrAlias: { model: 'MODEL_CLAUDE_NO_AUDIO' } },
        clientModelConfigs: [
          { label: 'Claude Opus 5.5 (High)', modelOrAlias: { model: 'MODEL_CLAUDE_NO_AUDIO' }, supportedMimeTypes: { 'image/jpeg': true } },
          { label: 'Gemini 4 Hydrogen (High)', modelOrAlias: { model: 'MODEL_HYDROGEN_HIGH' }, supportedMimeTypes: { 'image/jpeg': true, 'audio/mp4': true } },
          { label: 'Gemini 4 Hydrogen (Low)', modelOrAlias: { model: 'MODEL_HYDROGEN_LOW' }, supportedMimeTypes: { 'image/jpeg': true, 'audio/mp4': true } },
          { label: 'Gemini 4 Neon (Medium)', modelOrAlias: { model: 'MODEL_GEMINI_MED' }, supportedMimeTypes: { 'image/jpeg': true, 'audio/mp4': true } },
        ],
      },
    },
  };
  assert.equal(gwMod.selectAssistantModel(mockStatus, false).model, 'MODEL_CLAUDE_NO_AUDIO');
  assert.equal(gwMod.selectAssistantModel(mockStatus, true).model, 'MODEL_HYDROGEN_LOW');
  assert.equal(gwMod.selectAssistantModel(mockStatus, true, 'MODEL_HYDROGEN_HIGH').model, 'MODEL_HYDROGEN_HIGH');
  const catalog = gwMod.extractAssistantModelFamilies(mockStatus);
  const hydro = catalog.families.find((f) => f.shortName === 'Hydrogen');
  assert.ok(hydro);
  assert.deepEqual(hydro.efforts.map((e) => e.effort), ['Low', 'High']);

  const sumRunning = gwMod.summarizeAssistTrajectory({
    status: 'CASCADE_RUN_STATUS_RUNNING',
    numTotalSteps: 2,
    trajectory: {
      steps: [
        { type: 'CORTEX_STEP_TYPE_USER_INPUT' },
        { type: 'CORTEX_STEP_TYPE_PLANNER_RESPONSE', plannerResponse: { thinking: 'checking...', toolCalls: [{ name: 'run_command' }] } },
      ],
    },
  }, 1);
  assert.equal(sumRunning.running, true);
  assert.match(sumRunning.activityText, /执行命令/);

  // 2. End-to-end HTTP test via mock Hub
  let capturedSend = null;
  let canceledId = '';
  let deletedId = '';
  const mockHub = http.createServer((req, res) => {
    let body = '';
    req.on('data', (c) => { body += c.toString('utf8'); });
    req.on('end', () => {
      const parsed = body ? JSON.parse(body) : {};
      if (req.url === '/healthz') {
        res.writeHead(200); return res.end('ok');
      }
      if (req.url.endsWith('/GetUserStatus')) {
        res.writeHead(200, { 'Content-Type': 'application/json' });
        return res.end(JSON.stringify(mockStatus));
      }
      if (req.url.endsWith('/StartCascade')) {
        res.writeHead(200, { 'Content-Type': 'application/json' });
        return res.end(JSON.stringify({ cascadeId: 'assist-cid-001' }));
      }
      if (req.url.endsWith('/SendUserCascadeMessage')) {
        capturedSend = parsed;
        res.writeHead(200, { 'Content-Type': 'application/json' });
        return res.end('{}');
      }
      if (req.url.endsWith('/GetCascadeTrajectory')) {
        res.writeHead(200, { 'Content-Type': 'application/json' });
        return res.end(JSON.stringify({
          status: 'CASCADE_RUN_STATUS_IDLE',
          numTotalSteps: 2,
          trajectory: {
            steps: [
              { type: 'CORTEX_STEP_TYPE_USER_INPUT' },
              { type: 'CORTEX_STEP_TYPE_PLANNER_RESPONSE', plannerResponse: { response: '已帮你把亮度调低到 30%。' } },
            ],
          },
        }));
      }
      if (req.url.endsWith('/CancelCascadeInvocation')) {
        canceledId = parsed.cascadeId;
        res.writeHead(200, { 'Content-Type': 'application/json' });
        return res.end('{}');
      }
      if (req.url.endsWith('/DeleteCascadeTrajectory')) {
        deletedId = parsed.cascadeId;
        res.writeHead(200, { 'Content-Type': 'application/json' });
        return res.end('{}');
      }
      res.writeHead(404); res.end();
    });
  });
  await new Promise((r) => mockHub.listen(0, '127.0.0.1', r));
  const hubPort = mockHub.address().port;

  const gw = gwMod.createCompanionGatewayServer({
    mode: 'local',
    resolveHub: async () => ({ pid: process.pid, httpPort: hubPort, httpsPort: hubPort + 1, lsVersion: '2.39.0', csrfToken: 'tok-assist' }),
  });
  try {
    const addr = await gw.listen(0);
    const modelsRes = JSON.parse((await fetchRaw(addr.port, '/__hakimi__/api/assist-models', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: '{}',
    })).body);
    assert.equal(modelsRes.ok, true);
    assert.ok(modelsRes.families.some((f) => f.shortName === 'Hydrogen'));

    const askRes = JSON.parse((await fetchRaw(addr.port, '/__hakimi__/api/assist-ask', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        modelId: 'MODEL_HYDROGEN_HIGH',
        audioBase64: Buffer.from('FAKE_AAC_AUDIO').toString('base64'),
        audioMimeType: 'audio/mp4',
        imageBase64: Buffer.from('FAKE_JPEG_IMG').toString('base64'),
        imageMimeType: 'image/jpeg',
      }),
    })).body);
    assert.equal(askRes.ok, true);
    assert.equal(askRes.cascadeId, 'assist-cid-001');
    assert.equal(askRes.attachedAudio, true);
    assert.equal(askRes.attachedScreen, true);
    assert.equal(capturedSend.cascadeConfig.plannerConfig.planModel, 'MODEL_HYDROGEN_HIGH');
    assert.equal(capturedSend.media.length, 2);
    assert.equal(capturedSend.media[0].mimeType, 'image/jpeg');
    assert.equal(capturedSend.media[1].mimeType, 'audio/mp4');

    const pollRes = JSON.parse((await fetchRaw(addr.port, '/__hakimi__/api/assist-poll', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ cascadeId: 'assist-cid-001', afterStepIndex: 0 }),
    })).body);
    assert.equal(pollRes.ok, true);
    assert.equal(pollRes.running, false);
    assert.equal(pollRes.replyText, '已帮你把亮度调低到 30%。');

    const cancelRes = JSON.parse((await fetchRaw(addr.port, '/__hakimi__/api/assist-cancel', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ cascadeId: 'assist-cid-001' }),
    })).body);
    assert.equal(cancelRes.ok, true);
    assert.equal(canceledId, 'assist-cid-001');

    const keepRes = JSON.parse((await fetchRaw(addr.port, '/__hakimi__/api/assist-keep', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ cascadeId: 'assist-cid-001' }),
    })).body);
    assert.equal(keepRes.ok, true);

    const cleanupRes = JSON.parse((await fetchRaw(addr.port, '/__hakimi__/api/assist-cleanup', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ cascadeId: 'assist-cid-001' }),
    })).body);
    assert.equal(cleanupRes.ok, true);
    assert.equal(cleanupRes.deleted, true);
    assert.equal(deletedId, 'assist-cid-001');
  } finally {
    await gw.close();
    await new Promise((r) => mockHub.close(r));
  }
});

test('injectCompanionAssetsIntoHtml always replaces stale #t= token while keeping other hash params', () => {
  const html = '<html><head><title>Test</title></head><body></body></html>';
  const injected = gwMod.injectCompanionAssetsIntoHtml(html, 'fresh-tok-999');
  const scriptMatch = injected.match(/<script>([\s\S]*?)<\/script>/);
  assert.ok(scriptMatch);

  // Case 1: stale #t=old -> overwritten with fresh-tok-999
  let replaced1 = '';
  vm.runInNewContext(scriptMatch[1], {
    location: { pathname: '/c/abc', search: '', hash: '#t=expired-old-111' },
    history: { replaceState: (_s, _t, u) => { replaced1 = u; } },
  });
  assert.equal(replaced1, '/c/abc#t=fresh-tok-999');

  // Case 2: mixed hash params -> preserves foo=1, replaces t=
  let replaced2 = '';
  vm.runInNewContext(scriptMatch[1], {
    location: { pathname: '/', search: '?x=1', hash: '#foo=1&t=old&bar=2' },
    history: { replaceState: (_s, _t, u) => { replaced2 = u; } },
  });
  assert.equal(replaced2, '/?x=1#foo=1&bar=2&t=fresh-tok-999');
});

test('isGetAuthStatusValid decodes JSON and Connect protobuf responses accurately', () => {
  // JSON cases
  assert.equal(
    gwMod.isGetAuthStatusValid(200, 'application/json', Buffer.from(JSON.stringify({ authResult: { hasValidAuth: true } }))),
    true
  );
  assert.equal(
    gwMod.isGetAuthStatusValid(200, 'application/json', Buffer.from(JSON.stringify({ authResult: { hasValidAuth: false } }))),
    false
  );
  assert.equal(gwMod.isGetAuthStatusValid(502, 'application/json', Buffer.from('{}')), false);

  // Real unary application/proto wire bytes: field 1 (authResult) -> field 1 (hasValidAuth=true)
  const validProto = Buffer.from([0x0a, 0x02, 0x08, 0x01]);
  const invalidProto = Buffer.from([0x0a, 0x00]);
  const falseProto = Buffer.from([0x0a, 0x02, 0x08, 0x00]);
  assert.equal(gwMod.isGetAuthStatusValid(200, 'application/proto', validProto), true);
  assert.equal(gwMod.isGetAuthStatusValid(200, 'application/proto', invalidProto), false);
  assert.equal(gwMod.isGetAuthStatusValid(200, 'application/proto', falseProto), false);

  // Connect streaming frame envelope (application/connect+proto)
  const framedValid = Buffer.concat([Buffer.from([0x00, 0x00, 0x00, 0x00, validProto.length]), validProto]);
  assert.equal(gwMod.isGetAuthStatusValid(200, 'application/connect+proto', framedValid), true);
});

test('local gateway retries transient GetAuthStatus false-negative once token file exists, without spoofing real sign-out', async () => {
  let authHits = 0;
  let modeBehavior = 'flaky_proto';
  const validProto = Buffer.from([0x0a, 0x02, 0x08, 0x01]);
  const emptyProto = Buffer.from([0x0a, 0x00]);

  const mockHub = http.createServer((req, res) => {
    if (req.url === '/healthz') {
      res.writeHead(200);
      return res.end('ok');
    }
    if (req.url === '/exa.language_server_pb.LanguageServerService/GetAuthStatus') {
      authHits++;
      if (modeBehavior === 'flaky_proto') {
        if (authHits === 1) {
          res.writeHead(200, { 'Content-Type': 'application/proto' });
          return res.end(emptyProto);
        }
        res.writeHead(200, { 'Content-Type': 'application/proto' });
        return res.end(validProto);
      }
      // Always invalid (genuinely revoked or signed out)
      res.writeHead(200, { 'Content-Type': 'application/json' });
      return res.end(JSON.stringify({ authResult: { hasValidAuth: false } }));
    }
    res.writeHead(404);
    res.end();
  });
  await new Promise((r) => mockHub.listen(0, '127.0.0.1', r));
  const hubPort = mockHub.address().port;

  const tmpRoot = fs.mkdtempSync(path.join(os.tmpdir(), 'hakimi-auth-retry-'));
  const tokenPath = path.join(tmpRoot, 'oauth-token');
  fs.writeFileSync(tokenPath, 'valid-local-token', { mode: 0o600 });

  const gw = gwMod.createCompanionGatewayServer({
    mode: 'local',
    oauthTokenPath: tokenPath,
    authRetryDelaysMs: [10, 10],
    resolveHub: async () => ({ pid: process.pid, httpPort: hubPort, httpsPort: hubPort + 1, lsVersion: '2.39.0', csrfToken: 't' }),
  });

  try {
    const addr = await gw.listen(0);

    // 1. Flaky attempt #1 returns empty proto -> gateway retries and gets genuine validProto on attempt #2
    authHits = 0;
    modeBehavior = 'flaky_proto';
    const r1 = await fetchRaw(addr.port, '/exa.language_server_pb.LanguageServerService/GetAuthStatus', {
      method: 'POST',
      headers: { 'Content-Type': 'application/proto' },
      body: '',
    });
    assert.equal(r1.status, 200);
    assert.equal(authHits, 2);
    assert.equal(gwMod.isGetAuthStatusValid(r1.status, r1.headers['content-type'], Buffer.from(r1.body, 'binary')), true);

    // 2. Genuinely revoked token (all attempts fail) -> retries twice then truthfully returns hasValidAuth: false
    authHits = 0;
    modeBehavior = 'always_invalid';
    const r2 = await fetchRaw(addr.port, '/exa.language_server_pb.LanguageServerService/GetAuthStatus', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: '{}',
    });
    assert.equal(r2.status, 200);
    assert.equal(authHits, 3);
    assert.equal(JSON.parse(r2.body).authResult.hasValidAuth, false);

    // 3. No local token file (signed out) -> zero retries, immediate passthrough
    fs.rmSync(tokenPath, { force: true });
    authHits = 0;
    const r3 = await fetchRaw(addr.port, '/exa.language_server_pb.LanguageServerService/GetAuthStatus', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: '{}',
    });
    assert.equal(r3.status, 200);
    assert.equal(authHits, 1);
    assert.equal(JSON.parse(r3.body).authResult.hasValidAuth, false);
  } finally {
    await gw.close();
    await new Promise((r) => mockHub.close(r));
    fs.rmSync(tmpRoot, { recursive: true, force: true });
  }
});

test('discoverLiveHub honors preferredPid and findManagedLocalLsPids finds orphan watchers in /proc', async () => {
  const tmpRoot = fs.mkdtempSync(path.join(os.tmpdir(), 'hakimi-orphan-test-'));
  const tmpDaemon = path.join(tmpRoot, 'daemon');
  const tmpRuntime = path.join(tmpRoot, 'rt');
  const fakeProc = path.join(tmpRoot, 'proc');
  fs.mkdirSync(tmpDaemon, { recursive: true });
  fs.mkdirSync(path.join(tmpRuntime, 'state'), { recursive: true });
  fs.mkdirSync(path.join(fakeProc, '6366'), { recursive: true });
  fs.mkdirSync(path.join(fakeProc, '6373'), { recursive: true });
  fs.mkdirSync(path.join(fakeProc, '9999'), { recursive: true });

  try {
    // 1. discoverLiveHub prefers preferredPid even if another file is newer
    fs.writeFileSync(
      path.join(tmpDaemon, 'ls_aaaa1111.json'),
      JSON.stringify({ pid: 25155, httpPort: 39151, csrfToken: 'tok-a' })
    );
    fs.writeFileSync(
      path.join(tmpDaemon, 'hub_6373.json'),
      JSON.stringify({ pid: 6373, httpPort: 45805, csrfToken: 'tok-b' })
    );
    const chosen = await gwMod.discoverLiveHub({
      daemonDir: tmpDaemon,
      preferredPid: 25155,
      checkPid: () => true,
      checkHealth: async () => true,
    });
    assert.equal(chosen.pid, 25155);

    // 2. findManagedLocalLsPids picks up saved watcherPid + orphaned /proc watcher & LS, ignoring unrelated PID 9999
    const paths = lrMod.getRuntimePaths(tmpRuntime);
    paths.daemonDir = tmpDaemon;
    fs.writeFileSync(paths.lsPidFile, JSON.stringify({ pid: 25155, watcherPid: 25142 }));
    fs.writeFileSync(
      path.join(fakeProc, '6366', 'cmdline'),
      `node\0${tmpRuntime}/local-runtime.js\0--internal-watch-ls\0--runtime-dir\0${tmpRuntime}\0`
    );
    fs.writeFileSync(
      path.join(fakeProc, '6373', 'cmdline'),
      `ld-linux-aarch64.so.1\0${paths.lsBinary}\0--standalone\0`
    );
    fs.writeFileSync(path.join(fakeProc, '9999', 'cmdline'), 'sleep\x0060\x00');

    const pids = lrMod.findManagedLocalLsPids(paths, { procDir: fakeProc });
    assert.equal(pids.has(25155), true);
    assert.equal(pids.has(25142), true);
    assert.equal(pids.has(6366), true);
    assert.equal(pids.has(6373), true);
    assert.equal(pids.has(9999), false);
  } finally {
    fs.rmSync(tmpRoot, { recursive: true, force: true });
  }
});

test('local-runtime start never acquires Termux wake lock unless --wake-lock is explicitly passed', () => {
  assert.equal(lrMod.parseArgs(['start']).wakeLock, false);
  assert.equal(lrMod.parseArgs(['start', '--port', '18081']).wakeLock, false);
  assert.equal(lrMod.parseArgs(['start', '--wake-lock']).wakeLock, true);

  const src = fs.readFileSync(path.join(__dirname, 'local-runtime.js'), 'utf8');
  assert.match(src, /if\s*\(\s*args\.wakeLock\s*===\s*true\s*\)\s*\{\s*tryTermuxWakeLock\(true\);/);
});

test('patchElfBinaryWithCore executes region-unlock-core.py contract (with struct injected), verifies post-patch, and stays idempotent', () => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'hakimi-patch-elf-test-'));
  try {
    // Faithful minimal core implementing the exact region-unlock-core.py API WITHOUT `import struct` at top
    const corePath = path.join(tmpDir, 'region-unlock-core.py');
    fs.writeFileSync(
      corePath,
      [
        'REGION_FUNCS = ("authclient.checkFreeTierEligibility", "authclient.ValidateAndOnboardAccount")',
        'def parse_elf64_container(data, err_cls=RuntimeError):',
        '    if len(data) < 64 or data[:4] != b"\\x7fELF":',
        '        raise err_cls("not an ELF binary")',
        '    mach = struct.unpack_from("<H", data, 18)[0]',
        '    return {"format": "ELF64", "arch": "arm64" if mach == 0xB7 else "x86-64", "text_off": 64, "text_va": 64, "text_size": len(data) - 64}',
        'def find_go_region_funcs(data, container, targets=REGION_FUNCS, err_cls=RuntimeError):',
        '    return {"authclient.checkFreeTierEligibility": {"name": "authclient.checkFreeTierEligibility", "fn_start": 64, "fn_end": len(data)}}, 64, 64, "test", 1',
        'def analyze_region_a64(b, fn_s, fn_e, fn_name=""):',
        '    off = 64',
        '    cur = bytes(b[off:off+4])',
        '    orig = struct.pack("<I", 0xB40009A4)',
        '    patched = struct.pack("<I", 0x1400004D)',
        '    if cur == orig:',
        '        return {"ok": True, "status": "unpatched", "arch": "arm64", "branch_offset": off, "current_bytes": cur, "patched_bytes": patched}',
        '    if cur == patched:',
        '        return {"ok": True, "status": "patched", "arch": "arm64", "branch_offset": off, "current_bytes": cur, "patched_bytes": patched}',
        '    return {"ok": False, "status": "pattern_missing", "error": "unexpected bytes"}',
        'def analyze_region_x64(b, fn_s, fn_e, fn_name=""):',
        '    return {"ok": False, "status": "pattern_missing", "error": "x64 unused in test"}',
        'def select_region_candidate(evaluated):',
        '    return evaluated[0]',
      ].join('\n'),
      'utf8'
    );

    const binPath = path.join(tmpDir, 'language_server');
    const elfBuf = Buffer.alloc(128, 0);
    Buffer.from([0x7f, 0x45, 0x4c, 0x46, 2, 1, 1, 0]).copy(elfBuf, 0);
    elfBuf.writeUInt16LE(0xb7, 18); // EM_AARCH64
    elfBuf.writeUInt32LE(0xb40009a4, 64); // unpatched cbz
    fs.writeFileSync(binPath, elfBuf);

    const first = lrMod.patchElfBinaryWithCore(binPath, corePath);
    assert.equal(first, 'PATCHED @0x40');
    const afterBuf = fs.readFileSync(binPath);
    assert.equal(afterBuf.readUInt32LE(64), 0x1400004d);

    const second = lrMod.patchElfBinaryWithCore(binPath, corePath);
    assert.equal(second, 'ALREADY_PATCHED');

    // Invalid binary produces concise error without dumping inline Python source
    const badPath = path.join(tmpDir, 'not-elf');
    fs.writeFileSync(badPath, Buffer.from('not an elf'));
    assert.throws(
      () => lrMod.patchElfBinaryWithCore(badPath, corePath),
      (err) => {
        assert.match(err.message, /Not a valid ELF64 binary/);
        assert.doesNotMatch(err.message, /import os, struct/);
        return true;
      }
    );
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});

test('local gateway /__hakimi__/health exposes localRuntimeHash and hot-reloads modified local-runtime.js', async () => {
  const tmpRoot = fs.mkdtempSync(path.join(os.tmpdir(), 'hakimi-lr-hash-test-'));
  const distDir = path.join(tmpRoot, 'dist');
  fs.mkdirSync(path.join(distDir, 'i18n'), { recursive: true });
  fs.writeFileSync(path.join(distDir, 'i18n', 'i18n-runtime.js'), '');
  fs.writeFileSync(path.join(distDir, 'i18n', 'zh-CN.json'), '{}');
  fs.writeFileSync(path.join(distDir, 'meter-core.js'), '');
  fs.writeFileSync(path.join(distDir, 'meter-renderer.js'), '');
  fs.writeFileSync(path.join(distDir, 'modular-installer.js'), 'module.exports = { buildMarkdownMainWorldPatchScript: () => "" };');
  fs.writeFileSync(path.join(distDir, 'modules-config.js'), 'module.exports = { loadModulesConfig: () => ({ modules: { chinese: { enabled: true } } }), toggleModule: () => ({ ok: true }) };');
  fs.writeFileSync(path.join(distDir, 'meter-storage.js'), 'module.exports = { getPluginSettings: () => ({ ok: true }), savePluginSettings: () => ({ ok: true }), recordApiCalls: () => ({ ok: true }) };');

  const lrPath = path.join(tmpRoot, 'local-runtime.js');
  const lrV1 = 'module.exports = { getRuntimePaths: (d) => ({ root: d }), checkUpdates: async () => ({ ok: true, hasAnyUpdate: false, official: { installedVersion: "2.39.0", latestVersion: "2.39.0", hasUpdate: false }, hakimi: { installedSha: "aaa1111", latestSha: "aaa1111", hasUpdate: false } }) };\n';
  fs.writeFileSync(lrPath, lrV1);
  const hash1 = crypto.createHash('sha256').update(lrV1).digest('hex');

  const gw = gwMod.createCompanionGatewayServer({
    mode: 'local',
    payloadDistDir: distDir,
    localRuntimeDir: tmpRoot,
    oauthTokenPath: path.join(tmpRoot, 'oauth'),
    resolveHub: async () => null,
  });
  const addr = await gw.listen(0);
  const port = addr.port;

  try {
    const h1 = JSON.parse((await fetchRaw(port, '/__hakimi__/health')).body);
    assert.equal(h1.localRuntimeHash, hash1);

    const sync1 = JSON.parse((await fetchRaw(port, '/__hakimi__/api/upgrade-sync', { method: 'POST', body: '{}' })).body);
    assert.equal(sync1.official.latestVersion, '2.39.0');

    // Update local-runtime.js on disk with different size/content
    const lrV2 = 'module.exports = { getRuntimePaths: (d) => ({ root: d }), checkUpdates: async () => ({ ok: true, hasAnyUpdate: true, official: { installedVersion: "2.39.0", latestVersion: "2.40.0", hasUpdate: true }, hakimi: { installedSha: "aaa1111", latestSha: "bbb2222", hasUpdate: true } }) }; // v2\n';
    fs.writeFileSync(lrPath, lrV2);
    const hash2 = crypto.createHash('sha256').update(lrV2).digest('hex');

    const h2 = JSON.parse((await fetchRaw(port, '/__hakimi__/health')).body);
    assert.equal(h2.localRuntimeHash, hash2);

    const sync2 = JSON.parse((await fetchRaw(port, '/__hakimi__/api/upgrade-sync', { method: 'POST', body: '{}' })).body);
    assert.equal(sync2.official.latestVersion, '2.40.0');
    assert.equal(sync2.hasAnyUpdate, true);
  } finally {
    await gw.close();
    fs.rmSync(tmpRoot, { recursive: true, force: true });
  }
});

test('extractGatewayVersion parses GATEWAY_VERSION cleanly and prevents older remote downgrade checks', () => {
  assert.equal(lrMod.extractGatewayVersion("const GATEWAY_VERSION = '1.4.2';"), '1.4.2');
  assert.equal(lrMod.extractGatewayVersion('const GATEWAY_VERSION = "1.4.3";'), '1.4.3');
  assert.equal(lrMod.extractGatewayVersion('no version here'), '');
  assert.equal(lrMod.compareSemver('1.4.2', '1.4.3') < 0, true);
});
