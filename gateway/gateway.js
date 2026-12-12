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
const { execFileSync, spawn } = require('child_process');

const GATEWAY_VERSION = '1.4.4';
const DEFAULT_GATEWAY_PORT = 18080;
const DEFAULT_HAKIMI_ASAR = '/Applications/哈基米.app/Contents/Resources/app.asar';
const HUB_CACHE_TTL_MS = 5000;
const MAX_API_BODY_BYTES = 1024 * 1024;
const MAX_ASSIST_BODY_BYTES = 8 * 1024 * 1024;
const CODE_RUN_TIMEOUT_MS = 120000;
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
    let meterQuotaCycle = null;
    try {
      const qcPath = path.join(distDir, 'meter-quota-cycle.js');
      if (fs.existsSync(qcPath)) meterQuotaCycle = require(qcPath);
    } catch {}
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
      saveQuotaCycleConfig: meterQuotaCycle?.saveQuotaCycleConfig || null,
      resetQuotaCycleManual: meterQuotaCycle?.resetQuotaCycleManual || null,
      calibrateQuotaCycleGroup: meterQuotaCycle?.calibrateQuotaCycleGroup || null,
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
      throw new Error(`未找到 ${asarPath}，请先在目标 Mac 安装 哈基米.app`);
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

  function invalidate() {
    if (loadedBundle && loadedBundle.distDir) {
      const prefix = path.resolve(loadedBundle.distDir) + path.sep;
      for (const k of Object.keys(require.cache)) {
        if (k.startsWith(prefix)) {
          delete require.cache[k];
        }
      }
    }
    loadedSig = '';
    loadedBundle = null;
  }

  return {
    ensureLoaded,
    invalidate,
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
  // Companion/Android WebView has no Windows/Electron caption buttons (min/max/close), so never reserve the 138px #ag-wco-spacer on the top-right toolbar.
  if (!out.includes('__HAKIMI_NO_WCO_SPACER__')) {
    const wcoRe = /if\s*\(\s*\/\^Mac\|iPhone\|iPad\/i\.test\(plat\)\s*\)\s*return\s+0\s*;/;
    if (wcoRe.test(out)) {
      out = out.replace(
        wcoRe,
        '/* __HAKIMI_NO_WCO_SPACER__ */ if (globalThis.__HAKIMI_COMPANION__ === true || /^Mac|iPhone|iPad/i.test(plat)) return 0;'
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
    let cmd = '';
    try {
      cmd = execFileSync('ps', ['-p', String(num), '-o', 'args='], {
        encoding: 'utf8',
        timeout: 2000,
        stdio: ['ignore', 'pipe', 'ignore'],
      }).trim();
    } catch {
      try {
        if (process.platform === 'linux' && fs.existsSync(`/proc/${num}/cmdline`)) {
          cmd = fs.readFileSync(`/proc/${num}/cmdline`, 'utf8').replace(/\0+/g, ' ').trim();
        }
      } catch {}
    }
    if (!cmd) return true; // Process exists (kill(pid,0) succeeded) and ps unavailable
    const padded = ` ${cmd} `;
    if (!padded.includes('language_server')) return false;
    if (!padded.includes(` --app_data_dir ${appDataDir} `) && !padded.includes(` --app_data_dir=${appDataDir} `)) {
      return false;
    }
    if (padded.includes(' --app_data_dir antigravity-cli ') || padded.includes(' --app_data_dir=antigravity-cli ')) {
      return false;
    }
    return true;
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
  const preferredPid = Number(options.preferredPid || 0);
  const checkPid = typeof options.checkPid === 'function'
    ? options.checkPid
    : (pid) => isHubProcessAlive(pid, appDataDir);
  const checkHealth = typeof options.checkHealth === 'function' ? options.checkHealth : checkHubHealthz;

  if (!fs.existsSync(daemonDir)) return null;
  let files;
  try {
    files = fs.readdirSync(daemonDir).filter((f) => /^(?:hub_\d+|ls_[a-f0-9]+)\.json$/i.test(f));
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
      const isHubFile = /^hub_\d+\.json$/i.test(name);
      candidates.push({ file: full, isHubFile, mtimeMs: st.mtimeMs, pid, httpPort, httpsPort, csrfToken, lsVersion });
    } catch {}
  }

  candidates.sort(
    (a, b) =>
      (Number(preferredPid > 0 && b.pid === preferredPid) - Number(preferredPid > 0 && a.pid === preferredPid)) ||
      (Number(b.isHubFile) - Number(a.isHubFile)) ||
      (b.mtimeMs - a.mtimeMs)
  );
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

async function callHubServiceRpc(hub, servicePrefix, method, body = {}) {
  if (!hub || !hub.httpPort || !hub.csrfToken) {
    throw new Error('目标哈基米服务尚未就绪');
  }
  const cleanPrefix = String(servicePrefix || '/exa.language_server_pb.LanguageServerService').replace(/\/+$/, '');
  const res = await httpRequestLocal(
    hub.httpPort,
    `${cleanPrefix}/${method}`,
    {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        'Connect-Protocol-Version': '1',
        'x-codeium-csrf-token': hub.csrfToken,
        'x-antigravity-csrf-token': hub.csrfToken,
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

async function callHubRpc(hub, method, body = {}) {
  return callHubServiceRpc(hub, '/exa.language_server_pb.LanguageServerService', method, body);
}

function captureLocalAndroidScreen() {
  try {
    const prefix = process.env.PREFIX || '/data/data/com.termux/files/usr';
    const adbBin = fs.existsSync(path.join(prefix, 'bin', 'adb')) ? path.join(prefix, 'bin', 'adb') : 'adb';
    const pngBuf = execFileSync(adbBin, ['-s', '127.0.0.1:5555', 'exec-out', 'screencap', '-p'], {
      timeout: 3500,
      maxBuffer: 6 * 1024 * 1024,
      stdio: ['ignore', 'pipe', 'ignore'],
    });
    if (Buffer.isBuffer(pngBuf) && pngBuf.length > 512 && pngBuf[0] === 0x89 && pngBuf[1] === 0x50) {
      return {
        imageBase64: pngBuf.toString('base64'),
        imageMimeType: 'image/png',
      };
    }
  } catch {}
  return null;
}

async function deleteAssistantCascade(hub, cascadeId) {
  if (!hub || !cascadeId) return false;
  try {
    await callHubRpc(hub, 'CancelCascadeInvocation', { cascadeId });
  } catch {}
  try {
    await callHubRpc(hub, 'DeleteCascadeTrajectory', { cascadeId });
    return true;
  } catch {}
  for (const svc of ['/product.v1.ConversationService', '/jetski.product.v1.ConversationService']) {
    try {
      await callHubServiceRpc(hub, svc, 'DeleteConversation', { conversationId: cascadeId });
      return true;
    } catch {}
  }
  return false;
}

function readJsonBody(req, maxBytes = MAX_API_BODY_BYTES) {
  return new Promise((resolve, reject) => {
    let raw = '';
    let size = 0;
    req.on('data', (chunk) => {
      size += chunk.length;
      if (size > maxBytes) {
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

function parseModelLabelParts(label) {
  const raw = String(label || '').trim();
  const m = raw.match(/^(.*?)\s*\(([^()]+)\)\s*$/);
  const family = m ? m[1].trim() : raw;
  const effort = m ? m[2].trim() : 'Default';
  const shortName = family
    .replace(/^Gemini\s+\d+(?:\.\d+)?\s+/i, '')
    .replace(/^Claude\s+/i, 'Claude ')
    .trim() || family;
  return { family, shortName, effort };
}

function effortSortRank(effort) {
  const k = String(effort || '').toLowerCase();
  if (k === 'low' || k === 'minimal') return 1;
  if (k === 'medium' || k === 'med') return 2;
  if (k === 'high') return 3;
  if (k === 'xhigh' || k === 'extra high' || k === 'max') return 4;
  return 5;
}

function extractAssistantModelFamilies(userStatusRes) {
  const data = userStatusRes?.userStatus?.cascadeModelConfigData;
  const models = Array.isArray(data?.clientModelConfigs) ? data.clientModelConfigs : [];
  const defaultModelId = String(data?.defaultOverrideModelConfig?.modelOrAlias?.model || '').trim();
  const familyMap = new Map();

  for (const m of models) {
    const modelId = String(m?.modelOrAlias?.model || '').trim();
    const label = String(m?.label || '').trim();
    if (!modelId || !label) continue;
    // Skip internal orchestrator meta-models from the quick picker unless nothing else exists
    if (/^Orchestrator\b/i.test(label) && models.length > 3) continue;
    const { family, shortName, effort } = parseModelLabelParts(label);
    const supportsAudio = Boolean(m?.supportedMimeTypes?.['audio/mp4'] || m?.supportedMimeTypes?.['audio/m4a']);
    const supportsImage = Boolean(m?.supportedMimeTypes?.['image/jpeg'] || m?.supportedMimeTypes?.['image/png']);
    if (!familyMap.has(family)) {
      familyMap.set(family, { name: family, shortName, supportsAudio: false, efforts: [] });
    }
    const entry = familyMap.get(family);
    if (supportsAudio) entry.supportsAudio = true;
    entry.efforts.push({ effort, modelId, label, supportsAudio, supportsImage });
  }

  const families = [];
  for (const f of familyMap.values()) {
    f.efforts.sort((a, b) => effortSortRank(a.effort) - effortSortRank(b.effort));
    families.push(f);
  }
  return { defaultModelId, families };
}

function selectAssistantModel(userStatusRes, needsAudio, requestedModelId = '') {
  const data = userStatusRes?.userStatus?.cascadeModelConfigData;
  const models = Array.isArray(data?.clientModelConfigs) ? data.clientModelConfigs : [];
  const defaultModel = String(data?.defaultOverrideModelConfig?.modelOrAlias?.model || '').trim();
  const supportsAudio = (m) => Boolean(m?.supportedMimeTypes?.['audio/mp4'] || m?.supportedMimeTypes?.['audio/m4a']);
  const reqId = String(requestedModelId || '').trim();

  if (reqId) {
    const reqCfg = models.find((m) => m?.modelOrAlias?.model === reqId);
    if (reqCfg) {
      if (!needsAudio || supportsAudio(reqCfg)) {
        return { model: reqId, label: String(reqCfg.label || '') };
      }
      // Requested model does not support raw audio (e.g. Claude); fall back gracefully to audio-capable model
      const audioModels = models.filter(supportsAudio);
      const fallback = audioModels.find((m) => /medium|high/i.test(String(m?.label || ''))) || audioModels[0];
      if (fallback) {
        return {
          model: String(fallback.modelOrAlias?.model || '').trim(),
          label: String(fallback.label || ''),
          fallbackNote: `${reqCfg.label} 暂不支持原声直传，已自动使用 ${fallback.label}`,
        };
      }
    } else if (!needsAudio) {
      return { model: reqId, label: '' };
    }
  }

  if (!needsAudio) {
    const defCfg = defaultModel ? models.find((m) => m?.modelOrAlias?.model === defaultModel) : models[0];
    return { model: defaultModel || String(models[0]?.modelOrAlias?.model || '').trim(), label: String(defCfg?.label || '') };
  }
  const defCfg = defaultModel ? models.find((m) => m?.modelOrAlias?.model === defaultModel) : null;
  if (defCfg && supportsAudio(defCfg)) {
    return { model: defaultModel, label: String(defCfg.label || '') };
  }
  const audioModels = models.filter(supportsAudio);
  const preferred =
    audioModels.find((m) => /medium|low/i.test(String(m?.label || ''))) ||
    audioModels[0] ||
    null;
  if (preferred) {
    return { model: String(preferred.modelOrAlias?.model || '').trim(), label: String(preferred.label || '') };
  }
  return { model: defaultModel, label: '' };
}

function summarizeAssistTrajectory(trajRes, afterStepIndex = 0) {
  const status = String(trajRes?.status || '');
  const running = status === 'CASCADE_RUN_STATUS_RUNNING';
  const waitingForUser = status === 'CASCADE_RUN_STATUS_WAITING_FOR_USER';
  const steps = Array.isArray(trajRes?.trajectory?.steps) ? trajRes.trajectory.steps : [];
  const totalSteps = Math.max(steps.length, Number(trajRes?.numTotalSteps || 0));
  const sliceStart = Math.max(0, Number(afterStepIndex || 0));
  const recent = steps.slice(sliceStart);

  let replyText = '';
  let lastToolName = '';
  let hasThinking = false;
  for (const st of recent) {
    if (!st || typeof st !== 'object') continue;
    if (st.type === 'CORTEX_STEP_TYPE_PLANNER_RESPONSE' && st.plannerResponse) {
      const pr = st.plannerResponse;
      const candidate = String(pr.modifiedResponse || pr.response || '').trim();
      if (candidate) replyText = candidate;
      if (pr.thinking) hasThinking = true;
      if (Array.isArray(pr.toolCalls) && pr.toolCalls.length) {
        const lastCall = pr.toolCalls[pr.toolCalls.length - 1];
        if (lastCall?.name) lastToolName = String(lastCall.name);
      }
    } else if (st.type === 'CORTEX_STEP_TYPE_RUN_COMMAND') {
      lastToolName = 'run_command';
    }
  }

  let activityText = '';
  if (running) {
    if (replyText) activityText = '正在输出回复…';
    else if (lastToolName === 'run_command') activityText = '正在本机执行命令…';
    else if (lastToolName) activityText = `正在调用工具 (${lastToolName})…`;
    else if (hasThinking) activityText = '正在深度思考…';
    else activityText = '哈基米正在处理…';
  } else if (waitingForUser) {
    activityText = '等待你的确认（点「展开」查看）';
  } else if (status === 'CASCADE_RUN_STATUS_IDLE') {
    activityText = '已完成';
  }

  return {
    status,
    running,
    waitingForUser,
    replyText,
    activityText,
    stepCount: totalSteps,
  };
}

// ---------------------------------------------------------------------------
// Companion UI Asset Builders
// ---------------------------------------------------------------------------
function buildCompanionBridgeScript(meta = {}) {
  const mode = meta.mode === 'local' ? 'local' : 'remote';
  const isLocal = mode === 'local';
  const hostLabel = String(meta.hostLabel || (isLocal ? '平板本机' : os.hostname() || 'Mac')).trim();
  const chineseCfg = meta.chineseConfig || { enabled: true, language: 'zh-CN' };
  const settingsSnap = meta.settingsSnap || null;
  return `(function () {
  'use strict';
  if (globalThis.__HAKIMI_COMPANION_BRIDGE_READY__) return;
  globalThis.__HAKIMI_COMPANION_BRIDGE_READY__ = true;
  globalThis.__HAKIMI_COMPANION__ = true;
  globalThis.__HAKIMI_MODE__ = ${JSON.stringify(mode)};
  ${isLocal ? 'globalThis.__AGContextMeterRemote = null;' : `globalThis.__AGContextMeterRemote = {
    kind: 'ssh',
    hostId: 'companion',
    label: ${JSON.stringify(hostLabel)}
  };`}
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

  function openExternalUrlSafe(url) {
    try {
      if (typeof url !== 'string' || !/^https?:\\/\\//i.test(url)) return;
      if (globalThis.HakimiAndroid && typeof globalThis.HakimiAndroid.openExternalUrl === 'function') {
        globalThis.HakimiAndroid.openExternalUrl(url);
        return;
      }
      window.open(url, '_blank', 'noopener,noreferrer');
    } catch {}
  }

  const codeRunListeners = new Set();
  const upgradeListeners = new Set();
  const seenOpenUrlIds = new Set();

  if (${isLocal ? 'true' : 'false'} && typeof EventSource === 'function') {
    try {
      const es = new EventSource('/__hakimi__/events');
      es.addEventListener('code-block-run', (ev) => {
        try {
          const data = JSON.parse(ev.data);
          for (const fn of codeRunListeners) { try { fn(data); } catch {} }
        } catch {}
      });
      es.addEventListener('open-url', (ev) => {
        try {
          const data = JSON.parse(ev.data);
          if (data && data.url && (!data.id || !seenOpenUrlIds.has(data.id))) {
            if (data.id) seenOpenUrlIds.add(data.id);
            openExternalUrlSafe(data.url);
          }
        } catch {}
      });
      es.addEventListener('upgrade-status', (ev) => {
        try {
          const data = JSON.parse(ev.data);
          for (const fn of upgradeListeners) { try { fn(data); } catch {} }
        } catch {}
      });
      es.addEventListener('local-reload', () => {
        try {
          setTimeout(() => { location.reload(); }, 600);
        } catch {}
      });
    } catch {}
  }

  globalThis.contextMeterAPI = {
    getTokenHistory: (force) => apiPost('token-history', { force: force === true }),
    syncOverlay: () => Promise.resolve({ ok: true }),
    recordCalls: (calls) => apiPost('record-calls', { calls: Array.isArray(calls) ? calls : [] }),
    getSettings: (opts) => apiPost('get-settings', opts || {}),
    saveSettings: (payload) => apiPost('save-settings', payload || {}),
    saveQuotaCycleConfig: ${isLocal ? "(payload) => apiPost('quota-cycle-save-config', payload || {})" : "() => Promise.resolve({ ok: false, supported: false, error: '移动端伴侣模式不支持拼车本机周期修改' })"},
    resetQuotaCycle: ${isLocal ? "(payload) => apiPost('quota-cycle-reset', payload || {})" : "() => Promise.resolve({ ok: false, supported: false })"},
    calibrateQuotaCycle: ${isLocal ? "(payload) => apiPost('quota-cycle-calibrate', payload || {})" : "() => Promise.resolve({ ok: false, supported: false })"},
    openExternal: (url) => { openExternalUrlSafe(url); return Promise.resolve({ ok: true }); },
    compactSession: (cascadeId) => apiPost('compact-session', { cascadeId: String(cascadeId || '') }),
    runCodeBlock: ${isLocal ? "(payload) => apiPost('run-code-block', payload || {})" : "() => Promise.resolve({ ok: false, error: '移动端伴侣模式暂不开放一键本机执行' })"},
    stopCodeBlockRun: ${isLocal ? "(runId) => apiPost('stop-code-block', { runId: String(runId || '') })" : "() => Promise.resolve({ ok: true })"},
    resolveCodeBlockCwd: ${isLocal ? "(payload) => apiPost('resolve-code-block-cwd', payload || {})" : "() => Promise.resolve({ ok: false })"},
    onCodeBlockRunEvent: ${isLocal ? "(fn) => { if (typeof fn === 'function') codeRunListeners.add(fn); return () => codeRunListeners.delete(fn); }" : "() => () => {}"},
    getFileOpenWithApps: () => Promise.resolve({ ok: true, apps: [] }),
    resolveLocalFile: () => Promise.resolve({ ok: false }),
    revealLocalFile: () => Promise.resolve({ ok: false }),
    openFileWithApp: () => Promise.resolve({ ok: false }),
    copyLocalFile: () => Promise.resolve({ ok: false }),
    getCliUnlockStatus: ${isLocal ? "() => Promise.resolve({ ok: true, data: { status: 'patched', realPath: '~/.hakimi-local/bin/language_server', regionUnlock: { status: 'patched' } } })" : "() => Promise.resolve({ ok: true, supported: false })"},
    applyCliUnlock: () => Promise.resolve({ ok: false, supported: false }),
    networkSettings: ${isLocal ? "() => Promise.resolve({ ok: true, data: { enabled: false, url: '', restartRequired: false } })" : "() => Promise.resolve({ ok: false, supported: false })"},
    sleepBlockerSettings: ${isLocal ? "() => Promise.resolve({ ok: true, data: { keepDisplayAwake: false, mode: 'prevent-app-suspension', nativeKeepAwakeActive: true, patched: true } })" : "() => Promise.resolve({ ok: false, supported: false })"},
    windowTabsSettings: () => Promise.resolve({ ok: true, data: { supported: false, mode: 'off' } }),
    restartHost: ${isLocal ? "() => apiPost('restart-ls', {})" : "() => Promise.resolve({ ok: false, error: '移动端伴侣模式禁止重启远端宿主' })"},
    restartLanguageServers: ${isLocal ? "() => apiPost('restart-ls', {})" : "() => Promise.resolve({ ok: false, error: '移动端伴侣模式禁止重启远端服务' })"},
    getModulesStatus: () => apiPost('modules-status', {}),
    toggleModule: (name, enable, opts) => apiPost('toggle-module', { name, enable, opts: opts || {} }),
    getAccountsStatus: ${isLocal ? "() => apiPost('accounts-status', {})" : "() => Promise.resolve({ ok: true, supported: false, accounts: [] })"},
    saveCurrentAccount: ${isLocal ? "(payload) => apiPost('accounts-save', payload || {})" : "() => Promise.resolve({ ok: false, supported: false })"},
    switchAccount: ${isLocal ? "(payload) => apiPost('accounts-switch', payload || {})" : "() => Promise.resolve({ ok: false, supported: false })"},
    prepareAddAccount: ${isLocal ? "() => apiPost('accounts-add', {})" : "() => Promise.resolve({ ok: false, supported: false })"},
    renameAccount: ${isLocal ? "(payload) => apiPost('accounts-rename', payload || {})" : "() => Promise.resolve({ ok: false, supported: false })"},
    removeAccount: ${isLocal ? "(payload) => apiPost('accounts-remove', payload || {})" : "() => Promise.resolve({ ok: false, supported: false })"},
    getHakimiUpgradeStatus: ${isLocal ? "() => apiPost('upgrade-status', {})" : "() => Promise.resolve({ ok: true, supported: false })"},
    syncHakimiUpgrade: ${isLocal ? "(opts) => apiPost('upgrade-sync', opts || {})" : "() => Promise.resolve({ ok: false, supported: false })"},
    installHakimiUpgrade: ${isLocal ? "() => apiPost('upgrade-install', {})" : "() => Promise.resolve({ ok: false, supported: false })"},
    onHakimiUpgradeChanged: ${isLocal ? "(fn) => { if (typeof fn === 'function') upgradeListeners.add(fn); return () => upgradeListeners.delete(fn); }" : "() => () => {}"},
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
#ag-wco-spacer {
  display: none !important;
  width: 0 !important;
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

function readProtoVarint(buf, offset) {
  let result = 0;
  let shift = 0;
  let pos = offset;
  while (pos < buf.length && shift < 35) {
    const b = buf[pos++];
    result |= (b & 0x7f) << shift;
    if ((b & 0x80) === 0) return { value: result >>> 0, nextOffset: pos };
    shift += 7;
  }
  return null;
}

function skipProtoField(buf, offset, wireType) {
  if (wireType === 0) {
    const v = readProtoVarint(buf, offset);
    return v ? v.nextOffset : -1;
  }
  if (wireType === 1) return offset + 8 <= buf.length ? offset + 8 : -1;
  if (wireType === 2) {
    const len = readProtoVarint(buf, offset);
    if (!len) return -1;
    const end = len.nextOffset + len.value;
    return end <= buf.length ? end : -1;
  }
  if (wireType === 5) return offset + 4 <= buf.length ? offset + 4 : -1;
  return -1;
}

/**
 * Checks whether a GetAuthStatus RPC response (JSON or Connect binary protobuf)
 * genuinely reports authResult.hasValidAuth === true.
 */
function isGetAuthStatusValid(statusCode, contentType, bodyBuf) {
  if (statusCode !== 200 || !Buffer.isBuffer(bodyBuf) || bodyBuf.length === 0) return false;
  const ct = String(contentType || '').toLowerCase();
  if (ct.includes('json')) {
    try {
      const parsed = JSON.parse(bodyBuf.toString('utf8'));
      return parsed?.authResult?.hasValidAuth === true;
    } catch {
      return false;
    }
  }
  if (ct.includes('proto')) {
    let payload = bodyBuf;
    // Handle Connect streaming frame envelope (1 byte flags + 4 byte BE length) if present
    if (ct.includes('connect+proto') && bodyBuf.length >= 5) {
      const flags = bodyBuf[0];
      const frameLen = bodyBuf.readUInt32BE(1);
      if ((flags & 0x01) === 0 && 5 + frameLen <= bodyBuf.length) {
        payload = bodyBuf.subarray(5, 5 + frameLen);
      }
    }
    let pos = 0;
    while (pos < payload.length) {
      const tag = readProtoVarint(payload, pos);
      if (!tag) break;
      pos = tag.nextOffset;
      const fieldNum = tag.value >>> 3;
      const wireType = tag.value & 7;
      if (fieldNum === 1 && wireType === 2) {
        const subLen = readProtoVarint(payload, pos);
        if (!subLen) break;
        const subStart = subLen.nextOffset;
        const subEnd = subStart + subLen.value;
        if (subEnd > payload.length) break;
        let inner = subStart;
        while (inner < subEnd) {
          const iTag = readProtoVarint(payload, inner);
          if (!iTag) break;
          inner = iTag.nextOffset;
          const iField = iTag.value >>> 3;
          const iWire = iTag.value & 7;
          if (iField === 1 && iWire === 0) {
            const val = readProtoVarint(payload, inner);
            return Boolean(val && val.value === 1);
          }
          const nextInner = skipProtoField(payload, inner, iWire);
          if (nextInner < 0 || nextInner > subEnd) break;
          inner = nextInner;
        }
        return false;
      }
      const nextPos = skipProtoField(payload, pos, wireType);
      if (nextPos < 0) break;
      pos = nextPos;
    }
    return false;
  }
  return true;
}

function readRawBodyLimited(req, maxBytes = 64 * 1024) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    let total = 0;
    req.on('data', (chunk) => {
      total += chunk.length;
      if (total > maxBytes) {
        reject(new Error('Request body too large'));
        req.destroy();
        return;
      }
      chunks.push(chunk);
    });
    req.on('end', () => resolve(Buffer.concat(chunks)));
    req.on('error', reject);
  });
}

function forwardBufferedRequestToHub(hubPort, rawUrl, method, headers, bodyBuf, timeoutMs = 15000) {
  return new Promise((resolve, reject) => {
    const outHeaders = Object.assign({}, headers, {
      'accept-encoding': 'identity',
      'content-length': String(bodyBuf.length),
    });
    delete outHeaders['transfer-encoding'];
    const upReq = http.request(
      {
        hostname: '127.0.0.1',
        port: hubPort,
        path: rawUrl,
        method,
        headers: outHeaders,
      },
      (upRes) => {
        const chunks = [];
        upRes.on('data', (c) => chunks.push(c));
        upRes.on('end', () => {
          resolve({
            statusCode: upRes.statusCode || 502,
            headers: upRes.headers,
            body: Buffer.concat(chunks),
          });
        });
        upRes.on('error', reject);
      }
    );
    upReq.setTimeout(timeoutMs, () => upReq.destroy(new Error('Local hub auth check timeout')));
    upReq.on('error', reject);
    if (bodyBuf.length) upReq.write(bodyBuf);
    upReq.end();
  });
}

function injectCompanionAssetsIntoHtml(html, bootstrapToken = null) {
  if (typeof html !== 'string' || !html) return html;
  const authBootSnippet = bootstrapToken
    ? `<script>(function(){try{var t=${JSON.stringify(bootstrapToken)};var raw=(location.hash||'').replace(/^#/,'');var parts=raw?raw.split('&').filter(function(p){return p&&!/^t=/.test(p);}):[];parts.push('t='+encodeURIComponent(t));history.replaceState(null,'',location.pathname+location.search+'#'+parts.join('&'));}catch(e){}})();</script>`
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
  const mode = options.mode === 'local' ? 'local' : 'remote';
  const isLocal = mode === 'local';
  const hostLabel = options.hostLabel || (isLocal ? '平板本机' : os.hostname() || 'Mac');
  const localRuntimeDir = options.localRuntimeDir || path.join(os.homedir(), '.hakimi-local');
  const workspaceDir = options.workspaceDir || path.join(os.homedir(), 'workspace');
  const gatewayHash = typeof options.gatewayHash === 'string' ? options.gatewayHash : SELF_GATEWAY_HASH;
  const resolveHubFn = typeof options.resolveHub === 'function' ? options.resolveHub : null;
  const restartLocalLsOverride = typeof options.restartLocalLs === 'function' ? options.restartLocalLs : null;
  const oauthTokenPathOverride = options.oauthTokenPath || null;
  const authRetryDelaysMs = Array.isArray(options.authRetryDelaysMs) ? options.authRetryDelaysMs : [600, 1200];
  const resourceLoader = createHakimiAsarResourceLoader({
    hakimiAsarPath: options.hakimiAsarPath,
    asarCacheDir: options.asarCacheDir,
    payloadDistDir: options.payloadDistDir,
  });

  let cachedHub = null;
  let cachedHubAt = 0;
  const ephemeralAssistCascades = new Set();
  const mobileCss = buildCompanionMobileCss();
  const sseClients = new Set();
  const activeRuns = new Map();
  let lastRelayedOpenUrlId = '';
  let openUrlPollTimer = null;
  let upgradeState = {
    ok: true,
    supported: isLocal,
    status: isLocal ? 'idle' : 'unsupported',
    busy: false,
    installed: null,
    staged: null,
    official: null,
    hakimi: null,
    hasAnyUpdate: false,
    lastCheckedAt: null,
    lastError: null,
  };

  function broadcastSse(eventName, data) {
    if (!sseClients.size) return;
    const payload = `event: ${eventName}\ndata: ${JSON.stringify(data)}\n\n`;
    for (const res of [...sseClients]) {
      try {
        res.write(payload);
      } catch {
        sseClients.delete(res);
      }
    }
  }

  function pollPendingOpenUrl() {
    if (!isLocal || !sseClients.size) return;
    const p = path.join(localRuntimeDir, 'state', 'pending-open-url.json');
    try {
      if (!fs.existsSync(p)) return;
      const d = JSON.parse(fs.readFileSync(p, 'utf8'));
      if (!d || !d.url || !d.id) return;
      if (d.id === lastRelayedOpenUrlId) return;
      if (Date.now() - Number(d.createdAt || 0) > 120000) return;
      lastRelayedOpenUrlId = d.id;
      broadcastSse('open-url', { id: d.id, url: d.url });
      try { fs.rmSync(p, { force: true }); } catch {}
    } catch {}
  }

  if (isLocal) {
    openUrlPollTimer = setInterval(pollPendingOpenUrl, 800);
    if (typeof openUrlPollTimer.unref === 'function') openUrlPollTimer.unref();
  }

  let cachedLocalRuntimeStatSig = '';
  let cachedLocalRuntimeHash = '';

  function resolveLocalRuntimeScriptPath() {
    const candidates = [
      path.join(localRuntimeDir, 'local-runtime.js'),
      path.join(__dirname, 'local-runtime.js'),
    ];
    for (const c of candidates) {
      if (fs.existsSync(c)) return c;
    }
    return null;
  }

  function getLocalRuntimeHash() {
    if (!isLocal) return '';
    const scriptPath = resolveLocalRuntimeScriptPath();
    if (!scriptPath) return '';
    try {
      const st = fs.statSync(scriptPath);
      const sig = `${scriptPath}|${st.size}|${Math.trunc(st.mtimeMs)}`;
      if (sig === cachedLocalRuntimeStatSig && cachedLocalRuntimeHash) {
        return cachedLocalRuntimeHash;
      }
      const hash = crypto.createHash('sha256').update(fs.readFileSync(scriptPath)).digest('hex');
      cachedLocalRuntimeStatSig = sig;
      cachedLocalRuntimeHash = hash;
      return hash;
    } catch {
      return '';
    }
  }

  let loadedLocalRuntimeSig = '';

  function loadLocalRuntimeModule() {
    const scriptPath = resolveLocalRuntimeScriptPath();
    if (!scriptPath) return null;
    try {
      const st = fs.statSync(scriptPath);
      const sig = `${scriptPath}|${st.size}|${Math.trunc(st.mtimeMs)}`;
      if (loadedLocalRuntimeSig && loadedLocalRuntimeSig !== sig) {
        try {
          delete require.cache[require.resolve(scriptPath)];
        } catch {}
      }
      loadedLocalRuntimeSig = sig;
    } catch {}
    return require(scriptPath);
  }

  function resolveLocalShell() {
    const prefix = process.env.PREFIX || '/data/data/com.termux/files/usr';
    for (const c of [path.join(prefix, 'bin', 'bash'), process.env.SHELL, '/bin/bash', '/bin/sh']) {
      if (c && fs.existsSync(c)) return c;
    }
    return '/bin/sh';
  }

  function getAccountsManifestPath() {
    return path.join(localRuntimeDir, 'accounts', 'manifest.json');
  }

  function getOauthTokenPath() {
    return oauthTokenPathOverride || path.join(os.homedir(), '.gemini', 'jetski-standalone-oauth-token');
  }

  function readAccountsManifest() {
    const p = getAccountsManifestPath();
    try {
      if (fs.existsSync(p)) {
        const parsed = JSON.parse(fs.readFileSync(p, 'utf8'));
        if (parsed && Array.isArray(parsed.accounts)) return parsed;
      }
    } catch {}
    return { activeId: '', accounts: [] };
  }

  function saveAccountsManifest(data) {
    const p = getAccountsManifestPath();
    fs.mkdirSync(path.dirname(p), { recursive: true, mode: 0o700 });
    const tmp = `${p}.tmp.${process.pid}`;
    fs.writeFileSync(tmp, JSON.stringify(data, null, 2) + '\n', { mode: 0o600 });
    fs.renameSync(tmp, p);
  }

  async function buildAccountsStatusSnapshot() {
    const manifest = readAccountsManifest();
    const tokenPath = getOauthTokenPath();
    const hasActiveToken = fs.existsSync(tokenPath) && fs.statSync(tokenPath).size > 0;
    let activeEmail = '';
    let activeTierName = '';
    if (hasActiveToken) {
      try {
        const hub = await getActiveHub(false);
        if (hub) {
          const st = await callHubRpc(hub, 'GetUserStatus', {});
          activeEmail = String(st?.userStatus?.email || '').trim();
          activeTierName = String(st?.userStatus?.userTier?.name || '').trim();
        }
      } catch {}
    }
    const profiles = manifest.accounts.map((a) => {
      const vaultPresent = fs.existsSync(path.join(localRuntimeDir, 'accounts', `${a.id}.token`));
      const matchByEmail = Boolean(activeEmail && a.email && a.email.toLowerCase() === activeEmail.toLowerCase());
      const matchById = Boolean(!activeEmail && manifest.activeId && a.id === manifest.activeId);
      const isActive = hasActiveToken && (matchByEmail || matchById);
      if (isActive && !activeEmail && a.email) activeEmail = a.email;
      if (isActive && !activeTierName && (a.tierName || a.tier)) activeTierName = a.tierName || a.tier;
      return {
        id: a.id,
        email: a.email || '',
        label: a.label || '',
        tierName: a.tierName || a.tier || '',
        isActive,
        vaultPresent,
        savedAt: a.savedAt || '',
        lastSwitchedOutAt: a.lastSwitchedOutAt || null,
      };
    });
    const currentUnsaved = hasActiveToken && !profiles.some((p) => p.isActive && p.vaultPresent);
    return {
      ok: true,
      supported: true,
      hasActiveToken,
      activeEmail,
      activeTierName,
      currentUnsaved,
      agyCliRunning: false,
      agyCliPids: [],
      profiles,
    };
  }

  async function restartLocalLsNow() {
    if (restartLocalLsOverride) {
      const r = await restartLocalLsOverride();
      cachedHub = null;
      cachedHubAt = 0;
      return r || { ok: true };
    }
    const scriptPath = resolveLocalRuntimeScriptPath();
    if (!scriptPath) throw new Error('local-runtime.js unavailable');
    const proc = spawn(process.execPath, [scriptPath, 'restart-ls', '--runtime-dir', localRuntimeDir], {
      stdio: ['ignore', 'pipe', 'pipe'],
    });
    const out = await new Promise((resolve, reject) => {
      let stdout = '';
      let stderr = '';
      proc.stdout.on('data', (c) => { stdout += c.toString('utf8'); });
      proc.stderr.on('data', (c) => { stderr += c.toString('utf8'); });
      proc.on('error', reject);
      proc.on('exit', (code) => {
        if (code === 0) resolve(stdout.trim());
        else reject(new Error(stderr.trim() || stdout.trim() || `restart-ls exited ${code}`));
      });
    });
    cachedHub = null;
    cachedHubAt = 0;
    return { ok: true, detail: out };
  }

  function readTrackedLocalLsPid() {
    if (!isLocal) return 0;
    try {
      const p = path.join(localRuntimeDir, 'state', 'ls.pid.json');
      if (!fs.existsSync(p)) return 0;
      const d = JSON.parse(fs.readFileSync(p, 'utf8'));
      return Number(d?.pid || 0);
    } catch {
      return 0;
    }
  }

  function hasLocalOauthTokenFile() {
    try {
      const p = getOauthTokenPath();
      return fs.existsSync(p) && fs.statSync(p).size > 0;
    } catch {
      return false;
    }
  }

  async function getActiveHub(force = false) {
    const now = Date.now();
    if (!force && cachedHub && now - cachedHubAt < HUB_CACHE_TTL_MS) {
      return cachedHub;
    }
    const preferredPid = readTrackedLocalLsPid();
    const found = resolveHubFn
      ? await resolveHubFn()
      : await discoverLiveHub({ daemonDir: options.daemonDir, appDataDir: options.appDataDir, preferredPid });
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
    const title = isLocal ? '未检测到运行中的平板本机引擎' : '未检测到运行中的 哈基米.app';
    const fallbackHint = isLocal
      ? '本机 language_server 正在启动或未就绪，请稍候点击下方重试。'
      : '请先确认目标 Mac 上已打开 哈基米.app，然后点下方重试。';
    const html = `<!doctype html><html lang="zh-CN"><head><meta charset="utf-8"/><meta name="viewport" content="width=device-width,initial-scale=1"/><title>哈基米</title><style>:root{color-scheme:light dark}body{font-family:-apple-system,BlinkMacSystemFont,sans-serif;background:#f2f2f7;color:#1c1c1e;display:flex;align-items:center;justify-content:center;min-height:100vh;margin:0;padding:20px;box-sizing:border-box}.card{max-width:400px;width:100%;background:#fff;border-radius:20px;padding:24px;box-shadow:0 8px 30px rgba(0,0,0,.06)}h1{margin:0 0 10px;font-size:18px;font-weight:600}p{margin:0 0 18px;font-size:14px;line-height:1.55;color:#6e6e73}button{background:#007aff;color:#fff;border:0;border-radius:12px;padding:11px 20px;font-size:14px;font-weight:600;cursor:pointer}@media(prefers-color-scheme:dark){body{background:#000;color:#fff}.card{background:#1c1c1e;box-shadow:none}p{color:#8e8e93}button{background:#0a84ff}}</style></head><body><div class="card"><h1>${title}</h1><p>${String(detail || fallbackHint).replace(/[<>&]/g, '')}</p><button onclick="location.reload()">重新连接</button></div></body></html>`;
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
      const limit = apiName === 'assist-ask' ? MAX_ASSIST_BODY_BYTES : MAX_API_BODY_BYTES;
      body = await readJsonBody(req, limit);
    } catch (e) {
      return sendJson(res, 400, { ok: false, error: e.message });
    }

    try {
      // Assistant overlay endpoints work without needing ASAR/payload modules loaded first
      if (apiName === 'assist-capture') {
        if (!isLocal) {
          return sendJson(res, 200, { ok: false, error: '仅本机模式支持 ADB 截屏回退' });
        }
        const captured = captureLocalAndroidScreen();
        if (!captured) {
          return sendJson(res, 200, { ok: false, error: '未能截取当前屏幕' });
        }
        return sendJson(res, 200, { ok: true, ...captured });
      }

      if (apiName === 'assist-models') {
        const hub = (await getActiveHub(false)) || (await getActiveHub(true));
        if (!hub) {
          return sendJson(res, 503, { ok: false, error: isLocal ? '平板本机哈基米引擎尚未启动' : '远端哈基米服务未运行' });
        }
        const us = await callHubRpc(hub, 'GetUserStatus', {});
        const catalog = extractAssistantModelFamilies(us);
        return sendJson(res, 200, { ok: true, ...catalog });
      }

      if (apiName === 'assist-ask') {
        const hub = (await getActiveHub(false)) || (await getActiveHub(true));
        if (!hub) {
          return sendJson(res, 503, { ok: false, error: isLocal ? '平板本机哈基米引擎尚未启动' : '远端哈基米服务未运行' });
        }
        const text = String(body?.text || '').trim();
        const audioBase64 = typeof body?.audioBase64 === 'string' ? body.audioBase64.trim() : '';
        const audioMimeType = String(body?.audioMimeType || 'audio/mp4').trim();
        let imageBase64 = typeof body?.imageBase64 === 'string' ? body.imageBase64.trim() : '';
        let imageMimeType = String(body?.imageMimeType || 'image/jpeg').trim();

        // Optional local ADB screen capture fallback when invoked without OS screenshot
        if (!imageBase64 && isLocal && body?.captureLocalScreen === true) {
          const captured = captureLocalAndroidScreen();
          if (captured) {
            imageBase64 = captured.imageBase64;
            imageMimeType = captured.imageMimeType;
          }
        }

        const media = [];
        if (imageBase64) {
          media.push({ mimeType: imageMimeType, inlineData: imageBase64 });
        }
        if (audioBase64) {
          media.push({ mimeType: audioMimeType, inlineData: audioBase64 });
        }
        if (!text && media.length === 0) {
          return sendJson(res, 400, { ok: false, error: '请输入问题或录制语音' });
        }

        let chosen = { model: '', label: '', fallbackNote: '' };
        const requestedModelId = String(body?.modelId || '').trim();
        try {
          const us = await callHubRpc(hub, 'GetUserStatus', {});
          chosen = selectAssistantModel(us, Boolean(audioBase64), requestedModelId);
        } catch {
          if (requestedModelId) chosen = { model: requestedModelId, label: '' };
        }

        let cascadeId = String(body?.cascadeId || '').trim();
        let initialStepCount = 0;
        if (!cascadeId) {
          const started = await callHubRpc(hub, 'StartCascade', {
            source: 'CORTEX_TRAJECTORY_SOURCE_CASCADE_CLIENT',
            ...(chosen.model ? { requestedModel: chosen.model } : {}),
          });
          cascadeId = String(started?.cascadeId || '').trim();
          if (!cascadeId) {
            return sendJson(res, 502, { ok: false, error: '启动哈基米对话失败（未返回 cascadeId）' });
          }
          ephemeralAssistCascades.add(cascadeId);
        } else {
          try {
            const existing = await callHubRpc(hub, 'GetCascadeTrajectory', { cascadeId });
            initialStepCount = Math.max(
              Array.isArray(existing?.trajectory?.steps) ? existing.trajectory.steps.length : 0,
              Number(existing?.numTotalSteps || 0)
            );
          } catch {}
        }

        const items = text ? [{ text }] : [];
        const sendPayload = {
          cascadeId,
          items,
          ...(media.length ? { media } : {}),
          ...(chosen.model ? { cascadeConfig: { plannerConfig: { planModel: chosen.model } } } : {}),
        };
        await callHubRpc(hub, 'SendUserCascadeMessage', sendPayload);
        return sendJson(res, 200, {
          ok: true,
          cascadeId,
          initialStepCount,
          attachedScreen: Boolean(imageBase64),
          attachedAudio: Boolean(audioBase64),
          modelId: chosen.model,
          modelLabel: chosen.label,
          fallbackNote: chosen.fallbackNote || '',
        });
      }

      if (apiName === 'assist-poll') {
        const cascadeId = String(body?.cascadeId || '').trim();
        if (!cascadeId) return sendJson(res, 400, { ok: false, error: '缺少 cascadeId' });
        const afterStepIndex = Number(body?.afterStepIndex || 0);
        const hub = (await getActiveHub(false)) || (await getActiveHub(true));
        if (!hub) {
          return sendJson(res, 503, { ok: false, error: isLocal ? '平板本机哈基米引擎尚未启动' : '远端哈基米服务未运行' });
        }
        const traj = await callHubRpc(hub, 'GetCascadeTrajectory', { cascadeId });
        const steps = Array.isArray(traj?.trajectory?.steps) ? traj.trajectory.steps : [];
        const total = Number(traj?.numTotalSteps || steps.length);
        if (steps.length < total) {
          try {
            const extra = await callHubRpc(hub, 'GetCascadeTrajectorySteps', {
              cascadeId,
              stepOffset: steps.length,
            });
            if (Array.isArray(extra?.steps) && extra.steps.length) {
              traj.trajectory = traj.trajectory || {};
              traj.trajectory.steps = steps.concat(extra.steps);
            }
          } catch {}
        }
        const summary = summarizeAssistTrajectory(traj, afterStepIndex);
        return sendJson(res, 200, { ok: true, cascadeId, ...summary });
      }

      if (apiName === 'assist-cancel') {
        const cascadeId = String(body?.cascadeId || '').trim();
        if (!cascadeId) return sendJson(res, 400, { ok: false, error: '缺少 cascadeId' });
        const hub = (await getActiveHub(false)) || (await getActiveHub(true));
        if (!hub) return sendJson(res, 200, { ok: true });
        await callHubRpc(hub, 'CancelCascadeInvocation', { cascadeId });
        return sendJson(res, 200, { ok: true });
      }

      if (apiName === 'assist-cleanup') {
        const cascadeId = String(body?.cascadeId || '').trim();
        if (!cascadeId) return sendJson(res, 200, { ok: true, deleted: false });
        ephemeralAssistCascades.delete(cascadeId);
        const hub = (await getActiveHub(false)) || (await getActiveHub(true));
        if (!hub) return sendJson(res, 200, { ok: true, deleted: false });
        const deleted = await deleteAssistantCascade(hub, cascadeId);
        return sendJson(res, 200, { ok: true, deleted });
      }

      if (apiName === 'assist-keep') {
        const cascadeId = String(body?.cascadeId || '').trim();
        if (cascadeId) ephemeralAssistCascades.delete(cascadeId);
        return sendJson(res, 200, { ok: true });
      }

      // Local engine upgrade endpoints must stay reachable even if hakimi-dist is missing or corrupted
      if (isLocal && apiName === 'upgrade-status') {
        const lr = loadLocalRuntimeModule();
        if (!lr) return sendJson(res, 200, { ok: true, supported: false, status: 'unsupported' });
        const st = await lr.getFullLocalStatus(lr.getRuntimePaths(localRuntimeDir));
        const installed = {
          antigravityVersion: st.installedLsVersion || '?',
          hakimiCommit: st.installedHakimiSha || '',
          hakimiCommitShort: (st.installedHakimiSha || '').slice(0, 7) || 'local',
        };
        return sendJson(res, 200, {
          ...upgradeState,
          ok: true,
          supported: true,
          installed,
          installedLsVersion: st.installedLsVersion,
          installedHakimiSha: st.installedHakimiSha,
          installedHakimiRepo: st.installedHakimiRepo,
          updatedAt: st.updatedAt,
        });
      }
      if (isLocal && apiName === 'upgrade-sync') {
        const lr = loadLocalRuntimeModule();
        if (!lr) return sendJson(res, 500, { ok: false, error: 'local-runtime.js unavailable' });
        upgradeState = { ...upgradeState, ok: true, supported: true, status: 'checking', busy: true, lastError: null };
        broadcastSse('upgrade-status', upgradeState);
        try {
          const resCheck = await lr.checkUpdates(lr.getRuntimePaths(localRuntimeDir));
          const installed = {
            antigravityVersion: resCheck.official.installedVersion || '?',
            hakimiCommit: resCheck.hakimi.installedSha || '',
            hakimiCommitShort: (resCheck.hakimi.installedSha || '').slice(0, 7) || 'local',
          };
          const staged = resCheck.hasAnyUpdate
            ? {
                targetAntigravityVersion: resCheck.official.latestVersion,
                targetHakimiCommit: resCheck.hakimi.latestSha,
                targetHakimiCommitShort: (resCheck.hakimi.latestSha || '').slice(0, 7) || 'latest',
                antigravityChanged: Boolean(resCheck.official.hasUpdate),
                hakimiChanged: Boolean(resCheck.hakimi.hasUpdate),
              }
            : null;
          upgradeState = {
            ok: true,
            supported: true,
            status: resCheck.hasAnyUpdate ? 'ready' : 'idle',
            busy: false,
            installed,
            staged,
            official: resCheck.official,
            hakimi: resCheck.hakimi,
            hasAnyUpdate: resCheck.hasAnyUpdate,
            lastCheckedAt: new Date().toISOString(),
            lastError: null,
          };
          broadcastSse('upgrade-status', upgradeState);
          return sendJson(res, 200, upgradeState);
        } catch (err) {
          upgradeState = {
            ...upgradeState,
            ok: true,
            supported: true,
            status: 'error',
            busy: false,
            lastError: err?.message || String(err),
            lastCheckedAt: new Date().toISOString(),
          };
          broadcastSse('upgrade-status', upgradeState);
          return sendJson(res, 200, upgradeState);
        }
      }
      if (isLocal && apiName === 'upgrade-install') {
        const lr = loadLocalRuntimeModule();
        if (!lr) return sendJson(res, 500, { ok: false, error: 'local-runtime.js unavailable' });
        upgradeState = { ...upgradeState, ok: true, supported: true, status: 'staging', busy: true, lastError: null };
        broadcastSse('upgrade-status', upgradeState);
        try {
          const upd = await lr.runUpdateFlow(lr.getRuntimePaths(localRuntimeDir), { restart: false });
          resourceLoader.invalidate();
          await restartLocalLsNow();
          const installed = {
            antigravityVersion: upd.meta.lsVersion,
            hakimiCommit: upd.meta.hakimiSha,
            hakimiCommitShort: (upd.meta.hakimiSha || '').slice(0, 7),
          };
          upgradeState = {
            ok: true,
            supported: true,
            status: 'idle',
            busy: false,
            installed,
            staged: null,
            official: { installedVersion: upd.meta.lsVersion, latestVersion: upd.meta.lsVersion, hasUpdate: false },
            hakimi: { installedSha: upd.meta.hakimiSha, latestSha: upd.meta.hakimiSha, hasUpdate: false },
            hasAnyUpdate: false,
            lastCheckedAt: new Date().toISOString(),
            lastError: null,
          };
          broadcastSse('upgrade-status', upgradeState);
          broadcastSse('local-reload', { reason: 'upgraded', meta: upd.meta });
          return sendJson(res, 200, upgradeState);
        } catch (err) {
          upgradeState = {
            ...upgradeState,
            ok: true,
            supported: true,
            status: 'error',
            busy: false,
            lastError: err?.message || String(err),
          };
          broadcastSse('upgrade-status', upgradeState);
          return sendJson(res, 500, { ok: false, error: err?.message || String(err) });
        }
      }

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
        if (!hub) return sendJson(res, 503, { ok: false, error: isLocal ? '本机哈基米服务未运行' : '远端哈基米服务未运行' });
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

      if (isLocal && apiName === 'quota-cycle-save-config') {
        if (typeof bundle.saveQuotaCycleConfig !== 'function') {
          return sendJson(res, 200, { ok: false, supported: false, error: '当前模块版本不支持拼车周期配置' });
        }
        return sendJson(res, 200, bundle.saveQuotaCycleConfig(body || {}));
      }
      if (isLocal && apiName === 'quota-cycle-reset') {
        if (typeof bundle.resetQuotaCycleManual !== 'function') {
          return sendJson(res, 200, { ok: false, supported: false });
        }
        return sendJson(res, 200, bundle.resetQuotaCycleManual(body || {}));
      }
      if (isLocal && apiName === 'quota-cycle-calibrate') {
        if (typeof bundle.calibrateQuotaCycleGroup !== 'function') {
          return sendJson(res, 200, { ok: false, supported: false });
        }
        return sendJson(res, 200, bundle.calibrateQuotaCycleGroup(body || {}));
      }

      if (isLocal && apiName === 'resolve-code-block-cwd') {
        const cwd = fs.existsSync(workspaceDir) ? workspaceDir : os.homedir();
        return sendJson(res, 200, { ok: true, cwd, cwdSource: fs.existsSync(workspaceDir) ? 'workspace' : 'home' });
      }
      if (isLocal && apiName === 'run-code-block') {
        const command = String(body?.command || '').trim();
        if (!command) return sendJson(res, 400, { ok: false, error: '命令为空' });
        const cwd = fs.existsSync(workspaceDir) ? workspaceDir : os.homedir();
        const runId = `run_${Date.now()}_${crypto.randomBytes(4).toString('hex')}`;
        const shellBin = resolveLocalShell();
        const startedAt = Date.now();
        const child = spawn(shellBin, ['-c', command], {
          cwd,
          detached: true,
          stdio: ['ignore', 'pipe', 'pipe'],
          env: process.env,
        });
        const rec = { child, stopped: false, timedOut: false, timer: null };
        rec.timer = setTimeout(() => {
          rec.timedOut = true;
          try { process.kill(-child.pid, 'SIGKILL'); } catch { try { child.kill('SIGKILL'); } catch {} }
        }, CODE_RUN_TIMEOUT_MS);
        activeRuns.set(runId, rec);

        child.stdout.on('data', (chunk) => {
          broadcastSse('code-block-run', { runId, type: 'chunk', stream: 'stdout', text: chunk.toString('utf8') });
        });
        child.stderr.on('data', (chunk) => {
          broadcastSse('code-block-run', { runId, type: 'chunk', stream: 'stderr', text: chunk.toString('utf8') });
        });
        child.on('error', (err) => {
          clearTimeout(rec.timer);
          activeRuns.delete(runId);
          broadcastSse('code-block-run', {
            runId,
            type: 'exit',
            exitCode: null,
            error: err?.message || String(err),
            durationMs: Date.now() - startedAt,
          });
        });
        child.on('close', (exitCode, signal) => {
          clearTimeout(rec.timer);
          activeRuns.delete(runId);
          broadcastSse('code-block-run', {
            runId,
            type: 'exit',
            exitCode,
            signal,
            stopped: rec.stopped,
            timedOut: rec.timedOut,
            durationMs: Date.now() - startedAt,
          });
        });
        return sendJson(res, 200, {
          ok: true,
          runId,
          mode: 'inline',
          cwd,
          cwdSource: fs.existsSync(workspaceDir) ? 'workspace' : 'home',
        });
      }
      if (isLocal && apiName === 'stop-code-block') {
        const runId = String(body?.runId || '').trim();
        const rec = activeRuns.get(runId);
        if (rec) {
          rec.stopped = true;
          clearTimeout(rec.timer);
          try { process.kill(-rec.child.pid, 'SIGTERM'); } catch { try { rec.child.kill('SIGTERM'); } catch {} }
          setTimeout(() => {
            try { process.kill(-rec.child.pid, 'SIGKILL'); } catch {}
          }, 800);
        }
        return sendJson(res, 200, { ok: true });
      }

      if (isLocal && apiName === 'restart-ls') {
        await restartLocalLsNow();
        return sendJson(res, 200, { ok: true });
      }

      if (isLocal && apiName === 'accounts-status') {
        return sendJson(res, 200, await buildAccountsStatusSnapshot());
      }
      if (isLocal && apiName === 'accounts-save') {
        const tokenPath = getOauthTokenPath();
        if (!fs.existsSync(tokenPath) || fs.statSync(tokenPath).size === 0) {
          return sendJson(res, 400, { ok: false, error: '当前尚未登录，无可保存凭据' });
        }
        let email = String(body?.email || '').trim();
        let tierName = String(body?.tierName || body?.tier || '').trim();
        try {
          const hub = await getActiveHub(false);
          if (hub) {
            const st = await callHubRpc(hub, 'GetUserStatus', {});
            if (!email) email = String(st?.userStatus?.email || '').trim();
            if (!tierName) tierName = String(st?.userStatus?.userTier?.name || '').trim();
          }
        } catch {}
        const label = String(body?.label || '').trim();
        const manifest = readAccountsManifest();
        let entry = email
          ? manifest.accounts.find((a) => a.email && a.email.toLowerCase() === email.toLowerCase())
          : null;
        if (!entry) {
          entry = {
            id: `acc_${crypto.randomBytes(6).toString('hex')}`,
            email: email || label || `account-${Date.now().toString().slice(-4)}`,
            label,
            tierName,
            savedAt: new Date().toISOString(),
            lastSwitchedOutAt: null,
          };
          manifest.accounts.push(entry);
        } else {
          if (label) entry.label = label;
          if (tierName) entry.tierName = tierName;
          entry.savedAt = new Date().toISOString();
        }
        const vaultDir = path.join(localRuntimeDir, 'accounts');
        fs.mkdirSync(vaultDir, { recursive: true, mode: 0o700 });
        fs.writeFileSync(path.join(vaultDir, `${entry.id}.token`), fs.readFileSync(tokenPath), { mode: 0o600 });
        manifest.activeId = entry.id;
        saveAccountsManifest(manifest);
        const status = await buildAccountsStatusSnapshot();
        return sendJson(res, 200, { ok: true, id: entry.id, email: entry.email, profile: entry, status });
      }
      if (isLocal && apiName === 'accounts-switch') {
        const targetId = String(body?.targetId || body?.id || '').trim();
        const manifest = readAccountsManifest();
        const entry = manifest.accounts.find((a) => a.id === targetId);
        if (!entry) return sendJson(res, 404, { ok: false, error: '未找到目标账号档位' });
        const snapPath = path.join(localRuntimeDir, 'accounts', `${entry.id}.token`);
        if (!fs.existsSync(snapPath)) return sendJson(res, 404, { ok: false, error: '账号凭据快照丢失' });
        if (manifest.activeId && manifest.activeId !== entry.id) {
          const prev = manifest.accounts.find((a) => a.id === manifest.activeId);
          if (prev) prev.lastSwitchedOutAt = new Date().toISOString();
        }
        const tokenPath = getOauthTokenPath();
        fs.mkdirSync(path.dirname(tokenPath), { recursive: true, mode: 0o700 });
        const tmp = `${tokenPath}.tmp.${process.pid}`;
        fs.writeFileSync(tmp, fs.readFileSync(snapPath), { mode: 0o600 });
        fs.renameSync(tmp, tokenPath);
        manifest.activeId = entry.id;
        saveAccountsManifest(manifest);
        await restartLocalLsNow();
        broadcastSse('local-reload', { reason: 'account-switched', targetId: entry.id });
        return sendJson(res, 200, { ok: true, coldSwitching: true, switchedTo: entry.email, targetProfile: entry });
      }
      if (isLocal && apiName === 'accounts-add') {
        const tokenPath = getOauthTokenPath();
        const manifest = readAccountsManifest();
        if (manifest.activeId) {
          const prev = manifest.accounts.find((a) => a.id === manifest.activeId);
          if (prev) prev.lastSwitchedOutAt = new Date().toISOString();
        }
        try { fs.rmSync(tokenPath, { force: true }); } catch {}
        manifest.activeId = '';
        saveAccountsManifest(manifest);
        await restartLocalLsNow();
        broadcastSse('local-reload', { reason: 'account-add' });
        return sendJson(res, 200, { ok: true, coldSwitching: true });
      }
      if (isLocal && apiName === 'accounts-rename') {
        const targetId = String(body?.targetId || body?.id || '').trim();
        const label = String(body?.label || '').trim();
        if (!targetId) return sendJson(res, 400, { ok: false, error: '缺少参数' });
        const manifest = readAccountsManifest();
        const entry = manifest.accounts.find((a) => a.id === targetId);
        if (!entry) return sendJson(res, 404, { ok: false, error: '未找到账号' });
        entry.label = label;
        saveAccountsManifest(manifest);
        return sendJson(res, 200, { ok: true, status: await buildAccountsStatusSnapshot() });
      }
      if (isLocal && apiName === 'accounts-remove') {
        const targetId = String(body?.targetId || body?.id || '').trim();
        const manifest = readAccountsManifest();
        manifest.accounts = manifest.accounts.filter((a) => a.id !== targetId);
        if (manifest.activeId === targetId) manifest.activeId = '';
        saveAccountsManifest(manifest);
        try { fs.rmSync(path.join(localRuntimeDir, 'accounts', `${targetId}.token`), { force: true }); } catch {}
        return sendJson(res, 200, { ok: true, status: await buildAccountsStatusSnapshot() });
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
      const tokenPath = getOauthTokenPath();
      return sendJson(res, 200, {
        ok: true,
        companion: true,
        mode,
        gatewayVersion: GATEWAY_VERSION,
        gatewayHash,
        localRuntimeHash: isLocal ? getLocalRuntimeHash() : undefined,
        hostname: hostLabel,
        hubAlive: Boolean(hub),
        hubPid: hub ? hub.pid : null,
        lsVersion: hub ? hub.lsVersion : null,
        httpPort: hub ? hub.httpPort : null,
        httpsPort: hub ? hub.httpsPort : null,
        asarReady: resourceLoader.isReady(),
        hasAuthToken: isLocal ? (fs.existsSync(tokenPath) && fs.statSync(tokenPath).size > 0) : undefined,
      });
    }

    if (pathname === '/__hakimi__/events') {
      res.writeHead(200, {
        'Content-Type': 'text/event-stream; charset=utf-8',
        'Cache-Control': 'no-cache',
        Connection: 'keep-alive',
      });
      res.write('event: connected\ndata: {"ok":true}\n\n');
      sseClients.add(res);
      pollPendingOpenUrl();
      const hb = setInterval(() => {
        try { res.write(': keepalive\n\n'); } catch {}
      }, 20000);
      if (typeof hb.unref === 'function') hb.unref();
      req.on('close', () => {
        clearInterval(hb);
        sseClients.delete(res);
      });
      return;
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
      const js = buildCompanionBridgeScript({ mode, hostLabel, chineseConfig, settingsSnap });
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

    // Transient proxy EOF guard: in local mode when a saved OAuth token file is present,
    // retry a failed/invalid GetAuthStatus RPC up to 2 times so a single stale keep-alive
    // connection drop never falsely traps the WebView on the Antigravity sign-in page.
    if (
      isLocal &&
      req.method === 'POST' &&
      pathname === '/exa.language_server_pb.LanguageServerService/GetAuthStatus' &&
      hasLocalOauthTokenFile()
    ) {
      let reqBodyBuf;
      try {
        reqBodyBuf = await readRawBodyLimited(req, 64 * 1024);
      } catch (err) {
        return sendJson(res, 400, { ok: false, error: err?.message || 'Invalid GetAuthStatus request' });
      }
      let lastRes = null;
      let lastErr = null;
      const maxAttempts = 1 + authRetryDelaysMs.length;
      for (let attempt = 0; attempt < maxAttempts; attempt++) {
        if (attempt > 0) {
          const delayMs = Math.max(0, Number(authRetryDelaysMs[attempt - 1] || 0));
          if (delayMs > 0) await new Promise((r) => setTimeout(r, delayMs));
        }
        try {
          const up = await forwardBufferedRequestToHub(hub.httpPort, rawUrl, req.method, proxyHeaders, reqBodyBuf);
          lastRes = up;
          lastErr = null;
          if (isGetAuthStatusValid(up.statusCode, up.headers['content-type'], up.body)) {
            break;
          }
        } catch (err) {
          lastErr = err;
        }
      }
      if (lastRes) {
        const outHeaders = Object.assign({}, lastRes.headers);
        delete outHeaders['transfer-encoding'];
        delete outHeaders['content-encoding'];
        outHeaders['content-length'] = String(lastRes.body.length);
        res.writeHead(lastRes.statusCode || 502, outHeaders);
        res.end(lastRes.body);
      } else {
        cachedHub = null;
        cachedHubAt = 0;
        sendJson(res, 502, { ok: false, error: `Upstream hub unreachable: ${lastErr?.message || 'unknown'}` });
      }
      return;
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
      if (openUrlPollTimer) {
        clearInterval(openUrlPollTimer);
        openUrlPollTimer = null;
      }
      for (const client of [...sseClients]) {
        try { client.end(); } catch {}
      }
      sseClients.clear();
      for (const [, rec] of activeRuns) {
        clearTimeout(rec.timer);
        try { process.kill(-rec.child.pid, 'SIGKILL'); } catch {}
      }
      activeRuns.clear();
      return new Promise((resolve) => {
        const timer = setTimeout(resolve, 1200);
        if (typeof timer.unref === 'function') timer.unref();
        server.close(() => {
          clearTimeout(timer);
          resolve();
        });
        if (typeof server.closeAllConnections === 'function') {
          try { server.closeAllConnections(); } catch {}
        }
      });
    },
  };
}

function parseCliArgs(argv) {
  let port = DEFAULT_GATEWAY_PORT;
  let hakimiAsarPath = DEFAULT_HAKIMI_ASAR;
  let mode = 'remote';
  let payloadDistDir = null;
  let localRuntimeDir = null;
  let workspaceDir = null;
  let hostLabel = null;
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
    } else if (a === '--mode' && argv[i + 1]) {
      mode = argv[++i] === 'local' ? 'local' : 'remote';
    } else if (a.startsWith('--mode=')) {
      mode = a.slice('--mode='.length) === 'local' ? 'local' : 'remote';
    } else if (a === '--payload-dist-dir' && argv[i + 1]) {
      payloadDistDir = argv[++i];
    } else if (a.startsWith('--payload-dist-dir=')) {
      payloadDistDir = a.slice('--payload-dist-dir='.length);
    } else if (a === '--local-runtime-dir' && argv[i + 1]) {
      localRuntimeDir = argv[++i];
    } else if (a.startsWith('--local-runtime-dir=')) {
      localRuntimeDir = a.slice('--local-runtime-dir='.length);
    } else if (a === '--workspace-dir' && argv[i + 1]) {
      workspaceDir = argv[++i];
    } else if (a.startsWith('--workspace-dir=')) {
      workspaceDir = a.slice('--workspace-dir='.length);
    } else if (a === '--host-label' && argv[i + 1]) {
      hostLabel = argv[++i];
    } else if (a.startsWith('--host-label=')) {
      hostLabel = a.slice('--host-label='.length);
    }
  }
  return { port, hakimiAsarPath, mode, payloadDistDir, localRuntimeDir, workspaceDir, hostLabel };
}

async function main() {
  const cli = parseCliArgs(process.argv.slice(2));
  const gw = createCompanionGatewayServer({
    hakimiAsarPath: cli.hakimiAsarPath,
    mode: cli.mode,
    payloadDistDir: cli.payloadDistDir || undefined,
    localRuntimeDir: cli.localRuntimeDir || undefined,
    workspaceDir: cli.workspaceDir || undefined,
    hostLabel: cli.hostLabel || undefined,
  });
  const addr = await gw.listen(cli.port);
  const hub = await gw.getActiveHub(true);
  console.log(
    `[HakimiRemoteGateway] listening on http://${addr.host}:${addr.port} (mode=${cli.mode}, hash=${SELF_GATEWAY_HASH.slice(0, 12)}, asar=${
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
  isGetAuthStatusValid,
  extractAssistantModelFamilies,
  selectAssistantModel,
  summarizeAssistTrajectory,
  createCompanionGatewayServer,
  parseCliArgs,
};
