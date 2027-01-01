'use strict';
/**
 * SMS WebToolkit 后端
 * 通过 adb 的 content provider 查询 Android 设备短信，解析后以 JSON 返回。
 *
 * 流程：密码登录 → 选择/连接设备 → 查看短信
 * 支持多设备管理：TCP（IP:端口）与 USB/模拟器共存，按会话切换。
 *
 * 用法: node server.js
 *       PORT=8080 HOST=127.0.0.1 node server.js
 *       ADB_DEVICE=emulator-5554 node server.js   # 预设一个设备
 */
const http = require('http');
const { execFile } = require('child_process');
const dgram = require('dgram');
const net = require('net');
const path = require('path');
const fs = require('fs');
const crypto = require('crypto');
const os = require('os');

const PORT = parseInt(process.env.PORT || '3000', 10);
const HOST = process.env.HOST || '0.0.0.0';
const PRESET_DEVICE = process.env.ADB_DEVICE || '';
const WEB_ROOT = __dirname;
// 数据目录：可用 DATA_DIR 单独存放，保证凭证与设备清单可持久化到别处
const DATA_DIR = process.env.DATA_DIR || WEB_ROOT;

const AUTH_FILE = path.join(DATA_DIR, '.auth.json');
const DEVICES_FILE = path.join(DATA_DIR, '.devices.json');
const ENTRY_FILE = path.join(DATA_DIR, '.entry');
const API_TOKENS_FILE = path.join(DATA_DIR, '.api_tokens');
const API_TOKEN_FILE = path.join(DATA_DIR, '.api_token'); // 兼容旧版单 token
const DEFAULT_PASSWORD = '123456';
const MIN_PASSWORD_LEN = 6;
const SESSION_TTL_MS = 12 * 60 * 60 * 1000;
const COOKIE_NAME = 'sms_session';
const MAX_BODY = 4096;
const DEFAULT_ADB_PORT = 5555;

/* ================================================================== */
/* API Token（网页登录后随机生成，支持多个；外部调用 API 必须携带其一）      */
/* ================================================================== */
function generateApiToken() {
  return crypto.randomBytes(24).toString('hex');
}

function saveApiTokens(tokens) {
  try {
    fs.mkdirSync(DATA_DIR, { recursive: true });
    fs.writeFileSync(API_TOKENS_FILE,
      tokens.join('\n') + (tokens.length ? '\n' : ''), { mode: 0o600 });
    try { fs.unlinkSync(API_TOKEN_FILE); } catch (_) {}
  } catch (e) {
    console.warn(`[token] 保存失败: ${e.message}`);
    throw new Error('保存 API Token 失败，请检查 DATA_DIR 权限');
  }
}

function loadApiTokens() {
  const out = [];
  for (const file of [API_TOKENS_FILE, API_TOKEN_FILE]) {
    try {
      for (const line of fs.readFileSync(file, 'utf8').split(/\r?\n/)) {
        const t = line.trim();
        if (/^[A-Za-z0-9_-]{16,128}$/.test(t) && !out.includes(t)) out.push(t);
      }
    } catch (e) {
      if (e.code !== 'ENOENT') console.warn(`[token] 读取 ${file} 失败: ${e.message}`);
    }
  }
  if (out.length) saveApiTokens(out); // 自动迁移旧单 token 文件
  return out;
}

let API_TOKENS = loadApiTokens();

/** 校验请求携带的 API Token（Authorization: Bearer <token> 或 X-API-Token） */
function hasValidApiToken(req) {
  if (!API_TOKENS.length) return false;
  const auth = req.headers.authorization || '';
  const candidate = auth.startsWith('Bearer ')
    ? auth.slice(7).trim()
    : String(req.headers['x-api-token'] || '').trim();
  if (!candidate) return false;
  for (const t of API_TOKENS) {
    if (t.length === candidate.length &&
        crypto.timingSafeEqual(Buffer.from(candidate), Buffer.from(t))) return true;
  }
  return false;
}

/* ================================================================== */
/* 安全入口（仅未登录访问网页时需要，与 API Token 共存）                  */
/* ================================================================== */
function generateEntryToken() {
  const alphabet = 'abcdefghijkmnopqrstuvwxyz23456789';
  const bytes = crypto.randomBytes(10);
  let token = '';
  for (let i = 0; i < bytes.length; i++) token += alphabet[bytes[i] % alphabet.length];
  return token;
}

function saveSafeEntry(token) {
  try {
    fs.mkdirSync(DATA_DIR, { recursive: true });
    fs.writeFileSync(ENTRY_FILE, token || '', { mode: 0o600 });
  } catch (e) {
    console.warn(`[entry] 保存失败: ${e.message}`);
    throw new Error('保存安全入口失败，请检查 DATA_DIR 权限');
  }
}

function loadSafeEntry() {
  try {
    const saved = fs.readFileSync(ENTRY_FILE, 'utf8').trim().replace(/^\/+|\/+$/g, '');
    if (saved === '') return '';
    if (/^[A-Za-z0-9_-]{3,64}$/.test(saved)) return '/' + saved;
  } catch (e) {
    if (e.code !== 'ENOENT') console.warn(`[entry] 读取失败: ${e.message}`);
  }
  const raw = (process.env.SAFE_ENTRY || '').trim().replace(/^\/+|\/+$/g, '');
  if (!raw) return '';
  if (raw === '1' || raw === 'auto' || raw === 'true') {
    const token = generateEntryToken();
    saveSafeEntry(token);
    return '/' + token;
  }
  if (!/^[A-Za-z0-9_-]{3,64}$/.test(raw)) {
    console.error('[entry] SAFE_ENTRY 仅允许字母、数字、下划线、连字符，长度 3–64');
    process.exit(1);
  }
  saveSafeEntry(raw);
  return '/' + raw;
}

let SAFE_ENTRY = loadSafeEntry();

/* ================================================================== */
/* 密码与凭证                                                          */
/* ================================================================== */

function hashPassword(password, saltHex) {
  return crypto.scryptSync(password, Buffer.from(saltHex, 'hex'), 64).toString('hex');
}

function makeRecord(password, isDefault) {
  const salt = crypto.randomBytes(16).toString('hex');
  return {
    v: 1,
    salt,
    hash: hashPassword(password, salt),
    isDefault: !!isDefault,
    updatedAt: new Date().toISOString()
  };
}

function loadAuth() {
  try {
    const rec = JSON.parse(fs.readFileSync(AUTH_FILE, 'utf8'));
    if (!rec || !rec.salt || !rec.hash) throw new Error('凭证文件格式损坏');
    return rec;
  } catch (e) {
    if (e.code !== 'ENOENT') {
      console.warn(`[auth] 读取失败(${e.message})，重新生成默认密码`);
    }
    const rec = makeRecord(DEFAULT_PASSWORD, true);
    saveAuth(rec);
    console.log(`[auth] 已生成默认密码: ${DEFAULT_PASSWORD}`);
    return rec;
  }
}

function saveAuth(rec) {
  fs.writeFileSync(AUTH_FILE, JSON.stringify(rec, null, 2), { mode: 0o600 });
  try { fs.chmodSync(AUTH_FILE, 0o600); } catch (_) {}
}

// 确保数据目录存在（首次运行时目录可能尚未创建）
try { fs.mkdirSync(DATA_DIR, { recursive: true }); } catch (_) {}

let AUTH = loadAuth();

function verifyPassword(password) {
  const expected = Buffer.from(AUTH.hash, 'hex');
  const actual = Buffer.from(hashPassword(password, AUTH.salt), 'hex');
  if (expected.length !== actual.length) return false;
  return crypto.timingSafeEqual(expected, actual);
}

function setPassword(newPassword) {
  AUTH = makeRecord(newPassword, false);
  saveAuth(AUTH);
}

/* ================================================================== */
/* 会话（各自记录当前选中的设备）                                       */
/* ================================================================== */

const sessions = new Map();   // token -> { createdAt, ip, device }
const attempts = new Map();   // ip -> { count, lockUntil }

function createSession(ip) {
  const token = crypto.randomBytes(32).toString('hex');
  sessions.set(token, { createdAt: Date.now(), ip, device: null });
  return token;
}

function getSession(token) {
  if (!token) return null;
  const s = sessions.get(token);
  if (!s) return null;
  if (Date.now() - s.createdAt > SESSION_TTL_MS) {
    sessions.delete(token);
    return null;
  }
  return s;
}

function dropOtherSessions(keepToken) {
  for (const t of [...sessions.keys()]) {
    if (t !== keepToken) sessions.delete(t);
  }
}

setInterval(() => {
  const now = Date.now();
  for (const [t, s] of sessions) {
    if (now - s.createdAt > SESSION_TTL_MS) sessions.delete(t);
  }
}, 10 * 60 * 1000).unref();

/* ================================================================== */
/* 设备清单                                                            */
/* ================================================================== */

