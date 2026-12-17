/**
 * MyServer Android UI Modules
 *
 * Implements:
 * 1. First-Run & Add-Server Setup Wizard (IP / Domain + Connection Test)
 * 2. Multi-Server Switcher & Server Manager Modal
 * 3. Native Backup View (Auto-backup, folder selection, destination picker, progress)
 */
(function () {
  const ANDROID_I18N = {
    en: {
      navBackup: 'Backup',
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
      settingsUpdateTitle: 'App & Backend Updates',
      serverSwitcherTitle: 'Switch or manage servers',
      noServerSelected: 'No server configured',
      activeServerLabel: 'Connected Server',
      switchServerBtn: 'Switch Server',
      manageServersTitle: 'Manage Servers',
      addServerBtn: 'Add Server',
      setupWizardTitle: 'Connect to MyServer',
      setupWizardSub: 'Enter the local IP address or domain name of your MyServer backend.',
      step1Label: 'Server Address',
      step2Label: 'Ready',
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
      readyTitle: 'Server Profile Ready',
      readySub: 'Review your server connection below, then save to open the sign-in screen.',
      backupTitle: 'Phone Backup',
      activeBadge: 'Active',
      switchBtn: 'Switch',
      editBtn: 'Edit',
      deleteBtn: 'Delete',
      saveChangesBtn: 'Save Changes',
      editServerTitle: 'Edit Server',
      editServerSub: 'Update primary LAN and secondary WAN failover routes.',
      primaryRouteTitle: 'Primary Route (LAN IP / Local)',
      secondaryRouteTitle: 'Secondary Route (WAN Domain / Backup - Optional)',
      secondaryAddrLabel: 'Secondary IP or Domain',
      autoFailoverTitle: 'Auto Failover Route',
      autoFailoverSub: 'Prefer Primary (LAN) and switch automatically to Secondary (WAN) when unreachable.',
      routeAuto: 'Auto Failover',
      routePrimary: 'Primary (LAN)',
      routeSecondary: 'Secondary (WAN)',
      checkRouteBtn: 'Check Route',
      noServersEmpty: 'No servers saved yet. Add your first MyServer IP or domain to continue.',
    },
    id: {
      navBackup: 'Cadangan',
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
      settingsUpdateTitle: 'Pembaruan Aplikasi & Backend',
      serverSwitcherTitle: 'Ganti atau kelola server',
      noServerSelected: 'Belum ada server',
      activeServerLabel: 'Server Aktif',
      switchServerBtn: 'Ganti Server',
      manageServersTitle: 'Kelola Server',
      addServerBtn: 'Tambah Server',
      setupWizardTitle: 'Hubungkan ke MyServer',
      setupWizardSub: 'Masukkan alamat IP lokal atau domain dari MyServer Backend Anda.',
      step1Label: 'Alamat Server',
      step2Label: 'Siap',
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
      readyTitle: 'Profil Server Siap',
      readySub: 'Periksa ringkasan koneksi server di bawah ini, lalu simpan untuk masuk ke akun Anda.',
      backupTitle: 'Cadangan HP',
      activeBadge: 'Aktif',
      switchBtn: 'Pilih',
      editBtn: 'Ubah',
      deleteBtn: 'Hapus',
      saveChangesBtn: 'Simpan Perubahan',
      editServerTitle: 'Ubah Server',
      editServerSub: 'Perbarui rute utama LAN dan rute cadangan WAN auto-failover.',
      primaryRouteTitle: 'Rute Utama (IP LAN / Lokal)',
      secondaryRouteTitle: 'Rute Cadangan (Domain WAN / Opsional)',
      secondaryAddrLabel: 'IP atau Domain Cadangan',
      autoFailoverTitle: 'Auto Failover Rute',
      autoFailoverSub: 'Utamakan Rute Utama (LAN) lalu pindah otomatis ke Cadangan (WAN) jika tidak terjangkau.',
      routeAuto: 'Auto Failover',
      routePrimary: 'Utama (LAN)',
      routeSecondary: 'Cadangan (WAN)',
      checkRouteBtn: 'Cek Rute',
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
    editingServerId: null,
    wizardStep: 1,
    wizardCanCancel: false,
    wizardProbe: null,
    wizardProbeSecondary: null,
    backupConfig: null,
    backupStatus: null,
    backupLocalFolders: [],
    backupPollTimer: null,
    backupBrowsePath: '',
    lastFocusedTrigger: null,
  };

  function getActiveServer() {
    if (!androidState.servers.length) return null;
    return androidState.servers.find((s) => s.id === androidState.activeServerId) || androidState.servers[0];
  }

  function updateServerIndicators() {
    const active = getActiveServer();
    const effectiveUrl = active
      ? String(active.active_base_url || active.base_url || '').replace(/\/+$/, '')
      : '';
    const prevUrl = window.__MYSERVER_ACTIVE_SERVER_URL__ || '';
    window.__MYSERVER_ACTIVE_SERVER_URL__ = effectiveUrl;
    const altUrls = active ? [active.base_url, active.secondary_base_url].filter((u) => u && String(u).replace(/\/+$/, '') !== effectiveUrl) : [];
    window.__MYSERVER_ALT_SERVER_URL__ = altUrls.length ? String(altUrls[0]).replace(/\/+$/, '') : '';
    const sbName = document.getElementById('sbServerName');
    const sbUrl = document.getElementById('sbServerUrl');
    const sbDot = document.getElementById('sbServerDot');
    const sbRoutePill = document.getElementById('sbServerRoutePill');
    const authHost = document.getElementById('authActiveServerHost');
    const authLabel = document.getElementById('authActiveServerLabel');

    if (sbName) sbName.textContent = active ? active.name : at('noServerSelected');
    if (sbUrl) sbUrl.textContent = effectiveUrl ? effectiveUrl.replace(/^https?:\/\//, '') : 'Setup required';
    if (sbDot) sbDot.classList.toggle('is-offline', !active);
    if (sbRoutePill) {
      if (active && active.secondary_base_url) {
        const rTag = active.active_route === 'secondary' ? 'WAN' : 'LAN';
        sbRoutePill.textContent = rTag;
        sbRoutePill.style.display = 'inline-flex';
      } else {
        sbRoutePill.style.display = 'none';
      }
    }
    if (authLabel) authLabel.textContent = active ? `${at('activeServerLabel')}: ${active.name}` : at('noServerSelected');
    if (authHost) authHost.textContent = effectiveUrl || '---';

    if (effectiveUrl && effectiveUrl !== prevUrl && typeof syncBackgroundClipboardConfig === 'function') {
      setTimeout(syncBackgroundClipboardConfig, 50);
    }
    if (typeof window.v3SyncLiveViews === 'function') {
      window.v3SyncLiveViews();
    }
  }

  function applyAndroidTranslations() {
    const map = [
      ['lblNavBackup', 'navBackup'],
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
      ['lblWizServerName', 'serverNameLabel'],
      ['lblWizServerAddr', 'serverAddrLabel'],
      ['lblWizServerPort', 'serverPortLabel'],
      ['lblWizUseHttps', 'useHttpsLabel'],
      ['btnWizTestConn', 'testConnBtn'],
      ['btnWizNext1', 'nextBtn'],
      ['btnWizBack2', 'backBtn'],
      ['btnWizSave', 'saveConnectBtn'],
      ['btnWizCancel', 'cancelBtn'],
      ['btnWizQuickSave', 'saveChangesBtn'],
      ['lblWizPrimaryRouteTitle', 'primaryRouteTitle'],
      ['lblWizSecondaryRouteTitle', 'secondaryRouteTitle'],
      ['lblWizServerAddr2', 'secondaryAddrLabel'],
      ['lblWizServerPort2', 'serverPortLabel'],
      ['lblWizUseHttps2', 'useHttpsLabel'],
      ['lblWizAutoFailoverTitle', 'autoFailoverTitle'],
      ['lblWizAutoFailoverSub', 'autoFailoverSub'],
      ['lblWizReadyTitle', 'readyTitle'],
      ['lblWizReadySub', 'readySub'],
      ['lblBackupPageTitle', 'backupTitle'],
    ];
    map.forEach(([id, key]) => {
      const el = document.getElementById(id);
      if (el) el.textContent = at(key);
    });
    updateServerIndicators();
  }

  // ---------------- Setup Wizard ----------------
  function setWizardStep(step) {
    androidState.wizardStep = step;
    [1, 2].forEach((n) => {
      const panel = document.getElementById(`wizardStepPanel${n}`);
      const pill = document.getElementById(`wizardStepPill${n}`);
      if (panel) panel.classList.toggle('active', n === step);
      if (pill) {
        pill.classList.toggle('is-active', n === step);
        pill.classList.toggle('is-done', n < step);
      }
    });
    if (step === 2) {
      const nameVal = (document.getElementById('wizServerName')?.value || '').trim();
      const addrVal = (document.getElementById('wizServerAddr')?.value || '').trim();
      const addr2Val = (document.getElementById('wizServerAddr2')?.value || '').trim();
      const normalized = (androidState.wizardProbe && androidState.wizardProbe.normalized_url) || addrVal;
      const normalized2 = (androidState.wizardProbeSecondary && androidState.wizardProbeSecondary.normalized_url) || addr2Val;
      const sumEl = document.getElementById('wizardSummaryBox');
      if (sumEl) {
        sumEl.innerHTML = `
          <div style="display:flex;justify-content:space-between;gap:8px;"><span class="t-meta">${escapeHtml(at('serverNameLabel'))}</span><span class="t-body-strong">${escapeHtml(nameVal || normalized)}</span></div>
          <div style="display:flex;justify-content:space-between;gap:8px;"><span class="t-meta">Primary</span><span class="mono" style="font-size:12px;">${escapeHtml(normalized)}</span></div>
          ${normalized2 ? `<div style="display:flex;justify-content:space-between;gap:8px;"><span class="t-meta">Secondary</span><span class="mono" style="font-size:12px;">${escapeHtml(normalized2)}</span></div>` : ''}
        `;
      }
    }
  }

  function _configureWizardForm(opts) {
    const o = opts || {};
    androidState.wizardProbe = null;
    androidState.wizardProbeSecondary = null;
    const isEdit = Boolean(androidState.editingServerId);

    const titleEl = document.getElementById('lblWizardTitle');
    const subEl = document.getElementById('lblWizardSub');
    if (titleEl) titleEl.textContent = isEdit ? at('editServerTitle') : at('setupWizardTitle');
    if (subEl) subEl.textContent = isEdit ? at('editServerSub') : at('setupWizardSub');

    const cancelBtn = document.getElementById('btnWizCancel');
    if (cancelBtn) cancelBtn.style.display = androidState.wizardCanCancel ? 'inline-flex' : 'none';
    const quickSaveBtn = document.getElementById('btnWizQuickSave');
    if (quickSaveBtn) quickSaveBtn.style.display = isEdit ? 'inline-flex' : 'none';

    const probeBox = document.getElementById('wizardProbeBox');
    if (probeBox) {
      probeBox.classList.remove('visible', 'is-ok', 'is-err');
      probeBox.textContent = '';
    }

    const nameIn = document.getElementById('wizServerName');
    const addrIn = document.getElementById('wizServerAddr');
    const portIn = document.getElementById('wizServerPort');
    const httpsIn = document.getElementById('wizUseHttps');
    const addr2In = document.getElementById('wizServerAddr2');
    const port2In = document.getElementById('wizServerPort2');
    const https2In = document.getElementById('wizUseHttps2');
    const autoFoIn = document.getElementById('wizAutoFailover');

    if (nameIn) nameIn.value = o.name || '';
    if (addrIn) addrIn.value = o.address || '';
    if (portIn) portIn.value = o.port != null ? String(o.port) : '';
    if (httpsIn) httpsIn.checked = Boolean(o.use_https);
    if (addr2In) addr2In.value = o.secondary_address || '';
    if (port2In) port2In.value = o.secondary_port != null ? String(o.secondary_port) : '';
    if (https2In) https2In.checked = o.secondary_use_https !== false;
    if (autoFoIn) autoFoIn.checked = o.auto_failover !== false;

    setWizardStep(1);
    const overlay = document.getElementById('setupWizardOverlay');
    if (overlay) overlay.classList.add('active');
    if (addrIn) setTimeout(() => addrIn.focus(), 40);
  }

  function openSetupWizard(canCancel = false) {
    androidState.lastFocusedTrigger = document.activeElement;
    androidState.wizardCanCancel = canCancel;
    androidState.editingServerId = null;
    _configureWizardForm({});
  }

  function editServer(serverId) {
    const srv = androidState.servers.find((s) => s.id === serverId);
    if (!srv) return;
    closeServerManagerModal();
    androidState.lastFocusedTrigger = document.activeElement;
    androidState.wizardCanCancel = true;
    androidState.editingServerId = srv.id;
    _configureWizardForm(srv);
  }

  function closeSetupWizard() {
    androidState.editingServerId = null;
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
    const addr2 = (document.getElementById('wizServerAddr2')?.value || '').trim();
    const port2Raw = (document.getElementById('wizServerPort2')?.value || '').trim();
    const useHttps2 = Boolean(document.getElementById('wizUseHttps2')?.checked);
    const probeBox = document.getElementById('wizardProbeBox');
    const btn = document.getElementById('btnWizTestConn');

    if (!addr) {
      if (probeBox) {
        probeBox.className = 'wizard-probe-box visible is-err';
        probeBox.textContent = 'Enter a primary server IP address or domain first.';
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
      const port2 = port2Raw ? Number(port2Raw) : null;
      const tasks = [
        window.MyServerAndroidBridge.testConnection({
          address: addr,
          use_https: useHttps ? true : null,
          port: Number.isFinite(port) && port > 0 ? port : null,
        }),
      ];
      if (addr2) {
        tasks.push(
          window.MyServerAndroidBridge.testConnection({
            address: addr2,
            use_https: useHttps2 ? true : null,
            port: Number.isFinite(port2) && port2 > 0 ? port2 : null,
          })
        );
      }
      const results = await Promise.all(tasks);
      const res1 = results[0];
      const res2 = results[1] || null;
      androidState.wizardProbe = res1;
      androidState.wizardProbeSecondary = res2;

      const anyOk = res1.ok || Boolean(res2 && res2.ok);
      const lines = [];
      if (res1.ok) {
        const ver = res1.server_version ? `v${res1.server_version}` : 'MyServer';
        const lat = res1.latency_ms != null ? `${res1.latency_ms} ms` : '';
        lines.push(`<span class="t-body-strong">Primary OK: ${escapeHtml(res1.normalized_url)}</span><span class="t-meta mono">${escapeHtml(ver)}${lat ? ' | ' + escapeHtml(lat) : ''}</span>`);
      } else {
        lines.push(`<span class="t-meta">Primary unreachable: ${escapeHtml(res1.error || 'failed')}</span>`);
      }
      if (res2) {
        if (res2.ok) {
          const lat2 = res2.latency_ms != null ? `${res2.latency_ms} ms` : '';
          lines.push(`<span class="t-body-strong">Secondary OK: ${escapeHtml(res2.normalized_url)}</span><span class="t-meta mono">${escapeHtml(lat2)}</span>`);
        } else {
          lines.push(`<span class="t-meta">Secondary unreachable: ${escapeHtml(res2.error || 'failed')}</span>`);
        }
      }
      if (probeBox) {
        probeBox.className = `wizard-probe-box visible ${anyOk ? 'is-ok' : 'is-err'}`;
        probeBox.innerHTML = lines.join('');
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
    const addr2 = (document.getElementById('wizServerAddr2')?.value || '').trim();
    const port2Raw = (document.getElementById('wizServerPort2')?.value || '').trim();
    const useHttps2 = Boolean(document.getElementById('wizUseHttps2')?.checked);
    const autoFailover = Boolean(document.getElementById('wizAutoFailover')?.checked);
    const saveBtn = document.getElementById('btnWizSave');
    const quickSaveBtn = document.getElementById('btnWizQuickSave');

    if (!address) {
      setWizardStep(1);
      return;
    }

    if (saveBtn) saveBtn.disabled = true;
    if (quickSaveBtn) quickSaveBtn.disabled = true;
    try {
      const wasEditingId = androidState.editingServerId;
      const prevId = androidState.activeServerId;
      if (prevId && prevId !== wasEditingId) {
        window.MyServerAndroidBridge.stashSessionForServer(prevId);
      }

      const port = portRaw ? Number(portRaw) : null;
      const port2 = port2Raw ? Number(port2Raw) : null;
      const existing = wasEditingId ? androidState.servers.find((s) => s.id === wasEditingId) : null;
      const routePref = addr2
        ? (autoFailover ? 'auto' : (existing && existing.route_preference === 'secondary' ? 'secondary' : 'primary'))
        : 'primary';

      const saved = await window.MyServerAndroidBridge.saveServer({
        id: wasEditingId || null,
        name: name || address,
        address: (androidState.wizardProbe && androidState.wizardProbe.ok && androidState.wizardProbe.normalized_url) || address,
        use_https: useHttps ? true : null,
        port: Number.isFinite(port) && port > 0 ? port : null,
        secondary_address: addr2 ? ((androidState.wizardProbeSecondary && androidState.wizardProbeSecondary.ok && androidState.wizardProbeSecondary.normalized_url) || addr2) : null,
        secondary_use_https: addr2 ? (useHttps2 ? true : false) : null,
        secondary_port: addr2 && Number.isFinite(port2) && port2 > 0 ? port2 : null,
        auto_failover: autoFailover,
        route_preference: routePref,
        set_active: wasEditingId ? (wasEditingId === androidState.activeServerId) : true,
      });

      const list = await window.MyServerAndroidBridge.listServers();
      androidState.servers = list.servers || [];
      androidState.activeServerId = list.active_server_id || saved.id;
      if (!wasEditingId) {
        const restored = window.MyServerAndroidBridge.restoreSessionForServer(androidState.activeServerId);
        if (typeof authToken !== 'undefined') authToken = restored.token || '';
        const remEl = document.getElementById('loginRememberServer');
        if (remEl) remEl.checked = restored.remember !== false;
      }
      updateServerIndicators();
      await resolveActiveRouteAndSync(true);

      closeSetupWizard();
      notify(wasEditingId ? `Updated ${saved.name}` : `Connected to ${saved.name}`, 'ok');
      if (!wasEditingId && typeof checkAuthOnLoad === 'function') {
        checkAuthOnLoad();
      }
    } catch (err) {
      notify(err.message || 'Failed to save server.', 'error');
    } finally {
      if (saveBtn) saveBtn.disabled = false;
      if (quickSaveBtn) quickSaveBtn.disabled = false;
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
          const hasSec = Boolean(srv.secondary_base_url);
          const curRouteLabel = srv.active_route === 'secondary' ? 'WAN' : 'LAN';
          const routePref = srv.route_preference || (hasSec ? 'auto' : 'primary');
          const routeChip = hasSec
            ? `<span class="chip">${routePref === 'auto' ? `Auto: ${curRouteLabel}` : curRouteLabel}</span>`
            : '';
          const routeControls = hasSec
            ? `<div class="server-route-bar">
                <select class="server-route-select" aria-label="Route preference" onchange="window.MyServerAndroidUI.setServerRoutePref('${escapeHtml(srv.id)}', this.value)">
                  <option value="auto" ${routePref === 'auto' ? 'selected' : ''}>${escapeHtml(at('routeAuto'))}</option>
                  <option value="primary" ${routePref === 'primary' ? 'selected' : ''}>${escapeHtml(at('routePrimary'))}</option>
                  <option value="secondary" ${routePref === 'secondary' ? 'selected' : ''}>${escapeHtml(at('routeSecondary'))}</option>
                </select>
                ${isActive ? `<button type="button" class="btn btn-sec btn-sm" onclick="window.MyServerAndroidUI.checkActiveServerRoute()">${escapeHtml(at('checkRouteBtn'))}</button>` : ''}
              </div>`
            : '';

          return `
            <div class="server-item ${isActive ? 'is-active' : ''}">
              <div class="server-item-main">
                <div class="server-item-head">
                  <span class="t-body-strong truncate">${escapeHtml(srv.name)}</span>
                  ${activeChip}
                  ${routeChip}
                  ${latChip}
                </div>
                <span class="sync-row-path">1: ${escapeHtml(srv.base_url)}</span>
                ${hasSec ? `<span class="sync-row-path">2: ${escapeHtml(srv.secondary_base_url)}</span>` : ''}
                ${routeControls}
              </div>
              <div class="server-item-actions">
                ${isActive ? '' : `<button type="button" class="btn btn-primary btn-sm" onclick="window.MyServerAndroidUI.switchServer('${escapeHtml(srv.id)}')">${escapeHtml(at('switchBtn'))}</button>`}
                <button type="button" class="btn btn-sec btn-sm" onclick="window.MyServerAndroidUI.editServer('${escapeHtml(srv.id)}')">${escapeHtml(at('editBtn'))}</button>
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

  async function resolveActiveRouteAndSync(silent = true) {
    if (!androidState.activeServerId) return null;
    try {
      const res = await window.MyServerAndroidBridge.resolveActiveServerRoute();
      if (res && res.server_id) {
        const srv = androidState.servers.find((s) => s.id === res.server_id);
        if (srv) {
          srv.active_route = res.active_route;
          srv.active_base_url = res.active_base_url;
        }
        updateServerIndicators();
      }
      if (!silent && res) {
        const label = res.active_route === 'secondary' ? 'WAN' : 'LAN';
        notify(`Active route: ${label} (${res.active_base_url})`, 'info');
      }
      return res;
    } catch (_) {
      return null;
    }
  }

  async function setServerRoutePref(serverId, pref) {
    try {
      const updated = await window.MyServerAndroidBridge.setServerRoutePreference(serverId, pref);
      const idx = androidState.servers.findIndex((s) => s.id === updated.id);
      if (idx >= 0) androidState.servers[idx] = updated;
      if (updated.id === androidState.activeServerId) {
        await resolveActiveRouteAndSync(true);
      } else {
        updateServerIndicators();
      }
      await refreshServerManagerList();
    } catch (err) {
      notify(err.message || 'Failed to update route.', 'error');
    }
  }

  async function checkActiveServerRoute() {
    await resolveActiveRouteAndSync(false);
    await refreshServerManagerList();
  }

  function getBackupProfileKey() {
    const active = getActiveServer();
    const srvKey = String((active && (active.id || active.base_url)) || androidState.activeServerId || '').trim();
    const userKey = (typeof currentUser === 'string' && currentUser.trim())
      ? currentUser.trim().toLowerCase()
      : '';
    if (!srvKey) return userKey ? `u:${userKey}` : '';
    return userKey ? `srv:${srvKey}|u:${userKey}` : `srv:${srvKey}`;
  }
  window.__getMyServerBackupProfileKey = getBackupProfileKey;

  function _syncActiveBackupProfileSession() {
    const routes = _resolveBackupRouteUrls();
    const tok = (typeof authToken !== 'undefined' && authToken) || localStorage.getItem('myserver_auth_token') || '';
    const pk = getBackupProfileKey();
    if (!routes.primary || !tok || !pk) {
      window.MyServerAndroidBridge.backupClearSession();
      return '';
    }
    window.MyServerAndroidBridge.backupSyncAuth(pk, routes.primary, routes.fallback, tok);
    return pk;
  }

  async function switchServer(serverId) {
    try {
      androidState.backupConfig = null;
      androidState.backupStatus = null;
      window.MyServerAndroidBridge.backupClearSession();
      if (androidState.activeServerId) {
        const remEl = document.getElementById('loginRememberServer');
        window.MyServerAndroidBridge.stashSessionForServer(
          androidState.activeServerId,
          remEl ? Boolean(remEl.checked) : undefined
        );
      }
      if (typeof window.resetWorkspaceStateForSwitch === 'function') {
        window.resetWorkspaceStateForSwitch();
      }
      const activated = await window.MyServerAndroidBridge.setActiveServer(serverId);
      androidState.activeServerId = activated.id;
      const restored = window.MyServerAndroidBridge.restoreSessionForServer(activated.id);
      if (typeof authToken !== 'undefined') authToken = restored.token || '';
      const remEl = document.getElementById('loginRememberServer');
      if (remEl) remEl.checked = restored.remember !== false;
      updateServerIndicators();
      await resolveActiveRouteAndSync(true);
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

  // ---------------- Native Android Backup View ----------------
  function stopBackupPolling() {
    if (androidState.backupPollTimer) {
      clearInterval(androidState.backupPollTimer);
      androidState.backupPollTimer = null;
    }
  }

  function formatBackupBytes(bytes) {
    const n = Number(bytes) || 0;
    if (n < 1024) return `${n} B`;
    if (n < 1024 * 1024) return `${(n / 1024).toFixed(1)} KB`;
    if (n < 1024 * 1024 * 1024) return `${(n / (1024 * 1024)).toFixed(1)} MB`;
    return `${(n / (1024 * 1024 * 1024)).toFixed(2)} GB`;
  }

  function formatBackupRelTime(ms) {
    const v = Number(ms) || 0;
    if (!v) return 'Never run';
    const sec = Math.max(0, Math.round((Date.now() - v) / 1000));
    if (sec < 60) return 'Just now';
    if (sec < 3600) return `${Math.floor(sec / 60)}m ago`;
    if (sec < 86400) return `${Math.floor(sec / 3600)}h ago`;
    return `${Math.floor(sec / 86400)}d ago`;
  }

  window.__onLocalBackupFoldersLoaded = function (list) {
    if (Array.isArray(list)) {
      androidState.backupLocalFolders = list;
      renderLocalBackupFoldersList();
    }
  };

  async function openBackupView() {
    if (typeof closeMobileDrawer === 'function') closeMobileDrawer();
    if (typeof setActiveView === 'function') setActiveView('backup');
    if (androidState.backupConfig) renderBackupConfig(androidState.backupConfig);
    if (androidState.backupStatus) renderBackupStatus(androidState.backupStatus);
    renderLocalBackupFoldersList();
    stopBackupPolling();
    androidState.backupPollTimer = setInterval(() => {
      if (typeof activeView !== 'undefined' && activeView !== 'backup') {
        stopBackupPolling();
        return;
      }
      refreshBackupStatusOnly();
    }, 1500);
    requestAnimationFrame(() => {
      setTimeout(() => {
        loadBackupAll(true);
      }, 0);
    });
  }

  async function loadBackupAll(refreshLocal) {
    _syncActiveBackupProfileSession();
    const permBanner = document.getElementById('backupPermBanner');
    if (permBanner) {
      const hasPerm = window.MyServerAndroidBridge.backupHasPermission();
      permBanner.style.display = hasPerm ? 'none' : 'flex';
    }
    try {
      const [cfg, st, cachedFolders] = await Promise.all([
        window.MyServerAndroidBridge.backupGetConfig(),
        window.MyServerAndroidBridge.backupGetStatus(),
        refreshLocal ? window.MyServerAndroidBridge.backupListLocalFolders() : Promise.resolve(null),
      ]);
      androidState.backupConfig = cfg;
      androidState.backupStatus = st;
      renderBackupConfig(cfg);
      renderBackupStatus(st);
      if (Array.isArray(cachedFolders) && cachedFolders.length) {
        androidState.backupLocalFolders = cachedFolders;
      }
      renderLocalBackupFoldersList();
      if (refreshLocal && typeof window.MyServerAndroidBridge.backupRefreshLocalFoldersAsync === 'function') {
        window.MyServerAndroidBridge.backupRefreshLocalFoldersAsync();
      }
    } catch (err) {
      const errEl = document.getElementById('backupErrorBanner');
      if (errEl) {
        errEl.textContent = err.message || 'Could not load backup configuration.';
        errEl.classList.add('visible');
      }
    }
  }

  async function refreshBackupStatusOnly() {
    const permBanner = document.getElementById('backupPermBanner');
    if (permBanner) {
      const hasPerm = window.MyServerAndroidBridge.backupHasPermission();
      permBanner.style.display = hasPerm ? 'none' : 'flex';
    }
    try {
      const st = await window.MyServerAndroidBridge.backupGetStatus();
      androidState.backupStatus = st;
      renderBackupStatus(st);
    } catch (_) {}
  }

  function renderBackupConfig(cfg) {
    if (!cfg) return;
    const destEl = document.getElementById('backupDestPathDisplay');
    if (destEl) destEl.textContent = cfg.targetFolder || 'Backups/Android';
    const chkAuto = document.getElementById('chkBkpAutoEnabled');
    if (chkAuto) chkAuto.checked = Boolean(cfg.enabled);
    const selIv = document.getElementById('selBkpInterval');
    if (selIv && cfg.intervalMinutes) selIv.value = String(cfg.intervalMinutes);
    const chkWifi = document.getElementById('chkBkpWifiOnly');
    if (chkWifi) chkWifi.checked = cfg.wifiOnly !== false;
    const chkChg = document.getElementById('chkBkpChargingOnly');
    if (chkChg) chkChg.checked = Boolean(cfg.chargingOnly);
    const chkTree = document.getElementById('chkBkpPreserveStructure');
    if (chkTree) chkTree.checked = cfg.preserveStructure !== false;
    const chkVid = document.getElementById('chkBkpIncludeVideos');
    if (chkVid) chkVid.checked = cfg.includeVideos !== false;
  }

  function renderBackupStatus(st) {
    if (!st) return;
    const failedList = Array.isArray(st.failedItems) ? st.failedItems : [];
    const stateLabels = {
      idle: 'Idle',
      scanning: 'Scanning',
      hashing: 'Checking Changes',
      uploading: 'Backing Up',
      paused: 'Paused',
      waiting_wifi: 'Waiting Wi-Fi',
      waiting_charging: 'Waiting Charger',
      completed: 'Up to Date',
      partial: `Completed (${st.filesFailed || failedList.length || 0} failed)`,
      auth_required: 'Sign-in Required',
      error: 'Error',
    };
    const state = String(st.state || 'idle');
    const isRunning = Boolean(st.running);
    const isPaused = Boolean(st.paused || state === 'paused');

    const badge = document.getElementById('backupStatusBadge');
    const stTxt = document.getElementById('backupStatusText');
    if (badge) {
      badge.className = `status-pill ${isRunning && !isPaused ? '' : 'neutral'}`;
    }
    if (stTxt) stTxt.textContent = stateLabels[state] || state;

    const pct = Math.max(0, Math.min(100, Number(st.progressPct) || 0));
    const chip = document.getElementById('backupProgressChip');
    const fill = document.getElementById('backupProgressFill');
    const track = document.getElementById('backupProgressTrack');
    const dotBar = document.getElementById('v3BackupDotBar');
    if (chip) chip.textContent = `${pct}%`;
    if (fill) fill.style.width = `${pct}%`;
    if (track) track.setAttribute('aria-valuenow', String(pct));
    if (dotBar) {
      dotBar.dataset.dots = String(pct);
      dotBar.setAttribute('aria-label', `Backup progress ${pct}%`);
      if (typeof renderDotBars === 'function') renderDotBars();
    }
    const toolBkpBadge = document.getElementById('v3ToolBackupStatus');
    if (toolBkpBadge) {
      toolBkpBadge.textContent = isRunning ? (isPaused ? 'Paused' : `${pct}%`) : `${pct}%`;
      toolBkpBadge.classList.toggle('live', Boolean(isRunning && !isPaused));
    }

    const counts = document.getElementById('backupCountsLine');
    if (counts) {
      counts.textContent = `${st.filesUploaded || 0} uploaded | ${st.filesSkipped || 0} skipped | ${st.filesFailed || 0} failed`;
    }
    const speedEl = document.getElementById('backupSpeedLine');
    if (speedEl) {
      speedEl.textContent = isRunning ? formatSpeed(st.speedBps || 0) : formatBackupBytes(st.bytesUploaded || 0);
    }
    const curFileEl = document.getElementById('backupCurrentFileValue');
    if (curFileEl) {
      curFileEl.textContent = st.currentFile
        ? st.currentFile
        : (st.lastError
          ? st.lastError
          : (state === 'completed'
            ? 'All selected folders backed up'
            : (state === 'partial' ? `${failedList.length || st.filesFailed || 0} file(s) need attention` : 'Ready to back up')));
    }
    const lastRunEl = document.getElementById('backupLastRunValue');
    if (lastRunEl) {
      lastRunEl.textContent = formatBackupRelTime(st.lastSuccessAt || st.lastRunAt);
    }

    const errEl = document.getElementById('backupErrorBanner');
    if (errEl) {
      if (st.lastError && (state === 'error' || state === 'auth_required' || state === 'partial')) {
        errEl.textContent = st.lastError;
        errEl.classList.add('visible');
      } else {
        errEl.classList.remove('visible');
      }
    }

    const failedCard = document.getElementById('backupFailedCard');
    const failedCountBadge = document.getElementById('backupFailedCountBadge');
    const failedListEl = document.getElementById('backupFailedList');
    const btnRetry = document.getElementById('btnBackupRetryFailed');
    const btnClear = document.getElementById('btnBackupClearFailed');
    if (failedCard && failedListEl) {
      if (failedList.length > 0) {
        failedCard.style.display = '';
        if (failedCountBadge) failedCountBadge.textContent = String(failedList.length);
        if (btnRetry) btnRetry.disabled = isRunning;
        if (btnClear) btnClear.disabled = isRunning;
        failedListEl.innerHTML = failedList.slice(0, 25).map((item) => {
          const name = escapeHtml(item.name || item.relativePath || 'Unknown file');
          const reason = escapeHtml(item.reason || 'Transfer interrupted');
          const sz = item.sizeBytes ? formatBackupBytes(item.sizeBytes) : '';
          return `
            <div class="sync-row-card" style="gap:4px;padding:10px 12px;">
              <div style="display:flex;align-items:center;justify-content:space-between;gap:8px;min-width:0;">
                <span class="t-body-strong truncate" style="min-width:0;flex:1;">${name}</span>
                ${sz ? `<span class="t-meta tabular-nums" style="flex-shrink:0;">${escapeHtml(sz)}</span>` : ''}
              </div>
              <span class="t-meta" style="color:var(--danger-text);overflow-wrap:anywhere;">${reason}</span>
            </div>
          `;
        }).join('');
      } else {
        failedCard.style.display = 'none';
        failedListEl.innerHTML = '';
      }
    }

    const btnNow = document.getElementById('btnBackupNow');
    const btnPause = document.getElementById('btnBackupPause');
    const btnResume = document.getElementById('btnBackupResume');
    const btnStop = document.getElementById('btnBackupStop');
    if (btnNow) btnNow.style.display = isRunning ? 'none' : 'inline-flex';
    if (btnPause) btnPause.style.display = (isRunning && !isPaused) ? 'inline-flex' : 'none';
    if (btnResume) btnResume.style.display = (isRunning && isPaused) ? 'inline-flex' : 'none';
    if (btnStop) btnStop.style.display = isRunning ? 'inline-flex' : 'none';

    const logBox = document.getElementById('backupLogsOutput');
    if (logBox) {
      const lines = Array.isArray(st.logs) ? st.logs : [];
      logBox.textContent = lines.length ? lines.join('\n') : 'No backup runs yet.';
    }
  }

  async function refreshLocalBackupFolders() {
    try {
      const list = await window.MyServerAndroidBridge.backupListLocalFolders();
      if (Array.isArray(list) && list.length) {
        androidState.backupLocalFolders = list;
      }
      renderLocalBackupFoldersList();
      if (typeof window.MyServerAndroidBridge.backupRefreshLocalFoldersAsync === 'function') {
        window.MyServerAndroidBridge.backupRefreshLocalFoldersAsync();
      }
    } catch (_) {}
  }

  function renderLocalBackupFoldersList() {
    const wrap = document.getElementById('backupLocalFoldersList');
    if (!wrap) return;
    const cfg = androidState.backupConfig || {};
    const selected = Array.isArray(cfg.sourceFolders) ? cfg.sourceFolders : [];
    const byPath = new Map();
    androidState.backupLocalFolders.forEach((f) => {
      if (f && f.path) byPath.set(f.path, f);
    });
    selected.forEach((p) => {
      if (p && !byPath.has(p)) {
        const parts = p.split('/').filter(Boolean);
        byPath.set(p, { path: p, name: parts[parts.length - 1] || p, fileCount: null, totalBytes: 0 });
      }
    });
    const rows = Array.from(byPath.values());
    if (!rows.length) {
      wrap.innerHTML = `<div class="sync-empty-box"><span class="t-body-strong">No phone folders found</span><span class="t-meta">Grant storage access or tap + Add Folder to select folders manually.</span></div>`;
      return;
    }
    wrap.innerHTML = rows.map((f) => {
      const checked = selected.includes(f.path);
      const countText = f.fileCount == null ? 'Custom folder' : `${f.fileCount} files (${formatBackupBytes(f.totalBytes)})`;
      return `
        <div class="switch-row">
          <div class="switch-info">
            <strong class="truncate">${escapeHtml(f.name || f.path)}</strong>
            <span class="truncate">${escapeHtml(f.path)} · ${escapeHtml(countText)}</span>
          </div>
          <label class="toggle-pill-wrap">
            <input type="checkbox" class="sr-only toggle-pill-input" ${checked ? 'checked' : ''} onchange="window.MyServerAndroidUI.toggleLocalBackupFolder('${escapeHtml(f.path)}', this.checked)">
            <span class="toggle-pill" aria-hidden="true"></span>
          </label>
        </div>
      `;
    }).join('');
  }

  async function toggleLocalBackupFolder(folderPath, checked) {
    const pk = _syncActiveBackupProfileSession();
    const routes = _resolveBackupRouteUrls();
    const tok = (typeof authToken !== 'undefined' && authToken) || localStorage.getItem('myserver_auth_token') || '';
    const cfg = androidState.backupConfig || await window.MyServerAndroidBridge.backupGetConfig();
    const list = new Set(Array.isArray(cfg.sourceFolders) ? cfg.sourceFolders : []);
    if (checked) list.add(folderPath);
    else list.delete(folderPath);
    const updated = await window.MyServerAndroidBridge.backupSaveConfig({
      profileKey: pk,
      serverUrl: routes.primary,
      fallbackServerUrl: routes.fallback,
      authToken: tok,
      sourceFolders: Array.from(list),
    });
    androidState.backupConfig = updated;
    renderLocalBackupFoldersList();
  }

  function pickLocalBackupFolder() {
    window.__onNativeBackupFolderPicked = async function (pickedPath) {
      if (!pickedPath) return;
      await toggleLocalBackupFolder(pickedPath, true);
      notify(`Added folder: ${pickedPath}`, 'ok');
    };
    const opened = window.MyServerAndroidBridge.backupPickLocalFolder();
    if (!opened) {
      notify('Folder picker is available in the Android app.', 'info');
    }
  }

  function _resolveBackupRouteUrls() {
    const active = getActiveServer();
    const candidates = [];
    const pushUrl = (u) => {
      const s = String(u || '').trim().replace(/\/+$/, '');
      if ((s.startsWith('http://') || s.startsWith('https://')) && !candidates.includes(s)) {
        candidates.push(s);
      }
    };
    pushUrl(window.__MYSERVER_ACTIVE_SERVER_URL__);
    if (active) {
      pushUrl(active.active_base_url);
      pushUrl(active.base_url);
      pushUrl(active.secondary_base_url);
    }
    pushUrl(window.__MYSERVER_ALT_SERVER_URL__);
    return {
      primary: candidates[0] || '',
      fallback: candidates[1] || '',
    };
  }

  async function saveBackupFormOptions() {
    const enabled = Boolean(document.getElementById('chkBkpAutoEnabled')?.checked);
    const intervalMinutes = Number(document.getElementById('selBkpInterval')?.value || 60);
    const wifiOnly = Boolean(document.getElementById('chkBkpWifiOnly')?.checked);
    const chargingOnly = Boolean(document.getElementById('chkBkpChargingOnly')?.checked);
    const preserveStructure = Boolean(document.getElementById('chkBkpPreserveStructure')?.checked);
    const includeVideos = Boolean(document.getElementById('chkBkpIncludeVideos')?.checked);

    const routes = _resolveBackupRouteUrls();
    const tok = (typeof authToken !== 'undefined' && authToken) || localStorage.getItem('myserver_auth_token') || '';
    const pk = getBackupProfileKey();

    try {
      const updated = await window.MyServerAndroidBridge.backupSaveConfig({
        profileKey: pk,
        enabled,
        intervalMinutes,
        wifiOnly,
        chargingOnly,
        preserveStructure,
        includeVideos,
        serverUrl: routes.primary,
        fallbackServerUrl: routes.fallback,
        authToken: tok,
      });
      androidState.backupConfig = updated;
      notify('Backup settings saved', 'ok');
    } catch (err) {
      notify(err.message || 'Failed to save backup settings', 'error');
    }
  }

  function requestBackupPermission() {
    window.MyServerAndroidBridge.backupRequestPermission();
    setTimeout(() => {
      loadBackupAll(true);
    }, 1500);
  }

  async function triggerBackupNow() {
    if (!window.MyServerAndroidBridge.backupHasPermission()) {
      requestBackupPermission();
      notify('Grant storage access first to back up media and EXIF data.', 'warn');
      return;
    }
    const routes = _resolveBackupRouteUrls();
    const tok = (typeof authToken !== 'undefined' && authToken) || localStorage.getItem('myserver_auth_token') || '';
    const pk = getBackupProfileKey();
    if (!routes.primary || !tok) {
      notify('Sign in to a MyServer backend first.', 'warn');
      return;
    }
    const st = await window.MyServerAndroidBridge.backupStartNow(routes.primary, routes.fallback, tok, pk);
    androidState.backupStatus = st;
    renderBackupStatus(st);
  }

  async function pauseBackup() {
    const st = await window.MyServerAndroidBridge.backupPause();
    androidState.backupStatus = st;
    renderBackupStatus(st);
  }

  async function resumeBackup() {
    const st = await window.MyServerAndroidBridge.backupResume();
    androidState.backupStatus = st;
    renderBackupStatus(st);
  }

  async function stopBackup() {
    const st = await window.MyServerAndroidBridge.backupStop();
    androidState.backupStatus = st;
    renderBackupStatus(st);
  }

  async function retryFailedBackup() {
    if (!window.MyServerAndroidBridge.backupHasPermission()) {
      requestBackupPermission();
      notify('Grant storage access first to retry failed backups.', 'warn');
      return;
    }
    const routes = _resolveBackupRouteUrls();
    const tok = (typeof authToken !== 'undefined' && authToken) || localStorage.getItem('myserver_auth_token') || '';
    const pk = getBackupProfileKey();
    if (!routes.primary || !tok) {
      notify('Sign in to a MyServer backend first.', 'warn');
      return;
    }
    const st = await window.MyServerAndroidBridge.backupRetryFailed(routes.primary, routes.fallback, tok, pk);
    androidState.backupStatus = st;
    renderBackupStatus(st);
  }

  async function clearFailedBackup() {
    const st = await window.MyServerAndroidBridge.backupClearFailed();
    androidState.backupStatus = st;
    renderBackupStatus(st);
    notify('Cleared failed backup list', 'ok');
  }

  async function openBackupDestModal() {
    androidState.lastFocusedTrigger = document.activeElement;
    const cfg = androidState.backupConfig || await window.MyServerAndroidBridge.backupGetConfig();
    const curTarget = String(cfg.targetFolder || 'Backups/Android').trim();
    const inp = document.getElementById('backupDestManualInput');
    if (inp) inp.value = curTarget;
    const modal = document.getElementById('backupDestModal');
    if (modal) modal.classList.add('active');
    await loadBackupDestDir('');
  }

  function closeBackupDestModal() {
    const modal = document.getElementById('backupDestModal');
    if (modal) modal.classList.remove('active');
  }

  async function loadBackupDestDir(relPath) {
    const clean = String(relPath || '').replace(/^\/+|\/+$/g, '');
    androidState.backupBrowsePath = clean;
    const bc = document.getElementById('backupDestBrowseBreadcrumb');
    if (bc) bc.textContent = clean ? `/${clean}` : '/';
    const inp = document.getElementById('backupDestManualInput');
    if (inp && clean) inp.value = `${clean}/MobileBackup`;
    const listEl = document.getElementById('backupDestFolderList');
    if (!listEl) return;
    listEl.innerHTML = '<div class="t-meta">Loading folders...</div>';
    try {
      const origin = typeof backendOrigin !== 'undefined' ? backendOrigin : '';
      const fn = typeof authFetch === 'function' ? authFetch : fetch;
      const res = await fn(`${origin}/api/v1/storage/browse-files?path=${encodeURIComponent(clean)}`);
      if (!res.ok) throw new Error(`HTTP ${res.status}`);
      const data = await res.json();
      const dirs = (Array.isArray(data.items) ? data.items : []).filter((it) => it && it.is_dir && it.name !== '.trash');
      let html = '';
      if (clean) {
        const parent = clean.includes('/') ? clean.slice(0, clean.lastIndexOf('/')) : '';
        html += `<button type="button" class="server-card" style="width:100%;text-align:left;cursor:pointer;" onclick="window.MyServerAndroidUI.loadBackupDestDir('${escapeHtml(parent)}')"><span class="t-body-strong">.. (Up)</span></button>`;
      }
      if (!dirs.length) {
        html += '<div class="t-meta" style="padding:8px 4px;">No subfolders here. Type a folder path above or tap + Folder.</div>';
      } else {
        html += dirs.map((d) => {
          const nextP = clean ? `${clean}/${d.name}` : d.name;
          return `<div class="server-card" style="display:flex;align-items:center;justify-content:space-between;gap:8px;">
            <button type="button" style="flex:1;text-align:left;background:none;border:0;color:var(--ink);cursor:pointer;padding:2px 0;" onclick="window.MyServerAndroidUI.loadBackupDestDir('${escapeHtml(nextP)}')">
              <span class="t-body-strong truncate">${escapeHtml(d.name)}</span>
            </button>
            <button type="button" class="btn btn-sec btn-sm" onclick="document.getElementById('backupDestManualInput').value='${escapeHtml(nextP)}'">Select</button>
          </div>`;
        }).join('');
      }
      listEl.innerHTML = html;
    } catch (err) {
      listEl.innerHTML = `<div class="t-meta">Sign in to browse server folders or enter destination path above.</div>`;
    }
  }

  async function createBackupDestSubfolder() {
    const inp = document.getElementById('backupDestManualInput');
    const raw = (inp?.value || '').trim().replace(/^\/+|\/+$/g, '');
    if (!raw) return;
    try {
      const origin = typeof backendOrigin !== 'undefined' ? backendOrigin : '';
      const fn = typeof authFetch === 'function' ? authFetch : fetch;
      const res = await fn(`${origin}/api/v1/storage/mkdir`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ path: raw }),
      });
      if (!res.ok) throw new Error(`HTTP ${res.status}`);
      notify(`Created folder "${raw}"`, 'ok');
      const parent = raw.includes('/') ? raw.slice(0, raw.lastIndexOf('/')) : '';
      await loadBackupDestDir(parent);
      if (inp) inp.value = raw;
    } catch (err) {
      notify(err.message || 'Could not create server folder', 'error');
    }
  }

  async function confirmBackupDestFolder() {
    const inp = document.getElementById('backupDestManualInput');
    const clean = (inp?.value || '').trim().replace(/^\/+|\/+$/g, '');
    if (!clean || clean.includes('..')) {
      notify('Enter a valid destination folder path.', 'warn');
      return;
    }
    const pk = _syncActiveBackupProfileSession();
    const routes = _resolveBackupRouteUrls();
    const tok = (typeof authToken !== 'undefined' && authToken) || localStorage.getItem('myserver_auth_token') || '';
    const updated = await window.MyServerAndroidBridge.backupSaveConfig({
      profileKey: pk,
      serverUrl: routes.primary,
      fallbackServerUrl: routes.fallback,
      authToken: tok,
      targetFolder: clean,
    });
    androidState.backupConfig = updated;
    renderBackupConfig(updated);
    closeBackupDestModal();
    notify(`Backup destination set to "${clean}"`, 'ok');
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
    if (document.getElementById('backupDestModal')?.classList.contains('active')) closeBackupDestModal();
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
      updateServerIndicators();
      applyAndroidTranslations();
      if (!androidState.servers.length) {
        document.getElementById('authOverlay')?.classList.remove('active');
        openSetupWizard(false);
      } else {
        await resolveActiveRouteAndSync(true);
        if (typeof checkAuthOnLoad === 'function') {
          checkAuthOnLoad();
        }
      }
    } catch (_) {
      applyAndroidTranslations();
      if (!androidState.servers.length) {
        document.getElementById('authOverlay')?.classList.remove('active');
        openSetupWizard(false);
      } else {
        await resolveActiveRouteAndSync(true);
        if (typeof checkAuthOnLoad === 'function') {
          checkAuthOnLoad();
        }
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

  window.addEventListener('online', () => {
    resolveActiveRouteAndSync(true);
  });

  window.bootstrapAndroidShell = bootstrapAndroidShell;
  window.applyAndroidTranslations = applyAndroidTranslations;
  window.openBackupView = openBackupView;
  window.MyServerAndroidUI = {
    openSetupWizard,
    editServer,
    closeSetupWizard,
    getActiveServer,
    getActiveServerId: () => androidState.activeServerId || '',
    setWizardStep,
    runWizardConnectionTest,
    submitWizardSave,
    openServerManagerModal,
    switchServerModalTab,
    closeServerManagerModal,
    switchServer,
    setServerRoutePref,
    checkActiveServerRoute,
    deleteServer,
    refreshEasyTierState,
    startEasyTierMesh,
    stopEasyTierMesh,
    openBackupView,
    refreshLocalBackupFolders,
    toggleLocalBackupFolder,
    pickLocalBackupFolder,
    saveBackupFormOptions,
    requestBackupPermission,
    triggerBackupNow,
    pauseBackup,
    resumeBackup,
    stopBackup,
    retryFailedBackup,
    clearFailedBackup,
    openBackupDestModal,
    closeBackupDestModal,
    loadBackupDestDir,
    createBackupDestSubfolder,
    confirmBackupDestFolder,
  };

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', bootstrapAndroidShell);
  } else {
    bootstrapAndroidShell();
  }
})();
