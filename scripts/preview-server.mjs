#!/usr/bin/env node
/**
 * Local Preview & Verification Server for MyServer Android UI.
 * Serves `ui/` and provides in-memory `/_android/*` and `/api/v1/*` endpoints
 * so the Setup Wizard, Multi-Server Switcher, and Native Syncthing UI can be
 * verified end-to-end without requiring an Android emulator.
 */
import http from 'node:http';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const UI_DIR = path.resolve(__dirname, '..', 'ui');
const PORT = Number(process.env.PORT || 4173);

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.js': 'application/javascript; charset=utf-8',
  '.mjs': 'application/javascript; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.ico': 'image/x-icon',
};

const state = {
  active_server_id: null,
  servers: [],
  syncthing: {
    running: false,
    binary_found: true,
    binary_path: '/data/app/com.algithaproject.myserver.android/lib/arm64/libsyncthing.so',
    device_id: 'MYSERVR-ANDROID-PREVIEW-7K9P2QX-4M8N1VW-3J6H5TZ-2B4C8DF-9A1E3GH',
    version: 'v1.28.1',
    gui_url: 'http://127.0.0.1:8384',
    uptime_secs: 0,
    in_bps: 0,
    out_bps: 0,
    default_sync_path: '/storage/emulated/0/MyServerSync',
    folders: [],
    devices: [],
    error: null,
  },
};

function readBody(req) {
  return new Promise((resolve) => {
    let raw = '';
    req.on('data', (c) => { raw += c; });
    req.on('end', () => {
      try { resolve(raw ? JSON.parse(raw) : {}); }
      catch { resolve({}); }
    });
  });
}

function sendJson(res, status, obj) {
  const payload = JSON.stringify(obj);
  res.writeHead(status, {
    'Content-Type': 'application/json; charset=utf-8',
    'Content-Length': Buffer.byteLength(payload),
  });
  res.end(payload);
}

function normalizeUrl(raw, useHttps, port) {
  const trimmed = String(raw || '').trim();
  if (!trimmed) throw new Error('Server IP or domain cannot be empty.');
  const hasScheme = trimmed.startsWith('http://') || trimmed.startsWith('https://');
  const isIp = /^(\d{1,3}\.){3}\d{1,3}(:\d+)?$/.test(trimmed) || trimmed.startsWith('localhost');
  const scheme = hasScheme ? '' : (useHttps ? 'https://' : (isIp ? 'http://' : 'https://'));
  const u = new URL(scheme + trimmed);
  if (port) u.port = String(port);
  else if (!hasScheme && !u.port && isIp && u.protocol === 'http:') u.port = '8080';
  return u.origin;
}

