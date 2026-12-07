#!/usr/bin/env node
'use strict';

/**
 * Generates GitHub Release latest.json manifest for Hakimi Remote Android in-app updater.
 *
 * Usage:
 *   node scripts/build-release-manifest.js \
 *     --apk dist/hakimi-remote-v1.0.0.apk \
 *     --repo cli117/hakimi-remote \
 *     --tag v1.0.0 \
 *     --version-code 10000 \
 *     --notes "Release notes" \
 *     --out dist/latest.json
 */

const fs = require('fs');
const path = require('path');
const crypto = require('crypto');

function parseArgs(argv) {
  const out = {};
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    if (a.startsWith('--') && i + 1 < argv.length) {
      out[a.slice(2)] = argv[++i];
    }
  }
  return out;
}

function main() {
  const args = parseArgs(process.argv.slice(2));
  const apkPath = args.apk;
  const repo = (args.repo || 'cli117/hakimi-remote').trim();
  const tag = (args.tag || '').trim();
  const outPath = args.out || path.join(path.dirname(apkPath || '.'), 'latest.json');

  if (!apkPath || !fs.existsSync(apkPath)) {
    throw new Error(`APK file not found: ${apkPath || '(missing --apk)'}`);
  }
  if (!tag) {
    throw new Error('Missing --tag (e.g. v1.2.0)');
  }

  const versionName = (args['version-name'] || tag.replace(/^v/i, '')).trim();
  const versionCode = Number(args['version-code'] || 0);
  const apkBytes = fs.readFileSync(apkPath);
  const sha256 = crypto.createHash('sha256').update(apkBytes).digest('hex');
  const apkName = path.basename(apkPath);
  const apkUrl = `https://github.com/${repo}/releases/download/${tag}/${apkName}`;
  const notes = String(args.notes || '').trim();

  const manifest = {
    versionName,
    versionCode: Number.isInteger(versionCode) && versionCode > 0 ? versionCode : 0,
    tagName: tag,
    apkName,
    apkUrl,
    apkSize: apkBytes.length,
    sha256,
    notes,
    publishedAt: new Date().toISOString(),
  };

  fs.mkdirSync(path.dirname(path.resolve(outPath)), { recursive: true });
  fs.writeFileSync(outPath, `${JSON.stringify(manifest, null, 2)}\n`, 'utf8');
  console.log(`[build-release-manifest] wrote ${outPath} (v${versionName}, sha256=${sha256.slice(0, 12)}…)`);
}

if (require.main === module) {
  main();
}
