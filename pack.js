'use strict';
/**
 * pack.js — 零第三方依赖打包便携 zip(纯内置:CRC32 手写 + ZIP Store 格式)。
 * 依赖已自项目移除(清理测试工具时删掉了 archiver),故 archive 用纯内置实现。
 * 用法:node pack.js  → 产出 LocalHub-v<ver>-portable.zip
 * 版本:优先取 git 标签名(CI 环境变量 GITHUB_REF_NAME),否则取 package.json。
 */
const fs = require('fs');
const path = require('path');

const pkg = JSON.parse(fs.readFileSync('package.json', 'utf8'));
const tagVer = (process.env.GITHUB_REF_NAME || '').replace(/^v/, '');
const ver = tagVer || pkg.version;
const OUT = `LocalHub-v${ver}-portable.zip`;

const FILES = [
  'Start-LocalHub.bat',
  '快速开始.txt',
  'setup-firewall.bat',
  'README.md',
  '归档·移交说明.md',
  'package.json',
];
const DIRS = ['server', 'public', 'test'];

/* ---------- ZIP Store 格式:CRC32 + 本地头/中央目录/EOCD(全部内置) ---------- */
let out = Buffer.alloc(0);
const table = [];   // { name, size, crc, offset }

function bU16(v) { const b = Buffer.alloc(2); b.writeUInt16LE(v); return b; }
function bU32(v) { const b = Buffer.alloc(4); b.writeUInt32LE(v >>> 0); return b; }
function crc32(buf) {
  let c = ~0;
  for (let i = 0; i < buf.length; i++) {
    c ^= buf[i];
    for (let k = 0; k < 8; k++) c = (c >>> 1) ^ (0xEDB88320 & -(c & 1));
  }
  return ~c >>> 0;
}
function localHeader(nameBuf, size, crc) {
  const h = Buffer.alloc(30);
  h.writeUInt32LE(0x04034b50, 0);
  h.writeUInt16LE(20, 4);
  h.writeUInt16LE(0, 6);
  h.writeUInt16LE(0, 8);
  h.writeUInt16LE(0, 10);
  h.writeUInt16LE(0, 12);
  h.writeUInt32LE(crc, 14);
  h.writeUInt32LE(size, 18);
  h.writeUInt32LE(size, 22);
  h.writeUInt16LE(nameBuf.length, 26);
  h.writeUInt16LE(0, 28);
  return Buffer.concat([h, nameBuf]);
}
function centralHeader(nameBuf, size, crc, offset) {
  const h = Buffer.alloc(46);
  h.writeUInt32LE(0x02014b50, 0);
  h.writeUInt16LE(20, 4);
  h.writeUInt16LE(0, 6);
  h.writeUInt16LE(0, 8);
  h.writeUInt16LE(0, 10);
  h.writeUInt16LE(0, 12);
  h.writeUInt32LE(crc, 16);
  h.writeUInt32LE(size, 20);
  h.writeUInt32LE(size, 24);
  h.writeUInt16LE(nameBuf.length, 28);
  h.writeUInt16LE(0, 30);
  h.writeUInt16LE(0, 32);
  h.writeUInt16LE(0, 34);
  h.writeUInt16LE(0, 36);
  h.writeUInt32LE(0, 38);
  h.writeUInt32LE(offset, 42);
  return Buffer.concat([h, nameBuf]);
}
function addEntry(nameParts, data) {
  const nameBuf = Buffer.from(nameParts.join('/'), 'utf8');
  const offset = out.length;
  const crc = crc32(data);
  out = Buffer.concat([out, localHeader(nameBuf, data.length, crc), data]);
  table.push({ name: nameParts.join('/'), size: data.length, crc, offset });
}
function addDir(nameParts) {
  addEntry([...nameParts, ''], Buffer.alloc(0)); // 空目录条目(以 / 结尾)
}
function collect(dir, nameParts) {
  for (const e of fs.readdirSync(dir, { withFileTypes: true })) {
    const full = path.join(dir, e.name);
    if (e.isDirectory()) {
      const np = [...nameParts, e.name];
      addDir(np);                                   // 空目录也保留
      collect(full, np);
    } else {
      addEntry([...nameParts, e.name], fs.readFileSync(full));
    }
  }
}

for (const f of FILES) {
  if (!fs.existsSync(f)) { console.error('missing:', f); process.exit(1); }
  addEntry([f], fs.readFileSync(f));
}
for (const d of DIRS) {
  if (!fs.existsSync(d)) { console.error('missing dir:', d); process.exit(1); }
  collect(d, [d]);
}

// 中央目录
const cdStart = out.length;
let cd = Buffer.alloc(0);
for (const e of table) {
  cd = Buffer.concat([cd, centralHeader(Buffer.from(e.name, 'utf8'), e.size, e.crc, e.offset)]);
}
// EOCD(22 字节)
const eocd = Buffer.alloc(22);
eocd.writeUInt32LE(0x06054b50, 0);
eocd.writeUInt16LE(0, 4);
eocd.writeUInt16LE(0, 6);
eocd.writeUInt16LE(table.length, 8);
eocd.writeUInt16LE(table.length, 10);
eocd.writeUInt32LE(cd.length, 12);
eocd.writeUInt32LE(cdStart, 16);

out = Buffer.concat([out, cd, eocd]);
fs.writeFileSync(OUT, out);
console.log(`已生成: ${path.resolve(OUT)}`);
console.log(`大小: ${(out.length / 1024 / 1024).toFixed(1)} MB (${table.length} 个条目, 纯内置 zip/Store)`);
console.log('内容: 源码 + 文档 + 启动脚本(不含 data/ 个人数据, 不含 node_modules)');
console.log('对方使用: 安装 Node.js 22.5+ → 解压 → 双击 Start-LocalHub.bat');