/**
 * 结构：{ devices: [ { serial, host, port, type, alias, useRoot, addedAt } ] }
 * - type=tcp  : 由用户输入 IP:端口 添加，持久化
 * - type=usb  : 通过 adb devices 发现的本地设备，不持久化
 * - useRoot   : 是否用安卓端 su(root) 执行短信查询，TCP 设备持久化
 */
let DEVICE_STORE = { devices: [] };

// USB/本地设备（不持久化）的 root 偏好，进程内存态，重启后失效
const rootPrefs = new Map();

function loadDevices() {
  try {
    const d = JSON.parse(fs.readFileSync(DEVICES_FILE, 'utf8'));
    if (d && Array.isArray(d.devices)) {
      DEVICE_STORE = {
        devices: d.devices
          .filter(v => v && v.serial)
          .map(v => ({ useRoot: false, ...v }))
      };
    }
  } catch (e) {
    if (e.code !== 'ENOENT') console.warn(`[devices] 读取失败: ${e.message}`);
  }
}

function saveDevices() {
  try {
    fs.writeFileSync(DEVICES_FILE, JSON.stringify(DEVICE_STORE, null, 2), { mode: 0o600 });
  } catch (e) {
    console.warn(`[devices] 保存失败: ${e.message}`);
  }
}

function isValidHost(h) {
  if (typeof h !== 'string') return false;
  const s = h.trim();
  if (!s || s.length > 253) return false;
  // IPv4 / 主机名；拒绝空格、引号、shell 元字符
  if (!/^[A-Za-z0-9]([A-Za-z0-9._-]*[A-Za-z0-9])?$/.test(s)) return false;
  if (s.includes('..')) return false;
  return true;
}

function isValidPort(p) {
  const n = Number(p);
  return Number.isInteger(n) && n >= 1 && n <= 65535;
}

function findStored(serial) {
  return DEVICE_STORE.devices.find(d => d.serial === serial) || null;
}

/** 读取某设备的 root 偏好（TCP 持久化 / USB 内存态） */
function deviceUseRoot(serial) {
  const rec = findStored(serial);
  if (rec) return rec.useRoot === true;
  return rootPrefs.get(serial) === true;
}

/** 设置某设备的 root 偏好，返回是否已持久化 */
function setDeviceUseRoot(serial, useRoot) {
  const rec = findStored(serial);
  if (rec) {
    rec.useRoot = !!useRoot;
    saveDevices();
    return true;
  }
  rootPrefs.set(serial, !!useRoot);
  return false;
}

/* ================================================================== */
/* adb 操作                                                            */
/* ================================================================== */

/**
 * 定位 adb 可执行文件。
 *
 * 直接 execFile('adb') 依赖 process.env.PATH，容易出问题：
 *   - PATH 未包含 adb 所在目录
 *   - 目录权限不足导致无法进入（表现为 spawn ENOENT，
 *     尽管文件确实存在）
 * 因此这里显式探测常见安装位置，返回绝对路径。
 */
const ADB_CANDIDATES = [
  process.env.ADB_PATH,
  '/usr/local/bin/adb',
  '/usr/bin/adb',
  '/opt/android-sdk/platform-tools/adb',
  '/opt/android-platform-tools/bin/adb',
  path.join(os.homedir() || '/tmp', 'Android/Sdk/platform-tools/adb')
].filter(Boolean);

let ADB_BIN = null;

/** 探测某个路径是否可执行；不可执行时说明原因 */
function probeExec(p) {
  try {
    fs.accessSync(p, fs.constants.X_OK);
    return { path: p, ok: true, reason: null };
  } catch (e) {
    let exists = false;
    try { fs.accessSync(p, fs.constants.F_OK); exists = true; } catch (_) {}
    return {
      path: p, ok: false, exists,
      reason: !exists ? 'not-found' : 'not-executable'
    };
  }
}

function resolveAdb() {
  if (ADB_BIN) return ADB_BIN;
  // 1) PATH 中查找（最常见）
  const pathDirs = (process.env.PATH || '').split(':').filter(Boolean);
  for (const d of pathDirs) {
    const p = path.join(d, 'adb');
    try {
      fs.accessSync(p, fs.constants.X_OK);
      ADB_BIN = p;
      return ADB_BIN;
    } catch (_) { /* 继续找 */ }
  }
  // 2) 常见安装位置
  for (const p of ADB_CANDIDATES) {
    try {
      fs.accessSync(p, fs.constants.X_OK);
      ADB_BIN = p;
      return ADB_BIN;
    } catch (_) { /* 继续找 */ }
  }
  // 3) 兜底：仍返回 'adb'，让系统按 PATH 规则解析并给出原始错误
  ADB_BIN = 'adb';
  return ADB_BIN;
}

function adbDevices() {
  return new Promise((resolve, reject) => {
    execFile(resolveAdb(), ['devices'], { timeout: 10000 }, (err, stdout, stderr) => {
      if (err) return reject(new Error(err.message + '\n' + (stderr || '')));
      const list = [];
      for (const line of (stdout || '').split('\n')) {
        const t = line.trim();
        if (!t || t.startsWith('List of devices')) continue;
        const parts = t.split(/\s+/);
        if (parts.length >= 2) {
          list.push({ serial: parts[0], state: parts[1] });
        }
      }
      resolve(list);
    });
  });
}

function adbConnect(host, port) {
  return new Promise((resolve, reject) => {
    const target = `${host}:${port}`;
    execFile(resolveAdb(), ['connect', target], { timeout: 15000 },
      (err, stdout, stderr) => {
        if (err) return reject(new Error(`连接失败: ${err.message}`));
        const out = `${stdout || ''}${stderr || ''}`.trim();
        if (/connected to/i.test(out)) return resolve(out);
        if (/already connected/i.test(out)) return resolve(out);
        return reject(new Error(out || '连接失败'));
      });
  });
}

function adbDisconnect(target) {
  return new Promise((resolve) => {
    execFile(resolveAdb(), ['disconnect', target], { timeout: 10000 }, (err, stdout, stderr) => {
      resolve(`${stdout || ''}${stderr || ''}`.trim());
    });
  });
}

/* ================================================================== */
/* 无线调试：mDNS 发现 + 配对（Android 11+）                            */
/* ================================================================== */

const MDNS_ADDR = '224.0.0.251';
const MDNS_PORT = 5353;
const MDNS_QUERY_MS = 4000;
const SVC_CONNECT = '_adb-tls-connect._tcp';
const SVC_PAIRING = '_adb-tls-pairing._tcp';

/** 构造 mDNS PTR 查询报文（查询连接与配对两类服务） */
function buildMdnsQuery(names) {
  const chunks = [];
  let qdcount = 0;
  for (const name of names) {
    const labels = [];
    for (const l of name.split('.')) {
      labels.push(Buffer.from([l.length]), Buffer.from(l, 'ascii'));
    }
    labels.push(Buffer.from([0]));
    const tail = Buffer.alloc(4);
    tail.writeUInt16BE(12, 0);      // type PTR
    tail.writeUInt16BE(0x0001, 2);  // class IN
    chunks.push(Buffer.concat(labels), tail);
    qdcount++;
  }
  const header = Buffer.alloc(12);
  header.writeUInt16BE(qdcount, 4); // QDCOUNT
  return Buffer.concat([header, ...chunks]);
}

/** 读取 DNS 名称（支持 0xC0 压缩指针），返回 { name, end } */
function readDnsName(buf, off) {
  const labels = [];
  let jumped = false, end = off, guard = 0;
  while (guard++ < 128) {
    if (off >= buf.length) return { name: labels.join('.'), end: off };
    const len = buf[off];
    if (len === 0) { if (!jumped) end = off + 1; break; }
    if ((len & 0xC0) === 0xC0) {
      if (!jumped) end = off + 2;
      off = ((len & 0x3F) << 8) | buf[off + 1];
      jumped = true;
      continue;
    }
    labels.push(buf.slice(off + 1, off + 1 + len).toString('ascii'));
    off += 1 + len;
  }
  return { name: labels.join('.'), end };
}

/** 解析 mDNS 响应报文，返回 PTR/SRV 记录列表 */
function parseMdnsPacket(buf) {
  if (buf.length < 12 || buf.readUInt16BE(2) & 0x8000) return [];
  const qd = buf.readUInt16BE(4);
  const total = buf.readUInt16BE(6) + buf.readUInt16BE(8) + buf.readUInt16BE(10);
  let off = 12;
  for (let i = 0; i < qd && off < buf.length; i++) {
    off = readDnsName(buf, off).end + 4;
  }
  const records = [];
  for (let i = 0; i < total && off + 10 <= buf.length; i++) {
    const nm = readDnsName(buf, off);
    off = nm.end;
    const type = buf.readUInt16BE(off);
    const rdlen = buf.readUInt16BE(off + 8);
    const rdataOff = off + 10;
    if (rdataOff + rdlen > buf.length) break;
    records.push({ name: nm.name.toLowerCase().replace(/\.$/, ''), type, rdataOff, rdlen });
    off = rdataOff + rdlen;
  }
  return records;
}

