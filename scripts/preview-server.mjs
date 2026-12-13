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
  backupConfig: {
    enabled: false,
    intervalMinutes: 60,
    wifiOnly: true,
    chargingOnly: false,
    preserveStructure: true,
    includeVideos: true,
    targetFolder: 'Backups/PreviewPhone',
    sourceFolders: ['/storage/emulated/0/DCIM/Camera'],
  },
  backupStatus: {
    state: 'idle',
    running: false,
    paused: false,
    currentFile: '',
    progressPct: 0,
    filesUploaded: 0,
    filesSkipped: 0,
    filesFailed: 0,
    bytesUploaded: 0,
    bytesTotal: 0,
    speedBps: 0,
    lastError: '',
    logs: [],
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

  // Native Backup preview endpoints
  if (p === '/_android/backup/config' && req.method === 'GET') {
    return sendJson(res, 200, state.backupConfig);
  }
  if (p === '/_android/backup/config' && req.method === 'POST') {
    const body = await readBody(req);
    Object.assign(state.backupConfig, body || {});
    return sendJson(res, 200, state.backupConfig);
  }
  if (p === '/_android/backup/status' && req.method === 'GET') {
    return sendJson(res, 200, state.backupStatus);
  }
  if (p === '/_android/backup/folders' && req.method === 'GET') {
    return sendJson(res, 200, [
      { path: '/storage/emulated/0/DCIM/Camera', name: 'Camera (DCIM)', fileCount: 42, totalBytes: 184000000 },
      { path: '/storage/emulated/0/Pictures/Screenshots', name: 'Screenshots', fileCount: 15, totalBytes: 22000000 },
    ]);
  }
  if (p === '/_android/backup/start' && req.method === 'POST') {
    state.backupStatus.state = 'completed';
    state.backupStatus.progressPct = 100;
    state.backupStatus.filesUploaded = 3;
    return sendJson(res, 200, state.backupStatus);
  }
  if ((p === '/_android/backup/pause' || p === '/_android/backup/resume' || p === '/_android/backup/stop') && req.method === 'POST') {
    state.backupStatus.state = p.endsWith('pause') ? 'paused' : 'idle';
    state.backupStatus.paused = p.endsWith('pause');
    return sendJson(res, 200, state.backupStatus);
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
