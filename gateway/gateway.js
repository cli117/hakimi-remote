#!/usr/bin/env node
'use strict';

/**
 * Hakimi Remote Companion Loopback Gateway (Standalone Single-File Edition)
 *
 * - Zero external npm dependencies (Node.js built-ins only).
 * - Strictly binds to 127.0.0.1 (designed exclusively for encrypted SSH -L tunnels).
 * - Strictly READ-ONLY toward /Applications/哈基米.app/Contents/Resources/app.asar;
 *   refuses to touch /Applications/Antigravity.app or .orig in any way.
 * - Zero System Prompt modifications; zero outgoing network request interception.
 * - Auto-discovers the live local desktop language_server (hub_*.json), mints single-use
 *   #t= bootstrap tokens, proxies Hub assets/RPC/WebSockets, and injects Hakimi local UI
 *   enhancements (Chinese i18n, Markdown singleTilde fix, Context Meter, Model Quota).
 */

const fs = require('fs');
const os = require('os');
const path = require('path');
const http = require('http');
const net = require('net');
const crypto = require('crypto');
const { execFileSync } = require('child_process');

const GATEWAY_VERSION = '1.0.0';
const DEFAULT_GATEWAY_PORT = 18080;
const DEFAULT_HAKIMI_ASAR = '/Applications/哈基米.app/Contents/Resources/app.asar';
const HUB_CACHE_TTL_MS = 5000;
const MAX_API_BODY_BYTES = 1024 * 1024;
const OFFICIAL_ANTIGRAVITY_NAMES = new Set(['antigravity.app', 'antigravity.app.orig']);

const ASAR_REQUIRED_ENTRIES = [
  'dist/asar-engine.js',
  'dist/local-api.js',
  'dist/meter-collector.js',
  'dist/meter-core.js',
  'dist/meter-quota-cycle.js',
  'dist/meter-renderer.js',
  'dist/meter-storage.js',
  'dist/modular-installer.js',
  'dist/modules-config.js',
  'dist/i18n/i18n-runtime.js',
  'dist/i18n/zh-CN.json',
];

function computeSelfGatewayHash(filePath = __filename) {
  try {
    return crypto.createHash('sha256').update(fs.readFileSync(filePath)).digest('hex');
  } catch {
    return '';
  }
}

const SELF_GATEWAY_HASH = computeSelfGatewayHash();

function resolveWithExistingAncestor(targetPath) {
  const abs = path.resolve(String(targetPath || ''));
  const pending = [];
  let cur = abs;
  while (true) {
    try {
      if (fs.existsSync(cur)) {
        const real = fs.realpathSync(cur);
        return pending.length ? path.join(real, ...pending.reverse()) : real;
      }
    } catch {}
    const parent = path.dirname(cur);
    if (parent === cur) return abs;
    pending.push(path.basename(cur));
    cur = parent;
  }
}

function isOfficialAntigravityPath(targetPath) {
  if (!targetPath || typeof targetPath !== 'string') return false;
  const check = (candidate) => {
    const normalized = path.resolve(String(candidate || '')).replace(/\/+$/, '').toLowerCase();
    const parts = normalized.split('/').filter(Boolean);
    return parts.some((part) => OFFICIAL_ANTIGRAVITY_NAMES.has(part));
  };
  return check(targetPath) || check(resolveWithExistingAncestor(targetPath));
}

function assertNotOfficialAntigravityPath(targetPath, actionDesc = 'read') {
  if (isOfficialAntigravityPath(targetPath)) {
    throw new Error(`Refusing to ${actionDesc} official Antigravity.app path: ${targetPath}`);
  }
}

function isLoopbackHostHeader(hostHeader) {
  const raw = String(hostHeader || '').trim().toLowerCase();
  if (!raw) return true;
  if (/^127\.0\.0\.1(?::\d+)?$/.test(raw)) return true;
  if (/^localhost(?::\d+)?$/.test(raw)) return true;
  if (/^\[::1\](?::\d+)?$/.test(raw)) return true;
  return false;
}

// ---------------------------------------------------------------------------
// Minimal Pure-Node Read-Only ASAR Reader & Cache Extractor
// ---------------------------------------------------------------------------
function readAsarHeaderReadOnly(asarPath) {
  assertNotOfficialAntigravityPath(asarPath, 'read');
  const fd = fs.openSync(asarPath, 'r');
  try {
    const pre = Buffer.alloc(16);
    const n = fs.readSync(fd, pre, 0, 16, 0);
    if (n < 16 || pre.readUInt32LE(0) !== 4) {
      throw new Error(`Invalid ASAR header magic in ${asarPath}`);
    }
    const headerSizeField = pre.readUInt32LE(4);
    const strLen = pre.readUInt32LE(12);
    const headerBuf = Buffer.alloc(strLen);
    let readTotal = 0;
    while (readTotal < strLen) {
      const chunk = fs.readSync(fd, headerBuf, readTotal, strLen - readTotal, 16 + readTotal);
      if (chunk <= 0) break;
      readTotal += chunk;
    }
    if (readTotal !== strLen) {
      throw new Error(`Truncated ASAR header in ${asarPath}`);
    }
    return {
      header: JSON.parse(headerBuf.toString('utf8')),
      dataOffset: 8 + headerSizeField,
    };
  } finally {
    fs.closeSync(fd);
  }
}

function getAsarNode(header, relPath) {
  const parts = String(relPath || '')
    .replace(/^[\\/]+/, '')
    .split(/[\\/]+/)
    .filter(Boolean);
  let node = header;
  for (const part of parts) {
    if (!node || !node.files || !Object.prototype.hasOwnProperty.call(node.files, part)) {
      return null;
    }
    node = node.files[part];
  }
  return { node, parts };
}