/**
 * 通过 mDNS 组播发现局域网内开启了「无线调试」的 Android 设备。
 * 返回 [{ name, kind, ip, port, raw }]，kind = connect | pairing。
 */
function mdnsDiscover() {
  return new Promise((resolve) => {
    const services = new Map();
    const ports = new Map();        // instance name(小写) -> port（SRV）
    let settled = false;
    const finish = () => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      try { sock.close(); } catch (_) {}
      resolve([...services.values()]);
    };

    const sock = dgram.createSocket({ type: 'udp4', reuseAddr: true });
    sock.on('error', finish);
    sock.on('message', (msg, rinfo) => {
      if (rinfo.address.startsWith('127.')) return;
      for (const rec of parseMdnsPacket(msg)) {
        // SRV: owner 是实例名，rdata 的第 5-6 字节为端口
        if (rec.type === 33 && rec.rdataOff + 6 <= rec.rdataOff + rec.rdlen) {
          ports.set(rec.name, msg.readUInt16BE(rec.rdataOff + 4));
        }
        // PTR: owner 是服务类型，rdata 是实例名
        if (rec.type === 12) {
          const kind = rec.name.startsWith(SVC_CONNECT) ? 'connect'
                     : rec.name.startsWith(SVC_PAIRING) ? 'pairing' : null;
          if (!kind) continue;
          const inst = readDnsName(msg, rec.rdataOff).name;
          if (!inst) continue;
          const key = `${inst}|${kind}`;
          services.set(key, {
            name: inst,
            kind,
            ip: rinfo.address,
            port: ports.get(inst.toLowerCase()) || null
          });
        }
      }
      // SRV 可能晚于 PTR 到达，最后统一补端口
      for (const sv of services.values()) {
        sv.port = sv.port || ports.get(sv.name.toLowerCase()) || null;
      }
    });

    try {
      sock.bind(() => {
        const q = buildMdnsQuery([SVC_CONNECT + '.local', SVC_PAIRING + '.local']);
        sock.send(q, MDNS_PORT, MDNS_ADDR);
      });
    } catch (_) { finish(); return; }

    const timer = setTimeout(finish, MDNS_QUERY_MS);
  });
}

/** 兜底：adb 自身的 mdns 发现（openscreen 后端） */
function adbMdnsServices() {
  return new Promise((resolve) => {
    execFile(resolveAdb(), ['mdns', 'services'], { timeout: 8000 }, (err, stdout) => {
      const out = [];
      if (!err && stdout) {
        const re = new RegExp(
          `(_adb-tls-(?:connect|pairing)\._tcp)\.?\s+(\S+)\s+(\d+\.\d+\.\d+\.\d+):(\d+)`, 'i');
        for (const line of stdout.split('\n')) {
          const m = line.match(re);
          if (!m) continue;
          out.push({
            name: m[2],
            kind: m[1].toLowerCase().includes('pairing') ? 'pairing' : 'connect',
            ip: m[3],
            port: Number(m[4]),
            raw: 'adb-mdns'
          });
        }
      }
      resolve(out);
    });
  });
}

/** 合并去重：mDNS 直查 + adb mdns services */
async function wirelessScan() {
  const [own, adb] = await Promise.all([
    mdnsDiscover().catch(() => []),
    adbMdnsServices().catch(() => [])
  ]);
  const seen = new Map();
  for (const sv of [...own, ...adb]) {
    // adb mdns 结果信息更完整（含准确端口），优先采纳
    const key = `${sv.name}|${sv.kind}|${sv.ip}`;
    if (sv.raw === 'adb-mdns' || !seen.has(key)) seen.set(key, sv);
  }
  // 同名同 kind 多条时优先 adb 结果
  const rank = sv => sv.raw === 'adb-mdns' ? 0 : 1;
  const list = [...seen.values()].sort((a, b) => rank(a) - rank(b));
  const final = new Map();
  for (const sv of list) final.set(`${sv.name}|${sv.kind}|${sv.ip}`, sv);
  return [...final.values()];
}

/* ---------------- 网段 TCP 扫描（三阶段：网段探测 + 活跃主机全端口） ---------------- */

const PRIVATE_RE = /^(10\.\d+\.\d+\.\d+|172\.(1[6-9]|2\d|3[01])\.\d+\.\d+|192\.168\.\d+\.\d+|100\.(6[4-9]|[7-9]\d|1[01]\d|12[0-7])\.\d+\.\d+)$/;
const PROBE_PORT = 5555;            // 阶段 1 的网段发现端口（adb tcpip 5555）
const PHASE1_CONCURRENCY = 500;     // 网段探测并发
const PHASE1_TIMEOUT = 500;         // 网段探测超时 ms
const PHASE2_CONCURRENCY = 600;     // 全端口扫描并发
const PHASE2_TIMEOUT = 250;         // 全端口超时 ms
const PHASE2_MAX_HOSTS = 4;         // 全端口扫描主机上限
const FULL_PORT_FROM = 1, FULL_PORT_TO = 65535;

function isPrivateIp(ip) { return PRIVATE_RE.test(ip); }

/** 本机 IPv4 列表 */
function localIpv4s() {
  const out = [];
  for (const list of Object.values(os.networkInterfaces() || {})) {
    for (const n of list || []) {
      if (n && (n.family === 'IPv4' || n.family === 4)) out.push(n);
    }
  }
  return out;
}

/**
 * 确定扫描目标：
 * - subnet5555: /24 网段（WLAN 的 192.168 网段优先，加已连接设备网段）
 * - tailscale:  tailscale CLI 可用时列出全部 peer IP（100.x）
 * - arpHosts:   系统 ARP 邻居中曾与本机通信的活跃私有主机
 */
async function scanTargets(deviceStore) {
  const ifaces = localIpv4s();
  const selfIps = new Set(ifaces.map(n => n.address));

  // WLAN 网卡（接口名 wlan/wl 开头，如 wlan0 / wlp3s0）所在 192.168.x.0/24
  const wlanSubnets = new Set();
  const any192Subnets = new Set();
  for (const [name, list] of Object.entries(os.networkInterfaces() || {})) {
    if (!/wlan|wi-?fi|^wl/i.test(name)) continue;
    for (const n of list || []) {
      const m = (n && (n.family === 'IPv4' || n.family === 4) ? n.address : '').match(/^(192\.168\.\d+)\.\d+$/);
      if (m) wlanSubnets.add(m[1]);
    }
  }
  // 无 WLAN 时退回任意 192.168 网卡所在 /24
  for (const n of ifaces) {
    const m = (n.address || '').match(/^(192\.168\.\d+)\.\d+$/);
    if (m) any192Subnets.add(m[1]);
  }
  const subnet5555 = new Set([...wlanSubnets, ...any192Subnets]);

  // 已连接 / 已保存设备的网段（NAT/WSL 下设备不在本机网卡网段）
  const addHostNet = (h) => {
    const m = String(h || '').match(/^(\d+\.\d+\.\d+)\.\d+$/);
    if (m) subnet5555.add(m[1]);
  };
  for (const rec of (deviceStore && deviceStore.devices) || []) addHostNet(rec.host);

  // tailscale peers
  const tailscalePeers = new Set();
  try {
    const st = await new Promise((resolve) => {
      execFile('tailscale', ['status'], { timeout: 5000 }, (err, stdout) => resolve(err ? '' : String(stdout || '')));
    });
    for (const line of st.split('\n')) {
      const m = line.match(/^(100\.\d+\.\d+\.\d+)\b/);
      if (m) tailscalePeers.add(m[1]);
    }
  } catch (_) {}

  // 系统 ARP 邻居（ip neigh，含 lladdr 的行才算真实活跃主机）
  const arpHosts = new Set();
  try {
    const out = await new Promise((resolve) => {
      execFile('ip', ['neigh'], { timeout: 5000 }, (err, stdout) => resolve(err ? '' : String(stdout || '')));
    });
    for (const line of out.split('\n')) {
      const m = line.match(/^(\d+\.\d+\.\d+\.\d+)\s+dev\s+\S+.*lladdr\s+([0-9a-f:]+)/i);
      if (m && isPrivateIp(m[1]) && !m[1].endsWith('.0') && !m[1].endsWith('.255')) {
        arpHosts.add(m[1]);
      }
    }
  } catch (_) {}

  return { subnet5555: [...subnet5555], tailscalePeers: [...tailscalePeers], arpHosts: [...arpHosts], selfIps };
}

/** 单次 TCP connect 探测 */
function tcpProbe(ip, port, timeout) {
  return new Promise((resolve) => {
    const sock = new net.Socket();
    let done = false;
    const finish = (ok) => {
      if (done) return;
      done = true;
      try { sock.destroy(); } catch (_) {}
      resolve(ok);
    };
    sock.setTimeout(timeout);
    sock.once('connect', () => finish(true));
    sock.once('timeout', () => finish(false));
    sock.once('error', () => finish(false));
    try { sock.connect(port, ip); } catch (_) { finish(false); }
  });
}

