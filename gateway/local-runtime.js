#!/usr/bin/env node
'use strict';

/**
 * Hakimi Local Runtime Supervisor & Dual-Source Auto-Updater (Android Termux & Linux)
 *
 * - Zero external npm dependencies (Node.js built-ins only).
 * - Single-source reuse: fetches Hakimi payload/dist/* (including region-unlock-core.py,
 *   i18n, Context Meter, Model Quota, Quota Cycle) directly from antigravity-hakimi GitHub
 *   and fetches the official Google Linux arm64/x64 language_server directly from Google's
 *   public release bucket. Zero code duplication with antigravity-hakimi.
 * - On Android Termux (arm64-v8a), runs official Linux arm64 language_server natively via
 *   Termux glibc (ld-linux-aarch64.so.1) with GODEBUG=netdns=cgo and SSL_CERT_FILE — zero
 *   proot overhead and zero root required.
 * - Captures ANTIGRAVITY_OPEN_URL lines (Google OAuth sign-in URLs) into state/pending-open-url.json
 *   so the Android WebWorkspaceActivity can open Android Chrome for seamless 1-tap login.
 * - Zero System Prompt modifications; zero outgoing request interception.
 */

const fs = require('fs');
const os = require('os');
const path = require('path');
const http = require('http');
const https = require('https');
const crypto = require('crypto');
const { spawn, execFileSync } = require('child_process');

const OFFICIAL_UPDATER_BASE_URL = 'https://antigravity-hub-auto-updater-974169037036.us-central1.run.app';
const OFFICIAL_GCS_BASE_URL = 'https://storage.googleapis.com/antigravity-public';
const DEFAULT_HAKIMI_REPO = 'cli117/antigravity-hakimi';
const DEFAULT_LOCAL_PORT = 18081;
const DEFAULT_RUNTIME_DIR = path.join(os.homedir(), '.hakimi-local');

const ALLOWED_DOWNLOAD_HOSTS = new Set([
  'antigravity-hub-auto-updater-974169037036.us-central1.run.app',
  'storage.googleapis.com',
  'github.com',
  'codeload.github.com',
  'objects.githubusercontent.com',
  'raw.githubusercontent.com',
]);

const REQUIRED_HAKIMI_DIST_FILES = [
  'asar-engine.js',
  'local-api.js',
  'meter-collector.js',
  'meter-core.js',
  'meter-quota-cycle.js',
  'meter-renderer.js',
  'meter-storage.js',
  'modular-installer.js',
  'modules-config.js',
  'region-unlock-core.py',
  'i18n/i18n-runtime.js',
  'i18n/zh-CN.json',
];

function isAllowedHttpsUrl(rawUrl) {
  try {
    const u = new URL(String(rawUrl || ''));
    if (u.protocol !== 'https:') return false;
    return ALLOWED_DOWNLOAD_HOSTS.has(u.hostname.toLowerCase());
  } catch {
    return false;
  }
}

function isAllowedOpenSignInUrl(rawUrl) {
  try {
    const u = new URL(String(rawUrl || '').trim());
    if (u.protocol !== 'https:') return false;
    const h = u.hostname.toLowerCase();
    return (
      h === 'accounts.google.com' ||
      h.endsWith('.google.com') ||
      h === 'github.com' ||
      h.endsWith('.googleapis.com')
    );
  } catch {
    return false;
  }
}

function compareSemver(a, b) {
  const pa = String(a || '0').replace(/^v/i, '').split(/[^\d]+/).filter(Boolean).map(Number);
  const pb = String(b || '0').replace(/^v/i, '').split(/[^\d]+/).filter(Boolean).map(Number);
  const n = Math.max(pa.length, pb.length);
  for (let i = 0; i < n; i++) {
    const da = pa[i] || 0;
    const db = pb[i] || 0;
    if (da !== db) return da > db ? 1 : -1;
  }
  return 0;
}

function detectLinuxArch() {
  return process.arch === 'arm64' ? 'arm64' : 'x64';
}

function detectTermuxEnv() {
  const prefix = process.env.PREFIX || '/data/data/com.termux/files/usr';
  const ldPath = path.join(prefix, 'glibc', 'lib', 'ld-linux-aarch64.so.1');
  const glibcLib = path.join(prefix, 'glibc', 'lib');
  const sslCert = path.join(prefix, 'etc', 'tls', 'cert.pem');
  const bashPath = path.join(prefix, 'bin', 'bash');
  const isTermux = fs.existsSync(prefix) && fs.existsSync(ldPath);
  return {
    isTermux,
    prefix,
    ldPath: isTermux ? ldPath : null,
    glibcLib: isTermux ? glibcLib : null,
    sslCert: fs.existsSync(sslCert) ? sslCert : process.env.SSL_CERT_FILE || '',
    shellPath: fs.existsSync(bashPath) ? bashPath : process.env.SHELL || '/bin/sh',
    tmpDir: isTermux ? path.join(prefix, 'tmp') : os.tmpdir(),
  };
}

function readJsonSafe(filePath, fallback = null) {
  try {
    if (!fs.existsSync(filePath)) return fallback;
    return JSON.parse(fs.readFileSync(filePath, 'utf8'));
  } catch {
    return fallback;
  }
}

function writeJsonAtomic(filePath, data, mode = 0o600) {
  fs.mkdirSync(path.dirname(filePath), { recursive: true });
  const tmp = `${filePath}.tmp.${process.pid}.${Date.now()}`;
  fs.writeFileSync(tmp, JSON.stringify(data, null, 2) + '\n', { encoding: 'utf8', mode });
  fs.renameSync(tmp, filePath);
}

function isPidAlive(pid) {
  const n = Number(pid);
  if (!Number.isInteger(n) || n < 1) return false;
  try {
    process.kill(n, 0);
    return true;
  } catch {
    return false;
  }
}