const server = http.createServer(async (req, res) => {
  const urlObj = new URL(req.url || '/', `http://127.0.0.1:${PORT}`);
  const p = urlObj.pathname;

  // Android Bridge preview endpoints
  if (p === '/_android/bootstrap' && req.method === 'GET') {
    return sendJson(res, 200, {
      proxy_base_url: `http://127.0.0.1:${PORT}`,
      platform: 'android-preview',
      active_server_id: state.active_server_id,
      servers: state.servers,
    });
  }

  if (p === '/_android/servers' && req.method === 'GET') {
    return sendJson(res, 200, {
      active_server_id: state.active_server_id,
      servers: state.servers,
    });
  }

  if (p === '/_android/servers/test' && req.method === 'POST') {
    const body = await readBody(req);
    try {
      const normalized_url = normalizeUrl(body.address, body.use_https, body.port);
      return sendJson(res, 200, {
        ok: true,
        normalized_url,
        latency_ms: 12,
        server_version: '2.5.1',
        hostname: 'myserver-zimaos',
        needs_bootstrap: false,
        error: null,
      });
    } catch (err) {
      return sendJson(res, 200, {
        ok: false,
        normalized_url: body.address || '',
        latency_ms: null,
        server_version: null,
        hostname: null,
        needs_bootstrap: null,
        error: err.message,
      });
    }
  }

  if (p === '/_android/servers' && req.method === 'POST') {
    const body = await readBody(req);
    try {
      const base_url = normalizeUrl(body.address, body.use_https, body.port);
      const profile = {
        id: `srv-${Date.now()}`,
        name: (body.name || base_url).trim(),
        address: body.address,
        base_url,
        use_https: base_url.startsWith('https://'),
        port: body.port || null,
        added_at: new Date().toISOString(),
        last_connected_at: new Date().toISOString(),
        last_version: '2.5.1',
        last_latency_ms: 12,
      };
      state.servers.push(profile);
      if (body.set_active !== false || !state.active_server_id) {
        state.active_server_id = profile.id;
      }
      return sendJson(res, 200, profile);
    } catch (err) {
      return sendJson(res, 400, { error: err.message });
    }
  }

  const actMatch = p.match(/^\/_android\/servers\/([^/]+)\/activate$/);
  if (actMatch && req.method === 'POST') {
    const id = decodeURIComponent(actMatch[1]);
    const found = state.servers.find((s) => s.id === id);
    if (!found) return sendJson(res, 404, { error: 'Server not found' });
    state.active_server_id = found.id;
    return sendJson(res, 200, found);
  }

  const delMatch = p.match(/^\/_android\/servers\/([^/]+)$/);
  if (delMatch && req.method === 'DELETE') {
    const id = decodeURIComponent(delMatch[1]);
    state.servers = state.servers.filter((s) => s.id !== id);
    if (state.active_server_id === id) {
      state.active_server_id = state.servers[0]?.id || null;
    }
    return sendJson(res, 200, {
      active_server_id: state.active_server_id,
      servers: state.servers,
    });
  }

  // Syncthing preview endpoints
  if (p === '/_android/syncthing/state' && req.method === 'GET') {
    return sendJson(res, 200, state.syncthing);
  }
  if (p === '/_android/syncthing/start' && req.method === 'POST') {
    state.syncthing.running = true;
    return sendJson(res, 200, state.syncthing);
  }
  if (p === '/_android/syncthing/stop' && req.method === 'POST') {
    state.syncthing.running = false;
    return sendJson(res, 200, state.syncthing);
  }
  if (p === '/_android/syncthing/restart' && req.method === 'POST') {
    state.syncthing.running = true;
    return sendJson(res, 200, state.syncthing);
  }
  if (p === '/_android/syncthing/folders' && req.method === 'POST') {
    const body = await readBody(req);
    const id = body.id || String(body.label || 'folder').toLowerCase().replace(/[^a-z0-9]+/g, '-');
    state.syncthing.folders.push({
      id,
      label: body.label || id,
      path: body.path || state.syncthing.default_sync_path,
      folder_type: body.folder_type || 'sendreceive',
      paused: false,
      state: 'idle',
      completion_pct: 100,
      global_files: 0,
      local_files: 0,
      global_bytes: 0,
      local_bytes: 0,
      need_bytes: 0,
    });
    return sendJson(res, 200, state.syncthing);
  }
  const fPause = p.match(/^\/_android\/syncthing\/folders\/([^/]+)\/pause$/);
  if (fPause && req.method === 'POST') {
    const body = await readBody(req);
    const f = state.syncthing.folders.find((x) => x.id === decodeURIComponent(fPause[1]));
    if (f) { f.paused = Boolean(body.paused); f.state = f.paused ? 'paused' : 'idle'; }
    return sendJson(res, 200, state.syncthing);
  }
  const fScan = p.match(/^\/_android\/syncthing\/folders\/([^/]+)\/rescan$/);
  if (fScan && req.method === 'POST') {
    return sendJson(res, 200, state.syncthing);
  }
  const fDel = p.match(/^\/_android\/syncthing\/folders\/([^/]+)$/);
  if (fDel && req.method === 'DELETE') {
    const id = decodeURIComponent(fDel[1]);
    state.syncthing.folders = state.syncthing.folders.filter((x) => x.id !== id);
    return sendJson(res, 200, state.syncthing);
  }
  if (p === '/_android/syncthing/devices' && req.method === 'POST') {
    const body = await readBody(req);
    state.syncthing.devices.push({
      device_id: body.device_id,
      name: body.name,
      paused: false,
      connected: true,
      address: '192.168.1.50:22000',
      in_bytes_total: 0,
      out_bytes_total: 0,
    });
    return sendJson(res, 200, state.syncthing);
  }
  const dPause = p.match(/^\/_android\/syncthing\/devices\/([^/]+)\/pause$/);
  if (dPause && req.method === 'POST') {
    const body = await readBody(req);
    const d = state.syncthing.devices.find((x) => x.device_id === decodeURIComponent(dPause[1]));
    if (d) d.paused = Boolean(body.paused);
    return sendJson(res, 200, state.syncthing);
  }
  const dDel = p.match(/^\/_android\/syncthing\/devices\/([^/]+)$/);
  if (dDel && req.method === 'DELETE') {
    const id = decodeURIComponent(dDel[1]);
    state.syncthing.devices = state.syncthing.devices.filter((x) => x.device_id !== id);
    return sendJson(res, 200, state.syncthing);
  }

  // Minimal MyServer Backend API mocks for previewing Auth screen
  if (p === '/api/v1/health') {
    return sendJson(res, 200, { status: 'ok', version: '2.5.1', service: 'myserver-backend' });
  }
  if (p === '/api/v1/auth/bootstrap-status') {
    return sendJson(res, 200, { needs_bootstrap: false });
  }

  // Static files from ui/
  let rel = p === '/' ? '/index.html' : p;
  const fullPath = path.resolve(UI_DIR, '.' + rel);
  if (!fullPath.startsWith(UI_DIR) || !fs.existsSync(fullPath) || fs.statSync(fullPath).isDirectory()) {
    res.writeHead(404, { 'Content-Type': 'text/plain' });
    return res.end('Not found');
  }
  const ext = path.extname(fullPath).toLowerCase();
  res.writeHead(200, { 'Content-Type': MIME[ext] || 'application/octet-stream' });
  fs.createReadStream(fullPath).pipe(res);
});

server.listen(PORT, '127.0.0.1', () => {
  console.log(`MyServer Android preview server running at http://127.0.0.1:${PORT}`);
});