/** 并发任务池 */
async function runPool(tasks, concurrency, timeout, onHit) {
  let idx = 0;
  const worker = async () => {
    while (idx < tasks.length) {
      const t = tasks[idx++];
      if (await tcpProbe(t.ip, t.port, timeout)) onHit(t);
    }
  };
  await Promise.all(Array.from({ length: Math.min(concurrency, Math.max(1, tasks.length)) }, worker));
}

/**
 * 三阶段扫描：
 * 1) 网段 × 5555 探测（WLAN /24 + 192.168.0.0/16 NAT + 已连接设备网段 + tailscale peers）
 * 2) 活跃主机（tailscale peers / ARP 邻居 / 5555 命中，上限 4 台）全端口 1–65535
 * 返回 { found, hostsFullScan, subnets, probed }
 */
async function tcpScanSubnets(deviceStore) {
  const tg = await scanTargets(deviceStore);

  // 阶段 1 目标地址：192.168.0.0/16 全展开 + WLAN/已连接网段 + tailscale peers + ARP 邻居
  const addrs = new Set();
  const subnets = [];
  for (let b = 0; b <= 255; b++) subnets.push(`192.168.${b}`);
  for (const s of tg.subnet5555) if (!subnets.includes(s)) subnets.push(s);
  for (const s of subnets) {
    for (let h = 1; h <= 254; h++) addrs.add(`${s}.${h}`);
  }
  for (const ip of tg.tailscalePeers) addrs.add(ip);
  for (const ip of tg.arpHosts) addrs.add(ip);
  for (const ip of tg.selfIps) addrs.delete(ip);

  const phase1 = [];
  await runPool([...addrs].map(ip => ({ ip, port: PROBE_PORT })),
                PHASE1_CONCURRENCY, PHASE1_TIMEOUT, t => phase1.push(t));

  // 阶段 2：活跃主机全端口（tailscale > ARP > 5555 命中）
  const p1Ips = [...new Set(phase1.map(t => t.ip))];
  const fullHosts = [];
  for (const ip of tg.tailscalePeers) if (!fullHosts.includes(ip)) fullHosts.push(ip);
  for (const ip of tg.arpHosts) if (!fullHosts.includes(ip)) fullHosts.push(ip);
  for (const ip of p1Ips) if (!fullHosts.includes(ip)) fullHosts.push(ip);
  for (const ip of tg.selfIps) {
    const i = fullHosts.indexOf(ip);
    if (i >= 0) fullHosts.splice(i, 1);
  }
  const chosen = fullHosts.slice(0, PHASE2_MAX_HOSTS);

  const phase2Tasks = [];
  for (const ip of chosen) {
    for (let p = FULL_PORT_FROM; p <= FULL_PORT_TO; p++) phase2Tasks.push({ ip, port: p });
  }
  const phase2 = [];
  await runPool(phase2Tasks, PHASE2_CONCURRENCY, PHASE2_TIMEOUT, t => phase2.push(t));

  const seen = new Set();
  const found = [];
  for (const t of [...phase2, ...phase1]) {
    const k = `${t.ip}:${t.port}`;
    if (!seen.has(k)) { seen.add(k); found.push(t); }
  }
  found.sort((x, y) => x.ip.localeCompare(y.ip) || x.port - y.port);
  return { found, hostsFullScan: chosen, subnets, probed: addrs.size + phase2Tasks.length };
}

/** adb pair（无线调试配对码） */
function adbPair(host, port, code) {
  return new Promise((resolve, reject) => {
    execFile(resolveAdb(), ['pair', `${host}:${port}`, String(code)], { timeout: 20000 },
      (err, stdout, stderr) => {
        const out = `${stderr || ''}${stdout || ''}`.trim();
        if (/successfully paired|paired to/i.test(out)) return resolve(out);
        if (err) return reject(new Error(out || err.message));
        reject(new Error(out || '配对失败'));
      });
  });
}

function adbShell(serial, shellCmd, opts, cb) {
  const args = [];
  if (serial) args.push('-s', serial);
  args.push('shell', shellCmd);
  return execFile(resolveAdb(), args, opts, cb);
}

/* ================================================================== */
/* 解析                                                                */
/* ================================================================== */

/**
 * "Row: 0 _id=198, address=x, body=y" → 对象数组。
 * value 可含逗号与中文标点，因此按下一个 key= 的位置界定边界。
 */
function parseRows(output) {
  const rows = [];
  const lineRe = /^Row:\s*(\d+)\s+(.*)$/gm;
  let m;
  while ((m = lineRe.exec(output)) !== null) {
    const rowIndex = parseInt(m[1], 10);
    const rest = m[2];
    const obj = { _row: rowIndex };

    const keyRe = /(\w+)=/g;
    const marks = [];
    let k;
    while ((k = keyRe.exec(rest)) !== null) {
      marks.push({ key: k[1], start: k.index, valueStart: keyRe.lastIndex });
    }
    for (let i = 0; i < marks.length; i++) {
      const cur = marks[i];
      const end = (i + 1 < marks.length) ? marks[i + 1].start : rest.length;
      let value = rest.slice(cur.valueStart, end);
      value = value.replace(/,\s*$/, '').trim();
      obj[cur.key] = value;
    }
    rows.push(obj);
  }
  return rows;
}