function httpsGetBuffer(url, opts = {}) {
  const maxRedirects = opts.maxRedirects ?? 6;
  const timeoutMs = opts.timeoutMs ?? 20000;
  const maxAttempts = opts.retries ?? 2;

  function once() {
    return new Promise((resolve, reject) => {
      function step(curUrl, depth) {
        if (!isAllowedHttpsUrl(curUrl)) {
          return reject(new Error(`Disallowed download URL: ${curUrl}`));
        }
        const req = https.get(
          curUrl,
          {
            headers: {
              'User-Agent': 'HakimiLocalRuntime/1.0',
              ...(opts.headers || {}),
            },
            timeout: timeoutMs,
          },
          (res) => {
            const code = res.statusCode || 0;
            if (code >= 300 && code < 400 && res.headers.location) {
              res.resume();
              if (depth >= maxRedirects) return reject(new Error('Too many redirects'));
              const next = new URL(res.headers.location, curUrl).toString();
              return step(next, depth + 1);
            }
            if (code !== 200) {
              let errBody = '';
              res.on('data', (c) => {
                if (errBody.length < 400) errBody += c.toString('utf8');
              });
              res.on('end', () => reject(new Error(`HTTP ${code} for ${curUrl}: ${errBody.slice(0, 120)}`)));
              return;
            }
            const chunks = [];
            res.on('data', (c) => chunks.push(c));
            res.on('end', () => resolve(Buffer.concat(chunks)));
            res.on('error', reject);
          }
        );
        req.on('timeout', () => req.destroy(new Error(`Timeout fetching ${curUrl}`)));
        req.on('error', reject);
      }
      step(url, 0);
    });
  }

  return (async () => {
    let lastErr;
    for (let attempt = 1; attempt <= maxAttempts; attempt++) {
      try {
        return await once();
      } catch (err) {
        lastErr = err;
        const msg = String(err?.message || '');
        const retryable = /ECONNRESET|ETIMEDOUT|EAI_AGAIN|socket hang up|Timeout/i.test(msg);
        if (!retryable || attempt >= maxAttempts) throw err;
        await new Promise((r) => setTimeout(r, 600 * attempt));
      }
    }
    throw lastErr;
  })();
}

function httpsDownloadToFile(url, destPath, opts = {}) {
  const maxRedirects = opts.maxRedirects ?? 6;
  const timeoutMs = opts.timeoutMs ?? 300000;
  const maxAttempts = opts.retries ?? 2;

  function once() {
    return new Promise((resolve, reject) => {
      let settled = false;
      function fail(err) {
        if (settled) return;
        settled = true;
        try { fs.rmSync(destPath, { force: true }); } catch {}
        reject(err);
      }
      function ok(val) {
        if (settled) return;
        settled = true;
        resolve(val);
      }
      function step(curUrl, depth) {
        if (!isAllowedHttpsUrl(curUrl)) {
          return fail(new Error(`Disallowed download URL: ${curUrl}`));
        }
        const req = https.get(
          curUrl,
          {
            headers: {
              'User-Agent': 'HakimiLocalRuntime/1.0',
              ...(opts.headers || {}),
            },
            timeout: timeoutMs,
          },
          (res) => {
            const code = res.statusCode || 0;
            if (code >= 300 && code < 400 && res.headers.location) {
              res.resume();
              if (depth >= maxRedirects) return fail(new Error('Too many redirects'));
              const next = new URL(res.headers.location, curUrl).toString();
              return step(next, depth + 1);
            }
            if (code !== 200) {
              res.resume();
              return fail(new Error(`HTTP ${code} downloading ${curUrl}`));
            }
            const expectedBytes = Number(res.headers['content-length'] || 0);
            fs.mkdirSync(path.dirname(destPath), { recursive: true });
            const out = fs.createWriteStream(destPath, { mode: 0o700 });
            let bytes = 0;
            res.on('data', (c) => {
              bytes += c.length;
            });
            res.on('aborted', () => {
              out.destroy();
              fail(new Error(`Download aborted for ${curUrl} (${bytes} bytes received)`));
            });
            res.pipe(out);
            out.on('finish', () => {
              out.close((closeErr) => {
                if (closeErr) return fail(closeErr);
                if (Number.isFinite(expectedBytes) && expectedBytes > 0 && bytes !== expectedBytes) {
                  return fail(new Error(`Download truncated for ${curUrl}: got ${bytes} of ${expectedBytes} bytes`));
                }
                ok({ bytes });
              });
            });
            out.on('error', fail);
            res.on('error', fail);
          }
        );
        req.on('timeout', () => req.destroy(new Error(`Timeout downloading ${curUrl}`)));
        req.on('error', fail);
      }
      step(url, 0);
    });
  }

  return (async () => {
    let lastErr;
    for (let attempt = 1; attempt <= maxAttempts; attempt++) {
      try {
        return await once();
      } catch (err) {
        lastErr = err;
        const msg = String(err?.message || '');
        const retryable = /ECONNRESET|ETIMEDOUT|EAI_AGAIN|socket hang up|Timeout|aborted|truncated/i.test(msg);
        if (!retryable || attempt >= maxAttempts) throw err;
        await new Promise((r) => setTimeout(r, 800 * attempt));
      }
    }
    throw lastErr;
  })();
}

async function fetchLatestOfficialRelease(arch = detectLinuxArch()) {
  const buf = await httpsGetBuffer(`${OFFICIAL_UPDATER_BASE_URL}/releases`, { timeoutMs: 15000 });
  const list = JSON.parse(buf.toString('utf8'));
  if (!Array.isArray(list) || !list.length) {
    throw new Error('Official /releases returned empty list');
  }
  const sorted = [...list].sort((a, b) => compareSemver(b?.version, a?.version));
  const latest = sorted[0];
  const version = String(latest?.version || '').trim();
  const executionId = String(latest?.execution_id || '').trim();
  if (!version || !executionId) {
    throw new Error('Official release entry missing version or execution_id');
  }
  const downloadUrl = `${OFFICIAL_GCS_BASE_URL}/antigravity-hub/${version}-${executionId}/unsigned/language_server-linux-${arch}`;
  return { version, executionId, arch, downloadUrl };
}