function extractAsarSubsetReadOnly(asarPath, targetRootDir, entries = ASAR_REQUIRED_ENTRIES) {
  assertNotOfficialAntigravityPath(asarPath, 'read');
  const { header, dataOffset } = readAsarHeaderReadOnly(asarPath);
  const fd = fs.openSync(asarPath, 'r');
  try {
    for (const relPath of entries) {
      const found = getAsarNode(header, relPath);
      if (!found || !found.node || found.node.files) {
        throw new Error(`Missing required Hakimi ASAR entry: ${relPath}`);
      }
      const { node, parts } = found;
      let content;
      if (node.unpacked) {
        content = fs.readFileSync(path.join(`${asarPath}.unpacked`, ...parts));
      } else {
        const size = Number(node.size || 0);
        const offset = Number(node.offset || 0);
        content = Buffer.alloc(size);
        let readTotal = 0;
        while (readTotal < size) {
          const n = fs.readSync(fd, content, readTotal, size - readTotal, dataOffset + offset + readTotal);
          if (n <= 0) break;
          readTotal += n;
        }
        if (readTotal !== size) {
          throw new Error(`Truncated ASAR entry: ${relPath}`);
        }
      }
      const destPath = path.join(targetRootDir, ...parts);
      fs.mkdirSync(path.dirname(destPath), { recursive: true });
      fs.writeFileSync(destPath, content);
    }
  } finally {
    fs.closeSync(fd);
  }
}

function createHakimiAsarResourceLoader(options = {}) {
  const asarPath = options.hakimiAsarPath || DEFAULT_HAKIMI_ASAR;
  const cacheBaseDir = options.asarCacheDir || path.join(os.homedir(), '.hakimi-remote', 'asar-cache');
  const directDistDir = options.payloadDistDir || null;

  let loadedSig = '';
  let loadedBundle = null;

  function loadFromDistDir(distDir, sig) {
    const modularInstaller = require(path.join(distDir, 'modular-installer.js'));
    const modulesConfig = require(path.join(distDir, 'modules-config.js'));
    const meterCollector = require(path.join(distDir, 'meter-collector.js'));
    const coreCode = fs.readFileSync(path.join(distDir, 'meter-core.js'), 'utf8');
    const rawRendererCode = fs.readFileSync(path.join(distDir, 'meter-renderer.js'), 'utf8');
    const dictRaw = fs.readFileSync(path.join(distDir, 'i18n', 'zh-CN.json'), 'utf8');
    const runtimeRaw = fs.readFileSync(path.join(distDir, 'i18n', 'i18n-runtime.js'), 'utf8');

    const markdownFixScript = typeof modularInstaller.buildMarkdownMainWorldPatchScript === 'function'
      ? modularInstaller.buildMarkdownMainWorldPatchScript()
      : '';
    const patchedRendererCode = patchMeterRendererForCompanion(rawRendererCode);

    return {
      sig,
      distDir,
      markdownFixScript,
      i18nBundle: buildCompanionI18nBundleFromSources(dictRaw, runtimeRaw),
      meterBundle: `${coreCode}\n${patchedRendererCode}\n`,
      loadModulesConfig: modulesConfig.loadModulesConfig,
      saveModulesConfig: modulesConfig.saveModulesConfig,
      normalizeClientLanguage: modulesConfig.normalizeClientLanguage,
      collectTokenHistoryAsync: meterCollector.collectTokenHistoryAsync,
      recordModelCalls: meterCollector.recordModelCalls,
      getPluginSettings: meterCollector.getPluginSettings,
      savePluginSettings: meterCollector.savePluginSettings,
    };
  }

  function pruneOldCacheDirs(keepDirName) {
    try {
      if (!fs.existsSync(cacheBaseDir)) return;
      for (const name of fs.readdirSync(cacheBaseDir)) {
        if (name === keepDirName) continue;
        try {
          fs.rmSync(path.join(cacheBaseDir, name), { recursive: true, force: true });
        } catch {}
      }
    } catch {}
  }

  function ensureLoaded() {
    if (directDistDir) {
      if (loadedBundle) return loadedBundle;
      loadedSig = `dir:${directDistDir}`;
      loadedBundle = loadFromDistDir(directDistDir, loadedSig);
      return loadedBundle;
    }

    assertNotOfficialAntigravityPath(asarPath, 'read');
    if (!fs.existsSync(asarPath)) {
      throw new Error(`未找到 ${asarPath}，请先在公司 Mac 安装 哈基米.app`);
    }
    const st = fs.statSync(asarPath);
    const sig = `${st.size}-${Math.trunc(st.mtimeMs)}`;
    if (loadedBundle && loadedSig === sig) {
      return loadedBundle;
    }

    const slotDir = path.join(cacheBaseDir, sig);
    const readyMarker = path.join(slotDir, '.ready');
    if (!fs.existsSync(readyMarker)) {
      const tmpDir = `${slotDir}.tmp.${process.pid}.${Date.now()}`;
      try {
        fs.mkdirSync(tmpDir, { recursive: true });
        extractAsarSubsetReadOnly(asarPath, tmpDir, ASAR_REQUIRED_ENTRIES);
        fs.writeFileSync(path.join(tmpDir, '.ready'), `${sig}\n`, 'utf8');
        fs.rmSync(slotDir, { recursive: true, force: true });
        fs.renameSync(tmpDir, slotDir);
      } catch (err) {
        try { fs.rmSync(tmpDir, { recursive: true, force: true }); } catch {}
        throw err;
      }
      pruneOldCacheDirs(sig);
    }

    loadedSig = sig;
    loadedBundle = loadFromDistDir(path.join(slotDir, 'dist'), sig);
    return loadedBundle;
  }

  return {
    ensureLoaded,
    isReady() {
      try {
        ensureLoaded();
        return true;
      } catch {
        return false;
      }
    },
  };
}

/**
 * In-memory compatibility shim for stock Hakimi meter-renderer.js so the main
 * antigravity-hakimi repository stays completely untouched.
 * Only permits http: when BOTH globalThis.__HAKIMI_COMPANION__ === true AND
 * location.hostname === '127.0.0.1'.
 */