function formatDate(ms) {
  if (!ms) return '';
  const d = new Date(Number(ms));
  if (Number.isNaN(d.getTime())) return String(ms);
  const pad = (n) => String(n).padStart(2, '0');
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ` +
         `${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}`;
}

function querySms(serial, where, useRoot) {
  return new Promise((resolve, reject) => {
    // adb shell 会把多参数按空格重拼导致引号丢失，故整条命令拼成单字符串
    let cmd = 'content query --uri content://sms ' +
              '--projection _id:address:body:date:read:type';
    if (where) cmd += ` --where "${where}"`;

    // 用 su -c 包裹：外层单引号，内层 where 已是双引号，互不冲突。
    // su -c 在 Magisk / KernelSU 下均可用；设备未 root 时会报错。
    if (useRoot) {
      cmd = `su -c '${cmd}'`;
    }

    let settled = false;
    const watchdog = setTimeout(() => {
      if (settled) return;
      settled = true;
      reject(new Error('adb 查询超时（25 秒），请检查设备是否在线'));
    }, 30000);
    watchdog.unref();

    adbShell(serial, cmd, { timeout: 25000, maxBuffer: 64 * 1024 * 1024 },
      (err, stdout, stderr) => {
        if (settled) return;
        settled = true;
        clearTimeout(watchdog);
        if (err) {
          const msg = `${err.message}${stderr ? '\n' + stderr : ''}`;
          if (/device offline|not found|no devices/i.test(msg)) {
            return reject(new Error('设备不在线，请重新连接'));
          }
          if (useRoot && /su:|not found|permission denied|not permitted/i.test(msg)) {
            return reject(new Error('设备未 root 或 su 不可用，请关闭 root 模式或检查设备'));
          }
          return reject(new Error(`adb 执行失败: ${msg}`));
        }
        resolve(stdout || '');
      });
  });
}

function deviceModel(serial) {
  return new Promise((resolve) => {
    adbShell(serial, 'getprop ro.product.model', { timeout: 8000 }, (err, stdout) => {
      if (err) return resolve('');
      resolve((stdout || '').trim());
    });
  });
}

/* ================================================================== */
/* 短信发送（root 静默）                                                */
/* ================================================================== */

// 内置的 SmsSender dex：在 root 进程里用 app_process 加载，
// 通过 Parcel 直调 isms 服务发送短信，绕过厂商对 SmsManager 的 hook。
const SMS_SENDER_DEX = path.join(WEB_ROOT, 'assets', 'SmsSender.dex');
const REMOTE_DEX = '/data/local/tmp/sms-webtoolkit-sender.dex';

/** shell 单引号安全转义：' -> '\''  */
function shellQuote(s) {
  return "'" + String(s).replace(/'/g, "'\\''") + "'";
}

/** 推 dex 到设备（root 位置，需 su） */
function pushDex(serial) {
  return new Promise((resolve, reject) => {
    if (!fs.existsSync(SMS_SENDER_DEX)) {
      return reject(new Error('缺少内置 SmsSender.dex，请检查 assets 目录'));
    }
    const args = [];
    if (serial) args.push('-s', serial);
    args.push('push', SMS_SENDER_DEX, REMOTE_DEX);
    execFile(resolveAdb(), args, { timeout: 15000 }, (err, stdout, stderr) => {
      if (err) return reject(new Error(`推送 dex 失败: ${err.message}\n${stderr || ''}`));
      resolve();
    });
  });
}

/**
 * root 静默发送短信。
 * 依赖设备已 root（su 可用）且为 root 进程能访问 isms 服务。
 */
function sendSmsRoot(serial, number, text) {
  return new Promise(async (resolve, reject) => {
    // 1) 推 dex
    try { await pushDex(serial); }
    catch (e) { return reject(e); }

    // 2) 用 su 启动 app_process 加载 SmsSender，参数是 shell 转义后的号码与内容
    const cmd = `app_process -Djava.class.path=${REMOTE_DEX} /system/bin ` +
                `com.example.smsdemo.SmsSender ${shellQuote(number)} ${shellQuote(text)}`;

    let settled = false;
    const watchdog = setTimeout(() => {
      if (settled) return;
      settled = true;
      reject(new Error('发送超时（20 秒），请检查设备与 su 状态'));
    }, 25000);
    watchdog.unref();

    adbShell(serial, `su -c ${shellQuote(cmd)}`, { timeout: 20000, maxBuffer: 4 * 1024 * 1024 },
      (err, stdout, stderr) => {
        if (settled) return;
        settled = true;
        clearTimeout(watchdog);
        if (err) {
          const msg = `${err.message}${stderr ? '\n' + stderr : ''}`;
          if (/not found|permission denied|su:/i.test(msg)) {
            return reject(new Error('设备未 root 或 su 不可用，无法静默发送'));
          }
          return reject(new Error(`发送失败: ${msg}`));
        }
        const out = `${stdout || ''}${stderr || ''}`.trim();
        if (/ERROR/i.test(out)) {
          return reject(new Error(`发送失败: ${out}`));
        }
        resolve(out || 'OK');
      });
  });
}

/* ================================================================== */
/* HTTP 工具                                                           */
/* ================================================================== */

function parseCookies(req) {
  const out = {};
  const h = req.headers.cookie;
  if (!h) return out;
  for (const part of h.split(';')) {
    const i = part.indexOf('=');
    if (i === -1) continue;
    out[part.slice(0, i).trim()] = decodeURIComponent(part.slice(i + 1).trim());
  }
  return out;
}

function clientIp(req) {
  const xff = req.headers['x-forwarded-for'];
  if (typeof xff === 'string' && xff) return xff.split(',')[0].trim();
  return (req.socket && req.socket.remoteAddress) || 'unknown';
}

function sendJson(res, code, obj) {
  res.writeHead(code, {
    'Content-Type': 'application/json; charset=utf-8',
    'Cache-Control': 'no-store',
    'X-Content-Type-Options': 'nosniff'
  });
  res.end(JSON.stringify(obj));
}

function readJsonBody(req) {
  return new Promise((resolve, reject) => {
    let size = 0, overflow = false;
    const chunks = [];
    req.on('data', (c) => {
      if (overflow) return;
      size += c.length;
      if (size > MAX_BODY) { overflow = true; return; }
      chunks.push(c);
    });
    req.on('end', () => {
      if (overflow) return reject(new Error('请求体过大'));
      if (!chunks.length) return resolve({});
      try { resolve(JSON.parse(Buffer.concat(chunks).toString('utf8'))); }
      catch { reject(new Error('JSON 格式错误')); }
    });
    req.on('error', reject);
  });
}

/* ================================================================== */
/* 设备列表组装                                                         */
/* ================================================================== */

async function buildDeviceList(session) {
  let live = [];
  try { live = await adbDevices(); } catch (_) { live = []; }

  const liveMap = new Map(live.map(d => [d.serial, d.state]));
  const out = [];
  const seen = new Set();

  // 1) 用户添加的 TCP 设备
  for (const d of DEVICE_STORE.devices) {
    const state = liveMap.get(d.serial) || 'offline';
    out.push({
      serial: d.serial,
      alias: d.alias || '',
      type: d.type || 'tcp',
      host: d.host || '',
      port: d.port || '',
      useRoot: d.useRoot === true,
      state,
      selected: session && session.device === d.serial
    });
    seen.add(d.serial);
  }

  // 2) adb 发现但未登记的本地设备（USB / 模拟器）
  for (const d of live) {
    if (seen.has(d.serial)) continue;
    if (/:\d+$/.test(d.serial)) continue;   // TCP 设备由上面接管
    out.push({
      serial: d.serial,
      alias: '',
      type: 'usb',
      host: '',
      port: '',
      useRoot: rootPrefs.get(d.serial) === true,
      state: d.state,
      selected: session && session.device === d.serial
    });
    seen.add(d.serial);
  }

  return out;
}

/* ================================================================== */
/* 路由                                                                */
/* ================================================================== */

const server = http.createServer(async (req, res) => {
  const url = new URL(req.url, `http://${req.headers.host || 'localhost'}`);
  let p = url.pathname;

  try {
    const token = parseCookies(req)[COOKIE_NAME];
    let session = getSession(token);
    const hasEntryPrefix = !!SAFE_ENTRY &&
      (p === SAFE_ENTRY || p.startsWith(SAFE_ENTRY + '/'));
    // 携带有效 API Token 的 API 调用无需考虑安全入口前缀
    const apiWithToken = p.startsWith('/api/') && hasValidApiToken(req);
    // 纯 Token 调用没有网页会话：构造虚拟会话，默认使用首台设备，
    // 可通过 X-Device 请求头或 ?device=<serial> 指定目标设备。
    if (!session && apiWithToken) {
      const wantDevice = String(req.headers['x-device'] || url.searchParams.get('device') || '').trim();
      const dev = (wantDevice && DEVICE_STORE.devices.find(d => d.serial === wantDevice))
        || DEVICE_STORE.devices[0] || null;
      session = { device: dev ? dev.serial : null, ip: clientIp(req), createdAt: Date.now(), api: true };
    }

    // 安全入口：仅未登录访问网页/登录接口时需要；带有效 API Token 的 API 请求直接放行
    if (SAFE_ENTRY && !hasEntryPrefix && !session && !apiWithToken) {
      res.writeHead(404, { 'Content-Type': 'text/plain; charset=utf-8' });
      return res.end('404 Not Found');
    }
    // 已登录访问安全入口：跳转回原域名根路径
    if (hasEntryPrefix && session && (p === SAFE_ENTRY || p === SAFE_ENTRY + '/')) {
      res.writeHead(302, { Location: '/' });
      return res.end();
    }
    if (hasEntryPrefix) {
      p = p.slice(SAFE_ENTRY.length) || '/';
    }

    // 网段扫描可能持续数分钟，禁用默认 300s 请求超时（在 createServer 处统一设置）

    if (p === '/api/auth/status' && req.method === 'GET') {
      // 不泄露"是否为默认密码"
      const tok = parseCookies(req)[COOKIE_NAME];
      const s = getSession(tok);
      return sendJson(res, 200, { ok: true, authenticated: !!s });
    }

    if (p === '/api/login' && req.method === 'POST') {
      const ip = clientIp(req);
      const rec = attempts.get(ip);
      if (rec && rec.lockUntil && rec.lockUntil > Date.now()) {
        const wait = Math.ceil((rec.lockUntil - Date.now()) / 1000);
        return sendJson(res, 429, { ok: false, error: `尝试次数过多，请 ${wait} 秒后再试` });
      }

      let body;
      try { body = await readJsonBody(req); }
      catch (e) { return sendJson(res, 400, { ok: false, error: e.message }); }

      const password = typeof body.password === 'string' ? body.password : '';
      if (!password) return sendJson(res, 400, { ok: false, error: '密码不能为空' });

      if (!verifyPassword(password)) {
        const cur = attempts.get(ip) || { count: 0, lockUntil: 0 };
        cur.count += 1;
        if (cur.count >= 5) { cur.lockUntil = Date.now() + 60 * 1000; cur.count = 0; }
        attempts.set(ip, cur);
        return sendJson(res, 401, {
          ok: false,
          error: cur.lockUntil > Date.now()
            ? '尝试次数过多，已锁定 60 秒'
            : `密码错误，还可尝试 ${Math.max(0, 5 - (cur.count || 5))} 次`
        });
      }

      attempts.delete(ip);
      const token = createSession(ip);
      // Cookie 固定 Path=/：登录成功后会跳回根域名，后续 API 不再需要入口前缀
      res.setHeader('Set-Cookie',
        `${COOKIE_NAME}=${token}; Path=/; HttpOnly; SameSite=Strict; Max-Age=${Math.floor(SESSION_TTL_MS / 1000)}`);
      return sendJson(res, 200, { ok: true });
    }

    if ((p === '/' || p === '/index.html') &&
        (req.method === 'GET' || req.method === 'HEAD')) {
      return fs.readFile(path.join(WEB_ROOT, 'index.html'), (e, data) => {
        if (e) { res.writeHead(500); return res.end('index.html 读取失败\n'); }
        // 仅通过安全入口进入的登录页需要带前缀请求 API；已登录在根域名则为空串。
        // __SAFE_ENTRY_PATH__ 供会话过期/退出后跳回入口，仅出现在已授权返回的页面中。
        const inject = `<script>window.__SAFE_ENTRY__=${JSON.stringify(hasEntryPrefix ? SAFE_ENTRY : '')};` +
          `window.__SAFE_ENTRY_PATH__=${JSON.stringify(SAFE_ENTRY || '')};</script>`;
        const html = data.toString('utf8').replace('<head>', '<head>' + inject);
        res.writeHead(200, {
          'Content-Type': 'text/html; charset=utf-8',
          'Cache-Control': 'no-store',
          'X-Content-Type-Options': 'nosniff',
          'X-Frame-Options': 'DENY',
          'Referrer-Policy': 'no-referrer'
        });
        res.end(html);
      });
    }

    /* ---------- 需要网页会话或有效 API Token ---------- */

    if (!session && !hasValidApiToken(req)) {
      return sendJson(res, 401, { ok: false, error: '未登录或缺少有效的 API Token' });
    }

    /* ---------- API Token 管理（仅网页登录会话可操作） ---------- */

    if (p === '/api/token/status' && req.method === 'GET') {
      if (!session || session.api) return sendJson(res, 401, { ok: false, error: '请在网页登录后管理 API Token' });
      const ips = lanIps();
      return sendJson(res, 200, {
        ok: true, tokens: API_TOKENS,
        lanUrl: ips.length ? `http://${ips[0]}:${PORT}` : null
      });
    }

    if ((p === '/api/token/create' || p === '/api/token/rotate') && req.method === 'POST') {
      if (!session || session.api) return sendJson(res, 401, { ok: false, error: '请在网页登录后管理 API Token' });
      const t = generateApiToken();
      API_TOKENS.push(t);
      saveApiTokens(API_TOKENS);
      console.log(`[token] 已新增 API Token（共 ${API_TOKENS.length} 个，来源 IP: ${clientIp(req)}）`);
      return sendJson(res, 200, { ok: true, token: t, tokens: API_TOKENS });
    }

    if (p === '/api/token/delete' && req.method === 'POST') {
      if (!session || session.api) return sendJson(res, 401, { ok: false, error: '请在网页登录后管理 API Token' });
      let body;
      try { body = await readJsonBody(req); }
      catch (e) { return sendJson(res, 400, { ok: false, error: e.message }); }
      const t = typeof body.token === 'string' ? body.token.trim() : '';
      const before = API_TOKENS.length;
      API_TOKENS = API_TOKENS.filter(x => x !== t);
      saveApiTokens(API_TOKENS);
      console.log(`[token] 已删除 ${before - API_TOKENS.length} 个 API Token（剩余 ${API_TOKENS.length} 个）`);
      return sendJson(res, 200, { ok: true, removed: before - API_TOKENS.length, tokens: API_TOKENS });
    }

    if ((p === '/api/token/disable' || p === '/api/token/clear') && req.method === 'POST') {
      if (!session || session.api) return sendJson(res, 401, { ok: false, error: '请在网页登录后管理 API Token' });
      API_TOKENS = [];
      saveApiTokens(API_TOKENS);
      console.log(`[token] 已清空全部 API Token（来源 IP: ${clientIp(req)}）`);
      return sendJson(res, 200, { ok: true, tokens: [] });
    }

    /* ---------- 安全入口管理 ---------- */

    if (p === '/api/entry/status' && req.method === 'GET') {
      return sendJson(res, 200, {
        ok: true, enabled: !!SAFE_ENTRY, entry: SAFE_ENTRY || ''
      });
    }

    if (p === '/api/entry' && req.method === 'POST') {
      if (!session || session.api) return sendJson(res, 401, { ok: false, error: '请在网页登录后管理安全入口' });
      let body;
      try { body = await readJsonBody(req); }
      catch (e) { return sendJson(res, 400, { ok: false, error: e.message }); }

      const action = typeof body.action === 'string' ? body.action : '';
      const oldEntry = SAFE_ENTRY;
      let nextEntry = '';

      switch (action) {
        case 'enable':
          nextEntry = '/' + (oldEntry ? oldEntry.slice(1) : generateEntryToken());
          break;
        case 'disable':
          nextEntry = '';
          break;
        case 'rotate':
          nextEntry = '/' + generateEntryToken();
          break;
        case 'set': {
          const val = (typeof body.value === 'string' ? body.value : '')
            .trim().replace(/^\/+|\/+$/g, '');
          if (!/^[A-Za-z0-9_-]{3,64}$/.test(val)) {
            return sendJson(res, 400, {
              ok: false, error: '入口需为 3–64 位字母、数字、下划线或连字符'
            });
          }
          nextEntry = '/' + val;
          break;
        }
        default:
          return sendJson(res, 400, { ok: false, error: '未知操作' });
      }

      saveSafeEntry(nextEntry === '' ? '' : nextEntry.slice(1));
      SAFE_ENTRY = nextEntry;
      console.log(`[entry] 安全入口已更新: ${SAFE_ENTRY || '(关闭)'}（来源 IP: ${clientIp(req)}）`);
      return sendJson(res, 200, {
        ok: true,
        enabled: !!SAFE_ENTRY,
        entry: SAFE_ENTRY,
        changed: oldEntry !== SAFE_ENTRY
      });
    }

    if (p === '/api/logout' && req.method === 'POST') {
      sessions.delete(token);
      res.setHeader('Set-Cookie',
        `${COOKIE_NAME}=; Path=/; HttpOnly; SameSite=Strict; Max-Age=0`);
      return sendJson(res, 200, { ok: true });
    }

    if (p === '/api/password' && req.method === 'POST') {
      let body;
      try { body = await readJsonBody(req); }
      catch (e) { return sendJson(res, 400, { ok: false, error: e.message }); }

      const oldPassword = typeof body.oldPassword === 'string' ? body.oldPassword : '';
      const newPassword = typeof body.newPassword === 'string' ? body.newPassword : '';

      if (!verifyPassword(oldPassword)) {
        return sendJson(res, 400, { ok: false, error: '当前密码不正确' });
      }
      if (newPassword.length < MIN_PASSWORD_LEN) {
        return sendJson(res, 400, { ok: false, error: `新密码至少 ${MIN_PASSWORD_LEN} 位` });
      }
      if (newPassword === oldPassword) {
        return sendJson(res, 400, { ok: false, error: '新密码不能与当前密码相同' });
      }

      setPassword(newPassword);
      dropOtherSessions(token);
      console.log(`[auth] 密码已更新（来源 IP: ${clientIp(req)}）`);
      return sendJson(res, 200, { ok: true });
    }

    /* ---------- 无线调试（mDNS 发现 + 配对） ---------- */

    // 扫描局域网内开启「无线调试」的设备
    if (p === '/api/wireless/scan' && req.method === 'GET') {
      const services = await wirelessScan();
      return sendJson(res, 200, { ok: true, services });
    }

    // 网段扫描：5555 探测（WLAN/24 + 192.168.0.0/16 + tailscale + 已连接设备网段）
    // + 活跃主机（tailscale peers / ARP 邻居 / 5555 命中）全端口 1-65535
    if (p === '/api/wireless/tcpscan' && req.method === 'GET') {
      let result;
      try {
        result = await tcpScanSubnets(DEVICE_STORE);
      } catch (e) {
        return sendJson(res, 500, { ok: false, error: e.message });
      }
      return sendJson(res, 200, {
        ok: true,
        found: result.found,
        hostsFullScan: result.hostsFullScan,
        subnets: result.subnets,
        probed: result.probed
      });
    }

    // 使用配对码配对设备；成功后自动尝试连接（mDNS 找连接端口）
    if (p === '/api/wireless/pair' && req.method === 'POST') {
      let body;
      try { body = await readJsonBody(req); }
      catch (e) { return sendJson(res, 400, { ok: false, error: e.message }); }

      let host = typeof body.host === 'string' ? body.host.trim() : '';
      let portRaw = body.port;
      const code = typeof body.code === 'string' ? body.code.trim() : '';

      // 支持 "1.2.3.4:43567" 整体输入
      if (host.includes(':')) {
        const idx = host.lastIndexOf(':');
        const maybePort = host.slice(idx + 1);
        if (/^\d+$/.test(maybePort)) {
          portRaw = portRaw === undefined ? maybePort : portRaw;
          host = host.slice(0, idx);
        }
      }

      if (!isValidHost(host)) return sendJson(res, 400, { ok: false, error: '配对地址格式不正确' });
      if (portRaw === undefined || !isValidPort(portRaw)) {
        return sendJson(res, 400, { ok: false, error: '请输入配对端口（手机「使用配对码配对设备」页显示的端口）' });
      }
      if (!/^\d{6}$/.test(code)) {
        return sendJson(res, 400, { ok: false, error: '配对码需为手机上显示的 6 位数字' });
      }

      try {
        await adbPair(host, Number(portRaw), code);
      } catch (e) {
        return sendJson(res, 502, {
          ok: false,
          error: `配对失败：${e.message}（请确认 6 位配对码正确、配对窗口未过期）`
        });
      }

      // 配对成功后直接返回：mDNS 找连接端口自动连接，找不到则尝试 5555；
      // 连接失败不报错不提醒，用户可自行在设备列表里连接
      let connected = null;
      try {
        const svc = await wirelessScan();
        const candidates = svc.filter(x => x.kind === 'connect' && x.ip === host && x.port);
        for (const c of candidates) {
          try {
            await adbConnect(c.ip, c.port);
            connected = `${c.ip}:${c.port}`;
            break;
          } catch (_) {}
        }
      } catch (_) {}
      if (!connected) {
        try { await adbConnect(host, 5555); connected = `${host}:5555`; } catch (_) {}
      }

      // 连接成功后登记设备
      let state = 'unknown';
      if (connected) {
        try {
          const live = await adbDevices();
          const hit = live.find(d => d.serial === connected);
          if (hit) state = hit.state;
        } catch (_) {}
        if (state !== 'unauthorized' && state !== 'offline' && !findStored(connected)) {
          const [h, pt] = connected.split(':');
          DEVICE_STORE.devices.push({
            serial: connected, host: h, port: Number(pt), type: 'tcp', alias: '',
            useRoot: false, addedAt: new Date().toISOString()
          });
          saveDevices();
        }
      }

      return sendJson(res, 200, {
        ok: true,
        paired: true,
        connected,
        state,
        hint: connected ? `配对成功，已连接 ${connected}` : '配对成功'
      });
    }

    /* ---------- 设备管理 ---------- */

    // 列出设备
    if (p === '/api/devices' && req.method === 'GET') {
      const devices = await buildDeviceList(session);
      return sendJson(res, 200, { ok: true, devices, selected: session.device || null });
    }

    // 添加 / 连接设备
    if (p === '/api/devices' && req.method === 'POST') {
      let body;
      try { body = await readJsonBody(req); }
      catch (e) { return sendJson(res, 400, { ok: false, error: e.message }); }

      let host = typeof body.host === 'string' ? body.host.trim() : '';
      let portRaw = body.port;

      // 支持 "1.2.3.4:5555" 这种整体输入
      if (host.includes(':')) {
        const idx = host.lastIndexOf(':');
        const maybePort = host.slice(idx + 1);
        if (/^\d+$/.test(maybePort)) {
          portRaw = maybePort;
          host = host.slice(0, idx);
        }
      }

      if (!isValidHost(host)) {
        return sendJson(res, 400, { ok: false, error: '设备地址格式不正确' });
      }

      let port = DEFAULT_ADB_PORT;
      if (portRaw !== undefined && portRaw !== null && String(portRaw).trim() !== '') {
        if (!isValidPort(portRaw)) {
          return sendJson(res, 400, { ok: false, error: '端口需为 1–65535' });
        }
        port = Number(portRaw);
      }

      const serial = `${host}:${port}`;

      try {
        await adbConnect(host, port);
      } catch (e) {
        return sendJson(res, 502, { ok: false, error: e.message });
      }

      // 校验连接后是否为 device 状态
      let state = 'unknown';
      try {
        const live = await adbDevices();
        const hit = live.find(d => d.serial === serial);
        if (hit) state = hit.state;
      } catch (_) {}

      if (state === 'offline' || state === 'unauthorized') {
        return sendJson(res, 502, {
          ok: false,
          error: state === 'unauthorized'
            ? '设备未授权，请在手机上确认 USB 调试授权'
            : '设备连接后仍为离线状态'
        });
      }

      // 记录
      let rec = findStored(serial);
      if (!rec) {
        rec = {
          serial, host, port, type: 'tcp', alias: '',
          useRoot: body.useRoot === true,          // 连接时是否启用 root
          addedAt: new Date().toISOString()
        };
        DEVICE_STORE.devices.push(rec);
        saveDevices();
      } else if (body.useRoot !== undefined) {
        // 已有设备但本次连接携带了 root 开关
        rec.useRoot = body.useRoot === true;
        saveDevices();
      }

      // 仅连接，不自动选中设备；由用户点「使用」进入短信页面
      return sendJson(res, 200, { ok: true, serial, state, selected: session.device });
    }

    // 选中设备
    if (p === '/api/devices/select' && req.method === 'POST') {
      let body;
      try { body = await readJsonBody(req); }
      catch (e) { return sendJson(res, 400, { ok: false, error: e.message }); }

      const serial = typeof body.serial === 'string' ? body.serial.trim() : '';
      if (!serial) return sendJson(res, 400, { ok: false, error: '缺少设备序列号' });

      const devices = await buildDeviceList(session);
      const hit = devices.find(d => d.serial === serial);
      if (!hit) return sendJson(res, 404, { ok: false, error: '设备不存在' });
      if (hit.state !== 'device') {
        return sendJson(res, 400, { ok: false, error: '设备当前不可用，请先连接' });
      }

      session.device = serial;
      return sendJson(res, 200, { ok: true, selected: serial });
    }

    // 移除设备
    if (p === '/api/devices' && req.method === 'DELETE') {
      let body;
      try { body = await readJsonBody(req); }
      catch (e) { return sendJson(res, 400, { ok: false, error: e.message }); }

      const serial = typeof body.serial === 'string' ? body.serial.trim() : '';
      if (!serial) return sendJson(res, 400, { ok: false, error: '缺少设备序列号' });

      const idx = DEVICE_STORE.devices.findIndex(d => d.serial === serial);
      if (idx >= 0) {
        DEVICE_STORE.devices.splice(idx, 1);
        saveDevices();
      }
      // TCP 设备同时断开
      if (/:\d+$/.test(serial)) {
        try { await adbDisconnect(serial); } catch (_) {}
      }
      // 若该设备是任何会话的当前设备，清空
      for (const s of sessions.values()) {
        if (s.device === serial) s.device = null;
      }
      return sendJson(res, 200, { ok: true });
    }

    // 重命名（别名）
    if (p === '/api/devices/rename' && req.method === 'POST') {
      let body;
      try { body = await readJsonBody(req); }
      catch (e) { return sendJson(res, 400, { ok: false, error: e.message }); }

      const serial = typeof body.serial === 'string' ? body.serial.trim() : '';
      const alias = typeof body.alias === 'string' ? body.alias.trim().slice(0, 40) : '';
      if (!serial) return sendJson(res, 400, { ok: false, error: '缺少设备序列号' });

      const rec = findStored(serial);
      if (!rec) return sendJson(res, 404, { ok: false, error: '仅自定义设备可重命名' });
      rec.alias = alias;
      saveDevices();
      return sendJson(res, 200, { ok: true });
    }

    // 切换设备 root 模式
    if (p === '/api/devices/root' && req.method === 'POST') {
      let body;
      try { body = await readJsonBody(req); }
      catch (e) { return sendJson(res, 400, { ok: false, error: e.message }); }

      const serial = typeof body.serial === 'string' ? body.serial.trim() : '';
      const useRoot = body.useRoot === true;
      if (!serial) return sendJson(res, 400, { ok: false, error: '缺少设备序列号' });

      const devices = await buildDeviceList(session);
      const hit = devices.find(d => d.serial === serial);
      if (!hit) return sendJson(res, 404, { ok: false, error: '设备不存在' });

      const persisted = setDeviceUseRoot(serial, useRoot);
      return sendJson(res, 200, { ok: true, serial, useRoot, persisted });
    }

    /* ---------- 短信 ---------- */

    if (p === '/api/sms' && req.method === 'GET') {
      if (!session.device) {
        return sendJson(res, 400, { ok: false, error: '请先选择设备' });
      }

      const limit = Math.min(
        Math.max(parseInt(url.searchParams.get('limit') || '100', 10) || 100, 1), 2000);
      const keyword = (url.searchParams.get('keyword') || '').trim();
      const filter = url.searchParams.get('filter') || 'all';

      const useRoot = deviceUseRoot(session.device);
      // 查全量后在 Node 侧按号码合并成会话列表。
      // 不在 SQL 层用 where 筛选，是为了让「未读/收件箱/关键词」筛的是
      // 哪些会话显示，而每个会话仍显示自己最新的一条（不是被筛中的那条）。
      const output = await querySms(session.device, null, useRoot);
      const raw = parseRows(output);

      // 按地址分组
      const groups = new Map();
      for (const r of raw) {
        const addr = r.address || '';
        if (!groups.has(addr)) groups.set(addr, []);
        groups.get(addr).push(r);
      }

      const kw = keyword.toLowerCase();
      const convs = [];
      for (const [address, msgs] of groups) {
        // 组内按时间正序，最后一条即最新
        msgs.sort((a, b) => (Number(a.date) || 0) - (Number(b.date) || 0));
        const latest = msgs[msgs.length - 1];
        const unread = msgs.reduce((n, m) => n + (m.read === '0' ? 1 : 0), 0);
        const hasInbox = msgs.some(m => m.type === '1');

        // 筛选作用于「会话」
        if (filter === 'unread' && unread === 0) continue;
        if (filter === 'inbox' && !hasInbox) continue;
        if (kw) {
          const hit = msgs.some(m =>
            (m.body || '').toLowerCase().includes(kw) ||
            (m.address || '').toLowerCase().includes(kw));
          if (!hit) continue;
        }

        convs.push({
          id: latest._id,
          address,
          body: latest.body || '',
          date: formatDate(latest.date),
          dateMs: latest.date ? Number(latest.date) : 0,
          read: latest.read === '0' ? 0 : 1,
          type: latest.type,
          count: msgs.length,
          unread
        });
      }

      // 会话按最新时间倒序（最新会话在顶部）
      convs.sort((a, b) => b.dateMs - a.dateMs);
      const items = convs.slice(0, limit);

      return sendJson(res, 200, {
        ok: true, count: items.length, limit,
        device: session.device, useRoot, items
      });
    }

    // 会话历史：按号码查全部短信，按时间正序（旧→新），像短信 App 一样
    if (p === '/api/conversation' && req.method === 'GET') {
      if (!session.device) {
        return sendJson(res, 400, { ok: false, error: '请先选择设备' });
      }

      const address = (url.searchParams.get('address') || '').trim();
      if (!address) {
        return sendJson(res, 400, { ok: false, error: '缺少号码' });
      }

      const useRoot = deviceUseRoot(session.device);
      // 不加 where，查全量后在 Node 侧按地址精确匹配，避免 SQL 注入
      const output = await querySms(session.device, null, useRoot);
      let raw = parseRows(output);

      raw = raw.filter(r => (r.address || '') === address);
      // 按时间戳正序（旧→新）
      raw.sort((a, b) => {
        const ta = Number(a.date) || 0;
        const tb = Number(b.date) || 0;
        return ta - tb;
      });

      const items = raw.map(r => ({
        id: r._id,
        address: r.address || '',
        body: r.body || '',
        date: formatDate(r.date),
        dateMs: r.date ? Number(r.date) : 0,
        read: r.read === '0' ? 0 : 1,
        type: r.type
      }));

      return sendJson(res, 200, {
        ok: true, count: items.length, address,
        device: session.device, items
      });
    }

    // 发送短信（root 静默）
    if (p === '/api/sms/send' && req.method === 'POST') {
      if (!session.device) {
        return sendJson(res, 400, { ok: false, error: '请先选择设备' });
      }

      let body;
      try { body = await readJsonBody(req); }
      catch (e) { return sendJson(res, 400, { ok: false, error: e.message }); }

      const number = typeof body.number === 'string' ? body.number.trim() : '';
      const text = typeof body.text === 'string' ? body.text : '';

      if (!number) return sendJson(res, 400, { ok: false, error: '请填写收件人' });
      if (!text) return sendJson(res, 400, { ok: false, error: '请填写短信内容' });
      // 号码格式：允许数字、+、-、空格，长度合理
      if (!/^[0-9+\-\s]{5,25}$/.test(number)) {
        return sendJson(res, 400, { ok: false, error: '收件人号码格式不正确' });
      }
      if (text.length > 500) {
        return sendJson(res, 400, { ok: false, error: '短信内容过长（最多 500 字）' });
      }

      try {
        const result = await sendSmsRoot(session.device, number, text);
        console.log(`[sms] 已发送 -> ${number}（设备 ${session.device}）`);
        return sendJson(res, 200, {
          ok: true, device: session.device, number, result
        });
      } catch (e) {
        return sendJson(res, 500, { ok: false, error: e.message });
      }
    }

    // 当前设备信息
    if (p === '/api/device/info' && req.method === 'GET') {
      if (!session.device) {
        return sendJson(res, 400, { ok: false, error: '请先选择设备' });
      }
      const model = await deviceModel(session.device);
      return sendJson(res, 200, {
        ok: true, serial: session.device, model,
        useRoot: deviceUseRoot(session.device)
      });
    }

    // adb 诊断：报告 adb 的定位结果与各候选路径的实际状态
    if (p === '/api/device/adb-info' && req.method === 'GET') {
      const probes = [];
      for (const p of ADB_CANDIDATES) probes.push(probeExec(p));
      // 顺便列出 /opt/android-platform-tools 的目录结构（若存在）
      const optDir = '/opt/android-platform-tools';
      let optListing = null;
      try {
        optListing = {
          exists: true,
          entries: fs.readdirSync(optDir),
          bin: fs.existsSync(path.join(optDir, 'bin'))
            ? fs.readdirSync(path.join(optDir, 'bin')) : null,
          libTop: fs.existsSync(path.join(optDir, 'lib'))
            ? fs.readdirSync(path.join(optDir, 'lib')) : null,
          envSh: fs.existsSync(path.join(optDir, 'env.sh'))
        };
      } catch (e) {
        optListing = { exists: false, error: e.message };
      }
      return sendJson(res, 200, {
        ok: true,
        resolved: resolveAdb(),
        pathEnv: process.env.PATH || '',
        ldLibraryPath: process.env.LD_LIBRARY_PATH || '',
        home: os.homedir(),
        uid: process.getuid ? process.getuid() : null,
        probes,
        opt: optListing
      });
    }

    return sendJson(res, 404, { ok: false, error: 'Not Found' });
  } catch (e) {
    console.error('[error]', e);
    return sendJson(res, 500, { ok: false, error: e.message || '服务器内部错误' });
  }
});