async function fetchLatestHakimiCommit(repo = DEFAULT_HAKIMI_REPO, branch = 'main') {
  const cleanRepo = String(repo || DEFAULT_HAKIMI_REPO).trim().replace(/^https?:\/\/github\.com\//i, '').replace(/\.git$/i, '');
  if (!/^[A-Za-z0-9_.-]+\/[A-Za-z0-9_.-]+$/.test(cleanRepo)) {
    throw new Error(`Invalid Hakimi repo: ${repo}`);
  }
  const atomUrl = `https://github.com/${cleanRepo}/commits/${encodeURIComponent(branch)}.atom`;
  const xml = (await httpsGetBuffer(atomUrl, { timeoutMs: 15000 })).toString('utf8');
  const m = xml.match(/Commit\/([0-9a-f]{40})/i);
  if (!m) {
    throw new Error(`Could not parse latest commit SHA from ${atomUrl}`);
  }
  const sha = m[1].toLowerCase();
  const tarUrl = `https://codeload.github.com/${cleanRepo}/tar.gz/${sha}`;
  return { repo: cleanRepo, branch, sha, tarUrl };
}

function patchElfBinaryWithCore(binPath, regionCorePath) {
  if (!fs.existsSync(regionCorePath)) {
    throw new Error(`Missing region-unlock-core.py at ${regionCorePath}`);
  }
  const pyCode = [
    'import os, struct, sys',
    'core_path, bin_path = sys.argv[1], sys.argv[2]',
    'ns = {"__builtins__": __builtins__, "os": os, "struct": struct, "sys": sys}',
    'with open(core_path, "r", encoding="utf-8") as f:',
    '    exec(compile(f.read(), core_path, "exec"), ns)',
    '',
    'def analyze(buf):',
    '    container = ns["parse_elf64_container"](buf)',
    '    arch = container["arch"]',
    '    region_funcs = ns["REGION_FUNCS"]',
    '    funcs, _tva, _toff, _src, _nfunc = ns["find_go_region_funcs"](buf, container, region_funcs)',
    '    present = [(t, funcs[t]) for t in region_funcs if t in funcs]',
    '    if not present:',
    '        return {"ok": False, "status": "symbol_missing", "error": "REGION_FUNCS not found in pclntab"}',
    '    evaluated = []',
    '    for t, fn in present:',
    '        fn_s = max(container["text_off"], fn["fn_start"])',
    '        fn_e = min(len(buf), fn["fn_end"])',
    '        if fn_e <= fn_s + 24:',
    '            reg = {"ok": False, "status": "function_too_small", "error": "function body too small"}',
    '        else:',
    '            reg = (',
    '                ns["analyze_region_a64"](buf, fn_s, fn_e, t)',
    '                if arch == "arm64"',
    '                else ns["analyze_region_x64"](buf, fn_s, fn_e, t)',
    '            )',
    '        evaluated.append((t, fn, reg))',
    '    _sym, fn, reg = ns["select_region_candidate"](evaluated)',
    '    return {"arch": arch, "fn_name": fn["name"], **reg}',
    '',
    'with open(bin_path, "rb") as f:',
    '    data = bytearray(f.read())',
    'if not data.startswith(b"\\x7fELF"):',
    '    raise SystemExit("Not a valid ELF64 binary")',
    '',
    'res = analyze(data)',
    'status = res.get("status")',
    'if res.get("ok") and status == "patched":',
    '    print("ALREADY_PATCHED")',
    'elif res.get("ok") and status == "unpatched":',
    '    off = int(res["branch_offset"])',
    '    orig = bytes(res["current_bytes"])',
    '    patch = bytes(res["patched_bytes"])',
    '    if off < 0 or off + len(patch) > len(data):',
    '        raise SystemExit(f"Patch offset out of range: {off}")',
    '    if bytes(data[off:off + len(orig)]) != orig:',
    '        raise SystemExit("Original bytes mismatch before patch")',
    '    data[off:off + len(patch)] = patch',
    '    tmp = bin_path + ".patched.tmp"',
    '    try:',
    '        with open(tmp, "wb") as f:',
    '            f.write(data)',
    '        os.chmod(tmp, 0o700)',
    '        os.replace(tmp, bin_path)',
    '    except Exception:',
    '        try:',
    '            if os.path.exists(tmp):',
    '                os.unlink(tmp)',
    '        except OSError:',
    '            pass',
    '        raise',
    '    with open(bin_path, "rb") as f:',
    '        verify = analyze(bytearray(f.read()))',
    '    if not verify.get("ok") or verify.get("status") != "patched" or int(verify.get("branch_offset", -1)) != off:',
    '        raise SystemExit(f"Post-patch verification failed: {verify}")',
    '    print(f"PATCHED @{hex(off)}")',
    'else:',
    '    raise SystemExit(f"Unsupported binary status ({status}): {res.get(\'error\') or res}")',
  ].join('\n');

  const pythonBin = process.env.PREFIX && fs.existsSync(path.join(process.env.PREFIX, 'bin', 'python3'))
    ? path.join(process.env.PREFIX, 'bin', 'python3')
    : 'python3';
  try {
    const out = execFileSync(pythonBin, ['-', regionCorePath, binPath], {
      input: pyCode,
      encoding: 'utf8',
      stdio: ['pipe', 'pipe', 'pipe'],
      timeout: 120000,
    }).trim();
    return out;
  } catch (err) {
    const stderrLines = String(err?.stderr || '')
      .split(/\r?\n/)
      .map((s) => s.trim())
      .filter(Boolean);
    const detail = stderrLines.length
      ? stderrLines.slice(-3).join(' | ')
      : String(err?.message || err);
    throw new Error(`地区解锁补丁失败：${detail}`);
  }
}

function getRuntimePaths(runtimeDir = DEFAULT_RUNTIME_DIR) {
  const root = path.resolve(runtimeDir);
  return {
    root,
    binDir: path.join(root, 'bin'),
    lsBinary: path.join(root, 'bin', 'language_server'),
    hakimiDistDir: path.join(root, 'hakimi-dist'),
    logsDir: path.join(root, 'logs'),
    lsLog: path.join(root, 'logs', 'language_server.log'),
    gwLog: path.join(root, 'logs', 'gateway.log'),
    stateDir: path.join(root, 'state'),
    metaFile: path.join(root, 'meta.json'),
    lsPidFile: path.join(root, 'state', 'ls.pid.json'),
    gwPidFile: path.join(root, 'state', 'gateway.pid.json'),
    pendingOpenUrlFile: path.join(root, 'state', 'pending-open-url.json'),
    accountsDir: path.join(root, 'accounts'),
    gatewayScript: path.join(root, 'gateway.js'),
    daemonDir: path.join(os.homedir(), '.gemini', 'antigravity', 'daemon'),
    oauthTokenFile: path.join(os.homedir(), '.gemini', 'jetski-standalone-oauth-token'),
  };
}

function ensureGlibcResolvConf(envInfo) {
  if (!envInfo.isTermux) return;
  try {
    const resolvDir = path.join(envInfo.prefix, 'glibc', 'etc');
    const resolvPath = path.join(resolvDir, 'resolv.conf');
    fs.mkdirSync(resolvDir, { recursive: true });
    if (!fs.existsSync(resolvPath) || fs.readFileSync(resolvPath, 'utf8').trim() === '') {
      fs.writeFileSync(resolvPath, 'nameserver 223.5.5.5\nnameserver 1.1.1.1\nnameserver 8.8.8.8\n', 'utf8');
    }
  } catch {}
}

/**
 * On unrooted Android Termux, Linux namespace sandboxing (bwrap/unshare) fails with EINVAL.
 * When ~/.gemini/config/config.json has not explicitly configured enableTerminalSandbox yet,
 * initialize it to false so local shell commands run directly instead of failing with invalid argument.
 */
function ensureTermuxSandboxDefaultOff(envInfo) {
  if (!envInfo.isTermux) return;
  try {
    const cfgPath = path.join(os.homedir(), '.gemini', 'config', 'config.json');
    const data = readJsonSafe(cfgPath, {}) || {};
    const us = (data.userSettings && typeof data.userSettings === 'object') ? data.userSettings : {};
    if (us.enableTerminalSandbox === undefined) {
      data.userSettings = { ...us, enableTerminalSandbox: false };
      writeJsonAtomic(cfgPath, data, 0o600);
    }
  } catch {}
}

function probeLocalHttp(port, reqPath = '/healthz', timeoutMs = 2000) {
  return new Promise((resolve) => {
    const req = http.get({ hostname: '127.0.0.1', port, path: reqPath, timeout: timeoutMs }, (res) => {
      let body = '';
      res.on('data', (c) => {
        body += c.toString('utf8');
      });
      res.on('end', () => resolve({ ok: res.statusCode === 200, statusCode: res.statusCode || 0, body }));
    });
    req.on('timeout', () => {
      req.destroy();
      resolve({ ok: false, statusCode: 0, body: '' });
    });
    req.on('error', () => resolve({ ok: false, statusCode: 0, body: '' }));
  });
}

async function findLiveLocalLs(paths) {
  if (!fs.existsSync(paths.daemonDir)) return null;
  let files;
  try {
    files = fs.readdirSync(paths.daemonDir).filter((f) => /^(?:hub_\d+|ls_[a-f0-9]+)\.json$/i.test(f));
  } catch {
    return null;
  }
  const saved = readJsonSafe(paths.lsPidFile);
  const preferredPid = Number(saved?.pid || 0);
  const cands = [];
  for (const name of files) {
    const full = path.join(paths.daemonDir, name);
    try {
      const st = fs.statSync(full);
      const d = JSON.parse(fs.readFileSync(full, 'utf8'));
      if (d?.pid && d?.httpPort && d?.csrfToken) {
        cands.push({ file: full, mtimeMs: st.mtimeMs, ...d });
      }
    } catch {}
  }
  cands.sort(
    (a, b) =>
      (Number(preferredPid > 0 && Number(b.pid) === preferredPid) - Number(preferredPid > 0 && Number(a.pid) === preferredPid)) ||
      (b.mtimeMs - a.mtimeMs)
  );
  for (const c of cands) {
    if (!isPidAlive(c.pid)) continue;
    const probe = await probeLocalHttp(c.httpPort, '/healthz', 1500);
    if (probe.ok) return c;
  }
  return null;
}

function findManagedLocalLsPids(paths, options = {}) {
  const pids = new Set();
  const saved = readJsonSafe(paths.lsPidFile);
  if (saved?.pid) pids.add(Number(saved.pid));
  if (saved?.watcherPid) pids.add(Number(saved.watcherPid));
  if (fs.existsSync(paths.daemonDir)) {
    for (const f of fs.readdirSync(paths.daemonDir)) {
      if (!/^(?:hub_\d+|ls_[a-f0-9]+)\.json$/i.test(f)) continue;
      const d = readJsonSafe(path.join(paths.daemonDir, f));
      if (d?.pid) pids.add(Number(d.pid));
    }
  }
  const procDir = options.procDir || '/proc';
  const scanProc = options.procDir ? fs.existsSync(procDir) : (process.platform === 'linux' && fs.existsSync(procDir));
  if (scanProc) {
    const rootMarker = paths.root;
    const binMarker = paths.lsBinary;
    try {
      for (const entry of fs.readdirSync(procDir)) {
        if (!/^\d+$/.test(entry)) continue;
        const pid = Number(entry);
        if (!pid || pid === process.pid) continue;
        try {
          const cmd = fs.readFileSync(path.join(procDir, entry, 'cmdline'), 'utf8').replace(/\0+/g, ' ');
          const isManagedWatcher = cmd.includes('--internal-watch-ls') && cmd.includes(rootMarker);
          const isManagedLs = cmd.includes(binMarker);
          if (isManagedWatcher || isManagedLs) {
            pids.add(pid);
          }
        } catch {}
      }
    } catch {}
  }
  pids.delete(process.pid);
  return pids;
}

async function stopLocalLs(paths) {
  const pids = findManagedLocalLsPids(paths);
  for (const pid of pids) {
    if (!isPidAlive(pid)) continue;
    try {
      process.kill(pid, 'SIGTERM');
    } catch {}
  }
  for (let i = 0; i < 20; i++) {
    const anyAlive = [...pids].some((pid) => isPidAlive(pid));
    if (!anyAlive) break;
    await new Promise((r) => setTimeout(r, 150));
  }
  for (const pid of pids) {
    if (!isPidAlive(pid)) continue;
    try {
      process.kill(pid, 'SIGKILL');
    } catch {}
  }
  if (fs.existsSync(paths.daemonDir)) {
    for (const f of fs.readdirSync(paths.daemonDir)) {
      if (!/^(?:hub_\d+|ls_[a-f0-9]+)\.json$/i.test(f)) continue;
      const full = path.join(paths.daemonDir, f);
      const d = readJsonSafe(full);
      if (!d?.pid || !isPidAlive(d.pid)) {
        try { fs.rmSync(full, { force: true }); } catch {}
      }
    }
  }
  try { fs.rmSync(paths.lsPidFile, { force: true }); } catch {}
}

async function stopLocalGateway(paths) {
  const saved = readJsonSafe(paths.gwPidFile);
  if (saved?.pid && isPidAlive(saved.pid)) {
    try { process.kill(saved.pid, 'SIGTERM'); } catch {}
    for (let i = 0; i < 15; i++) {
      if (!isPidAlive(saved.pid)) break;
      await new Promise((r) => setTimeout(r, 100));
    }
    if (isPidAlive(saved.pid)) {
      try { process.kill(saved.pid, 'SIGKILL'); } catch {}
    }
  }
  try { fs.rmSync(paths.gwPidFile, { force: true }); } catch {}
}

/**
 * Starts language_server via a tiny detached child supervisor (self --watch-ls)
 * so ANTIGRAVITY_OPEN_URL lines printed by language_server are intercepted in real time
 * and written to state/pending-open-url.json while logs rotate safely to logs/language_server.log.
 */
async function startLocalLs(paths, options = {}) {
  const existing = await findLiveLocalLs(paths);
  if (existing && !options.forceRestart) {
    return { alreadyRunning: true, ...existing };
  }
  await stopLocalLs(paths);
  if (!fs.existsSync(paths.lsBinary)) {
    throw new Error(`未找到本机引擎 ${paths.lsBinary}，请先执行更新拉取官方内核`);
  }

  fs.mkdirSync(paths.logsDir, { recursive: true });
  fs.mkdirSync(paths.stateDir, { recursive: true });

  const envInfo = detectTermuxEnv();
  ensureGlibcResolvConf(envInfo);
  ensureTermuxSandboxDefaultOff(envInfo);
  const meta = readJsonSafe(paths.metaFile, {}) || {};
  const lsVersion = String(meta.lsVersion || options.lsVersion || '2.39.0').trim();
  const csrfToken = crypto.randomBytes(24).toString('hex');

  const nodeBin = process.execPath;
  const watcher = spawn(
    nodeBin,
    [__filename, '--internal-watch-ls', '--runtime-dir', paths.root, '--ls-version', lsVersion],
    {
      detached: true,
      stdio: 'ignore',
      env: {
        ...process.env,
        TMPDIR: envInfo.tmpDir,
        SHELL: envInfo.shellPath,
        SSL_CERT_FILE: envInfo.sslCert,
        GODEBUG: 'netdns=cgo',
        AGY_CLI_FORCE_FILE_TOKEN_STORAGE: '1',
        AGY_REQUIRE_AUTHENTICATED_UI_BOOTSTRAP: '1',
        ANTIGRAVITY_VSCODE_HOST: '1',
        ANTIGRAVITY_SERVER_CSRF_TOKEN: csrfToken,
      },
    }
  );
  watcher.unref();

  for (let i = 0; i < 45; i++) {
    await new Promise((r) => setTimeout(r, 400));
    const live = await findLiveLocalLs(paths);
    if (live) {
      return { alreadyRunning: false, ...live };
    }
  }
  throw new Error(`本机 language_server 启动超时，请查看日志：${paths.lsLog}`);
}

function runInternalWatchLs(paths, lsVersion) {
  const envInfo = detectTermuxEnv();
  ensureGlibcResolvConf(envInfo);
  fs.mkdirSync(paths.logsDir, { recursive: true });
  fs.mkdirSync(paths.stateDir, { recursive: true });
  fs.mkdirSync(envInfo.tmpDir, { recursive: true });

  const lsArgs = [
    '--standalone',
    '--override_ide_name', 'antigravity',
    '--subclient_type', 'hub',
    '--override_ide_version', lsVersion || '2.39.0',
    '--override_user_agent_name', 'antigravity',
    '--https_server_port', '0',
    '--app_data_dir', 'antigravity',
    '--api_server_url', 'https://generativelanguage.googleapis.com',
    '--cloud_code_endpoint', 'https://daily-cloudcode-pa.googleapis.com',
    '--persistent_mode',
  ];

  const cmd = envInfo.isTermux ? envInfo.ldPath : paths.lsBinary;
  const argv = envInfo.isTermux
    ? ['--library-path', envInfo.glibcLib, paths.lsBinary, ...lsArgs]
    : lsArgs;

  const logStream = fs.createWriteStream(paths.lsLog, { flags: 'a', mode: 0o600 });
  const child = spawn(cmd, argv, {
    stdio: ['ignore', 'pipe', 'pipe'],
    env: process.env,
  });

  writeJsonAtomic(paths.lsPidFile, {
    pid: child.pid,
    watcherPid: process.pid,
    startedAt: new Date().toISOString(),
    lsVersion,
  });

  let lineBuf = '';
  function handleChunk(buf) {
    try { logStream.write(buf); } catch {}
    lineBuf += buf.toString('utf8');
    let nl;
    while ((nl = lineBuf.indexOf('\n')) !== -1) {
      const line = lineBuf.slice(0, nl).trim();
      lineBuf = lineBuf.slice(nl + 1);
      const m = line.match(/^ANTIGRAVITY_OPEN_URL:\s+(https:\/\/\S+)$/);
      if (m && isAllowedOpenSignInUrl(m[1])) {
        try {
          writeJsonAtomic(paths.pendingOpenUrlFile, {
            id: crypto.randomBytes(8).toString('hex'),
            url: m[1],
            createdAt: Date.now(),
          });
        } catch {}
      }
    }
    if (lineBuf.length > 8192) lineBuf = lineBuf.slice(-2048);
  }

  child.stdout.on('data', handleChunk);
  child.stderr.on('data', handleChunk);
  child.on('exit', () => {
    try { logStream.end(); } catch {}
    process.exit(0);
  });

  const forwardSignal = (sig) => {
    try { child.kill(sig); } catch {}
  };
  process.on('SIGTERM', () => forwardSignal('SIGTERM'));
  process.on('SIGINT', () => forwardSignal('SIGINT'));
}

async function startLocalGateway(paths, options = {}) {
  const port = Number(options.port || DEFAULT_LOCAL_PORT);
  const hostLabel = String(options.hostLabel || '平板本机').trim();
  const workspaceDir = String(options.workspaceDir || path.join(os.homedir(), 'workspace')).trim();
  fs.mkdirSync(workspaceDir, { recursive: true });

  const existingProbe = await probeLocalHttp(port, '/__hakimi__/health', 1500);
  if (existingProbe.ok && !options.forceRestart) {
    try {
      const parsed = JSON.parse(existingProbe.body);
      if (parsed?.ok && parsed?.mode === 'local') {
        return { alreadyRunning: true, port, health: parsed };
      }
    } catch {}
  }

  await stopLocalGateway(paths);
  const gwScript = fs.existsSync(paths.gatewayScript)
    ? paths.gatewayScript
    : path.join(__dirname, 'gateway.js');
  if (!fs.existsSync(gwScript)) {
    throw new Error(`Missing gateway.js at ${gwScript}`);
  }

  fs.mkdirSync(paths.logsDir, { recursive: true });
  const envInfo = detectTermuxEnv();
  const outFd = fs.openSync(paths.gwLog, 'a', 0o600);
  const child = spawn(
    process.execPath,
    [
      gwScript,
      '--mode', 'local',
      '--port', String(port),
      '--payload-dist-dir', paths.hakimiDistDir,
      '--local-runtime-dir', paths.root,
      '--workspace-dir', workspaceDir,
      '--host-label', hostLabel,
    ],
    {
      detached: true,
      stdio: ['ignore', outFd, outFd],
      env: {
        ...process.env,
        TMPDIR: envInfo.tmpDir,
        SHELL: envInfo.shellPath,
        SSL_CERT_FILE: envInfo.sslCert,
      },
    }
  );
  child.unref();
  try { fs.closeSync(outFd); } catch {}

  writeJsonAtomic(paths.gwPidFile, {
    pid: child.pid,
    port,
    startedAt: new Date().toISOString(),
  });

  for (let i = 0; i < 30; i++) {
    await new Promise((r) => setTimeout(r, 250));
    const probe = await probeLocalHttp(port, '/__hakimi__/health', 1500);
    if (probe.ok) {
      try {
        return { alreadyRunning: false, port, health: JSON.parse(probe.body) };
      } catch {}
    }
  }
  throw new Error(`本机网关启动超时 (port ${port})，请查看日志：${paths.gwLog}`);
}

async function updateHakimiDistFromGitHub(paths, repo = DEFAULT_HAKIMI_REPO) {
  const commit = await fetchLatestHakimiCommit(repo, 'main');
  const tmpDir = path.join(paths.root, `.dist-update.${process.pid}.${Date.now()}`);
  const tarPath = path.join(tmpDir, 'repo.tar.gz');
  const extractDir = path.join(tmpDir, 'extracted');
  try {
    fs.mkdirSync(extractDir, { recursive: true });
    await httpsDownloadToFile(commit.tarUrl, tarPath, { timeoutMs: 90000 });
    execFileSync('tar', ['-xzf', tarPath, '-C', extractDir], { timeout: 60000 });
    const topEntries = fs.readdirSync(extractDir);
    if (!topEntries.length) throw new Error('Empty GitHub tarball');
    const srcDist = path.join(extractDir, topEntries[0], 'payload', 'dist');
    if (!fs.existsSync(srcDist)) throw new Error('Tarball missing payload/dist');

    const stagedDist = path.join(tmpDir, 'staged-dist');
    for (const rel of REQUIRED_HAKIMI_DIST_FILES) {
      const srcFile = path.join(srcDist, rel);
      if (!fs.existsSync(srcFile)) throw new Error(`Missing required dist file in tarball: ${rel}`);
      const dstFile = path.join(stagedDist, rel);
      fs.mkdirSync(path.dirname(dstFile), { recursive: true });
      fs.copyFileSync(srcFile, dstFile);
    }

    const prevDist = `${paths.hakimiDistDir}.prev.${Date.now()}`;
    if (fs.existsSync(paths.hakimiDistDir)) {
      fs.renameSync(paths.hakimiDistDir, prevDist);
    }
    try {
      fs.renameSync(stagedDist, paths.hakimiDistDir);
      fs.rmSync(prevDist, { recursive: true, force: true });
    } catch (err) {
      if (fs.existsSync(prevDist) && !fs.existsSync(paths.hakimiDistDir)) {
        fs.renameSync(prevDist, paths.hakimiDistDir);
      }
      throw err;
    }
    return commit;
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
}

async function updateOfficialLanguageServer(paths, options = {}) {
  const arch = detectLinuxArch();
  const rel = await fetchLatestOfficialRelease(arch);
  const meta = readJsonSafe(paths.metaFile, {}) || {};
  const needsDownload =
    options.force === true ||
    !fs.existsSync(paths.lsBinary) ||
    meta.lsVersion !== rel.version ||
    meta.lsExecutionId !== rel.executionId;

  let patchResult = 'SKIPPED';
  if (needsDownload) {
    fs.mkdirSync(paths.binDir, { recursive: true });
    const tmpBin = path.join(paths.binDir, `.language_server.dl.${process.pid}.${Date.now()}`);
    try {
      await httpsDownloadToFile(rel.downloadUrl, tmpBin, { timeoutMs: 300000 });
      fs.chmodSync(tmpBin, 0o700);
      const corePy = path.join(paths.hakimiDistDir, 'region-unlock-core.py');
      patchResult = patchElfBinaryWithCore(tmpBin, corePy);
      fs.renameSync(tmpBin, paths.lsBinary);
    } catch (err) {
      try { fs.rmSync(tmpBin, { force: true }); } catch {}
      throw err;
    }
  }
  return { ...rel, downloaded: needsDownload, patchResult };
}

async function getFullLocalStatus(paths, options = {}) {
  const meta = readJsonSafe(paths.metaFile, {}) || {};
  const lsLive = await findLiveLocalLs(paths);
  const port = Number(options.port || DEFAULT_LOCAL_PORT);
  const gwProbe = await probeLocalHttp(port, '/__hakimi__/health', 1200);
  let gwHealth = null;
  if (gwProbe.ok) {
    try { gwHealth = JSON.parse(gwProbe.body); } catch {}
  }
  const hasDist = REQUIRED_HAKIMI_DIST_FILES.every((rel) => fs.existsSync(path.join(paths.hakimiDistDir, rel)));
  return {
    ok: true,
    runtimeDir: paths.root,
    arch: detectLinuxArch(),
    isTermux: detectTermuxEnv().isTermux,
    installedLsBinary: fs.existsSync(paths.lsBinary),
    installedLsVersion: meta.lsVersion || lsLive?.lsVersion || '',
    installedHakimiRepo: meta.hakimiRepo || DEFAULT_HAKIMI_REPO,
    installedHakimiSha: meta.hakimiSha || '',
    hasHakimiDist: hasDist,
    hasAuthToken: fs.existsSync(paths.oauthTokenFile),
    lsAlive: Boolean(lsLive),
    lsPid: lsLive?.pid || null,
    lsHttpPort: lsLive?.httpPort || null,
    gatewayAlive: Boolean(gwHealth?.ok),
    gatewayPort: port,
    updatedAt: meta.updatedAt || null,
  };
}

async function checkUpdates(paths, options = {}) {
  const status = await getFullLocalStatus(paths, options);
  const repo = options.hakimiRepo || status.installedHakimiRepo || DEFAULT_HAKIMI_REPO;
  const [official, hakimi] = await Promise.all([
    fetchLatestOfficialRelease(detectLinuxArch()),
    fetchLatestHakimiCommit(repo, 'main'),
  ]);
  const officialHasUpdate =
    !status.installedLsBinary ||
    !status.installedLsVersion ||
    compareSemver(official.version, status.installedLsVersion) > 0;
  const hakimiHasUpdate =
    !status.hasHakimiDist ||
    !status.installedHakimiSha ||
    hakimi.sha !== status.installedHakimiSha;

  return {
    ok: true,
    supported: true,
    status,
    official: {
      installedVersion: status.installedLsVersion,
      latestVersion: official.version,
      executionId: official.executionId,
      hasUpdate: officialHasUpdate,
    },
    hakimi: {
      repo: hakimi.repo,
      installedSha: status.installedHakimiSha,
      latestSha: hakimi.sha,
      hasUpdate: hakimiHasUpdate,
    },
    hasAnyUpdate: officialHasUpdate || hakimiHasUpdate,
  };
}

function extractGatewayVersion(sourceText) {
  const m = String(sourceText || '').match(/const\s+GATEWAY_VERSION\s*=\s*['"]([^'"]+)['"]/);
  return m ? m[1].trim() : '';
}

async function syncLocalGatewayFromGitHub(paths, remoteRepo = 'cli117/hakimi-remote') {
  const cleanRepo = String(remoteRepo || 'cli117/hakimi-remote').trim();
  if (!/^[A-Za-z0-9_.-]+\/[A-Za-z0-9_.-]+$/.test(cleanRepo)) return { updated: false };
  const url = `https://raw.githubusercontent.com/${cleanRepo}/main/gateway/gateway.js`;
  const tmpFile = path.join(paths.root, `.gateway.dl.${process.pid}.${Date.now()}.js`);
  try {
    const buf = await httpsGetBuffer(url, { timeoutMs: 20000 });
    if (!buf || buf.length < 4096 || !buf.toString('utf8', 0, 200).includes('Hakimi')) {
      return { updated: false };
    }
    const remoteVer = extractGatewayVersion(buf.toString('utf8', 0, 4096));
    if (fs.existsSync(paths.gatewayScript)) {
      const localVer = extractGatewayVersion(fs.readFileSync(paths.gatewayScript, 'utf8').slice(0, 4096));
      if (localVer && (!remoteVer || compareSemver(remoteVer, localVer) <= 0)) {
        return { updated: false, skippedDowngrade: true, localVer, remoteVer };
      }
    }
    fs.writeFileSync(tmpFile, buf, { mode: 0o700 });
    execFileSync(process.execPath, ['--check', tmpFile], { timeout: 10000 });
    fs.renameSync(tmpFile, paths.gatewayScript);
    return { updated: true, bytes: buf.length, remoteVer };
  } catch {
    try { fs.rmSync(tmpFile, { force: true }); } catch {}
    return { updated: false };
  }
}

async function runUpdateFlow(paths, options = {}) {
  const prevMeta = readJsonSafe(paths.metaFile, {}) || {};
  const repo = options.hakimiRepo || prevMeta.hakimiRepo || DEFAULT_HAKIMI_REPO;

  const hakimiCommit = await updateHakimiDistFromGitHub(paths, repo);
  const lsRes = await updateOfficialLanguageServer(paths, { force: options.force === true });
  const gwSync = await syncLocalGatewayFromGitHub(paths);

  const newMeta = {
    lsVersion: lsRes.version,
    lsExecutionId: lsRes.executionId,
    arch: lsRes.arch,
    hakimiRepo: hakimiCommit.repo,
    hakimiSha: hakimiCommit.sha,
    updatedAt: new Date().toISOString(),
  };
  writeJsonAtomic(paths.metaFile, newMeta, 0o644);

  if (options.restart) {
    await startLocalLs(paths, { forceRestart: true, lsVersion: lsRes.version });
    await startLocalGateway(paths, { port: options.port || DEFAULT_LOCAL_PORT, forceRestart: true });
  }
  return { ok: true, meta: newMeta, ls: lsRes, hakimi: hakimiCommit, gatewaySynced: gwSync.updated };
}

function tryTermuxWakeLock(enable) {
  const envInfo = detectTermuxEnv();
  if (!envInfo.isTermux) return;
  const bin = path.join(envInfo.prefix, 'bin', enable ? 'termux-wake-lock' : 'termux-wake-unlock');
  if (!fs.existsSync(bin)) return;
  try {
    execFileSync(bin, [], { timeout: 2000, stdio: 'ignore' });
  } catch {}
}

function parseArgs(argv) {
  const out = { cmd: 'status', runtimeDir: DEFAULT_RUNTIME_DIR, port: DEFAULT_LOCAL_PORT, wakeLock: false };
  const pos = [];
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    if (a === '--internal-watch-ls') out.cmd = 'internal-watch-ls';
    else if (a === '--runtime-dir' && argv[i + 1]) out.runtimeDir = argv[++i];
    else if (a === '--port' && argv[i + 1]) out.port = Number(argv[++i]) || DEFAULT_LOCAL_PORT;
    else if (a === '--ls-version' && argv[i + 1]) out.lsVersion = argv[++i];
    else if (a === '--hakimi-repo' && argv[i + 1]) out.hakimiRepo = argv[++i];
    else if (a === '--workspace-dir' && argv[i + 1]) out.workspaceDir = argv[++i];
    else if (a === '--host-label' && argv[i + 1]) out.hostLabel = argv[++i];
    else if (a === '--force') out.force = true;
    else if (a === '--restart') out.restart = true;
    else if (a === '--wake-lock') out.wakeLock = true;
    else if (!a.startsWith('-')) pos.push(a);
  }
  if (out.cmd !== 'internal-watch-ls' && pos.length) out.cmd = pos[0];
  return out;
}

async function main() {
  const args = parseArgs(process.argv.slice(2));
  const paths = getRuntimePaths(args.runtimeDir);

  if (args.cmd === 'internal-watch-ls') {
    runInternalWatchLs(paths, args.lsVersion);
    return;
  }
  if (args.cmd === 'status') {
    console.log(JSON.stringify(await getFullLocalStatus(paths, args), null, 2));
    return;
  }
  if (args.cmd === 'check') {
    console.log(JSON.stringify(await checkUpdates(paths, args), null, 2));
    return;
  }
  if (args.cmd === 'update') {
    console.log(JSON.stringify(await runUpdateFlow(paths, args), null, 2));
    return;
  }
  if (args.cmd === 'start') {
    if (args.wakeLock === true) {
      tryTermuxWakeLock(true);
    }
    const ls = await startLocalLs(paths, { forceRestart: args.force === true });
    const gw = await startLocalGateway(paths, {
      port: args.port,
      hostLabel: args.hostLabel,
      workspaceDir: args.workspaceDir,
      forceRestart: args.force === true,
    });
    console.log(JSON.stringify({ ok: true, ls: { pid: ls.pid, httpPort: ls.httpPort, lsVersion: ls.lsVersion }, gateway: gw }, null, 2));
    return;
  }
  if (args.cmd === 'restart-ls') {
    const ls = await startLocalLs(paths, { forceRestart: true });
    console.log(JSON.stringify({ ok: true, pid: ls.pid, httpPort: ls.httpPort, lsVersion: ls.lsVersion }, null, 2));
    return;
  }
  if (args.cmd === 'stop') {
    await stopLocalGateway(paths);
    await stopLocalLs(paths);
    tryTermuxWakeLock(false);
    console.log(JSON.stringify({ ok: true, stopped: true }));
    return;
  }
  throw new Error(`Unknown command: ${args.cmd}`);
}

if (require.main === module) {
  main().catch((err) => {
    console.error(JSON.stringify({ ok: false, error: err?.message || String(err) }));
    process.exit(1);
  });
}

module.exports = {
  OFFICIAL_UPDATER_BASE_URL,
  OFFICIAL_GCS_BASE_URL,
  DEFAULT_HAKIMI_REPO,
  DEFAULT_LOCAL_PORT,
  ALLOWED_DOWNLOAD_HOSTS,
  REQUIRED_HAKIMI_DIST_FILES,
  isAllowedHttpsUrl,
  isAllowedOpenSignInUrl,
  compareSemver,
  extractGatewayVersion,
  getRuntimePaths,
  findManagedLocalLsPids,
  findLiveLocalLs,
  stopLocalLs,
  parseArgs,
  fetchLatestOfficialRelease,
  fetchLatestHakimiCommit,
  patchElfBinaryWithCore,
  getFullLocalStatus,
  checkUpdates,
  runUpdateFlow,
};
