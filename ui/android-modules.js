/**
 * MyServer Android UI Modules
 *
 * Implements:
 * 1. First-Run & Add-Server Setup Wizard (IP / Domain + Connection Test + Syncthing Step)
 * 2. Multi-Server Switcher & Server Manager Modal
 * 3. Native Syncthing View (Daemon lifecycle, Device ID + QR, Folders CRUD, Devices CRUD)
 */
(function () {
  const ANDROID_I18N = {
    en: {
      navSyncthing: 'Syncthing',
      navSettings: 'Settings',
      settingsAppearanceTitle: 'Appearance & Connection',
      settingsAppearanceSub: 'Theme, language, saved servers, and mesh VPN.',
      settingsClipTitle: 'Clipboard Sync',
      settingsClipSub: 'Sync copied text and screenshots between this phone and your desktop.',
      clipSendText: 'Send copied text',
      clipSendTextSub: 'Push text you copy on this phone to your desktop clipboard.',
      clipReceiveText: 'Receive copied text',
      clipReceiveTextSub: "Copy text from your desktop into this phone's clipboard.",
      clipSendImage: 'Send screenshots',
      clipSendImageSub: 'Send new screenshots from this phone to your desktop clipboard.',
      clipReceiveImage: 'Receive screenshots',
      clipReceiveImageSub: 'Save desktop screenshots to Pictures/MyServer with a notification.',
      clipAutoDelete: 'Auto-delete received screenshots',
      clipAutoDeleteSub: 'Deletes only screenshots saved by MyServer in Pictures/MyServer. Never touches your other photos.',
      settingsUpdateTitle: 'App Updates',
      serverSwitcherTitle: 'Switch or manage servers',
      noServerSelected: 'No server configured',
      activeServerLabel: 'Connected Server',
      switchServerBtn: 'Switch Server',
      manageServersTitle: 'Manage Servers',
      addServerBtn: 'Add Server',
      setupWizardTitle: 'Connect to MyServer',
      setupWizardSub: 'Enter the local IP address or domain name of your MyServer backend.',
      step1Label: 'Server Address',
      step2Label: 'Native Syncthing',
      step3Label: 'Ready',
      serverNameLabel: 'Server Name',
      serverAddrLabel: 'IP Address or Domain',
      serverPortLabel: 'Port (optional)',
      useHttpsLabel: 'Use HTTPS (TLS)',
      testConnBtn: 'Test Connection',
      testingConn: 'Testing connection...',
      connOkPrefix: 'Connected',
      nextBtn: 'Next',
      backBtn: 'Back',
      saveConnectBtn: 'Save & Connect',
      cancelBtn: 'Cancel',
      syncStepTitle: 'Native Syncthing on Android',
      syncStepSub: 'Sync folders directly between this Android device and your MyServer server over LAN or WAN.',
      syncAutoStartLabel: 'Start native Syncthing daemon after setup',
      readyTitle: 'Server Profile Ready',
      readySub: 'Review your server connection below, then save to open the sign-in screen.',
      syncTitle: 'Native Syncthing',
      syncRunning: 'Running',
      syncStopped: 'Stopped',
      syncStart: 'Start Daemon',
      syncStop: 'Stop Daemon',
      syncRestart: 'Restart',
      syncDeviceIdLabel: 'This Device ID',
      syncCopyId: 'Copy ID',
      syncShowQr: 'Show QR',
      syncCopied: 'Device ID copied',
      syncFoldersTitle: 'Synced Folders',
      syncAddFolder: 'Add Folder',
      syncDevicesTitle: 'Remote Devices',
      syncAddDevice: 'Add Device',
      syncRescan: 'Rescan',
      syncPause: 'Pause',
      syncResume: 'Resume',
      syncRemove: 'Remove',
      syncEmptyFoldersTitle: 'No synced folders yet',
      syncEmptyFoldersDesc: 'Add a local Android folder such as DCIM or Documents to start syncing with your server.',
      syncEmptyDevicesTitle: 'No remote devices paired',
      syncEmptyDevicesDesc: 'Add your MyServer or desktop Device ID to share folders directly.',
      syncLoading: 'Loading Syncthing status...',
      syncDownload: 'Download',
      syncUpload: 'Upload',
      activeBadge: 'Active',
      switchBtn: 'Switch',
      deleteBtn: 'Delete',
      noServersEmpty: 'No servers saved yet. Add your first MyServer IP or domain to continue.',
    },
    id: {
      navSyncthing: 'Syncthing',
      navSettings: 'Pengaturan',
      settingsAppearanceTitle: 'Tampilan & Koneksi',
      settingsAppearanceSub: 'Tema, bahasa, daftar server, dan mesh VPN.',
      settingsClipTitle: 'Sinkronisasi Clipboard',
      settingsClipSub: 'Sinkronkan teks dan screenshot antara HP ini dan desktop.',
      clipSendText: 'Kirim teks yang disalin',
      clipSendTextSub: 'Kirim teks dari HP ini ke clipboard desktop.',
      clipReceiveText: 'Terima teks dari desktop',
      clipReceiveTextSub: 'Salin teks dari desktop ke clipboard HP ini.',
      clipSendImage: 'Kirim screenshot',
      clipSendImageSub: 'Kirim screenshot baru dari HP ini ke clipboard desktop.',
      clipReceiveImage: 'Terima screenshot',
      clipReceiveImageSub: 'Simpan screenshot dari desktop ke Pictures/MyServer dengan notifikasi.',
      clipAutoDelete: 'Hapus otomatis screenshot diterima',
      clipAutoDeleteSub: 'Hanya menghapus screenshot dari MyServer di Pictures/MyServer. Tidak menyentuh foto lain.',
      settingsUpdateTitle: 'Pembaruan Aplikasi',
      serverSwitcherTitle: 'Ganti atau kelola server',
      noServerSelected: 'Belum ada server',
      activeServerLabel: 'Server Aktif',
      switchServerBtn: 'Ganti Server',
      manageServersTitle: 'Kelola Server',
      addServerBtn: 'Tambah Server',
      setupWizardTitle: 'Hubungkan ke MyServer',
      setupWizardSub: 'Masukkan alamat IP lokal atau domain dari MyServer Backend Anda.',
      step1Label: 'Alamat Server',
      step2Label: 'Syncthing Native',
      step3Label: 'Siap',
      serverNameLabel: 'Nama Server',
      serverAddrLabel: 'Alamat IP atau Domain',
      serverPortLabel: 'Port (opsional)',
      useHttpsLabel: 'Gunakan HTTPS (TLS)',
      testConnBtn: 'Uji Koneksi',
      testingConn: 'Menguji koneksi...',
      connOkPrefix: 'Terhubung',
      nextBtn: 'Lanjut',
      backBtn: 'Kembali',
      saveConnectBtn: 'Simpan & Hubungkan',
      cancelBtn: 'Batal',
      syncStepTitle: 'Syncthing Native di Android',
      syncStepSub: 'Sinkronisasi folder langsung antara perangkat Android ini dan server MyServer melalui LAN atau WAN.',
      syncAutoStartLabel: 'Jalankan daemon Syncthing native setelah setup',
      readyTitle: 'Profil Server Siap',
      readySub: 'Periksa ringkasan koneksi server di bawah ini, lalu simpan untuk masuk ke akun Anda.',
      syncTitle: 'Syncthing Native',
      syncRunning: 'Berjalan',
      syncStopped: 'Berhenti',
      syncStart: 'Jalankan Daemon',
      syncStop: 'Hentikan Daemon',
      syncRestart: 'Mulai Ulang',
      syncDeviceIdLabel: 'ID Perangkat Ini',
      syncCopyId: 'Salin ID',
      syncShowQr: 'Tampilkan QR',
      syncCopied: 'ID Perangkat disalin',
      syncFoldersTitle: 'Folder Tersinkron',
      syncAddFolder: 'Tambah Folder',
      syncDevicesTitle: 'Perangkat Jarak Jauh',
      syncAddDevice: 'Tambah Perangkat',
      syncRescan: 'Pindai Ulang',
      syncPause: 'Jeda',
      syncResume: 'Lanjutkan',
      syncRemove: 'Hapus',
      syncEmptyFoldersTitle: 'Belum ada folder sinkronisasi',
      syncEmptyFoldersDesc: 'Tambahkan folder lokal Android seperti DCIM atau Documents untuk mulai sinkronisasi dengan server.',
      syncEmptyDevicesTitle: 'Belum ada perangkat terhubung',
      syncEmptyDevicesDesc: 'Tambahkan Device ID server MyServer atau PC Anda untuk berbagi folder langsung.',
      syncLoading: 'Memuat status Syncthing...',
      syncDownload: 'Unduh',
      syncUpload: 'Unggah',
      activeBadge: 'Aktif',
      switchBtn: 'Pilih',
      deleteBtn: 'Hapus',
      noServersEmpty: 'Belum ada server tersimpan. Tambahkan IP atau domain MyServer pertama Anda.',
    },
  };

  function at(key) {
    const lang = (typeof currentLang !== 'undefined' && currentLang === 'id') ? 'id' : 'en';
    return (ANDROID_I18N[lang] && ANDROID_I18N[lang][key]) || ANDROID_I18N.en[key] || key;
  }

  function formatSpeed(bps) {
    const n = Number(bps) || 0;
    if (n < 1024) return `${Math.round(n)} B/s`;
    if (n < 1024 * 1024) return `${(n / 1024).toFixed(1)} KB/s`;
    return `${(n / (1024 * 1024)).toFixed(2)} MB/s`;
  }

  function escapeHtml(str) {
    return String(str == null ? '' : str)
      .replace(/&/g, '&amp;')
      .replace(/</g, '&lt;')
      .replace(/>/g, '&gt;')
      .replace(/"/g, '&quot;');
  }

  function notify(msg, type) {
    if (typeof showToast === 'function') {
      showToast(msg, type || 'info');
    }
  }

  const androidState = {
    proxyBaseUrl: window.location.origin,
    servers: [],
    activeServerId: null,
    wizardStep: 1,
    wizardCanCancel: false,
    wizardProbe: null,
    syncthingState: null,
    syncthingPollTimer: null,
    lastFocusedTrigger: null,
  };

  function getActiveServer() {
    if (!androidState.servers.length) return null;
    return androidState.servers.find((s) => s.id === androidState.activeServerId) || androidState.servers[0];
  }

  function updateServerIndicators() {
    const active = getActiveServer();
    window.__MYSERVER_ACTIVE_SERVER_URL__ = active && active.base_url
      ? String(active.base_url).replace(/\/+$/, '')
      : '';
    const sbName = document.getElementById('sbServerName');
    const sbUrl = document.getElementById('sbServerUrl');
    const sbDot = document.getElementById('sbServerDot');
    const authHost = document.getElementById('authActiveServerHost');
    const authLabel = document.getElementById('authActiveServerLabel');

    if (sbName) sbName.textContent = active ? active.name : at('noServerSelected');
    if (sbUrl) sbUrl.textContent = active ? active.base_url.replace(/^https?:\/\//, '') : 'Setup required';
    if (sbDot) sbDot.classList.toggle('is-offline', !active);
    if (authLabel) authLabel.textContent = active ? `${at('activeServerLabel')}: ${active.name}` : at('noServerSelected');
    if (authHost) authHost.textContent = active ? active.base_url : '---';
  }

  function applyAndroidTranslations() {
    const map = [
      ['lblNavSyncthing', 'navSyncthing'],
      ['lblNavSettings', 'navSettings'],
      ['lblSettingsPageTitle', 'navSettings'],
      ['lblSettingsAppearanceTitle', 'settingsAppearanceTitle'],
      ['lblSettingsAppearanceSub', 'settingsAppearanceSub'],
      ['lblSettingsClipTitle', 'settingsClipTitle'],
      ['lblSettingsClipSub', 'settingsClipSub'],
      ['lblClipSendText', 'clipSendText'],
      ['lblClipSendTextSub', 'clipSendTextSub'],
      ['lblClipReceiveText', 'clipReceiveText'],
      ['lblClipReceiveTextSub', 'clipReceiveTextSub'],
      ['lblClipSendImage', 'clipSendImage'],
      ['lblClipSendImageSub', 'clipSendImageSub'],
      ['lblClipReceiveImage', 'clipReceiveImage'],
      ['lblClipReceiveImageSub', 'clipReceiveImageSub'],
      ['lblClipAutoDelete', 'clipAutoDelete'],
      ['lblClipAutoDeleteSub', 'clipAutoDeleteSub'],
      ['lblSettingsUpdateTitle', 'settingsUpdateTitle'],
      ['btnAuthSwitchServer', 'switchServerBtn'],
      ['lblServerManagerTitle', 'manageServersTitle'],
      ['btnOpenWizardFromManager', 'addServerBtn'],
      ['lblWizardTitle', 'setupWizardTitle'],
      ['lblWizardSub', 'setupWizardSub'],
      ['lblWizStep1', 'step1Label'],
      ['lblWizStep2', 'step2Label'],
      ['lblWizStep3', 'step3Label'],
      ['lblWizServerName', 'serverNameLabel'],
      ['lblWizServerAddr', 'serverAddrLabel'],
      ['lblWizServerPort', 'serverPortLabel'],
      ['lblWizUseHttps', 'useHttpsLabel'],
      ['btnWizTestConn', 'testConnBtn'],
      ['btnWizNext1', 'nextBtn'],
      ['btnWizBack2', 'backBtn'],
      ['btnWizNext2', 'nextBtn'],
      ['btnWizBack3', 'backBtn'],
      ['btnWizSave', 'saveConnectBtn'],
      ['btnWizCancel', 'cancelBtn'],
      ['lblWizSyncTitle', 'syncStepTitle'],
      ['lblWizSyncSub', 'syncStepSub'],
      ['lblWizAutoStartSync', 'syncAutoStartLabel'],
      ['lblWizReadyTitle', 'readyTitle'],
      ['lblWizReadySub', 'readySub'],
      ['lblSyncPageTitle', 'syncTitle'],
      ['lblSyncDeviceId', 'syncDeviceIdLabel'],
      ['btnSyncCopyId', 'syncCopyId'],
      ['btnSyncShowQr', 'syncShowQr'],
      ['lblSyncFoldersTitle', 'syncFoldersTitle'],
      ['btnSyncAddFolder', 'syncAddFolder'],
      ['lblSyncDevicesTitle', 'syncDevicesTitle'],
      ['btnSyncAddDevice', 'syncAddDevice'],
    ];
    map.forEach(([id, key]) => {
      const el = document.getElementById(id);
      if (el) el.textContent = at(key);
    });
    updateServerIndicators();
    if (androidState.syncthingState) {
      renderSyncthingState(androidState.syncthingState);
    }
  }

  // ---------------- Setup Wizard ----------------
  function setWizardStep(step) {
    androidState.wizardStep = step;
    [1, 2, 3].forEach((n) => {
      const panel = document.getElementById(`wizardStepPanel${n}`);
      const pill = document.getElementById(`wizardStepPill${n}`);
      if (panel) panel.classList.toggle('active', n === step);
      if (pill) {
        pill.classList.toggle('is-active', n === step);
        pill.classList.toggle('is-done', n < step);
      }
    });
    if (step === 3) {
      const nameVal = (document.getElementById('wizServerName')?.value || '').trim();
      const addrVal = (document.getElementById('wizServerAddr')?.value || '').trim();
      const normalized = (androidState.wizardProbe && androidState.wizardProbe.normalized_url) || addrVal;
      const sumEl = document.getElementById('wizardSummaryBox');
      if (sumEl) {
        sumEl.innerHTML = `
          <div style="display:flex;justify-content:space-between;gap:8px;"><span class="t-meta">${escapeHtml(at('serverNameLabel'))}</span><span class="t-body-strong">${escapeHtml(nameVal || normalized)}</span></div>
          <div style="display:flex;justify-content:space-between;gap:8px;"><span class="t-meta">${escapeHtml(at('serverAddrLabel'))}</span><span class="mono" style="font-size:12px;">${escapeHtml(normalized)}</span></div>
        `;
      }
    }
  }

  function openSetupWizard(canCancel = false) {
    androidState.lastFocusedTrigger = document.activeElement;
    androidState.wizardCanCancel = canCancel;
    androidState.wizardProbe = null;
    const cancelBtn = document.getElementById('btnWizCancel');
    if (cancelBtn) cancelBtn.style.display = canCancel ? 'inline-flex' : 'none';
    const probeBox = document.getElementById('wizardProbeBox');
    if (probeBox) {
      probeBox.classList.remove('visible', 'is-ok', 'is-err');
      probeBox.textContent = '';
    }
    const nameIn = document.getElementById('wizServerName');
    const addrIn = document.getElementById('wizServerAddr');
    const portIn = document.getElementById('wizServerPort');
    if (nameIn) nameIn.value = '';
    if (addrIn) addrIn.value = '';
    if (portIn) portIn.value = '';
    setWizardStep(1);
    const overlay = document.getElementById('setupWizardOverlay');
    if (overlay) overlay.classList.add('active');
    if (addrIn) setTimeout(() => addrIn.focus(), 40);
  }

  function closeSetupWizard() {
    const overlay = document.getElementById('setupWizardOverlay');
    if (overlay) overlay.classList.remove('active');
    if (androidState.lastFocusedTrigger && typeof androidState.lastFocusedTrigger.focus === 'function') {
      androidState.lastFocusedTrigger.focus();
    }
  }

  async function runWizardConnectionTest() {
    const addr = (document.getElementById('wizServerAddr')?.value || '').trim();
    const portRaw = (document.getElementById('wizServerPort')?.value || '').trim();
    const useHttps = Boolean(document.getElementById('wizUseHttps')?.checked);
    const probeBox = document.getElementById('wizardProbeBox');
    const btn = document.getElementById('btnWizTestConn');

    if (!addr) {
      if (probeBox) {
        probeBox.className = 'wizard-probe-box visible is-err';
        probeBox.textContent = 'Enter a server IP address or domain first.';
      }
      return;
    }

    if (btn) btn.disabled = true;
    if (probeBox) {
      probeBox.className = 'wizard-probe-box visible';
      probeBox.textContent = at('testingConn');
    }

    try {
      const port = portRaw ? Number(portRaw) : null;
      const res = await window.MyServerAndroidBridge.testConnection({
        address: addr,
        use_https: useHttps ? true : null,
        port: Number.isFinite(port) && port > 0 ? port : null,
      });
      androidState.wizardProbe = res;
      if (res.ok) {
        const ver = res.server_version ? `v${res.server_version}` : 'MyServer';
        const lat = res.latency_ms != null ? `${res.latency_ms} ms` : '';
        if (probeBox) {
          probeBox.className = 'wizard-probe-box visible is-ok';
          probeBox.innerHTML = `<span class="t-body-strong">${escapeHtml(at('connOkPrefix'))}: ${escapeHtml(res.normalized_url)}</span><span class="t-meta mono">${escapeHtml(ver)}${lat ? ' | ' + escapeHtml(lat) : ''}</span>`;
        }
      } else if (probeBox) {
        probeBox.className = 'wizard-probe-box visible is-err';
        probeBox.textContent = res.error || 'Could not reach server.';
      }
    } catch (err) {
      if (probeBox) {
        probeBox.className = 'wizard-probe-box visible is-err';
        probeBox.textContent = err.message || 'Connection test failed.';
      }
    } finally {
      if (btn) btn.disabled = false;
    }
  }

  async function submitWizardSave() {
    const name = (document.getElementById('wizServerName')?.value || '').trim();
    const address = (document.getElementById('wizServerAddr')?.value || '').trim();
    const portRaw = (document.getElementById('wizServerPort')?.value || '').trim();
    const useHttps = Boolean(document.getElementById('wizUseHttps')?.checked);
    const autoStartSync = Boolean(document.getElementById('wizAutoStartSync')?.checked);
    const saveBtn = document.getElementById('btnWizSave');

    if (!address) {
      setWizardStep(1);
      return;
    }

    if (saveBtn) saveBtn.disabled = true;
    try {
      const prevId = androidState.activeServerId;
      if (prevId) window.MyServerAndroidBridge.stashSessionForServer(prevId);

      const port = portRaw ? Number(portRaw) : null;
      const saved = await window.MyServerAndroidBridge.saveServer({
        name: name || address,
        address: (androidState.wizardProbe && androidState.wizardProbe.ok && androidState.wizardProbe.normalized_url) || address,
        use_https: useHttps ? true : null,
        port: Number.isFinite(port) && port > 0 ? port : null,
        set_active: true,
      });

      const list = await window.MyServerAndroidBridge.listServers();
      androidState.servers = list.servers || [];
      androidState.activeServerId = list.active_server_id || saved.id;
      const restored = window.MyServerAndroidBridge.restoreSessionForServer(androidState.activeServerId);
      if (typeof authToken !== 'undefined') authToken = restored.token || '';
      const remEl = document.getElementById('loginRememberServer');
      if (remEl) remEl.checked = restored.remember !== false;
      updateServerIndicators();

      if (autoStartSync) {
        window.MyServerAndroidBridge.syncthingStart().catch(() => {});
      }

      closeSetupWizard();
      notify(`Connected to ${saved.name}`, 'ok');
      if (typeof checkAuthOnLoad === 'function') {
        checkAuthOnLoad();
      }
    } catch (err) {
      notify(err.message || 'Failed to save server.', 'error');
    } finally {
      if (saveBtn) saveBtn.disabled = false;
    }
  }

  // ---------------- Multi-Server Manager ----------------
  function switchServerModalTab(tab) {
    const isEt = tab === 'easytier';
    const btnSrv = document.getElementById('btnSrvTabServers');
    const btnEt = document.getElementById('btnSrvTabEasyTier');
    const pnlSrv = document.getElementById('serverTabPanelServers');
    const pnlEt = document.getElementById('serverTabPanelEasyTier');
    const addBtn = document.getElementById('btnOpenWizardFromManager');
    if (btnSrv) {
      btnSrv.classList.toggle('is-active', !isEt);
      btnSrv.setAttribute('aria-selected', String(!isEt));
    }
    if (btnEt) {
      btnEt.classList.toggle('is-active', isEt);
      btnEt.setAttribute('aria-selected', String(isEt));
    }
    if (pnlSrv) pnlSrv.classList.toggle('is-active', !isEt);
    if (pnlEt) pnlEt.classList.toggle('is-active', isEt);
    if (addBtn) addBtn.style.display = isEt ? 'none' : 'inline-flex';
  }

  async function openServerManagerModal(initialTab) {
    androidState.lastFocusedTrigger = document.activeElement;
    if (typeof closeMobileDrawer === 'function') closeMobileDrawer();
    switchServerModalTab(initialTab === 'easytier' ? 'easytier' : 'servers');
    const modal = document.getElementById('serverManagerModal');
    if (modal) modal.classList.add('active');
    await Promise.all([refreshServerManagerList(), refreshEasyTierState()]);
  }

  function closeServerManagerModal() {
    const modal = document.getElementById('serverManagerModal');
    if (modal) modal.classList.remove('active');
    if (androidState.lastFocusedTrigger && typeof androidState.lastFocusedTrigger.focus === 'function') {
      androidState.lastFocusedTrigger.focus();
    }
  }

  async function refreshServerManagerList() {
    const container = document.getElementById('serverManagerList');
    if (!container) return;
    try {
      const store = await window.MyServerAndroidBridge.listServers();
      androidState.servers = store.servers || [];
      androidState.activeServerId = store.active_server_id || null;
      updateServerIndicators();

      if (!androidState.servers.length) {
        container.innerHTML = `<div class="sync-empty-box"><span class="t-body">${escapeHtml(at('noServersEmpty'))}</span></div>`;
        return;
      }

      container.innerHTML = androidState.servers
        .map((srv) => {
          const isActive = srv.id === androidState.activeServerId;
          const latChip = srv.last_latency_ms != null ? `<span class="chip tabular-nums">${srv.last_latency_ms} ms</span>` : '';
          const activeChip = isActive ? `<span class="chip" style="background:var(--ok-bg);border-color:var(--ok-border);color:var(--ok-ink);">${escapeHtml(at('activeBadge'))}</span>` : '';
          return `
            <div class="server-item ${isActive ? 'is-active' : ''}">
              <div class="server-item-main">
                <div class="server-item-head">
                  <span class="t-body-strong truncate">${escapeHtml(srv.name)}</span>
                  ${activeChip}
                  ${latChip}
                </div>
                <span class="sync-row-path">${escapeHtml(srv.base_url)}</span>
              </div>
              <div class="server-item-actions">
                ${isActive ? '' : `<button type="button" class="btn btn-primary btn-sm" onclick="window.MyServerAndroidUI.switchServer('${escapeHtml(srv.id)}')">${escapeHtml(at('switchBtn'))}</button>`}
                <button type="button" class="btn btn-sec btn-sm" onclick="window.MyServerAndroidUI.deleteServer('${escapeHtml(srv.id)}')">${escapeHtml(at('deleteBtn'))}</button>
              </div>
            </div>
          `;
        })
        .join('');
    } catch (err) {
      container.innerHTML = `<div class="alert-inline visible">${escapeHtml(err.message || 'Failed to load servers.')}</div>`;
    }
  }

  async function switchServer(serverId) {
    try {
      if (androidState.activeServerId) {
        const remEl = document.getElementById('loginRememberServer');
        window.MyServerAndroidBridge.stashSessionForServer(
          androidState.activeServerId,
          remEl ? Boolean(remEl.checked) : undefined
        );
      }
      const activated = await window.MyServerAndroidBridge.setActiveServer(serverId);
      androidState.activeServerId = activated.id;
      const restored = window.MyServerAndroidBridge.restoreSessionForServer(activated.id);
      if (typeof authToken !== 'undefined') authToken = restored.token || '';
      const remEl = document.getElementById('loginRememberServer');
      if (remEl) remEl.checked = restored.remember !== false;
      updateServerIndicators();
      closeServerManagerModal();
      notify(`Switched to ${activated.name}`, 'ok');
      if (typeof checkAuthOnLoad === 'function') {
        checkAuthOnLoad();
      }
    } catch (err) {
      notify(err.message || 'Failed to switch server.', 'error');
    }
  }

  async function deleteServer(serverId) {
    try {
      const store = await window.MyServerAndroidBridge.deleteServer(serverId);
      androidState.servers = store.servers || [];
      androidState.activeServerId = store.active_server_id || null;
      updateServerIndicators();
      await refreshServerManagerList();
      if (!androidState.servers.length) {
        closeServerManagerModal();
        openSetupWizard(false);
      }
    } catch (err) {
      notify(err.message || 'Failed to remove server.', 'error');
    }
  }

  async function refreshEasyTierState() {
    try {
      const saved = JSON.parse(localStorage.getItem('myserver_easytier_cfg_v1') || '{}');
      const nameEl = document.getElementById('etNetworkNameInput');
      const secEl = document.getElementById('etNetworkSecretInput');
      if (nameEl && !nameEl.value && saved.network_name) nameEl.value = saved.network_name;
      if (secEl && !secEl.value && saved.network_secret) secEl.value = saved.network_secret;

      const st = await window.MyServerAndroidBridge.easytierGetState();
      const badge = document.getElementById('easyTierStatusBadge');
      const errBox = document.getElementById('easyTierErrorBox');
      const btnOn = document.getElementById('btnEtConnect');
      const btnOff = document.getElementById('btnEtDisconnect');
      const logsEl = document.getElementById('easyTierLogsOutput');
      if (badge) badge.textContent = st.running ? `Running (${st.network_name || 'mesh'})` : (st.binary_found ? 'Stopped' : 'Binary missing');
      if (btnOn) btnOn.style.display = st.running ? 'none' : 'inline-flex';
      if (btnOff) btnOff.style.display = st.running ? 'inline-flex' : 'none';
      if (errBox) {
        if (st.error) { errBox.textContent = st.error; errBox.classList.add('visible'); }
        else { errBox.classList.remove('visible'); }
      }
      if (logsEl) {
        const lines = Array.isArray(st.last_logs) ? st.last_logs : [];
        logsEl.textContent = lines.length ? lines.join('\n') : (st.running ? 'EasyTier running on socks5h://127.0.0.1:10808' : 'EasyTier idle.');
      }
    } catch (_) {}
  }

  async function startEasyTierMesh() {
    const network_name = (document.getElementById('etNetworkNameInput')?.value || '').trim();
    const network_secret = (document.getElementById('etNetworkSecretInput')?.value || '').trim();
    if (!network_name) { notify('Enter Network Name / Remote ID first.', 'warn'); return; }
    try {
      localStorage.setItem('myserver_easytier_cfg_v1', JSON.stringify({ network_name, network_secret }));
      await window.MyServerAndroidBridge.easytierStart({
        network_name,
        network_secret: network_secret || null,
        custom_peer: null,
      });
      notify('EasyTier mesh started', 'ok');
      await refreshEasyTierState();
    } catch (err) {
      notify(err.message || 'Failed to start EasyTier.', 'error');
      await refreshEasyTierState();
    }
  }

  async function stopEasyTierMesh() {
    try {
      await window.MyServerAndroidBridge.easytierStop();
      notify('EasyTier mesh stopped', 'info');
      await refreshEasyTierState();
    } catch (err) {
      notify(err.message || 'Failed to stop EasyTier.', 'error');
    }
  }

  // ---------------- Native Syncthing View ----------------
  function stopSyncthingPolling() {
    if (androidState.syncthingPollTimer) {
      clearInterval(androidState.syncthingPollTimer);
      androidState.syncthingPollTimer = null;
    }
  }

  async function openSyncthingView() {
    if (typeof closeMobileDrawer === 'function') closeMobileDrawer();
    if (typeof setActiveView === 'function') setActiveView('syncthing');
    await loadSyncthingState(true);
    stopSyncthingPolling();
    androidState.syncthingPollTimer = setInterval(() => {
      if (typeof activeView !== 'undefined' && activeView !== 'syncthing') {
        stopSyncthingPolling();
        return;
      }
      loadSyncthingState(false);
    }, 4000);
  }

  async function loadSyncthingState(showLoading) {
    const errEl = document.getElementById('syncErrorBanner');
    const loadingEl = document.getElementById('syncLoadingState');
    if (showLoading && loadingEl) loadingEl.style.display = 'flex';
    if (errEl) errEl.classList.remove('visible');

    try {
      const st = await window.MyServerAndroidBridge.syncthingGetState();
      androidState.syncthingState = st;
      renderSyncthingState(st);
    } catch (err) {
      if (errEl) {
        errEl.textContent = err.message || 'Could not load native Syncthing status.';
        errEl.classList.add('visible');
      }
    } finally {
      if (loadingEl) loadingEl.style.display = 'none';
    }
  }

  function renderSyncthingState(st) {
    const badge = document.getElementById('syncStatusBadge');
    const verEl = document.getElementById('syncVersionChip');
    const idEl = document.getElementById('syncDeviceIdValue');
    const inEl = document.getElementById('syncSpeedIn');
    const outEl = document.getElementById('syncSpeedOut');
    const startBtn = document.getElementById('btnSyncStart');
    const stopBtn = document.getElementById('btnSyncStop');
    const restartBtn = document.getElementById('btnSyncRestart');
    const errEl = document.getElementById('syncErrorBanner');

    if (badge) {
      badge.className = `sync-status-badge ${st.running ? 'is-running' : 'is-stopped'}`;
      badge.innerHTML = `<span class="sync-status-dot" aria-hidden="true"></span><span>${escapeHtml(st.running ? at('syncRunning') : at('syncStopped'))}</span>`;
    }
    if (verEl) verEl.textContent = st.version ? st.version : (st.binary_found ? 'Native binary ready' : 'Binary missing');
    if (idEl) idEl.textContent = st.device_id || 'Start daemon to generate Device ID';
    if (inEl) inEl.textContent = `${at('syncDownload')}: ${formatSpeed(st.in_bps)}`;
    if (outEl) outEl.textContent = `${at('syncUpload')}: ${formatSpeed(st.out_bps)}`;

    if (startBtn) startBtn.style.display = st.running ? 'none' : 'inline-flex';
    if (stopBtn) stopBtn.style.display = st.running ? 'inline-flex' : 'none';
    if (restartBtn) restartBtn.style.display = st.running ? 'inline-flex' : 'none';

    if (errEl) {
      if (st.error) {
        errEl.textContent = st.error;
        errEl.classList.add('visible');
      } else {
        errEl.classList.remove('visible');
      }
    }

    const logBox = document.getElementById('syncLogsOutput');
    if (logBox) {
      const lines = Array.isArray(st.last_logs) ? st.last_logs : [];
      logBox.textContent = lines.length ? lines.join('\n') : 'No daemon logs yet.';
    }

    if (st.options) {
      const o = st.options;
      if (document.getElementById('syncOptRecvKbps')) document.getElementById('syncOptRecvKbps').value = o.max_recv_kbps || 0;
      if (document.getElementById('syncOptSendKbps')) document.getElementById('syncOptSendKbps').value = o.max_send_kbps || 0;
      if (document.getElementById('syncOptRelays')) document.getElementById('syncOptRelays').checked = Boolean(o.relays_enabled);
      if (document.getElementById('syncOptGlobalDisc')) document.getElementById('syncOptGlobalDisc').checked = Boolean(o.global_announce_enabled);
      if (document.getElementById('syncOptLocalDisc')) document.getElementById('syncOptLocalDisc').checked = Boolean(o.local_announce_enabled);
      if (document.getElementById('syncOptNat')) document.getElementById('syncOptNat').checked = Boolean(o.nat_enabled);
    }

    const foldersWrap = document.getElementById('syncFoldersList');
    if (foldersWrap) {
      if (!st.folders || !st.folders.length) {
        foldersWrap.innerHTML = `
          <div class="sync-empty-box">
            <span class="t-body-strong">${escapeHtml(at('syncEmptyFoldersTitle'))}</span>
            <span class="t-meta">${escapeHtml(at('syncEmptyFoldersDesc'))}</span>
            <button type="button" class="btn btn-primary btn-sm" onclick="window.MyServerAndroidUI.openAddSyncFolderModal()">${escapeHtml(at('syncAddFolder'))}</button>
          </div>
        `;
      } else {
        foldersWrap.innerHTML = st.folders
          .map((f) => {
            const pct = Math.round(Number(f.completion_pct) || 0);
            const nextPause = !f.paused;
            return `
              <div class="sync-row-card">
                <div class="sync-row-head">
                  <div class="sync-row-meta">
                    <span class="t-body-strong truncate">${escapeHtml(f.label)}</span>
                    <span class="sync-row-path">${escapeHtml(f.path)}</span>
                  </div>
                  <span class="chip tabular-nums">${escapeHtml(f.state)} (${pct}%)</span>
                </div>
                <div class="sync-progress-track" role="progressbar" aria-valuenow="${pct}" aria-valuemin="0" aria-valuemax="100">
                  <div class="sync-progress-fill" style="width:${pct}%"></div>
                </div>
                <div style="display:flex;justify-content:space-between;align-items:center;gap:8px;flex-wrap:wrap;">
                  <span class="t-meta tabular-nums">${f.local_files}/${f.global_files} files</span>
                  <div class="sync-row-actions">
                    <button type="button" class="btn btn-sec btn-sm" onclick="window.MyServerAndroidUI.rescanFolder('${escapeHtml(f.id)}')">${escapeHtml(at('syncRescan'))}</button>
                    <button type="button" class="btn btn-sec btn-sm" onclick="window.MyServerAndroidUI.toggleFolderPause('${escapeHtml(f.id)}', ${nextPause})">${escapeHtml(f.paused ? at('syncResume') : at('syncPause'))}</button>
                    <button type="button" class="btn btn-sec btn-sm" onclick="window.MyServerAndroidUI.removeFolder('${escapeHtml(f.id)}')">${escapeHtml(at('syncRemove'))}</button>
                  </div>
                </div>
              </div>
            `;
          })
          .join('');
      }
    }

    const devicesWrap = document.getElementById('syncDevicesList');
    if (devicesWrap) {
      if (!st.devices || !st.devices.length) {
        devicesWrap.innerHTML = `
          <div class="sync-empty-box">
            <span class="t-body-strong">${escapeHtml(at('syncEmptyDevicesTitle'))}</span>
            <span class="t-meta">${escapeHtml(at('syncEmptyDevicesDesc'))}</span>
            <button type="button" class="btn btn-sec btn-sm" onclick="window.MyServerAndroidUI.openAddSyncDeviceModal()">${escapeHtml(at('syncAddDevice'))}</button>
          </div>
        `;
      } else {
        devicesWrap.innerHTML = st.devices
          .map((d) => {
            const nextPause = !d.paused;
            const statusText = d.paused ? 'Paused' : (d.connected ? 'Connected' : 'Disconnected');
            return `
              <div class="sync-row-card">
                <div class="sync-row-head">
                  <div class="sync-row-meta">
                    <span class="t-body-strong truncate">${escapeHtml(d.name)}</span>
                    <span class="sync-row-path">${escapeHtml(d.device_id)}</span>
                  </div>
                  <span class="chip">${escapeHtml(statusText)}</span>
                </div>
                <div class="sync-row-actions">
                  <button type="button" class="btn btn-sec btn-sm" onclick="window.MyServerAndroidUI.toggleDevicePause('${escapeHtml(d.device_id)}', ${nextPause})">${escapeHtml(d.paused ? at('syncResume') : at('syncPause'))}</button>
                  <button type="button" class="btn btn-sec btn-sm" onclick="window.MyServerAndroidUI.removeDevice('${escapeHtml(d.device_id)}')">${escapeHtml(at('syncRemove'))}</button>
                </div>
              </div>
            `;
          })
          .join('');
      }
    }
  }

  async function daemonAction(action) {
    try {
      let st;
      if (action === 'start') st = await window.MyServerAndroidBridge.syncthingStart();
      else if (action === 'stop') st = await window.MyServerAndroidBridge.syncthingStop();
      else if (action === 'rescan-all') st = await window.MyServerAndroidBridge.syncthingRescanAll();
      else if (action === 'pause-all') st = await window.MyServerAndroidBridge.syncthingPauseAll(true);
      else if (action === 'resume-all') st = await window.MyServerAndroidBridge.syncthingPauseAll(false);
      else st = await window.MyServerAndroidBridge.syncthingRestart();
      androidState.syncthingState = st;
      renderSyncthingState(st);
    } catch (err) {
      notify(err.message || 'Syncthing daemon action failed.', 'error');
    }
  }

  async function saveSyncthingOptions(ev) {
    if (ev) ev.preventDefault();
    try {
      const opts = {
        device_name: (androidState.syncthingState?.options?.device_name) || 'MyServer Android',
        max_recv_kbps: Number(document.getElementById('syncOptRecvKbps')?.value || 0),
        max_send_kbps: Number(document.getElementById('syncOptSendKbps')?.value || 0),
        relays_enabled: Boolean(document.getElementById('syncOptRelays')?.checked),
        global_announce_enabled: Boolean(document.getElementById('syncOptGlobalDisc')?.checked),
        local_announce_enabled: Boolean(document.getElementById('syncOptLocalDisc')?.checked),
        nat_enabled: Boolean(document.getElementById('syncOptNat')?.checked),
      };
      const st = await window.MyServerAndroidBridge.syncthingUpdateOptions(opts);
      androidState.syncthingState = st;
      renderSyncthingState(st);
      notify('Syncthing settings saved', 'ok');
    } catch (err) {
      notify(err.message || 'Failed to save Syncthing settings.', 'error');
    }
  }

  async function copyDeviceId() {
    const id = androidState.syncthingState && androidState.syncthingState.device_id;
    if (!id) return;
    try {
      if (window.MyServerNativeAndroid && typeof window.MyServerNativeAndroid.setClipboardText === 'function') {
        window.MyServerNativeAndroid.setClipboardText(id);
        notify(at('syncCopied'), 'ok');
        return;
      }
      await navigator.clipboard.writeText(id);
      notify(at('syncCopied'), 'ok');
    } catch (_) {
      notify(id, 'info');
    }
  }

  async function openSyncQrModal() {
    const id = androidState.syncthingState && androidState.syncthingState.device_id;
    if (!id) {
      notify('Start Syncthing daemon first to generate a Device ID.', 'warn');
      return;
    }
    androidState.lastFocusedTrigger = document.activeElement;
    const modal = document.getElementById('syncQrModal');
    const box = document.getElementById('syncQrPreviewBox');
    if (box) {
      try {
        const mod = await import('/static/vendor/uqr.mjs');
        const svg = mod.renderSVG(id, { border: 2 });
        box.innerHTML = `${svg}<span class="mono" style="font-size:11px;word-break:break-all;text-align:center;">${escapeHtml(id)}</span>`;
      } catch (_) {
        box.innerHTML = `<span class="mono" style="font-size:12px;word-break:break-all;">${escapeHtml(id)}</span>`;
      }
    }
    if (modal) modal.classList.add('active');
  }

  function closeSyncQrModal() {
    const modal = document.getElementById('syncQrModal');
    if (modal) modal.classList.remove('active');
  }

  function openAddSyncFolderModal() {
    androidState.lastFocusedTrigger = document.activeElement;
    const pathEl = document.getElementById('syncFolderPathInput');
    if (pathEl && !pathEl.value && androidState.syncthingState && androidState.syncthingState.default_sync_path) {
      pathEl.value = androidState.syncthingState.default_sync_path;
    }
    const modal = document.getElementById('addSyncFolderModal');
    if (modal) modal.classList.add('active');
  }

  function closeAddSyncFolderModal() {
    const modal = document.getElementById('addSyncFolderModal');
    if (modal) modal.classList.remove('active');
  }

  async function submitAddSyncFolder(ev) {
    if (ev) ev.preventDefault();
    const label = (document.getElementById('syncFolderLabelInput')?.value || '').trim();
    const path = (document.getElementById('syncFolderPathInput')?.value || '').trim();
    const folderType = document.getElementById('syncFolderTypeSelect')?.value || 'sendreceive';
    if (!label || !path) return;
    try {
      const st = await window.MyServerAndroidBridge.syncthingAddFolder({
        label,
        path,
        folder_type: folderType,
      });
      androidState.syncthingState = st;
      renderSyncthingState(st);
      closeAddSyncFolderModal();
      notify(`Folder "${label}" added`, 'ok');
    } catch (err) {
      notify(err.message || 'Failed to add folder.', 'error');
    }
  }

  function openAddSyncDeviceModal() {
    androidState.lastFocusedTrigger = document.activeElement;
    const modal = document.getElementById('addSyncDeviceModal');
    if (modal) modal.classList.add('active');
  }

  function closeAddSyncDeviceModal() {
    const modal = document.getElementById('addSyncDeviceModal');
    if (modal) modal.classList.remove('active');
  }

  async function submitAddSyncDevice(ev) {
    if (ev) ev.preventDefault();
    const deviceId = (document.getElementById('syncDeviceIdInput')?.value || '').trim();
    const name = (document.getElementById('syncDeviceNameInput')?.value || '').trim();
    const autoAccept = Boolean(document.getElementById('syncDeviceAutoAccept')?.checked);
    if (!deviceId || !name) return;
    try {
      const st = await window.MyServerAndroidBridge.syncthingAddDevice({
        device_id: deviceId,
        name,
        auto_accept_folders: autoAccept,
      });
      androidState.syncthingState = st;
      renderSyncthingState(st);
      closeAddSyncDeviceModal();
      notify(`Device "${name}" paired`, 'ok');
    } catch (err) {
      notify(err.message || 'Failed to add device.', 'error');
    }
  }

  async function rescanFolder(folderId) {
    try {
      const st = await window.MyServerAndroidBridge.syncthingRescanFolder(folderId);
      androidState.syncthingState = st;
      renderSyncthingState(st);
      notify('Folder rescan triggered', 'info');
    } catch (err) {
      notify(err.message || 'Rescan failed.', 'error');
    }
  }

  async function toggleFolderPause(folderId, paused) {
    try {
      const st = await window.MyServerAndroidBridge.syncthingToggleFolderPause(folderId, paused);
      androidState.syncthingState = st;
      renderSyncthingState(st);
    } catch (err) {
      notify(err.message || 'Failed to update folder.', 'error');
    }
  }

  async function removeFolder(folderId) {
    try {
      const st = await window.MyServerAndroidBridge.syncthingRemoveFolder(folderId);
      androidState.syncthingState = st;
      renderSyncthingState(st);
    } catch (err) {
      notify(err.message || 'Failed to remove folder.', 'error');
    }
  }

  async function toggleDevicePause(deviceId, paused) {
    try {
      const st = await window.MyServerAndroidBridge.syncthingToggleDevicePause(deviceId, paused);
      androidState.syncthingState = st;
      renderSyncthingState(st);
    } catch (err) {
      notify(err.message || 'Failed to update device.', 'error');
    }
  }

  async function removeDevice(deviceId) {
    try {
      const st = await window.MyServerAndroidBridge.syncthingRemoveDevice(deviceId);
      androidState.syncthingState = st;
      renderSyncthingState(st);
    } catch (err) {
      notify(err.message || 'Failed to remove device.', 'error');
    }
  }

  // Route external target="_blank" links to Android's native browser in WebView APK
  document.addEventListener('click', (e) => {
    const link = e.target && e.target.closest ? e.target.closest('a[target="_blank"]') : null;
    if (!link) return;
    if (link.id === 'btnPdfOpenTab') return;
    const href = String(link.getAttribute('href') || '').trim();
    if (!href || href === '#') return;
    if ((href.startsWith('http://') || href.startsWith('https://')) &&
      !href.startsWith('http://127.0.0.1') &&
      !href.startsWith('http://tauri.localhost') &&
      !href.startsWith('https://tauri.localhost') &&
      window.MyServerNativeAndroid &&
      typeof window.MyServerNativeAndroid.openExternalUrl === 'function'
    ) {
      e.preventDefault();
      window.MyServerNativeAndroid.openExternalUrl(href);
    }
  });

  // Global Escape key handler for Android modals (R-32)
  document.addEventListener('keydown', (e) => {
    if (e.key !== 'Escape') return;
    if (document.getElementById('syncQrModal')?.classList.contains('active')) closeSyncQrModal();
    else if (document.getElementById('addSyncFolderModal')?.classList.contains('active')) closeAddSyncFolderModal();
    else if (document.getElementById('addSyncDeviceModal')?.classList.contains('active')) closeAddSyncDeviceModal();
    else if (document.getElementById('serverManagerModal')?.classList.contains('active')) closeServerManagerModal();
    else if (androidState.wizardCanCancel && document.getElementById('setupWizardOverlay')?.classList.contains('active')) closeSetupWizard();
  });

  let androidBootstrapped = false;
  async function bootstrapAndroidShell() {
    if (androidBootstrapped) return;
    androidBootstrapped = true;
    try {
      const boot = await window.MyServerAndroidBridge.getBootstrap();
      if (boot && boot.proxy_base_url) {
        androidState.proxyBaseUrl = boot.proxy_base_url;
        if (typeof backendOrigin !== 'undefined') {
          backendOrigin = boot.proxy_base_url;
        }
      }
      androidState.servers = (boot && boot.servers) || [];
      androidState.activeServerId = (boot && boot.active_server_id) || null;
      if (androidState.activeServerId) {
        window.MyServerAndroidBridge.restoreSessionForServer(androidState.activeServerId);
      }
      applyAndroidTranslations();
      if (!androidState.servers.length) {
        document.getElementById('authOverlay')?.classList.remove('active');
        openSetupWizard(false);
      } else if (typeof checkAuthOnLoad === 'function') {
        checkAuthOnLoad();
      }
    } catch (_) {
      applyAndroidTranslations();
      if (!androidState.servers.length) {
        document.getElementById('authOverlay')?.classList.remove('active');
        openSetupWizard(false);
      } else if (typeof checkAuthOnLoad === 'function') {
        checkAuthOnLoad();
      }
    }
  }

  // Sync Android system status bar icons (black in Light Mode, white in Dark Mode, Item 3)
  function syncNativeSystemBars() {
    try {
      const isLight = document.documentElement.getAttribute('data-theme') === 'light';
      if (window.MyServerNativeAndroid && typeof window.MyServerNativeAndroid.setSystemBarTheme === 'function') {
        window.MyServerNativeAndroid.setSystemBarTheme(isLight);
      }
    } catch (_) {}
  }

  new MutationObserver(syncNativeSystemBars).observe(document.documentElement, {
    attributes: true,
    attributeFilter: ['data-theme'],
  });
  syncNativeSystemBars();

  // Persist active server credentials automatically on page hide / login change (Item 10)
  window.addEventListener('pagehide', () => {
    if (androidState.activeServerId) {
      const remEl = document.getElementById('loginRememberServer');
      window.MyServerAndroidBridge.stashSessionForServer(
        androidState.activeServerId,
        remEl ? Boolean(remEl.checked) : undefined
      );
    }
  });

  window.bootstrapAndroidShell = bootstrapAndroidShell;
  window.applyAndroidTranslations = applyAndroidTranslations;
  window.openSyncthingView = openSyncthingView;
  window.MyServerAndroidUI = {
    openSetupWizard,
    closeSetupWizard,
    setWizardStep,
    runWizardConnectionTest,
    submitWizardSave,
    openServerManagerModal,
    switchServerModalTab,
    closeServerManagerModal,
    switchServer,
    deleteServer,
    refreshEasyTierState,
    startEasyTierMesh,
    stopEasyTierMesh,
    openSyncthingView,
    daemonAction,
    saveSyncthingOptions,
    copyDeviceId,
    openSyncQrModal,
    closeSyncQrModal,
    openAddSyncFolderModal,
    closeAddSyncFolderModal,
    submitAddSyncFolder,
    openAddSyncDeviceModal,
    closeAddSyncDeviceModal,
    submitAddSyncDevice,
    rescanFolder,
    toggleFolderPause,
    removeFolder,
    toggleDevicePause,
    removeDevice,
  };

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', bootstrapAndroidShell);
  } else {
    bootstrapAndroidShell();
  }
})();