/* ================================================================== */
/* 启动                                                                */
/* ================================================================== */

function lanIps() {
  const out = [];
  const ifs = os.networkInterfaces();
  const skip = /^(lo|docker|br-|veth|virbr|tun|tap|tailscale|wg|zt|ppp|vmnet|utun)/i;
  for (const name of Object.keys(ifs)) {
    if (skip.test(name)) continue;
    for (const ni of ifs[name] || []) {
      if (ni.family === 'IPv4' && !ni.internal &&
          !/^169\.254\./.test(ni.address) &&
          !/^100\.(6[4-9]|[7-9]\d|1[01]\d|12[0-7])\./.test(ni.address)) {
        out.push(ni.address);
      }
    }
  }
  // 常见局域网网段优先
  const rank = ip => /^192\.168\./.test(ip) ? 0
    : /^10\./.test(ip) ? 1
    : /^172\.(1[6-9]|2\d|3[01])\./.test(ip) ? 2 : 3;
  out.sort((a, b) => rank(a) - rank(b));
  return out;
}

// 预置设备（ADB_DEVICE），仅登记不自动连接
if (PRESET_DEVICE) {
  loadDevices();
  if (!findStored(PRESET_DEVICE)) {
    const m = /^(.+):(\d+)$/.exec(PRESET_DEVICE);
    if (m && isValidHost(m[1]) && isValidPort(m[2])) {
      DEVICE_STORE.devices.push({
        serial: PRESET_DEVICE, host: m[1], port: Number(m[2]),
        type: 'tcp', alias: '', addedAt: new Date().toISOString()
      });
      saveDevices();
    }
  }
} else {
  loadDevices();
}

