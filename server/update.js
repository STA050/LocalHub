'use strict';
const fs = require('fs');
const path = require('path');
const https = require('https');
const { execFile } = require('child_process');

const REPO = 'STA050/LocalHub';
const ROOT = path.join(__dirname, '..');

function currentVersion() {
  try { return JSON.parse(fs.readFileSync(path.join(ROOT, 'package.json'), 'utf8')).version || '0.0.0'; }
  catch { return '0.0.0'; }
}

function fetchBuffer(url, redirects = 0) {
  return new Promise((resolve, reject) => {
    const req = https.get(url, { headers: { 'User-Agent': 'LocalHub-Updater' } }, (res) => {
      if ([301, 302, 303, 307, 308].includes(res.statusCode) && res.headers.location) {
        res.resume();
        if (redirects > 5) return reject(new Error('重定向过多'));
        return resolve(fetchBuffer(res.headers.location, redirects + 1));
      }
      if (res.statusCode !== 200) {
        res.resume();
        return reject(new Error('下载失败 HTTP ' + res.statusCode));
      }
      const chunks = [];
      res.on('data', (c) => chunks.push(c));
      res.on('end', () => resolve(Buffer.concat(chunks)));
      res.on('error', reject);
    });
    req.setTimeout(15000, () => req.destroy(new Error('连接 GitHub 超时,NAS 可能无法直连 GitHub,检查网络或代理设置')));
    req.on('error', reject);
  });
}

async function checkUpdate() {
  const buf = await fetchBuffer(`https://raw.githubusercontent.com/${REPO}/main/package.json`);
  const latest = JSON.parse(buf.toString('utf8')).version || '0.0.0';
  const cur = currentVersion();
  const cmp = (a, b) => {
    const pa = a.split('.').map(Number), pb = b.split('.').map(Number);
    for (let i = 0; i < 3; i++) if ((pa[i] || 0) !== (pb[i] || 0)) return (pa[i] || 0) - (pb[i] || 0);
    return 0;
  };
  return { current: cur, latest, hasUpdate: cmp(latest, cur) > 0 };
}

function run(cmd, args) {
  return new Promise((resolve, reject) => {
    execFile(cmd, args, { timeout: 120000 }, (err, stdout, stderr) =>
      err ? reject(new Error(stderr || err.message)) : resolve(stdout));
  });
}

/** Download main branch tarball, replace server/ + public/ + package.json, then exit(42) for supervisor restart. */
async function applyUpdate() {
  if (process.env.LOCALHUB_SELF_UPDATE !== '1') {
    throw new Error('当前运行方式不支持在线更新,请用新版安装包覆盖');
  }
  const buf = await fetchBuffer(`https://codeload.github.com/${REPO}/tar.gz/refs/heads/main`);
  const tmp = fs.mkdtempSync(path.join(require('os').tmpdir(), 'localhub-update-'));
  const tarPath = path.join(tmp, 'src.tar.gz');
  fs.writeFileSync(tarPath, buf);
  await run('tar', ['-xzf', tarPath, '-C', tmp]);
  const srcDir = fs.readdirSync(tmp).map((n) => path.join(tmp, n))
    .find((p) => fs.statSync(p).isDirectory());
  if (!srcDir || !fs.existsSync(path.join(srcDir, 'server', 'index.js'))) {
    throw new Error('更新包内容不完整,已取消');
  }
  const backup = path.join(ROOT, '.update-backup');
  fs.rmSync(backup, { recursive: true, force: true });
  fs.mkdirSync(backup, { recursive: true });
  for (const item of ['server', 'public', 'package.json']) {
    const from = path.join(ROOT, item);
    if (fs.existsSync(from)) fs.cpSync(from, path.join(backup, item), { recursive: true });
  }
  try {
    for (const item of ['server', 'public']) {
      fs.rmSync(path.join(ROOT, item), { recursive: true, force: true });
      fs.cpSync(path.join(srcDir, item), path.join(ROOT, item), { recursive: true });
    }
    fs.copyFileSync(path.join(srcDir, 'package.json'), path.join(ROOT, 'package.json'));
  } catch (e) {
    for (const item of ['server', 'public', 'package.json']) {
      const b = path.join(backup, item);
      if (fs.existsSync(b)) {
        fs.rmSync(path.join(ROOT, item), { recursive: true, force: true });
        fs.cpSync(b, path.join(ROOT, item), { recursive: true });
      }
    }
    throw new Error('更新失败已回滚:' + e.message);
  } finally {
    fs.rmSync(tmp, { recursive: true, force: true });
  }
  const version = currentVersion();
  setTimeout(() => process.exit(42), 800);
  return { ok: true, version, restarting: true };
}

module.exports = { checkUpdate, applyUpdate, currentVersion };