function patchMeterRendererForCompanion(rendererCode) {
  if (typeof rendererCode !== 'string' || !rendererCode) return rendererCode;
  let out = rendererCode;
  if (!out.includes('__HAKIMI_COMPANION__')) {
    const guardRe = /if\s*\(\s*location\.protocol\s*!==\s*(['"])https:\1\s*\|\|\s*location\.hostname\s*!==\s*(['"])127\.0\.0\.1\2\s*\)\s*return\s*;/;
    if (guardRe.test(out)) {
      out = out.replace(
        guardRe,
        "if ((location.protocol !== 'https:' && !(globalThis.__HAKIMI_COMPANION__ === true && location.protocol === 'http:')) || location.hostname !== '127.0.0.1') return;"
      );
    }
  }
  // Mobile companion fix: when quota card is docked near top of viewport, open shortcuts popover downward instead of clipping off the top edge.
  if (!out.includes('__HAKIMI_SHORTCUTS_DOWNWARD_FIX__')) {
    const shortcutsPosRe = /if\s*\(\s*left\s*\+\s*popWidth\s*>\s*vw\s*-\s*12\s*\)\s*\{\s*left\s*=\s*Math\.max\(10,\s*Math\.min\(vw\s*-\s*popWidth\s*-\s*10,\s*Math\.round\(rect\.left\)\)\);\s*bottom\s*=\s*Math\.max\(12,\s*Math\.round\(vh\s*-\s*rect\.top\s*\+\s*8\)\);\s*\}\s*msDom\.popover\.style\.left\s*=\s*`\$\{Math\.round\(left\)\}px`;\s*msDom\.popover\.style\.bottom\s*=\s*`\$\{Math\.max\(10,\s*Math\.min\(vh\s*-\s*140,\s*bottom\)\)\}px`;/;
    if (shortcutsPosRe.test(out)) {
      out = out.replace(
        shortcutsPosRe,
        `/* __HAKIMI_SHORTCUTS_DOWNWARD_FIX__ */
        if (left + popWidth > vw - 12) {
          left = Math.max(10, Math.min(vw - popWidth - 10, Math.round((vw - popWidth) / 2)));
          const spaceBelow = vh - rect.bottom - 16;
          const spaceAbove = rect.top - 16;
          if (spaceBelow >= spaceAbove) {
            const top = Math.max(12, Math.min(vh - 200, Math.round(rect.bottom + 8)));
            msDom.popover.style.left = \`\${Math.round(left)}px\`;
            msDom.popover.style.top = \`\${top}px\`;
            msDom.popover.style.bottom = 'auto';
            msDom.popover.style.maxHeight = \`\${Math.max(180, vh - top - 16)}px\`;
            return;
          }
          bottom = Math.max(12, Math.round(vh - rect.top + 8));
        }
        msDom.popover.style.top = 'auto';
        msDom.popover.style.maxHeight = '';
        msDom.popover.style.left = \`\${Math.round(left)}px\`;
        msDom.popover.style.bottom = \`\${Math.max(10, Math.min(vh - 140, bottom))}px\`;`
      );
    }
  }
  return out;
}

// ---------------------------------------------------------------------------
// Local Hub Discovery, Auth Minting & RPC Helpers
// ---------------------------------------------------------------------------
function isHubProcessAlive(pid, appDataDir = 'antigravity') {
  const num = Number(pid);
  if (!Number.isInteger(num) || num < 1) return false;
  try {
    process.kill(num, 0);
  } catch {
    return false;
  }
  if (process.platform === 'darwin' || process.platform === 'linux') {
    try {
      const cmd = execFileSync('ps', ['-p', String(num), '-o', 'args='], {
        encoding: 'utf8',
        timeout: 2000,
        stdio: ['ignore', 'pipe', 'ignore'],
      }).trim();
      const padded = ` ${cmd} `;
      if (!padded.includes('language_server')) return false;
      if (!padded.includes(` --app_data_dir ${appDataDir} `) && !padded.includes(` --app_data_dir=${appDataDir} `)) {
        return false;
      }
      if (padded.includes(' --app_data_dir antigravity-cli ') || padded.includes(' --app_data_dir=antigravity-cli ')) {
        return false;
      }
      return true;
    } catch {
      return false;
    }
  }
  return true;
}

function httpRequestLocal(port, reqPath, options = {}) {
  return new Promise((resolve, reject) => {
    const method = options.method || 'GET';
    const headers = Object.assign({}, options.headers || {});
    let bodyStr = null;
    if (options.body !== undefined && options.body !== null) {
      bodyStr = typeof options.body === 'string' ? options.body : JSON.stringify(options.body);
      if (!headers['Content-Type']) headers['Content-Type'] = 'application/json';
      headers['Content-Length'] = Buffer.byteLength(bodyStr);
    }
    const req = http.request(
      {
        hostname: '127.0.0.1',
        port,
        path: reqPath,
        method,
        headers,
      },
      (res) => {
        let data = '';
        res.on('data', (chunk) => {
          data += chunk;
        });
        res.on('end', () => {
          resolve({ statusCode: res.statusCode || 0, headers: res.headers, body: data });
        });
      }
    );
    req.setTimeout(options.timeoutMs || 5000, () => req.destroy(new Error('Local hub request timeout')));
    req.on('error', reject);
    if (bodyStr !== null) req.write(bodyStr);
    req.end();
  });
}

async function checkHubHealthz(httpPort) {
  const port = Number(httpPort);
  if (!Number.isInteger(port) || port < 1 || port > 65535) return false;
  try {
    const res = await httpRequestLocal(port, '/healthz', { timeoutMs: 2000 });
    return res.statusCode === 200;
  } catch {
    return false;
  }
}

async function discoverLiveHub(options = {}) {
  const daemonDir = options.daemonDir || path.join(os.homedir(), '.gemini', 'antigravity', 'daemon');
  const appDataDir = options.appDataDir || 'antigravity';
  const checkPid = typeof options.checkPid === 'function'
    ? options.checkPid
    : (pid) => isHubProcessAlive(pid, appDataDir);
  const checkHealth = typeof options.checkHealth === 'function' ? options.checkHealth : checkHubHealthz;

  if (!fs.existsSync(daemonDir)) return null;
  let files;
  try {
    files = fs.readdirSync(daemonDir).filter((f) => /^hub_\d+\.json$/.test(f));
  } catch {
    return null;
  }

  const candidates = [];
  for (const name of files) {
    const full = path.join(daemonDir, name);
    try {
      const st = fs.statSync(full);
      if (!st.isFile()) continue;
      const parsed = JSON.parse(fs.readFileSync(full, 'utf8'));
      const pid = Number(parsed?.pid || 0);
      const httpPort = Number(parsed?.httpPort || 0);
      const httpsPort = Number(parsed?.httpsPort || 0);
      const csrfToken = String(parsed?.csrfToken || '').trim();
      const lsVersion = String(parsed?.lsVersion || '').trim();
      if (!pid || !httpPort || !csrfToken) continue;
      candidates.push({ file: full, mtimeMs: st.mtimeMs, pid, httpPort, httpsPort, csrfToken, lsVersion });
    } catch {}
  }

  candidates.sort((a, b) => b.mtimeMs - a.mtimeMs);
  for (const cand of candidates) {
    if (!checkPid(cand.pid)) continue;
    const healthy = await checkHealth(cand.httpPort);
    if (healthy) return cand;
  }
  return null;
}

async function mintBootstrapTokenForHub(hub) {
  if (!hub || !hub.httpPort || !hub.csrfToken) return null;
  try {
    const res = await httpRequestLocal(hub.httpPort, '/auth/mint', {
      method: 'POST',
      headers: {
        'x-codeium-csrf-token': hub.csrfToken,
        'Content-Type': 'application/json',
      },
      body: '{}',
      timeoutMs: 4000,
    });
    if (res.statusCode !== 200) return null;
    const parsed = JSON.parse(res.body);
    return typeof parsed?.bootstrapToken === 'string' && parsed.bootstrapToken.trim()
      ? parsed.bootstrapToken.trim()
      : null;
  } catch {
    return null;
  }
}

async function callHubRpc(hub, method, body = {}) {
  if (!hub || !hub.httpPort || !hub.csrfToken) {
    throw new Error('公司 Mac 哈基米服务尚未就绪');
  }
  const res = await httpRequestLocal(
    hub.httpPort,
    `/exa.language_server_pb.LanguageServerService/${method}`,
    {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        'Connect-Protocol-Version': '1',
        'x-codeium-csrf-token': hub.csrfToken,
      },
      body: body || {},
      timeoutMs: 20000,
    }
  );
  if (res.statusCode !== 200) {
    throw new Error(`Hub RPC ${method} HTTP ${res.statusCode}: ${res.body.slice(0, 200)}`);
  }
  return JSON.parse(res.body || '{}');
}

function readJsonBody(req) {
  return new Promise((resolve, reject) => {
    let raw = '';
    let size = 0;
    req.on('data', (chunk) => {
      size += chunk.length;
      if (size > MAX_API_BODY_BYTES) {
        reject(new Error('Request body too large'));
        req.destroy();
        return;
      }
      raw += chunk.toString('utf8');
    });
    req.on('end', () => {
      if (!raw.trim()) return resolve({});
      try {
        resolve(JSON.parse(raw));
      } catch {
        reject(new Error('Invalid JSON body'));
      }
    });
    req.on('error', reject);
  });
}

// ---------------------------------------------------------------------------
// Companion UI Asset Builders
// ---------------------------------------------------------------------------
function buildCompanionBridgeScript(meta = {}) {
  const hostLabel = String(meta.hostLabel || os.hostname() || 'Mac').trim();
  const chineseCfg = meta.chineseConfig || { enabled: true, language: 'zh-CN' };
  const settingsSnap = meta.settingsSnap || null;
  return `(function () {
  'use strict';
  if (globalThis.__HAKIMI_COMPANION_BRIDGE_READY__) return;
  globalThis.__HAKIMI_COMPANION_BRIDGE_READY__ = true;
  globalThis.__HAKIMI_COMPANION__ = true;
  globalThis.__AGContextMeterRemote = {
    kind: 'ssh',
    hostId: 'companion',
    label: ${JSON.stringify(hostLabel)}
  };
  globalThis.__AGY_I18N_CONFIG__ = ${JSON.stringify(chineseCfg)};
  globalThis.__AGY_CHINESE_CONFIG__ = globalThis.__AGY_I18N_CONFIG__;
  ${settingsSnap ? `globalThis.__AGContextMeterSettings = ${JSON.stringify(settingsSnap)};` : ''}

  async function apiPost(endpoint, payload) {
    const res = await fetch('/__hakimi__/api/' + endpoint, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(payload === undefined ? {} : payload)
    });
    const text = await res.text();
    let parsed = null;
    try { parsed = JSON.parse(text); } catch {}
    if (!res.ok) {
      return parsed || { ok: false, error: 'HTTP ' + res.status };
    }
    return parsed || { ok: true };
  }

  globalThis.contextMeterAPI = {
    getTokenHistory: (force) => apiPost('token-history', { force: force === true }),
    syncOverlay: () => Promise.resolve({ ok: true }),
    recordCalls: (calls) => apiPost('record-calls', { calls: Array.isArray(calls) ? calls : [] }),
    getSettings: (opts) => apiPost('get-settings', opts || {}),
    saveSettings: (payload) => apiPost('save-settings', payload || {}),
    saveQuotaCycleConfig: () => Promise.resolve({ ok: false, supported: false, error: '移动端伴侣模式不支持拼车本机周期修改' }),
    resetQuotaCycle: () => Promise.resolve({ ok: false, supported: false }),
    calibrateQuotaCycle: () => Promise.resolve({ ok: false, supported: false }),
    openExternal: (url) => {
      try { if (typeof url === 'string' && /^https?:\\/\\//i.test(url)) window.open(url, '_blank', 'noopener,noreferrer'); } catch {}
      return Promise.resolve({ ok: true });
    },
    compactSession: (cascadeId) => apiPost('compact-session', { cascadeId: String(cascadeId || '') }),
    runCodeBlock: () => Promise.resolve({ ok: false, error: '移动端伴侣模式暂不开放一键本机执行' }),
    stopCodeBlockRun: () => Promise.resolve({ ok: true }),
    resolveCodeBlockCwd: () => Promise.resolve({ ok: false }),
    onCodeBlockRunEvent: () => () => {},
    getFileOpenWithApps: () => Promise.resolve({ ok: true, apps: [] }),
    resolveLocalFile: () => Promise.resolve({ ok: false }),
    revealLocalFile: () => Promise.resolve({ ok: false }),
    openFileWithApp: () => Promise.resolve({ ok: false }),
    copyLocalFile: () => Promise.resolve({ ok: false }),
    getCliUnlockStatus: () => Promise.resolve({ ok: true, supported: false }),
    applyCliUnlock: () => Promise.resolve({ ok: false, supported: false }),
    networkSettings: () => Promise.resolve({ ok: false, supported: false }),
    sleepBlockerSettings: () => Promise.resolve({ ok: false, supported: false }),
    restartHost: () => Promise.resolve({ ok: false, error: '移动端伴侣模式禁止重启远端宿主' }),
    restartLanguageServers: () => Promise.resolve({ ok: false, error: '移动端伴侣模式禁止重启远端服务' }),
    getModulesStatus: () => apiPost('modules-status', {}),
    toggleModule: (name, enable, opts) => apiPost('toggle-module', { name, enable, opts: opts || {} }),
    getAccountsStatus: () => Promise.resolve({ ok: true, supported: false, accounts: [] }),
    saveCurrentAccount: () => Promise.resolve({ ok: false, supported: false }),
    switchAccount: () => Promise.resolve({ ok: false, supported: false }),
    prepareAddAccount: () => Promise.resolve({ ok: false, supported: false }),
    renameAccount: () => Promise.resolve({ ok: false, supported: false }),
    removeAccount: () => Promise.resolve({ ok: false, supported: false }),
    getHakimiUpgradeStatus: () => Promise.resolve({ ok: true, supported: false }),
    syncHakimiUpgrade: () => Promise.resolve({ ok: false, supported: false }),
    installHakimiUpgrade: () => Promise.resolve({ ok: false, supported: false }),
    onHakimiUpgradeChanged: () => () => {},
    getHakimiIconStatus: () => Promise.resolve({ ok: true, supported: false }),
    pickHakimiIconFile: () => Promise.resolve({ ok: false, supported: false }),
    previewHakimiIcon: () => Promise.resolve({ ok: false, supported: false }),
    applyHakimiIcon: () => Promise.resolve({ ok: false, supported: false }),
    restoreHakimiIcon: () => Promise.resolve({ ok: false, supported: false }),
    getFilePathForDrop: () => ''
  };
})();
`;
}

function buildCompanionMobileCss() {
  return `/* Hakimi Companion Mobile & Tablet Ergonomics */
html, body, #root {
  height: 100%;
  margin: 0;
  padding: 0;
  overflow: hidden;
  -webkit-overflow-scrolling: touch;
  overscroll-behavior: contain;
}
@media (max-width: 768px) {
  /* Reserve dedicated space in mobile title bar so conversation titles truncate cleanly before the quota & context rings */
  [data-testid="mobile-title-bar"] > :first-child {
    padding-right: 60px !important;
  }
  #ag-context-meter[data-dock="fixed"] {
    top: 10px !important;
    right: 104px !important;
    left: auto !important;
    max-width: calc(100vw - 160px) !important;
  }
  #ag-model-quota-host[data-dock="fixed"][data-minimized="true"] {
    top: 9px !important;
    right: 138px !important;
    left: auto !important;
    bottom: auto !important;
    width: auto !important;
  }
  #ag-model-quota-host[data-dock="fixed"]:not([data-minimized="true"]) {
    top: 52px !important;
    right: 12px !important;
    left: auto !important;
    bottom: auto !important;
    width: min(280px, calc(100vw - 24px)) !important;
  }
}
`;
}

function buildCompanionI18nBundleFromSources(dictRaw, runtimeRaw) {
  return `(function () {
  try {
    var cfg = globalThis.__AGY_I18N_CONFIG__ || globalThis.__AGY_CHINESE_CONFIG__;
    if (cfg && (cfg.enabled === false || cfg.language === 'en')) return;
    globalThis.__AGY_I18N_CONFIG__ = cfg || { enabled: true, language: 'zh-CN' };
    globalThis.__AGY_I18N_DATA__ = ${dictRaw};
    if (typeof window !== 'undefined') {
      window.__AGY_I18N_CONFIG__ = globalThis.__AGY_I18N_CONFIG__;
      window.__AGY_I18N_DATA__ = globalThis.__AGY_I18N_DATA__;
      ${runtimeRaw}
    }
  } catch (e) {}
})();
`;
}

function injectCompanionAssetsIntoHtml(html, bootstrapToken = null) {
  if (typeof html !== 'string' || !html) return html;
  const authBootSnippet = bootstrapToken
    ? `<script>(function(){try{var t=${JSON.stringify(bootstrapToken)};var h=location.hash||'';if(!/(?:^|[#&])t=/.test(h)){history.replaceState(null,'',location.pathname+location.search+'#t='+encodeURIComponent(t));}}catch(e){}})();</script>`
    : '';
  const headInjection = [
    authBootSnippet,
    '<script src="/__hakimi__/markdown-fix.js"></script>',
    '<script src="/__hakimi__/bridge.js"></script>',
    '<link rel="stylesheet" href="/__hakimi__/mobile.css" />',
  ]
    .filter(Boolean)
    .join('\n');
  const bodyInjection = [
    '<script defer src="/__hakimi__/i18n.js"></script>',
    '<script defer src="/__hakimi__/meter.js"></script>',
  ].join('\n');

  let out = html;
  if (/<head[^>]*>/i.test(out)) {
    out = out.replace(/<head[^>]*>/i, (m) => `${m}\n${headInjection}`);
  } else {
    out = `${headInjection}\n${out}`;
  }
  if (/<\/body>/i.test(out)) {
    out = out.replace(/<\/body>/i, `${bodyInjection}\n</body>`);
  } else {
    out = `${out}\n${bodyInjection}`;
  }
  return out;
}

// ---------------------------------------------------------------------------
// Gateway HTTP + WebSocket Server
// ---------------------------------------------------------------------------
function createCompanionGatewayServer(options = {}) {
  const hostLabel = options.hostLabel || os.hostname() || 'Mac';
  const gatewayHash = typeof options.gatewayHash === 'string' ? options.gatewayHash : SELF_GATEWAY_HASH;
  const resolveHubFn = typeof options.resolveHub === 'function' ? options.resolveHub : null;
  const resourceLoader = createHakimiAsarResourceLoader({
    hakimiAsarPath: options.hakimiAsarPath,
    asarCacheDir: options.asarCacheDir,
    payloadDistDir: options.payloadDistDir,
  });

  let cachedHub = null;
  let cachedHubAt = 0;
  const mobileCss = buildCompanionMobileCss();

  async function getActiveHub(force = false) {
    const now = Date.now();
    if (!force && cachedHub && now - cachedHubAt < HUB_CACHE_TTL_MS) {
      return cachedHub;
    }
    const found = resolveHubFn
      ? await resolveHubFn()
      : await discoverLiveHub({ daemonDir: options.daemonDir, appDataDir: options.appDataDir });
    cachedHub = found || null;
    cachedHubAt = now;
    return cachedHub;
  }

  function sendJson(res, status, data) {
    const body = JSON.stringify(data);
    res.writeHead(status, {
      'Content-Type': 'application/json; charset=utf-8',
      'Cache-Control': 'no-store',
      'Content-Length': Buffer.byteLength(body),
    });
    res.end(body);
  }

  function sendOfflinePage(res, detail) {
    const html = `<!doctype html><html lang="zh-CN"><head><meta charset="utf-8"/><meta name="viewport" content="width=device-width,initial-scale=1"/><title>哈基米伴侣网关</title><style>body{font-family:-apple-system,BlinkMacSystemFont,sans-serif;background:#0f172a;color:#e2e8f0;display:flex;align-items:center;justify-content:center;min-height:100vh;margin:0;padding:20px;box-sizing:border-box}.card{max-width:420px;background:#1e293b;border:1px solid #334155;border-radius:16px;padding:24px}h1{margin:0 0 12px;font-size:18px;color:#fff}p{margin:0 0 14px;font-size:14px;line-height:1.6;color:#94a3b8}button{background:#3b82f6;color:#fff;border:0;border-radius:10px;padding:10px 18px;font-size:14px;font-weight:600;cursor:pointer}</style></head><body><div class="card"><h1>未检测到运行中的 哈基米.app</h1><p>${String(detail || '请先确认公司 Mac 上已打开 哈基米.app，然后点下方重试。').replace(/[<>&]/g, '')}</p><button onclick="location.reload()">重新连接</button></div></body></html>`;
    res.writeHead(503, {
      'Content-Type': 'text/html; charset=utf-8',
      'Cache-Control': 'no-store',
      'Content-Length': Buffer.byteLength(html),
    });
    res.end(html);
  }

  async function handleCompanionApi(req, res, apiName) {
    if (req.method !== 'POST') {
      return sendJson(res, 405, { ok: false, error: 'Method Not Allowed' });
    }
    let body;
    try {
      body = await readJsonBody(req);
    } catch (e) {
      return sendJson(res, 400, { ok: false, error: e.message });
    }

    try {
      const bundle = resourceLoader.ensureLoaded();
      if (apiName === 'token-history') {
        const hub = await getActiveHub(false);
        const remoteOpts = hub
          ? {
              remoteHostId: 'companion',
              requestFn: (method, payload) => callHubRpc(hub, method, payload),
            }
          : null;
        const data = await bundle.collectTokenHistoryAsync({
          force: body?.force === true,
          ...(remoteOpts ? { remoteUserStatusOptions: remoteOpts } : {}),
        });
        return sendJson(res, 200, { ok: true, data });
      }
      if (apiName === 'record-calls') {
        const calls = Array.isArray(body?.calls) ? body.calls : [];
        const resRec = bundle.recordModelCalls(calls);
        return sendJson(res, 200, { ok: true, data: resRec });
      }
      if (apiName === 'get-settings') {
        return sendJson(res, 200, bundle.getPluginSettings(body || {}));
      }
      if (apiName === 'save-settings') {
        return sendJson(res, 200, bundle.savePluginSettings(body || {}));
      }
      if (apiName === 'modules-status') {
        return sendJson(res, 200, { ok: true, data: bundle.loadModulesConfig() });
      }
      if (apiName === 'toggle-module') {
        const cfg = bundle.loadModulesConfig();
        if (body?.name === 'chinese') {
          const lang = body?.opts?.language
            ? bundle.normalizeClientLanguage(body.opts.language)
            : body?.enable === false
              ? 'en'
              : 'zh-CN';
          cfg.modules.chinese.language = lang;
          cfg.modules.chinese.enabled = lang !== 'en';
          cfg.modules.chinese.lastUpdated = new Date().toISOString();
          bundle.saveModulesConfig(cfg);
        }
        return sendJson(res, 200, { ok: true, data: cfg });
      }
      if (apiName === 'compact-session') {
        const cascadeId = String(body?.cascadeId || '').trim();
        if (!cascadeId) return sendJson(res, 400, { ok: false, error: '缺少 cascadeId' });
        const hub = await getActiveHub(false);
        if (!hub) return sendJson(res, 503, { ok: false, error: '远端哈基米服务未运行' });
        const cmdRes = await callHubRpc(hub, 'GetSlashCommands', { cascadeId });
        const list = cmdRes?.slashCommands || cmdRes?.commands || [];
        const compactCmd = Array.isArray(list)
          ? list.find((c) => /^\/?compact$/i.test(String(c?.name || c?.command || '').trim()))
          : null;
        await callHubRpc(hub, 'SendUserCascadeMessage', {
          cascadeId,
          items: [{ text: compactCmd?.command || '/compact' }],
        });
        return sendJson(res, 200, { ok: true });
      }
      return sendJson(res, 404, { ok: false, error: `Unknown API: ${apiName}` });
    } catch (e) {
      return sendJson(res, 500, { ok: false, error: e?.message || String(e) });
    }
  }

  async function handleRequest(req, res) {
    if (!isLoopbackHostHeader(req.headers.host)) {
      res.writeHead(403, { 'Content-Type': 'text/plain; charset=utf-8' });
      res.end('Forbidden: loopback host required');
      return;
    }

    const rawUrl = req.url || '/';
    let pathname = '/';
    try {
      pathname = new URL(rawUrl, 'http://127.0.0.1').pathname;
    } catch {}

    // 1. Gateway health & internal Hakimi companion assets/APIs
    if (pathname === '/__hakimi__/health') {
      const hub = await getActiveHub(true);
      return sendJson(res, 200, {
        ok: true,
        companion: true,
        gatewayVersion: GATEWAY_VERSION,
        gatewayHash,
        hostname: hostLabel,
        hubAlive: Boolean(hub),
        hubPid: hub ? hub.pid : null,
        lsVersion: hub ? hub.lsVersion : null,
        httpPort: hub ? hub.httpPort : null,
        httpsPort: hub ? hub.httpsPort : null,
        asarReady: resourceLoader.isReady(),
      });
    }

    if (pathname === '/__hakimi__/mobile.css') {
      res.writeHead(200, {
        'Content-Type': 'text/css; charset=utf-8',
        'Cache-Control': 'no-cache',
      });
      res.end(mobileCss);
      return;
    }

    if (pathname === '/__hakimi__/markdown-fix.js') {
      const bundle = resourceLoader.ensureLoaded();
      res.writeHead(200, {
        'Content-Type': 'application/javascript; charset=utf-8',
        'Cache-Control': 'no-cache',
      });
      res.end(bundle.markdownFixScript);
      return;
    }

    if (pathname === '/__hakimi__/bridge.js') {
      let chineseConfig = { enabled: true, language: 'zh-CN' };
      let settingsSnap = null;
      try {
        const bundle = resourceLoader.ensureLoaded();
        const cfg = bundle.loadModulesConfig();
        if (cfg?.modules?.chinese) chineseConfig = cfg.modules.chinese;
        const snap = bundle.getPluginSettings();
        if (snap && snap.ok) settingsSnap = snap;
      } catch {}
      const js = buildCompanionBridgeScript({ hostLabel, chineseConfig, settingsSnap });
      res.writeHead(200, {
        'Content-Type': 'application/javascript; charset=utf-8',
        'Cache-Control': 'no-store',
      });
      res.end(js);
      return;
    }

    if (pathname === '/__hakimi__/i18n.js') {
      const bundle = resourceLoader.ensureLoaded();
      res.writeHead(200, {
        'Content-Type': 'application/javascript; charset=utf-8',
        'Cache-Control': 'no-cache',
      });
      res.end(bundle.i18nBundle);
      return;
    }

    if (pathname === '/__hakimi__/meter.js') {
      const bundle = resourceLoader.ensureLoaded();
      res.writeHead(200, {
        'Content-Type': 'application/javascript; charset=utf-8',
        'Cache-Control': 'no-cache',
      });
      res.end(bundle.meterBundle);
      return;
    }

    if (pathname.startsWith('/__hakimi__/api/')) {
      const apiName = pathname.slice('/__hakimi__/api/'.length);
      return handleCompanionApi(req, res, apiName);
    }

    // 2. Reverse proxy to live local desktop language_server
    let hub = await getActiveHub(false);
    if (!hub) {
      hub = await getActiveHub(true);
    }
    if (!hub) {
      return sendOfflinePage(res, '未找到活跃的 ~/.gemini/antigravity/daemon/hub_*.json');
    }

    const isLikelySpaHtml =
      req.method === 'GET' &&
      (pathname === '/' || pathname.startsWith('/c/') || (req.headers.accept || '').includes('text/html'));

    const proxyHeaders = Object.assign({}, req.headers, {
      host: `127.0.0.1:${hub.httpPort}`,
    });
    if (isLikelySpaHtml) {
      proxyHeaders['accept-encoding'] = 'identity';
    }
    if (proxyHeaders.origin && /^https?:\/\/(127\.0\.0\.1|localhost)(:\d+)?$/i.test(proxyHeaders.origin)) {
      proxyHeaders.origin = `http://127.0.0.1:${hub.httpPort}`;
    }
    if (proxyHeaders.referer && /^https?:\/\/(127\.0\.0\.1|localhost)(:\d+)?/i.test(proxyHeaders.referer)) {
      proxyHeaders.referer = proxyHeaders.referer.replace(
        /^https?:\/\/(127\.0\.0\.1|localhost)(:\d+)?/i,
        `http://127.0.0.1:${hub.httpPort}`
      );
    }

    const upstreamReq = http.request(
      {
        hostname: '127.0.0.1',
        port: hub.httpPort,
        path: rawUrl,
        method: req.method,
        headers: proxyHeaders,
      },
      async (upstreamRes) => {
        const ct = String(upstreamRes.headers['content-type'] || '').toLowerCase();
        if (isLikelySpaHtml && upstreamRes.statusCode === 200 && ct.includes('text/html')) {
          const chunks = [];
          upstreamRes.on('data', (c) => chunks.push(c));
          upstreamRes.on('end', async () => {
            try {
              const rawHtml = Buffer.concat(chunks).toString('utf8');
              const token = await mintBootstrapTokenForHub(hub);
              const patchedHtml = injectCompanionAssetsIntoHtml(rawHtml, token);
              const outHeaders = Object.assign({}, upstreamRes.headers);
              delete outHeaders['content-length'];
              delete outHeaders['content-encoding'];
              delete outHeaders['transfer-encoding'];
              outHeaders['cache-control'] = 'no-store';
              outHeaders['content-length'] = Buffer.byteLength(patchedHtml, 'utf8');
              res.writeHead(200, outHeaders);
              res.end(patchedHtml);
            } catch (err) {
              sendOfflinePage(res, err?.message || '注入哈基米伴侣脚本失败');
            }
          });
          return;
        }

        const outHeaders = Object.assign({}, upstreamRes.headers);
        res.writeHead(upstreamRes.statusCode || 502, outHeaders);
        upstreamRes.pipe(res);
      }
    );

    upstreamReq.on('error', async (err) => {
      cachedHub = null;
      cachedHubAt = 0;
      if (!res.headersSent) {
        if (isLikelySpaHtml) {
          sendOfflinePage(res, `连接本机语言服务失败：${err.message}`);
        } else {
          sendJson(res, 502, { ok: false, error: `Upstream hub unreachable: ${err.message}` });
        }
      } else {
        res.end();
      }
    });

    req.pipe(upstreamReq);
  }

  const server = http.createServer((req, res) => {
    void handleRequest(req, res).catch((err) => {
      if (!res.headersSent) {
        sendJson(res, 500, { ok: false, error: err?.message || String(err) });
      }
    });
  });

  // Transparent WebSocket / Upgrade TCP tunnel to active local hub
  server.on('upgrade', async (req, clientSocket, head) => {
    try {
      if (!isLoopbackHostHeader(req.headers.host)) {
        clientSocket.write('HTTP/1.1 403 Forbidden\r\n\r\n');
        clientSocket.destroy();
        return;
      }
      const hub = (await getActiveHub(false)) || (await getActiveHub(true));
      if (!hub) {
        clientSocket.write('HTTP/1.1 503 Service Unavailable\r\n\r\n');
        clientSocket.destroy();
        return;
      }
      const upstreamSocket = net.connect(hub.httpPort, '127.0.0.1', () => {
        const lines = [`${req.method} ${req.url} HTTP/${req.httpVersion}`];
        for (let i = 0; i < req.rawHeaders.length; i += 2) {
          const k = req.rawHeaders[i];
          let v = req.rawHeaders[i + 1];
          if (/^host$/i.test(k)) v = `127.0.0.1:${hub.httpPort}`;
          else if (/^origin$/i.test(k) && /^https?:\/\/(127\.0\.0\.1|localhost)(:\d+)?$/i.test(v)) {
            v = `http://127.0.0.1:${hub.httpPort}`;
          }
          lines.push(`${k}: ${v}`);
        }
        lines.push('', '');
        upstreamSocket.write(lines.join('\r\n'));
        if (head && head.length) upstreamSocket.write(head);
        upstreamSocket.pipe(clientSocket);
        clientSocket.pipe(upstreamSocket);
      });
      upstreamSocket.on('error', () => clientSocket.destroy());
      clientSocket.on('error', () => upstreamSocket.destroy());
    } catch {
      clientSocket.destroy();
    }
  });

  return {
    server,
    getActiveHub,
    resourceLoader,
    listen(port = DEFAULT_GATEWAY_PORT) {
      return new Promise((resolve, reject) => {
        server.once('error', reject);
        server.listen(port, '127.0.0.1', () => {
          server.removeListener('error', reject);
          const addr = server.address();
          resolve({ host: '127.0.0.1', port: addr.port });
        });
      });
    },
    close() {
      return new Promise((resolve) => server.close(() => resolve()));
    },
  };
}

function parseCliArgs(argv) {
  let port = DEFAULT_GATEWAY_PORT;
  let hakimiAsarPath = DEFAULT_HAKIMI_ASAR;
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    if ((a === '--port' || a === '-p') && argv[i + 1]) {
      const n = Number(argv[++i]);
      if (Number.isInteger(n) && n >= 0 && n <= 65535) port = n;
    } else if (/^--port=\d+$/.test(a)) {
      const n = Number(a.split('=')[1]);
      if (Number.isInteger(n) && n >= 0 && n <= 65535) port = n;
    } else if (a === '--asar' && argv[i + 1]) {
      hakimiAsarPath = argv[++i];
    } else if (a.startsWith('--asar=')) {
      hakimiAsarPath = a.slice('--asar='.length);
    }
  }
  return { port, hakimiAsarPath };
}

async function main() {
  const { port, hakimiAsarPath } = parseCliArgs(process.argv.slice(2));
  const gw = createCompanionGatewayServer({ hakimiAsarPath });
  const addr = await gw.listen(port);
  const hub = await gw.getActiveHub(true);
  console.log(
    `[HakimiRemoteGateway] listening on http://${addr.host}:${addr.port} (hash=${SELF_GATEWAY_HASH.slice(0, 12)}, asar=${
      gw.resourceLoader.isReady() ? 'ok' : 'missing'
    }, hub=${hub ? `pid=${hub.pid},v=${hub.lsVersion},http=${hub.httpPort}` : 'waiting'})`
  );

  const shutdown = async () => {
    await gw.close();
    process.exit(0);
  };
  process.on('SIGINT', shutdown);
  process.on('SIGTERM', shutdown);
}

if (require.main === module) {
  main().catch((err) => {
    console.error('[HakimiRemoteGateway] failed to start:', err?.message || err);
    process.exit(1);
  });
}

module.exports = {
  GATEWAY_VERSION,
  DEFAULT_GATEWAY_PORT,
  DEFAULT_HAKIMI_ASAR,
  SELF_GATEWAY_HASH,
  computeSelfGatewayHash,
  isOfficialAntigravityPath,
  assertNotOfficialAntigravityPath,
  isLoopbackHostHeader,
  readAsarHeaderReadOnly,
  extractAsarSubsetReadOnly,
  patchMeterRendererForCompanion,
  discoverLiveHub,
  mintBootstrapTokenForHub,
  buildCompanionBridgeScript,
  buildCompanionMobileCss,
  injectCompanionAssetsIntoHtml,
  createCompanionGatewayServer,
  parseCliArgs,
};