// 启动时尝试重连已保存的 TCP 设备（失败不阻塞）
(async () => {
  const tcp = DEVICE_STORE.devices.filter(d => d.type === 'tcp');
  for (const d of tcp) {
    try {
      await adbConnect(d.host, d.port);
      console.log(`[devices] 已重连 ${d.serial}`);
    } catch (_) {
      // 静默失败，页面上会显示离线
    }
  }
})();

server.listen(PORT, HOST, () => {
  console.log('─'.repeat(56));
// 网段扫描可能持续数分钟，禁用 Node 默认 300s 请求超时
server.requestTimeout = 0;

  console.log('SMS WebToolkit 已启动');
  console.log(`  监听地址 : ${HOST}:${PORT}`);
  if (HOST === '0.0.0.0') {
    console.log(`  本机访问 : http://127.0.0.1:${PORT}/`);
    for (const ip of lanIps()) console.log(`  局域网访问: http://${ip}:${PORT}/`);
  } else {
    console.log(`  访问地址 : http://${HOST}:${PORT}/`);
  }
  if (SAFE_ENTRY) {
    console.log(`  🔒 安全入口 : ${SAFE_ENTRY}（仅未登录访问网页时需要）`);
  } else {
    console.log('  ℹ️  安全入口 : 未启用（可用 SAFE_ENTRY=1 开启）');
  }
  console.log(`  🔑 API Token : ${API_TOKENS.length ? `已启用 ${API_TOKENS.length} 个（网页登录后管理）` : '未生成（网页登录后点「API Token」生成）'}`);
  if (AUTH.isDefault) console.log(`  ⚠️  当前使用默认密码 ${DEFAULT_PASSWORD}`);
  const n = DEVICE_STORE.devices.length;
  if (n) console.log(`  已保存设备: ${n} 个`);
  console.log('─'.repeat(56));
});
