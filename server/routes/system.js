'use strict';
const express = require('express');
const QRCode = require('qrcode');
const { storageStats } = require('../cleanup');
const { detectAddresses, addressUrlsStable } = require('../ddns');
const { checkFirewall, fixFirewall } = require('../firewall');
const { SECRET_KEYS } = require('../settings');
const { checkUpdate, applyUpdate, currentVersion } = require('../update');

/** 系统:设置 / 网络 / 仪表盘 */
function systemRouter(ctx) {
  const { settings, hub, cleaner, dirs, startedAt } = ctx;
  const r = express.Router();

  // ---- 局域网信息(IP 列表公开;二维码因含免密 key 而需登录) ----
  r.get('/lan', async (req, res) => {
    const port = ctx.port;
    let urls = await addressUrlsStable(port);
    if (!settings.get('ipv6_enabled')) urls = urls.filter(u => u.family === 4);
    // DDNS 域名作为首选入口:仅在 DDNS 已启用且填了域名时展示
    const ddnsDomain = String(settings.get('ddns_domain') || '').trim();
    if (settings.get('ddns_enabled') && ddnsDomain) {
      urls = urls.filter(u => u.host !== ddnsDomain);
      urls.unshift({ label: 'DDNS 域名', host: ddnsDomain, url: `http://${ddnsDomain}:${port}`, family: 0, iface: 'ddns' });
    }
    res.json({
      ips: urls.filter(u => u.family === 4).map(u => u.host),
      ipv6: urls.filter(u => u.family === 6).map(u => u.host),
      urls,
      port,
      url: (urls[0] || {}).url || `http://127.0.0.1:${port}`,
      hasGlobalIPv6: urls.some(u => u.family === 6 && u.global),
      protected: !!settings.get('access_password_enabled'),
    });
  });

  r.get('/lan/qr', async (req, res) => {
    let urls = await addressUrlsStable(ctx.port);
    if (!settings.get('ipv6_enabled')) urls = urls.filter(u => u.family === 4);
    // 只允许为本机地址/DDNS 域名生成二维码,防止把免密 key 拼到任意主机上
    const allowedHosts = new Set(urls.map(u => u.host));
    const ddnsDomain = String(settings.get('ddns_domain') || '').trim();
    if (settings.get('ddns_enabled') && ddnsDomain) allowedHosts.add(ddnsDomain);
    const host = String(req.query.host || req.query.ip || (urls[0] || {}).host || '127.0.0.1');
    if (!allowedHosts.has(host)) {
      return res.status(400).json({ error: 'bad_host', message: '该地址不在本机可用地址列表中' });
    }
    let url = `http://${host}:${ctx.port}`;
    if (settings.get('access_password_enabled')) url += `?key=${encodeURIComponent(String(settings.get('access_key')))}`;
    const svg = await QRCode.toString(url, { type: 'svg', margin: 1, width: 240 });
    res.json({ url, svg, host });
  });

  // ---- DDNS 远程访问 ----
  r.get('/ddns', async (req, res) => {
    const detected = await ctx.ddns.detect();
    res.json({ ...ctx.ddns.status(), localIPv6: detected.ipv6, ipv4Local: detected.ipv4Local });
  });

  r.post('/ddns/run', async (req, res) => {
    const result = await ctx.ddns.updateNow();
    res.json({ ...result, status: ctx.ddns.status() });
  });

  // 测试按钮:无需启用 DDNS 即可执行,返回分步诊断
  r.post('/ddns/test', async (req, res) => {
    const started = Date.now();
    const result = await ctx.ddns.updateNow({ force: true });
    res.json({
      ...result,
      durationMs: Date.now() - started,
      steps: [
        { name: '探测本机地址', detail: result.addrs ? `IPv6: ${result.addrs.ipv6 || '无'} · 公网IPv4: ${result.addrs.ipv4 || '未获取到'}` : null },
        { name: '连接服务商并写入解析', detail: result.message },
      ].filter(s => s.detail),
    });
  });

  // ---- 在线设备注册表(按浏览器指纹去重) ----
  r.get('/devices', (req, res) => {
    res.json({ count: hub.deviceCount(), items: hub.devices() });
  });

  // ---- 设置(可视化设置页数据源) ----
  r.get('/settings', (req, res) => {
    res.json({
      items: settings.describe().map(it => {
        if (SECRET_KEYS.has(it.key)) {
          // 密钥只下发"是否已设置",不回传明文/哈希;前端留空 = 保持不变
          return { ...it, value: '', passwordSet: !!settings.get(it.key), tokenSet: !!settings.get(it.key) };
        }
        return it;
      }),
      restartRequired: ['port'],
    });
  });

  r.put('/settings', (req, res) => {
    const body = req.body || {};
    const before = { port: settings.get('port'), pwEnabled: settings.get('access_password_enabled') };
    const asBool = (v) => v === true || v === 'true' || v === 1;
    const next = (key) => (body[key] !== undefined ? asBool(body[key]) : !!settings.get(key));
    const passwordWillSet = !!settings.get('access_password')
      || (typeof body.access_password === 'string' && body.access_password.trim() !== '');
    const touchesGuard = ['access_password_enabled', 'access_password', 'ipv6_enabled', 'ddns_enabled']
      .some(k => body[k] !== undefined);
    if (touchesGuard) {
      if (next('access_password_enabled') && !passwordWillSet) {
        return res.status(400).json({ error: 'password_required', message: '开启访问保护前请先设置口令' });
      }
      // 公网入口与口令联锁:没有口令保护时不允许开启 IPv6/DDNS,
      // 公网开启期间也不允许关掉口令保护(先关公网开关)
      if ((next('ipv6_enabled') || next('ddns_enabled')) && !(next('access_password_enabled') && passwordWillSet)) {
        return res.status(400).json({
          error: 'public_requires_password',
          message: '开启 IPv6/DDNS 公网访问前,必须先设置访问口令并开启访问保护',
        });
      }
    }
    let applied;
    try { applied = settings.setMany(body); }
    catch (err) { return res.status(err.status || 400).json({ error: 'bad_value', message: err.message }); }
    if (applied.access_password_enabled === false) {
      // 关闭保护后清空所有会话
      require('../db').getDB().prepare('DELETE FROM sessions').run();
    }
    if (applied.access_password !== undefined) {
      // 改口令后旧会话与旧二维码免密 key 一并失效,需重新登录/扫码
      require('../db').getDB().prepare('DELETE FROM sessions').run();
      const { shortId } = require('../util');
      settings.set('access_key', shortId(16), true);
    }
    // 广播与响应都不携带密钥明文/哈希
    const safeApplied = { ...applied };
    for (const k of SECRET_KEYS) if (k in safeApplied) safeApplied[k] = true;
    hub.broadcast('settings:updated', { applied: safeApplied });
    res.json({
      ok: true, applied: safeApplied,
      restartRequired: applied.port !== undefined && applied.port !== before.port,
      notice: applied.port !== undefined && applied.port !== before.port ? `端口已改为 ${applied.port},重启服务后生效` : null,
    });
  });

  // ---- 在线更新(从 GitHub main 拉源码覆盖 server/public,监督进程以退出码 42 重启) ----
  r.get('/update/check', async (req, res) => {
    try { res.json({ ...(await checkUpdate()), supported: process.env.LOCALHUB_SELF_UPDATE === '1' }); }
    catch (e) { res.status(502).json({ error: 'check_failed', message: '检查更新失败:' + e.message, current: currentVersion() }); }
  });
  r.post('/update/apply', async (req, res) => {
    try { res.json(await applyUpdate()); }
    catch (e) { res.status(500).json({ error: 'update_failed', message: e.message }); }
  });

  // ---- 仪表盘 ----
  r.get('/dashboard', (req, res) => {
    const stats = storageStats(dirs);
    res.json({
      ...stats,
      onlineDevices: hub.onlineCount(),
      uptimeMs: Date.now() - startedAt,
      cleaner: { lastRun: cleaner.lastRun, lastResult: cleaner.lastResult },
      port: ctx.port,
      maxFileSizeMb: settings.get('max_file_size_mb'),
      retentionMinutes: settings.get('item_retention_minutes'),
      autoCleanup: !!settings.get('auto_cleanup_enabled'),
      cleanupIntervalMinutes: settings.get('cleanup_interval_minutes'),
    });
  });

  r.post('/cleanup', async (req, res) => {
    const result = await cleaner.run({ manual: true });
    res.json({ ok: true, result });
  });

  // ---- 防火墙连通性自检与一键修复(需登录;修复会弹 UAC 由本机用户确认) ----
  r.get('/firewall', async (req, res) => {
    res.json(await checkFirewall(ctx.port));
  });

  r.post('/firewall/fix', async (req, res) => {
    res.json(await fixFirewall(ctx.port));
  });

  return r;
}

module.exports = { systemRouter };
