/**
 * MyServer Android Native Bridge
 *
 * Routes commands to Tauri v2 Rust backend (`window.__TAURI__.core.invoke`)
 * when running inside the Android/Desktop Tauri shell, and falls back cleanly
 * to `/_android/*` HTTP endpoints when running in the local preview server.
 */
(function () {
  const SERVER_TOKEN_PREFIX = 'myserver_server_token_v1::';

  function hasTauriInvoke() {
    return Boolean(window.__TAURI__ && window.__TAURI__.core && typeof window.__TAURI__.core.invoke === 'function');
  }

  async function invokeOrFetch(command, args, httpMethod, httpPath, body) {
    if (hasTauriInvoke()) {
      return window.__TAURI__.core.invoke(command, args || {});
    }
    const opts = {
      method: httpMethod || 'GET',
      headers: { 'Content-Type': 'application/json' },
    };
    if (body !== undefined && httpMethod !== 'GET') {
      opts.body = JSON.stringify(body);
    }
    const res = await fetch(httpPath, opts);
    const data = await res.json().catch(() => ({}));
    if (!res.ok) {
      throw new Error(data.error || data.detail || `HTTP ${res.status}`);
    }
    return data;
  }

  async function previewBackupFetch(httpMethod, httpPath, body, unavailableFallback) {
    if (hasTauriInvoke()) {
      if (unavailableFallback !== undefined) return unavailableFallback;
      throw new Error('Native Android backup bridge is unavailable');
    }
    const opts = {
      method: httpMethod || 'GET',
      headers: { 'Content-Type': 'application/json' },
    };
    if (body !== undefined && httpMethod !== 'GET') {
      opts.body = JSON.stringify(body);
    }
    const res = await fetch(httpPath, opts);
    const data = await res.json().catch(() => ({}));
    if (!res.ok) {
      throw new Error(data.error || data.detail || `HTTP ${res.status}`);
    }
    return data;
  }

  function stashSessionForServer(serverId, rememberOverride) {
    if (!serverId) return;
    try {
      const existingRaw = localStorage.getItem(SERVER_TOKEN_PREFIX + serverId);
      const existing = existingRaw ? JSON.parse(existingRaw) : {};
      const remember = typeof rememberOverride === 'boolean'
        ? rememberOverride
        : (typeof existing.remember === 'boolean' ? existing.remember : true);
      if (!remember) {
        localStorage.setItem(SERVER_TOKEN_PREFIX + serverId, JSON.stringify({ tok: '', refresh: '', vault: '', remember: false }));
        return;
      }
      const tok = localStorage.getItem('myserver_auth_token') || '';
      const refresh = localStorage.getItem('myserver_refresh_token') || '';
      const vault = localStorage.getItem('myserver_account_vault_v1') || '';
      localStorage.setItem(SERVER_TOKEN_PREFIX + serverId, JSON.stringify({ tok, refresh, vault, remember: true }));
    } catch (_) {}
  }

  function restoreSessionForServer(serverId) {
    try {
      const raw = serverId ? localStorage.getItem(SERVER_TOKEN_PREFIX + serverId) : null;
      if (raw) {
        const parsed = JSON.parse(raw);
        const remember = parsed.remember !== false;
        if (remember && parsed.tok) localStorage.setItem('myserver_auth_token', parsed.tok);
        else localStorage.removeItem('myserver_auth_token');
        if (remember && parsed.refresh) localStorage.setItem('myserver_refresh_token', parsed.refresh);
        else localStorage.removeItem('myserver_refresh_token');
        if (remember && parsed.vault) localStorage.setItem('myserver_account_vault_v1', parsed.vault);
        else localStorage.removeItem('myserver_account_vault_v1');
        return { token: remember ? (parsed.tok || '') : '', remember };
      } else {
        localStorage.removeItem('myserver_auth_token');
        localStorage.removeItem('myserver_refresh_token');
        localStorage.removeItem('myserver_account_vault_v1');
        return { token: '', remember: true };
      }
    } catch (_) {
      return { token: '', remember: true };
    }
  }

  function clearSessionForServer(serverId) {
    if (!serverId) return;
    try {
      localStorage.removeItem(SERVER_TOKEN_PREFIX + serverId);
    } catch (_) {}
  }

  window.MyServerAndroidBridge = {
    isNativeTauri: hasTauriInvoke,
    stashSessionForServer,
    restoreSessionForServer,
    clearSessionForServer,

    getBootstrap() {
      return invokeOrFetch('get_app_bootstrap', {}, 'GET', '/_android/bootstrap');
    },

    listServers() {
      return invokeOrFetch('list_servers', {}, 'GET', '/_android/servers');
    },

    testConnection(input) {
      return invokeOrFetch('test_server_connection', { input }, 'POST', '/_android/servers/test', input);
    },

    saveServer(input) {
      return invokeOrFetch('save_server', { input }, 'POST', '/_android/servers', input);
    },

    setActiveServer(serverId) {
      return invokeOrFetch(
        'set_active_server',
        { serverId },
        'POST',
        `/_android/servers/${encodeURIComponent(serverId)}/activate`,
        {}
      );
    },

    deleteServer(serverId) {
      return invokeOrFetch(
        'delete_server',
        { serverId },
        'DELETE',
        `/_android/servers/${encodeURIComponent(serverId)}`
      );
    },

    resolveActiveServerRoute() {
      return invokeOrFetch(
        'resolve_active_server_route',
        {},
        'POST',
        '/_android/servers/resolve-route',
        {}
      );
    },

    setServerRoutePreference(serverId, routePreference) {
      return invokeOrFetch(
        'set_server_route_preference',
        { serverId, routePreference },
        'POST',
        `/_android/servers/${encodeURIComponent(serverId)}/route-preference`,
        { routePreference }
      );
    },

    async backupGetConfig() {
      if (window.MyServerNativeAndroid && typeof window.MyServerNativeAndroid.getNativeBackupConfig === 'function') {
        return JSON.parse(window.MyServerNativeAndroid.getNativeBackupConfig() || '{}');
      }
      return previewBackupFetch('GET', '/_android/backup/config', undefined, {});
    },

    async backupSaveConfig(cfg) {
      if (window.MyServerNativeAndroid && typeof window.MyServerNativeAndroid.saveNativeBackupConfig === 'function') {
        return JSON.parse(window.MyServerNativeAndroid.saveNativeBackupConfig(JSON.stringify(cfg || {})) || '{}');
      }
      return previewBackupFetch('POST', '/_android/backup/config', cfg || {});
    },

    async backupGetStatus() {
      if (window.MyServerNativeAndroid && typeof window.MyServerNativeAndroid.getNativeBackupStatus === 'function') {
        return JSON.parse(window.MyServerNativeAndroid.getNativeBackupStatus() || '{}');
      }
      return previewBackupFetch('GET', '/_android/backup/status', undefined, { state: 'unavailable' });
    },

    async backupListLocalFolders() {
      if (window.MyServerNativeAndroid && typeof window.MyServerNativeAndroid.listLocalBackupFolders === 'function') {
        return JSON.parse(window.MyServerNativeAndroid.listLocalBackupFolders() || '[]');
      }
      return previewBackupFetch('GET', '/_android/backup/folders', undefined, []);
    },

    backupRefreshLocalFoldersAsync() {
      if (window.MyServerNativeAndroid && typeof window.MyServerNativeAndroid.refreshLocalBackupFoldersAsync === 'function') {
        window.MyServerNativeAndroid.refreshLocalBackupFoldersAsync();
        return true;
      }
      return false;
    },

    backupPickLocalFolder() {
      if (window.MyServerNativeAndroid && typeof window.MyServerNativeAndroid.pickLocalBackupFolder === 'function') {
        window.MyServerNativeAndroid.pickLocalBackupFolder();
        return true;
      }
      return false;
    },

    backupHasPermission() {
      if (window.MyServerNativeAndroid && typeof window.MyServerNativeAndroid.hasBackupStoragePermission === 'function') {
        return Boolean(window.MyServerNativeAndroid.hasBackupStoragePermission());
      }
      return true;
    },

    backupRequestPermission() {
      if (window.MyServerNativeAndroid && typeof window.MyServerNativeAndroid.requestBackupStoragePermission === 'function') {
        window.MyServerNativeAndroid.requestBackupStoragePermission();
        return true;
      }
      return false;
    },

    async backupStartNow(serverUrl, fallbackUrl, authToken, profileKey) {
      if (window.MyServerNativeAndroid) {
        if (typeof window.MyServerNativeAndroid.startNativeBackupNowV2 === 'function') {
          window.MyServerNativeAndroid.startNativeBackupNowV2(profileKey || '', serverUrl || '', fallbackUrl || '', authToken || '');
          return this.backupGetStatus();
        }
        if (typeof window.MyServerNativeAndroid.startNativeBackupNow === 'function') {
          window.MyServerNativeAndroid.startNativeBackupNow(serverUrl || '', fallbackUrl || '', authToken || '');
          return this.backupGetStatus();
        }
      }
      return previewBackupFetch('POST', '/_android/backup/start', {});
    },

    backupSyncAuth(profileKey, serverUrl, fallbackUrl, authToken) {
      if (window.MyServerNativeAndroid) {
        if (typeof window.MyServerNativeAndroid.syncNativeBackupAuthV2 === 'function') {
          window.MyServerNativeAndroid.syncNativeBackupAuthV2(profileKey || '', serverUrl || '', fallbackUrl || '', authToken || '');
          return true;
        }
        if (typeof window.MyServerNativeAndroid.syncNativeBackupAuth === 'function') {
          window.MyServerNativeAndroid.syncNativeBackupAuth(serverUrl || '', fallbackUrl || '', authToken || '');
          return true;
        }
      }
      return false;
    },

    backupClearSession() {
      if (window.MyServerNativeAndroid && typeof window.MyServerNativeAndroid.clearNativeBackupSession === 'function') {
        window.MyServerNativeAndroid.clearNativeBackupSession();
        return true;
      }
      return false;
    },

    async backupPause() {
      if (window.MyServerNativeAndroid && typeof window.MyServerNativeAndroid.pauseNativeBackup === 'function') {
        window.MyServerNativeAndroid.pauseNativeBackup();
        return this.backupGetStatus();
      }
      return previewBackupFetch('POST', '/_android/backup/pause', {});
    },

    async backupResume() {
      if (window.MyServerNativeAndroid && typeof window.MyServerNativeAndroid.resumeNativeBackup === 'function') {
        window.MyServerNativeAndroid.resumeNativeBackup();
        return this.backupGetStatus();
      }
      return previewBackupFetch('POST', '/_android/backup/resume', {});
    },

    async backupStop() {
      if (window.MyServerNativeAndroid && typeof window.MyServerNativeAndroid.stopNativeBackup === 'function') {
        window.MyServerNativeAndroid.stopNativeBackup();
        return this.backupGetStatus();
      }
      return previewBackupFetch('POST', '/_android/backup/stop', {});
    },

    async backupRetryFailed(serverUrl, fallbackUrl, authToken, profileKey) {
      if (window.MyServerNativeAndroid) {
        if (typeof window.MyServerNativeAndroid.retryFailedNativeBackupV2 === 'function') {
          window.MyServerNativeAndroid.retryFailedNativeBackupV2(profileKey || '', serverUrl || '', fallbackUrl || '', authToken || '');
          return this.backupGetStatus();
        }
        if (typeof window.MyServerNativeAndroid.retryFailedNativeBackup === 'function') {
          window.MyServerNativeAndroid.retryFailedNativeBackup(serverUrl || '', fallbackUrl || '', authToken || '');
          return this.backupGetStatus();
        }
      }
      return previewBackupFetch('POST', '/_android/backup/retry-failed', {});
    },

    async backupClearFailed() {
      if (window.MyServerNativeAndroid && typeof window.MyServerNativeAndroid.clearFailedNativeBackup === 'function') {
        window.MyServerNativeAndroid.clearFailedNativeBackup();
        return this.backupGetStatus();
      }
      return previewBackupFetch('POST', '/_android/backup/clear-failed', {});
    },

    getStableDeviceId() {
      if (window.MyServerNativeAndroid && typeof window.MyServerNativeAndroid.getStableDeviceId === 'function') {
        try { return String(window.MyServerNativeAndroid.getStableDeviceId() || '').trim(); } catch (_) {}
      }
      return '';
    },

    getMobileShareFolder() {
      if (window.MyServerNativeAndroid && typeof window.MyServerNativeAndroid.getMobileShareFolder === 'function') {
        try {
          const parsed = JSON.parse(window.MyServerNativeAndroid.getMobileShareFolder() || '{}');
          return { uri: parsed.uri || '', label: parsed.label || 'Downloads/My-Server' };
        } catch (_) {}
      }
      return { uri: '', label: 'Downloads/My-Server' };
    },

    pickMobileShareFolder() {
      if (window.MyServerNativeAndroid && typeof window.MyServerNativeAndroid.pickMobileShareFolder === 'function') {
        window.MyServerNativeAndroid.pickMobileShareFolder();
        return true;
      }
      return false;
    },

    resetMobileShareFolder() {
      if (window.MyServerNativeAndroid && typeof window.MyServerNativeAndroid.resetMobileShareFolder === 'function') {
        try {
          const parsed = JSON.parse(window.MyServerNativeAndroid.resetMobileShareFolder() || '{}');
          return { uri: parsed.uri || '', label: parsed.label || 'Downloads/My-Server' };
        } catch (_) {}
      }
      return { uri: '', label: 'Downloads/My-Server' };
    },

    getMobileShareConfig() {
      if (window.MyServerNativeAndroid && typeof window.MyServerNativeAndroid.getMobileShareConfig === 'function') {
        try {
          const parsed = JSON.parse(window.MyServerNativeAndroid.getMobileShareConfig() || '{}');
          return {
            enabled: parsed.enabled !== false,
            auto_extract: parsed.auto_extract !== false,
            uri: parsed.uri || '',
            label: parsed.label || 'Downloads/My-Server',
          };
        } catch (_) {}
      }
      return { enabled: true, auto_extract: true, uri: '', label: 'Downloads/My-Server' };
    },

    setMobileShareConfig(enabled, autoExtract) {
      if (window.MyServerNativeAndroid && typeof window.MyServerNativeAndroid.setMobileShareConfig === 'function') {
        window.MyServerNativeAndroid.setMobileShareConfig(Boolean(enabled), Boolean(autoExtract));
        return true;
      }
      return false;
    },

    downloadMobileShareItem(itemObj) {
      if (window.MyServerNativeAndroid && typeof window.MyServerNativeAndroid.downloadMobileShareItem === 'function') {
        try {
          window.MyServerNativeAndroid.downloadMobileShareItem(JSON.stringify(itemObj || {}));
          return true;
        } catch (_) {}
      }
      return false;
    },

    localFiles: {
      isSupported() {
        return Boolean(
          window.MyServerNativeAndroid &&
          typeof window.MyServerNativeAndroid.listLocalFiles === 'function'
        );
      },

      hasPermission() {
        if (window.MyServerNativeAndroid && typeof window.MyServerNativeAndroid.hasLocalFileManagerPermission === 'function') {
          try { return Boolean(window.MyServerNativeAndroid.hasLocalFileManagerPermission()); } catch (_) {}
        }
        return false;
      },

      requestPermission() {
        if (window.MyServerNativeAndroid && typeof window.MyServerNativeAndroid.requestLocalFileManagerPermission === 'function') {
          window.MyServerNativeAndroid.requestLocalFileManagerPermission();
          return true;
        }
        return false;
      },

      listRoots() {
        if (window.MyServerNativeAndroid && typeof window.MyServerNativeAndroid.listLocalStorageRoots === 'function') {
          try { return JSON.parse(window.MyServerNativeAndroid.listLocalStorageRoots() || '[]'); } catch (_) {}
        }
        return [];
      },

      listDir(dirPath, showHidden) {
        if (window.MyServerNativeAndroid && typeof window.MyServerNativeAndroid.listLocalFiles === 'function') {
          try {
            return JSON.parse(window.MyServerNativeAndroid.listLocalFiles(String(dirPath || ''), Boolean(showHidden)) || '{}');
          } catch (_) {}
        }
        return { ok: false, error: 'Local file manager unavailable', items: [] };
      },

      listDirAsync(dirPath, showHidden) {
        const self = this;
        if (window.MyServerNativeAndroid && typeof window.MyServerNativeAndroid.listLocalFilesAsync === 'function') {
          return new Promise((resolve) => {
            if (!window.__localDirPending) window.__localDirPending = Object.create(null);
            if (!window.__onLocalDirResult) {
              window.__onLocalDirResult = function (reqId, jsonStr) {
                const entry = window.__localDirPending && window.__localDirPending[reqId];
                if (!entry) return;
                delete window.__localDirPending[reqId];
                clearTimeout(entry.timer);
                try { entry.resolve(JSON.parse(jsonStr || '{}')); }
                catch (_) { entry.resolve({ ok: false, error: 'Invalid folder response', items: [] }); }
              };
            }
            const reqId = 'd_' + Date.now() + '_' + (window.__localAsyncSeq = (window.__localAsyncSeq || 0) + 1);
            const timer = setTimeout(() => {
              if (window.__localDirPending && window.__localDirPending[reqId]) {
                delete window.__localDirPending[reqId];
                resolve({ ok: false, error: 'Reading phone folder timed out', items: [] });
              }
            }, 15000);
            window.__localDirPending[reqId] = { resolve, timer };
            try {
              window.MyServerNativeAndroid.listLocalFilesAsync(reqId, String(dirPath || ''), Boolean(showHidden));
            } catch (_) {
              clearTimeout(timer);
              delete window.__localDirPending[reqId];
              resolve(self.listDir(dirPath, showHidden));
            }
          });
        }
        return Promise.resolve(self.listDir(dirPath, showHidden));
      },

      openFile(filePath) {
        if (window.MyServerNativeAndroid && typeof window.MyServerNativeAndroid.openLocalFile === 'function') {
          try { return JSON.parse(window.MyServerNativeAndroid.openLocalFile(String(filePath || '')) || '{}'); } catch (_) {}
        }
        return { ok: false, error: 'Unable to open file' };
      },

      saveBase64File(dirPath, fileName, base64Data) {
        if (window.MyServerNativeAndroid && typeof window.MyServerNativeAndroid.saveLocalBase64File === 'function') {
          try {
            return JSON.parse(
              window.MyServerNativeAndroid.saveLocalBase64File(
                String(dirPath || ''),
                String(fileName || ''),
                String(base64Data || '')
              ) || '{}'
            );
          } catch (_) {}
        }
        return { ok: false, error: 'Native local save unavailable' };
      },

      shareFile(filePath) {
        if (window.MyServerNativeAndroid && typeof window.MyServerNativeAndroid.shareLocalFile === 'function') {
          try { return JSON.parse(window.MyServerNativeAndroid.shareLocalFile(String(filePath || '')) || '{}'); } catch (_) {}
        }
        return { ok: false, error: 'Unable to share file' };
      },

      createFolder(parentPath, folderName) {
        if (window.MyServerNativeAndroid && typeof window.MyServerNativeAndroid.createLocalFolder === 'function') {
          try {
            return JSON.parse(window.MyServerNativeAndroid.createLocalFolder(String(parentPath || ''), String(folderName || '')) || '{}');
          } catch (_) {}
        }
        return { ok: false, error: 'Unable to create folder' };
      },

      renameItem(filePath, newName) {
        if (window.MyServerNativeAndroid && typeof window.MyServerNativeAndroid.renameLocalItem === 'function') {
          try {
            return JSON.parse(window.MyServerNativeAndroid.renameLocalItem(String(filePath || ''), String(newName || '')) || '{}');
          } catch (_) {}
        }
        return { ok: false, error: 'Unable to rename item' };
      },

      deleteItem(filePath) {
        if (window.MyServerNativeAndroid && typeof window.MyServerNativeAndroid.deleteLocalItem === 'function') {
          try {
            return JSON.parse(window.MyServerNativeAndroid.deleteLocalItem(String(filePath || '')) || '{}');
          } catch (_) {}
        }
        return { ok: false, error: 'Unable to delete item' };
      },

      uploadToServer(localPath, serverDestPath, serverUrl, authToken) {
        if (window.MyServerNativeAndroid && typeof window.MyServerNativeAndroid.uploadLocalFileToServer === 'function') {
          try {
            return JSON.parse(
              window.MyServerNativeAndroid.uploadLocalFileToServer(
                String(localPath || ''),
                String(serverDestPath || ''),
                String(serverUrl || ''),
                String(authToken || '')
              ) || '{}'
            );
          } catch (_) {}
        }
        return { ok: false, error: 'Native upload unavailable' };
      },

      copyItems(paths, destDir, move) {
        if (window.MyServerNativeAndroid && typeof window.MyServerNativeAndroid.copyLocalItems === 'function') {
          try {
            return JSON.parse(
              window.MyServerNativeAndroid.copyLocalItems(JSON.stringify(paths || []), String(destDir || ''), Boolean(move)) || '{}'
            );
          } catch (_) {}
        }
        return { ok: false, error: 'Copy/Move unavailable' };
      },

      copyItemsAsync(paths, destDir, move) {
        if (window.MyServerNativeAndroid && typeof window.MyServerNativeAndroid.copyLocalItemsAsync === 'function') {
          try {
            return JSON.parse(
              window.MyServerNativeAndroid.copyLocalItemsAsync(JSON.stringify(paths || []), String(destDir || ''), Boolean(move)) || '{}'
            );
          } catch (_) {}
        }
        return this.copyItems(paths, destDir, move);
      },

      duplicateItem(filePath) {
        if (window.MyServerNativeAndroid && typeof window.MyServerNativeAndroid.duplicateLocalItem === 'function') {
          try { return JSON.parse(window.MyServerNativeAndroid.duplicateLocalItem(String(filePath || '')) || '{}'); } catch (_) {}
        }
        return { ok: false, error: 'Duplicate unavailable' };
      },

      compressItems(paths, zipName, destDir) {
        if (window.MyServerNativeAndroid && typeof window.MyServerNativeAndroid.compressLocalItems === 'function') {
          try {
            return JSON.parse(
              window.MyServerNativeAndroid.compressLocalItems(JSON.stringify(paths || []), String(zipName || 'archive.zip'), String(destDir || '')) || '{}'
            );
          } catch (_) {}
        }
        return { ok: false, error: 'Compress unavailable' };
      },

      extractZip(zipPath, destDir) {
        if (window.MyServerNativeAndroid && typeof window.MyServerNativeAndroid.extractLocalZip === 'function') {
          try {
            return JSON.parse(window.MyServerNativeAndroid.extractLocalZip(String(zipPath || ''), String(destDir || '')) || '{}');
          } catch (_) {}
        }
        return { ok: false, error: 'Extract unavailable' };
      },

      getDetails(filePath) {
        if (window.MyServerNativeAndroid && typeof window.MyServerNativeAndroid.getLocalItemDetails === 'function') {
          try { return JSON.parse(window.MyServerNativeAndroid.getLocalItemDetails(String(filePath || '')) || '{}'); } catch (_) {}
        }
        return { ok: false, error: 'Details unavailable' };
      },

      getThumbnail(filePath, maxSize) {
        if (window.MyServerNativeAndroid && typeof window.MyServerNativeAndroid.getLocalThumbnailBase64 === 'function') {
          try { return String(window.MyServerNativeAndroid.getLocalThumbnailBase64(String(filePath || ''), Number(maxSize || 160)) || ''); } catch (_) {}
        }
        return '';
      },

      getThumbnailAsync(filePath, maxSize) {
        if (window.MyServerNativeAndroid && typeof window.MyServerNativeAndroid.getLocalThumbnailAsync === 'function') {
          return new Promise((resolve) => {
            if (!window.__localThumbPending) window.__localThumbPending = Object.create(null);
            if (!window.__onLocalThumbResult) {
              window.__onLocalThumbResult = function (reqId, dataUri) {
                const entry = window.__localThumbPending && window.__localThumbPending[reqId];
                if (!entry) return;
                delete window.__localThumbPending[reqId];
                clearTimeout(entry.timer);
                resolveSafe(entry.resolve, String(dataUri || ''));
              };
            }
            const resolveSafe = (fn, val) => { try { fn(val); } catch (_) {} };
            const reqId = 't_' + Date.now() + '_' + (window.__localAsyncSeq = (window.__localAsyncSeq || 0) + 1);
            const timer = setTimeout(() => {
              if (window.__localThumbPending && window.__localThumbPending[reqId]) {
                delete window.__localThumbPending[reqId];
                resolve('');
              }
            }, 8000);
            window.__localThumbPending[reqId] = { resolve, timer };
            try {
              window.MyServerNativeAndroid.getLocalThumbnailAsync(reqId, String(filePath || ''), Number(maxSize || 160));
            } catch (_) {
              clearTimeout(timer);
              delete window.__localThumbPending[reqId];
              resolve('');
            }
          });
        }
        return Promise.resolve('');
      },

      getAudioMetaAsync(paths) {
        if (window.MyServerNativeAndroid && typeof window.MyServerNativeAndroid.getLocalAudioMetaAsync === 'function') {
          return new Promise((resolve) => {
            if (!window.__localAudioMetaPending) window.__localAudioMetaPending = Object.create(null);
            if (!window.__onLocalAudioMetaResult) {
              window.__onLocalAudioMetaResult = function (reqId, rawJson) {
                const entry = window.__localAudioMetaPending && window.__localAudioMetaPending[reqId];
                if (!entry) return;
                delete window.__localAudioMetaPending[reqId];
                clearTimeout(entry.timer);
                let parsed = { items: {} };
                try { parsed = JSON.parse(rawJson || '{}'); } catch (_) {}
                try { entry.resolve(parsed && parsed.items ? parsed.items : {}); } catch (_) {}
              };
            }
            const reqId = 'am_' + Date.now() + '_' + (window.__localAsyncSeq = (window.__localAsyncSeq || 0) + 1);
            const timer = setTimeout(() => {
              if (window.__localAudioMetaPending && window.__localAudioMetaPending[reqId]) {
                delete window.__localAudioMetaPending[reqId];
                resolve({});
              }
            }, 15000);
            window.__localAudioMetaPending[reqId] = { resolve, timer };
            try {
              window.MyServerNativeAndroid.getLocalAudioMetaAsync(reqId, JSON.stringify(paths || []));
            } catch (_) {
              clearTimeout(timer);
              delete window.__localAudioMetaPending[reqId];
              resolve({});
            }
          });
        }
        return Promise.resolve({});
      },

      uploadPathsToServer(paths, serverDestPath, serverUrl, authToken, deleteSourceAfter) {
        if (window.MyServerNativeAndroid && typeof window.MyServerNativeAndroid.uploadLocalPathsToServer === 'function') {
          try {
            return JSON.parse(
              window.MyServerNativeAndroid.uploadLocalPathsToServer(
                JSON.stringify(paths || []),
                String(serverDestPath || ''),
                String(serverUrl || ''),
                String(authToken || ''),
                Boolean(deleteSourceAfter)
              ) || '{}'
            );
          } catch (_) {}
        }
        return { ok: false, error: 'Batch upload unavailable' };
      },

      downloadServerPaths(items, localDestDir, serverUrl, authToken) {
        if (window.MyServerNativeAndroid && typeof window.MyServerNativeAndroid.downloadServerPathsToLocal === 'function') {
          try {
            return JSON.parse(
              window.MyServerNativeAndroid.downloadServerPathsToLocal(
                JSON.stringify(items || []),
                String(localDestDir || ''),
                String(serverUrl || ''),
                String(authToken || '')
              ) || '{}'
            );
          } catch (_) {}
        }
        return { ok: false, error: 'Download to phone unavailable' };
      },

      cancelTransfer() {
        if (window.MyServerNativeAndroid && typeof window.MyServerNativeAndroid.cancelClipboardTransfer === 'function') {
          try {
            return JSON.parse(window.MyServerNativeAndroid.cancelClipboardTransfer() || '{}');
          } catch (_) {}
        }
        return { ok: false };
      },

      relayToDesktop(localPath, mode, deviceId, targetUsername, serverUrl, authToken) {
        if (window.MyServerNativeAndroid && typeof window.MyServerNativeAndroid.relayLocalItemToDesktop === 'function') {
          try {
            return JSON.parse(
              window.MyServerNativeAndroid.relayLocalItemToDesktop(
                String(localPath || ''),
                String(mode || 'share'),
                String(deviceId || ''),
                String(targetUsername || ''),
                String(serverUrl || ''),
                String(authToken || '')
              ) || '{}'
            );
          } catch (_) {}
        }
        return { ok: false, error: 'Desktop relay unavailable' };
      },
    },
  };
})();
